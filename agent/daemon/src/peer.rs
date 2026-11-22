//! 设备之间（协议 §7.6）：发起方的等待表、目标方的审批表、名单与超时。
//!
//! 请求与结果都经 relay 走密文，`req` 是唯一的对应关系：发出前在 [`Pending`] 里登记一个
//! one-shot，结果到达（或超时）后把登记拿掉，迟到的结果就没人接、直接丢弃。

use std::collections::HashMap;
use std::sync::Mutex;
use std::time::Duration;

use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use nion_agent_protocol::crypto::verify_roster;
use nion_agent_protocol::{
    now_ms, Msg, OpErrorCode, Via, FS_CHUNK_MAX,
};
use rand::RngCore;
use tokio::sync::oneshot;

use crate::hub::Ctx;

/// 等手机审批的上限（§7.6）。
pub const APPROVAL_WAIT: Duration = Duration::from_secs(10 * 60);
/// `fs.*` 请求的超时。
pub const FS_TIMEOUT: Duration = Duration::from_secs(60);
/// `agent.ask` 请求的超时。
pub const ASK_TIMEOUT: Duration = Duration::from_secs(30 * 60);
/// `settings.request` 的超时。
pub const SETTINGS_TIMEOUT: Duration = Duration::from_secs(10 * 60);

/// 发起方等结果的超时 = 基础超时 + 等审批的余量（§7.6）。
pub fn with_approval(base: Duration) -> Duration {
    base + APPROVAL_WAIT
}

/// `shell.exec` 的等结果超时：`timeout_ms` + 30 秒，再加审批余量。
pub fn exec_timeout(timeout_ms: u64) -> Duration {
    with_approval(Duration::from_millis(timeout_ms) + Duration::from_secs(30))
}

/// 生成 `<prefix><32 位十六进制>`：协议里的 `r_…` / `a_…` / `w_…` 都是 uuid 去横线。
pub fn new_id(prefix: &str) -> String {
    let mut bytes = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut bytes);
    let hex: String = bytes.iter().map(|b| format!("{b:02x}")).collect();
    format!("{prefix}{hex}")
}

/// 发起方还没等到结果的请求：`req` → one-shot。
#[derive(Default)]
pub struct Pending {
    slots: Mutex<HashMap<String, oneshot::Sender<Msg>>>,
}

impl Pending {
    /// 空表。
    pub fn new() -> Self {
        Self::default()
    }

    /// 登记一个请求，返回等结果的一端。
    pub fn expect(&self, req: &str) -> oneshot::Receiver<Msg> {
        let (tx, rx) = oneshot::channel();
        self.slots.lock().unwrap().insert(req.to_string(), tx);
        rx
    }

    /// 撤销登记（请求还没发出去就失败了）。
    pub fn cancel(&self, req: &str) {
        self.slots.lock().unwrap().remove(req);
    }

    /// 收到一条结果：交给对应请求的接收端；没人等（超时、重复、伪造）时返回 false。
    pub fn resolve(&self, msg: &Msg) -> bool {
        let Some(req) = req_of(msg) else { return false };
        let Some(tx) = self.slots.lock().unwrap().remove(req) else { return false };
        tx.send(msg.clone()).is_ok()
    }
}

/// 目标方还没被手机拍板的审批：`approval` → one-shot（true = 允许）。
#[derive(Default)]
pub struct Approvals {
    slots: Mutex<HashMap<String, oneshot::Sender<bool>>>,
}

impl Approvals {
    /// 空表。
    pub fn new() -> Self {
        Self::default()
    }

    /// 登记一次审批，返回等决定的一端。
    pub fn expect(&self, approval: &str) -> oneshot::Receiver<bool> {
        let (tx, rx) = oneshot::channel();
        self.slots.lock().unwrap().insert(approval.to_string(), tx);
        rx
    }

    /// `mesh.approval.decide`：把决定交给正在等的那次审批；已经超时 / 不认识返回 false。
    pub fn decide(&self, approval: &str, allow: bool) -> bool {
        let Some(tx) = self.slots.lock().unwrap().remove(approval) else { return false };
        tx.send(allow).is_ok()
    }
}

/// 消息里的 `req`（请求与结果的对应关系）。
pub fn req_of(msg: &Msg) -> Option<&str> {
    match msg {
        Msg::FsList { req, .. }
        | Msg::FsRead { req, .. }
        | Msg::FsWrite { req, .. }
        | Msg::ShellExec { req, .. }
        | Msg::FsListResult { req, .. }
        | Msg::FsReadResult { req, .. }
        | Msg::FsWriteResult { req, .. }
        | Msg::ShellExecResult { req, .. }
        | Msg::OpError { req, .. }
        | Msg::AgentAsk { req, .. }
        | Msg::AgentAskResult { req, .. }
        | Msg::SettingsRequest { req, .. }
        | Msg::SettingsResult { req, .. } => Some(req),
        _ => None,
    }
}

/// 消息里的 `via`（只有设备间请求带）。
pub fn via_of(msg: &Msg) -> Option<&Via> {
    match msg {
        Msg::FsList { via, .. }
        | Msg::FsRead { via, .. }
        | Msg::FsWrite { via, .. }
        | Msg::ShellExec { via, .. } => via.as_ref(),
        Msg::AgentAsk { via, .. } | Msg::SettingsRequest { via, .. } => Some(via),
        _ => None,
    }
}

/// 审批卡片里的 `op`：原请求去掉 `req` / `via`，`fs.write` 的 `data` 换成解码后的字节数。
///
/// 返回 Err 说明请求本身非法（base64 坏了、块超限），不必再打扰用户。
pub fn approval_op(msg: &Msg) -> Result<serde_json::Value, (OpErrorCode, String)> {
    let mut value = serde_json::to_value(msg).expect("业务消息必须可序列化");
    let obj = value.as_object_mut().expect("业务消息是 JSON 对象");
    obj.remove("req");
    obj.remove("via");
    if let Msg::FsWrite { data, .. } = msg {
        let bytes = STANDARD
            .decode(data.as_bytes())
            .map_err(|e| (OpErrorCode::BadRequest, format!("data 不是标准 base64：{e}")))?;
        if bytes.len() > FS_CHUNK_MAX {
            return Err((
                OpErrorCode::TooLarge,
                format!("一块最多 {FS_CHUNK_MAX} 字节，收到 {}", bytes.len()),
            ));
        }
        obj.insert("size".into(), bytes.len().into());
        obj.remove("data");
    }
    Ok(value)
}

/// 目标方发一条 `mesh.approval` 给手机并等决定；超时（手机不在线）按拒绝。
pub async fn ask_approval(ctx: &Ctx, approval: &str, from: &str, via: &Via, op: serde_json::Value) -> bool {
    let rx = ctx.approvals.expect(approval);
    ctx.emit(&Msg::MeshApproval {
        approval: approval.to_string(),
        from: from.to_string(),
        via: via.clone(),
        op,
        at: now_ms(),
    });
    match tokio::time::timeout(APPROVAL_WAIT, rx).await {
        Ok(Ok(allow)) => allow,
        // 超时或审批表被丢掉了（daemon 重启）：都当用户没同意。
        _ => false,
    }
}

/// 发一个设备间请求并等结果；超时返回 None（迟到的结果没人接，直接丢）。
pub async fn request(ctx: &Ctx, to: &str, msg: Msg, timeout: Duration) -> Option<Msg> {
    let req = req_of(&msg).expect("请求必须带 req").to_string();
    let rx = ctx.pending.expect(&req);
    ctx.emit_to(to, &msg);
    match tokio::time::timeout(timeout, rx).await {
        Ok(Ok(reply)) => Some(reply),
        // 超时：把登记撤掉，之后的迟到结果没人接（直接丢弃）。
        _ => {
            ctx.pending.cancel(&req);
            None
        }
    }
}

/// 收下一份名单：只认信任的 user 签的，并且 `issued_at` 比本地的新（§7.6）。
///
/// 验不过（别的 user 签的、签名坏了、时间不比已存的晚、某一台设备的背书不对）整份丢弃。
pub fn accept_roster(ctx: &Ctx, roster: &str) -> bool {
    let Some(payload) = verify_roster(roster) else {
        eprintln!("[daemon] 设备名单验不过（签名 / 设备背书），整份丢弃");
        return false;
    };
    let trust = match ctx.store.trust() {
        Ok(Some(trust)) => trust,
        Ok(None) => return false,
        Err(e) => {
            eprintln!("[daemon] 读信任状态失败：{e:#}");
            return false;
        }
    };
    if payload.user != trust.user_id {
        eprintln!("[daemon] 设备名单不是信任的手机签的（{}），丢弃", payload.user);
        return false;
    }
    let stored_at = match ctx.store.roster() {
        Ok(Some(stored)) => stored.issued_at,
        Ok(None) => i64::MIN,
        Err(e) => {
            eprintln!("[daemon] 读设备名单失败：{e:#}");
            return false;
        }
    };
    if payload.issued_at <= stored_at {
        eprintln!("[daemon] 设备名单不比已存的（{}）新，丢弃", payload.issued_at);
        return false;
    }
    if let Err(e) = ctx.store.set_roster(&payload) {
        eprintln!("[daemon] 保存设备名单失败：{e:#}");
        return false;
    }
    eprintln!(
        "[daemon] 收到设备名单：{} 台设备，签发时间 {}",
        payload.devices.len(),
        payload.issued_at
    );
    true
}

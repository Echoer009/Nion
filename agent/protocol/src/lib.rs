//! Nion Super Agent 线协议类型（见 docs/super-agent/protocol.md）。
//!
//! relay 只用 [`ClientFrame`] / [`ServerFrame`] 信封；业务消息 [`Msg`] 由 daemon 解析，relay 透传为 `serde_json::Value`。

use serde::{Deserialize, Serialize};

/// 协议版本，随 `/v1` 前缀一起变化。
pub const PROTOCOL_VERSION: u32 = 1;

/// owner 身份的固定 id。
pub const OWNER_ID: &str = "owner";

/// 单帧上限（字节）。
pub const MAX_FRAME_BYTES: usize = 1024 * 1024;

/// 关闭码：凭据无效。
pub const CLOSE_UNAUTHORIZED: u16 = 4401;
/// 关闭码：设备已被删除。
pub const CLOSE_DEVICE_REMOVED: u16 = 4403;
/// 关闭码：被同身份的新连接顶掉。
pub const CLOSE_REPLACED: u16 = 4409;

/// 设备摘要（owner 看到的设备列表项）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DeviceSummary {
    pub id: String,
    pub name: String,
    pub os: String,
    pub online: bool,
    pub last_seen: Option<i64>,
    pub paired_at: i64,
}

/// 客户端发给 relay 的信封帧。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum ClientFrame {
    /// 发送一条业务消息给 `to`。`id` 是发送方自增序号，用于幂等。
    Send { id: u64, to: String, msg: serde_json::Value },
    /// 累计确认：`seq` 及之前的投递都已处理。
    Ack { seq: u64 },
}

/// relay 发给客户端的信封帧。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum ServerFrame {
    /// 连接成功后的第一帧。owner 带设备列表。
    /// `last_id`：relay 已接受的该身份最大发送 id。客户端若发现它大于自己分配过的最大 id，说明本地计数被重置，
    /// 必须把未确认帧重新编号到 `last_id` 之后，否则会被当成重复吞掉。
    Hello {
        you: String,
        #[serde(default)]
        last_id: u64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        devices: Option<Vec<DeviceSummary>>,
    },
    /// 发送已入队。
    Accepted { id: u64 },
    /// 发送被拒（不会重试成功）。
    Rejected { id: u64, error: String },
    /// 投递一条消息。
    Deliver { seq: u64, from: String, at: i64, msg: serde_json::Value },
    /// 设备上下线（只发给 owner）。
    Presence { device: String, online: bool, at: i64 },
}

/// 一个可用（或不可用）的 agent。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AgentInfo {
    pub id: String,
    pub name: String,
    pub version: Option<String>,
    pub ready: bool,
    pub note: Option<String>,
}

/// 权限请求的一个选项（`kind` 原样取自 ACP）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PermissionOption {
    pub option_id: String,
    pub name: String,
    pub kind: String,
}

/// 计划条目。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PlanEntry {
    pub content: String,
    pub status: String,
}

/// Worker 状态。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WorkerState {
    Starting,
    Running,
    Waiting,
    Idle,
    Stopped,
    Failed,
}

/// `worker.event` 的种类。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EventKind {
    User,
    Agent,
    Thought,
    Tool,
    Plan,
    TurnEnd,
    System,
}

/// 块操作：替换或追加。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum BlockOp {
    Set,
    Append,
}

/// 业务消息（信封里的 `msg`）。未知 type 由调用方忽略。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type")]
pub enum Msg {
    // ---- owner -> device ----
    #[serde(rename = "device.refresh")]
    DeviceRefresh,
    #[serde(rename = "worker.spawn")]
    WorkerSpawn { worker: String, agent: String, cwd: String, title: String, prompt: String },
    #[serde(rename = "worker.send")]
    WorkerSend { worker: String, text: String },
    #[serde(rename = "worker.decide")]
    WorkerDecide { worker: String, request_id: String, option_id: String },
    #[serde(rename = "worker.cancel")]
    WorkerCancel { worker: String },
    #[serde(rename = "worker.stop")]
    WorkerStop { worker: String },

    // ---- device -> owner ----
    #[serde(rename = "device.info")]
    DeviceInfo {
        name: String,
        os: String,
        arch: String,
        hostname: String,
        daemon_version: String,
        home: String,
        roots: Vec<String>,
        tags: Vec<String>,
        agents: Vec<AgentInfo>,
    },
    #[serde(rename = "worker.state")]
    WorkerStateMsg {
        worker: String,
        state: WorkerState,
        agent: String,
        cwd: String,
        title: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        session_id: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        detail: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        summary: Option<String>,
        at: i64,
    },
    #[serde(rename = "worker.event")]
    WorkerEvent {
        worker: String,
        n: u64,
        block: String,
        kind: EventKind,
        op: BlockOp,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        text: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        title: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        status: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        entries: Option<Vec<PlanEntry>>,
        at: i64,
    },
    #[serde(rename = "worker.permission")]
    WorkerPermission {
        worker: String,
        request_id: String,
        title: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        detail: Option<String>,
        options: Vec<PermissionOption>,
        at: i64,
    },
    #[serde(rename = "worker.permission_resolved")]
    WorkerPermissionResolved {
        worker: String,
        request_id: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        option_id: Option<String>,
    },
}

/// 当前 Unix 毫秒。
pub fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 线上 JSON 形状必须和协议文档一致（Kotlin 端按文档手写）。
    #[test]
    fn wire_shapes_match_spec() {
        let f = ClientFrame::Send { id: 17, to: "dev_x".into(), msg: serde_json::json!({"type":"device.refresh"}) };
        assert_eq!(serde_json::to_value(&f).unwrap(), serde_json::json!({"t":"send","id":17,"to":"dev_x","msg":{"type":"device.refresh"}}));

        let m = Msg::WorkerStateMsg {
            worker: "w_1".into(), state: WorkerState::Idle, agent: "omp".into(), cwd: "/r".into(), title: "t".into(),
            session_id: None, detail: None, summary: Some("done".into()), at: 5,
        };
        assert_eq!(
            serde_json::to_value(&m).unwrap(),
            serde_json::json!({"type":"worker.state","worker":"w_1","state":"idle","agent":"omp","cwd":"/r","title":"t","summary":"done","at":5})
        );

        let e: Msg = serde_json::from_value(serde_json::json!({
            "type":"worker.event","worker":"w_1","n":3,"block":"a1","kind":"turn_end","op":"set","text":"end_turn","at":1
        })).unwrap();
        assert!(matches!(e, Msg::WorkerEvent { kind: EventKind::TurnEnd, op: BlockOp::Set, n: 3, .. }));

        let r = ServerFrame::Hello { you: "dev_x".into(), last_id: 0, devices: None };
        assert_eq!(serde_json::to_value(&r).unwrap(), serde_json::json!({"t":"hello","you":"dev_x","last_id":0}));
    }
}

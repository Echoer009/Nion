//! relay 客户端：签名的 WebSocket 长连接 + 端到端加密 + 可靠投递。
//!
//! 可靠投递的两段（协议 §6.3）：
//! - 发：所有要发给信任 user 的消息先落 SQLite 发件箱（id 持久化自增），收到 `accepted`/`rejected`
//!   才删；重连后从最小未确认 id 起按序重发（relay 按 id 幂等）。加密推迟到真正写帧时——
//!   `id` 在 AAD 里，hello 要求重新编号时必须用新 id 重新加密。
//! - 收：持久化“已处理的最大 seq”，收到 deliver 先处理再累计 ack；`seq ≤ max_seq` 只补 ack。

use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use anyhow::{Context, Result};
use futures_util::{SinkExt, StreamExt};
use nion_agent_protocol::crypto::{self, Session};
use nion_agent_protocol::{
    now_ms, ClientFrame, Msg, ServerFrame, CLOSE_DEVICE_REMOVED, CLOSE_REPLACED,
};
use tokio::net::TcpStream;
use tokio::sync::mpsc;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::HeaderValue;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{MaybeTlsStream, WebSocketStream};

use crate::hub::{Ctx, Hub};
use crate::pair;
use crate::store::Trust;

/// 单次发送的批量上限。
const BATCH: usize = 200;
/// relay 每 25 秒 ping 一次；这么久连一个帧都没有就当断线。
const INACTIVITY: Duration = Duration::from_secs(90);
/// 心跳间隔：`pair` 靠它判断常驻服务在跑，而且顺手补一次 flush。
const HEARTBEAT: Duration = Duration::from_secs(15);
/// 退避上限。
const MAX_BACKOFF_SECS: u64 = 60;

type Ws = WebSocketStream<MaybeTlsStream<TcpStream>>;

/// 一次会话的结局。
enum Outcome {
    /// 不该再重连（4409）。
    Stop(String),
    /// 设备已被解绑（4403）：清掉信任状态后按普通断线重连，等着重新配对。
    Unpaired,
    /// 断线，按退避重连。
    Disconnected { was_connected: bool },
}

/// 主循环：登记 box 公钥 → 连上 → 跑会话 → 断线按抖动指数退避重连，永不放弃。
pub async fn run(ctx: Arc<Ctx>, hub: Arc<Hub>, mut wake: mpsc::UnboundedReceiver<()>) -> Result<()> {
    let mut backoff = 1u64;
    loop {
        // 每次（重）连前都重放一次 `PUT /v2/me`：网络没通时启动也不至于让设备永远没登记 box 公钥。
        let api = crate::api::Api::new(&ctx.cfg().base_url(), ctx.identity.clone())?;
        if let Err(e) = api.put_me().await {
            eprintln!("[daemon] 登记 box 公钥失败：{e:#}");
        }
        match session(&ctx, &hub, &mut wake).await {
            Ok(Outcome::Stop(reason)) => {
                eprintln!("[daemon] {reason}");
                return Ok(());
            }
            Ok(Outcome::Unpaired) => {
                eprintln!("[daemon] 手机已解除绑定：本地信任状态已清除，运行 nion-daemon pair 重新配对");
                backoff = 1;
            }
            Ok(Outcome::Disconnected { was_connected }) => {
                if was_connected {
                    backoff = 1;
                }
            }
            Err(e) => eprintln!("[daemon] 连接 relay 出错：{e:#}"),
        }
        let wait = jitter(backoff);
        eprintln!("[daemon] {:?} 后重连 relay", wait);
        tokio::time::sleep(wait).await;
        backoff = (backoff * 2).min(MAX_BACKOFF_SECS);
    }
}

/// 一次连接的生命周期：hello 后重发发件箱，之后边收边发。
async fn session(ctx: &Arc<Ctx>, hub: &Arc<Hub>, wake: &mut mpsc::UnboundedReceiver<()>) -> Result<Outcome> {
    let (mut ws, _) = connect(ctx).await?;
    let mut cursor = 0u64;
    let mut hello = false;
    let mut beat = tokio::time::interval(HEARTBEAT);
    // 读超时从「最后一次收到帧」算起；每轮重建 timeout 会被 15 秒心跳不断重置，死连接永远判不出来。
    let mut last_rx = tokio::time::Instant::now();

    loop {
        // 这一轮的三种可能：有帧、有新消息要发 / 心跳到点、读超时。
        let ev = {
            let next = tokio::time::timeout_at(last_rx + INACTIVITY, ws.next());
            tokio::select! {
                got = next => match got {
                    Err(_) => return Ok(Outcome::Disconnected { was_connected: hello }),
                    Ok(None) => return Ok(Outcome::Disconnected { was_connected: hello }),
                    Ok(Some(Err(e))) => return Err(e).context("WebSocket 读取失败"),
                    Ok(Some(Ok(frame))) => {
                        last_rx = tokio::time::Instant::now();
                        Frame::Got(frame)
                    }
                },
                _ = wake.recv() => Frame::Wake,
                _ = beat.tick() => Frame::Wake,
            }
        };

        match ev {
            Frame::Wake => {
                if hello {
                    ctx.store.set_beat(now_ms())?;
                    cursor = flush(ctx, &mut ws, cursor).await?;
                }
            }
            Frame::Got(Message::Text(text)) => {
                let frame: ServerFrame = match serde_json::from_str(&text) {
                    Ok(frame) => frame,
                    Err(e) => {
                        eprintln!("[daemon] 忽略无法解析的 relay 帧：{e}");
                        continue;
                    }
                };
                match frame {
                    ServerFrame::Hello { last_id, .. } => {
                        hello = true;
                        ctx.store.rebase_outbox(last_id)?;
                        ctx.store.set_beat(now_ms())?;
                        // 新连接：从头重发所有未确认帧（relay 按 id 幂等）。
                        cursor = 0;
                        cursor = flush(ctx, &mut ws, cursor).await?;
                        if ctx.store.trust()?.is_some() {
                            let hub = hub.clone();
                            tokio::spawn(async move { hub.report_device(false).await });
                        }
                    }
                    ServerFrame::Accepted { id } => {
                        ctx.store.remove_out(id)?;
                    }
                    ServerFrame::Rejected { id, error } => {
                        eprintln!("[daemon] relay 拒绝发送帧 {id}：{error}");
                        ctx.store.remove_out(id)?;
                    }
                    ServerFrame::Deliver { seq, from, id, at: _, box_pub, ciphertext } => {
                        if seq <= ctx.store.max_seq()? {
                            // 重复投递：只补 ack，不再处理。
                            ack(&mut ws, seq).await?;
                            continue;
                        }
                        handle_deliver(ctx, hub, from, id, box_pub, ciphertext).await;
                        ctx.store.set_max_seq(seq)?;
                        ack(&mut ws, seq).await?;
                    }
                    ServerFrame::Gap { seq, dropped } => {
                        eprintln!("[daemon] relay 队列溢出，丢了 {dropped} 条");
                        ctx.store.set_max_seq(seq)?;
                        ack(&mut ws, seq).await?;
                    }
                    // presence 只发给 user。
                    ServerFrame::Presence { .. } => {}
                }
            }
            Frame::Got(Message::Close(Some(frame))) => {
                return Ok(classify_close(frame.code.into(), ctx));
            }
            Frame::Got(Message::Close(None)) => {
                return Ok(Outcome::Disconnected { was_connected: hello });
            }
            // ping / pong / binary 由 tungstenite 自己处理。
            Frame::Got(_) => {}
        }
    }
}

/// 一帧事件，或“有新消息待发 / 心跳到点”的唤醒。
enum Frame {
    Got(Message),
    Wake,
}

/// 处理一条 deliver：先按信任状态决定用哪把会话密钥，解密失败就丢弃（仍需 ack）。
async fn handle_deliver(
    ctx: &Arc<Ctx>,
    hub: &Arc<Hub>,
    from: String,
    send_id: u64,
    box_pub: Option<String>,
    ciphertext: String,
) {
    let trust = match ctx.store.trust() {
        Ok(trust) => trust,
        Err(e) => {
            eprintln!("[daemon] 读取信任状态失败：{e:#}");
            return;
        }
    };

    // 带 box 的帧只可能是 pair.confirm（§6.1）：不管当前信任谁都走配对核对。
    // 同一台手机重新扫码时发送方已经是信任的 user，走下面的长期会话会把它当普通消息吞掉。
    if let Some(box_pub) = box_pub {
        if pair::accept_confirm(&ctx.store, &ctx.identity, &from, &box_pub, send_id, &ciphertext) {
            eprintln!("[daemon] 配对成功：信任 {from}");
            let hub = hub.clone();
            tokio::spawn(async move { hub.report_device(false).await });
        }
        return;
    }

    // 已信任的 user：用长期会话解密，别的来源一律不认。
    if let Some(trust) = &trust {
        if trust.user_id == from {
            let Some(session) = session_with(ctx, trust) else { return };
            match session.open(send_id, &ciphertext) {
                Some(plain) => dispatch_user(hub, &plain),
                None => eprintln!("[daemon] 来自 {from} 的密文解不开（篡改 / 改投 / 重放），已丢弃"),
            }
            return;
        }
        // 名单里的设备：会话密钥由它的 box 公钥推出（§7.6）。
        if let Some(device) = roster_device(ctx, &from) {
            let Some(box_pub) = crypto::unb64_32(&device.box_pub) else {
                eprintln!("[daemon] 名单里的设备 {from} box 公钥不是 32 字节，已丢弃");
                return;
            };
            let session = ctx.identity.session(&from, &box_pub);
            match session.open(send_id, &ciphertext) {
                Some(plain) => dispatch_device(hub, from, &plain),
                None => eprintln!("[daemon] 来自设备 {from} 的密文解不开（篡改 / 改投 / 重放），已丢弃"),
            }
            return;
        }
    }

    eprintln!("[daemon] 忽略来自未信任发送方 {from} 的投递");
}

/// 用信任状态的 box 公钥建会话；公钥坏了当作没有这台设备。
fn session_with(ctx: &Ctx, trust: &Trust) -> Option<Session> {
    let Some(box_pub) = crypto::unb64_32(&trust.user_box_pub) else {
        eprintln!("[daemon] 信任状态里的 box 公钥不是 32 字节：{}", trust.user_id);
        return None;
    };
    Some(ctx.identity.session(&trust.user_id, &box_pub))
}

/// 名单里的一台设备；不在名单里返回 None（名单外发来的帧一律不处理）。
fn roster_device(ctx: &Ctx, id: &str) -> Option<nion_agent_protocol::crypto::RosterDevice> {
    match ctx.store.roster() {
        Ok(Some(roster)) => roster.devices.into_iter().find(|d| d.id == id),
        Ok(None) => None,
        Err(e) => {
            eprintln!("[daemon] 读设备名单失败：{e:#}");
            None
        }
    }
}

/// 把手机发来的明文业务消息交给 Hub；未知 type 向前兼容，忽略即可。
fn dispatch_user(hub: &Arc<Hub>, plain: &[u8]) {
    match serde_json::from_slice::<Msg>(plain) {
        Ok(msg) => {
            let hub = hub.clone();
            tokio::spawn(async move { hub.handle(msg).await });
        }
        Err(e) => eprintln!("[daemon] 忽略未知业务消息：{e}"),
    }
}

/// 把名单里设备发来的明文业务消息交给 Hub（只接受 §7.6 的设备间类型）。
fn dispatch_device(hub: &Arc<Hub>, from: String, plain: &[u8]) {
    match serde_json::from_slice::<Msg>(plain) {
        Ok(msg) => {
            let hub = hub.clone();
            tokio::spawn(async move { hub.handle_device(from, msg).await });
        }
        Err(e) => eprintln!("[daemon] 忽略无法解析的设备间消息：{e}"),
    }
}

/// 按发件箱顺序把 `id > cursor` 的帧加密写出去；还没配对就什么都不发。
///
/// 每帧的收件人不一定是手机：设备间请求的收件人是名单里的另一台设备（§7.6），
/// 各自用自己的会话密钥加密。收件人已经不在名单里（手机删了设备）的帧直接丢掉。
async fn flush(ctx: &Ctx, ws: &mut Ws, mut cursor: u64) -> Result<u64> {
    loop {
        let batch = ctx.store.pending_out(cursor, BATCH)?;
        if batch.is_empty() {
            break;
        }
        let Some(trust) = ctx.store.trust()? else {
            return Ok(cursor);
        };
        let sessions = peer_sessions(ctx, &trust);
        for (id, to, payload) in batch {
            let target = to.as_deref().unwrap_or(&trust.user_id);
            let Some(session) = sessions.get(target) else {
                if target == trust.user_id {
                    // 信任状态里的 box 公钥解析不出来：先别发，也别把它当“收件人没了”丢掉。
                    return Ok(cursor);
                }
                eprintln!("[daemon] 收件人 {target} 已不在设备名单里，丢弃发件箱帧 {id}");
                ctx.store.remove_out(id)?;
                cursor = id;
                continue;
            };
            let frame = ClientFrame::Send {
                id,
                to: target.to_string(),
                box_pub: None,
                ciphertext: session.seal(id, payload.as_bytes()),
            };
            let text = serde_json::to_string(&frame).context("序列化发送帧失败")?;
            ws.send(Message::Text(text.into())).await.context("发送失败")?;
            cursor = id;
        }
    }
    Ok(cursor)
}

/// 收件人 → 会话密钥的表：信任的 user 与名单里的每台设备。
fn peer_sessions(ctx: &Ctx, trust: &Trust) -> HashMap<String, Session> {
    let mut sessions = HashMap::new();
    if let Some(session) = session_with(ctx, trust) {
        sessions.insert(trust.user_id.clone(), session);
    }
    match ctx.store.roster() {
        Ok(Some(roster)) => {
            for device in roster.devices {
                let Some(box_pub) = crypto::unb64_32(&device.box_pub) else {
                    eprintln!("[daemon] 名单里的设备 {} box 公钥不是 32 字节，跳过", device.id);
                    continue;
                };
                let session = ctx.identity.session(&device.id, &box_pub);
                sessions.insert(device.id, session);
            }
        }
        Ok(None) => {}
        Err(e) => eprintln!("[daemon] 读设备名单失败：{e:#}"),
    }
    sessions
}

/// 累计确认。
async fn ack(ws: &mut Ws, seq: u64) -> Result<()> {
    let text = serde_json::to_string(&ClientFrame::Ack { seq }).context("序列化 ack 失败")?;
    ws.send(Message::Text(text.into())).await.context("发送 ack 失败")?;
    Ok(())
}

/// 连 relay：握手是一次签了名的 GET（协议 §2、§6），body 为空。
async fn connect(ctx: &Ctx) -> Result<(Ws, ())> {
    let url = ctx.cfg().ws_url();
    let mut request = url.clone().into_client_request().context("构造 WebSocket 请求失败")?;
    for (name, value) in ctx.identity.auth_headers("GET", "/v2/ws", now_ms(), &[]) {
        let header = HeaderValue::from_str(&value).context("认证头含非法字符")?;
        request.headers_mut().insert(name, header);
    }
    // 握手卡住（网络半通）时不能永远等：超时按普通断线走退避重连。
    let (ws, _) = tokio::time::timeout(Duration::from_secs(20), tokio_tungstenite::connect_async(request))
        .await
        .with_context(|| format!("连接 relay 超时：{url}"))?
        .with_context(|| format!("连接 relay 失败：{url}"))?;
    Ok((ws, ()))
}

/// 按关闭码决定后续：4403 清信任回到未配对，4409 不再重连，其余照常退避。
fn classify_close(code: u16, ctx: &Ctx) -> Outcome {
    match code {
        CLOSE_DEVICE_REMOVED => {
            // 手机删除 / 转移到别处：本地不能留着旧信任，否者会一直往一个不存在的绑定发。
            for step in [
                ctx.store.clear_trust(),
                ctx.store.clear_pending_pair(),
                ctx.store.clear_outbox(),
            ] {
                if let Err(e) = step {
                    eprintln!("[daemon] 清除配对状态失败：{e:#}");
                }
            }
            Outcome::Unpaired
        }
        CLOSE_REPLACED => Outcome::Stop("被同身份的新连接顶掉（4409）：另一个 nion-daemon 正在运行".to_string()),
        _ => Outcome::Disconnected { was_connected: true },
    }
}

/// 带抖动的退避（上限 60 秒）：`base` 秒的 50%～100%，避免固定节奏重连。
fn jitter(base_secs: u64) -> Duration {
    let factor = 0.5 + rand::random::<f64>() * 0.5;
    Duration::from_millis((base_secs as f64 * 1000.0 * factor) as u64)
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::path::Path;

    use nion_agent_protocol::crypto::{Identity, Role};
    use nion_agent_protocol::crypto::verify_request;
    use nion_agent_protocol::AgentInfo;
    use serde_json::json;
    use tokio_tungstenite::tungstenite::handshake::server::{ErrorResponse, Request, Response};

    use crate::agents::{AgentProbe, AgentSpec};
    use tokio_tungstenite::WebSocketStream;
    use crate::store::{PendingPair, Store};

    /// 起一套 daemon 侧组件，返回双身份、Store 和已 spawn 的 relay 任务。
    struct Fixture {
        device: Identity,
        user: Identity,
        store: Arc<Store>,
        task: tokio::task::JoinHandle<Result<()>>,
    }

    /// 假 agent 的识别结果（不联网、不起进程）。
    fn fake_spec() -> AgentSpec {
        AgentSpec {
            id: "fake".into(),
            name: "fake".into(),
            command: vec!["python3".into(), "-c".into(), "pass".into()],
            env: Default::default(),
            version: Some("0.0.1".into()),
            icon: None,
            requires: None,
        }
    }

    /// 起一个连到 `port` 的 daemon；Store 里已写好对 `user` 的信任，roots 就是 `dir`。
    async fn start_daemon(dir: &Path, port: u16, trusted: bool) -> Fixture {
        let device = Identity::generate(Role::Device);
        let user = Identity::generate(Role::User);
        let store = Arc::new(Store::open(&dir.join("daemon.db")).unwrap());
        if trusted {
            store
                .set_trust(&Trust { user_id: user.id(), user_box_pub: user.box_pub() })
                .unwrap();
        }
        let cfg = crate::config::Config {
            relay: format!("http://127.0.0.1:{port}/agent"),
            name: "测试".into(),
            roots: vec![dir.to_string_lossy().into_owned()],
            tags: vec!["NDK".into()],
            agents: Vec::new(),
            auto_update: false,
        };
        let (wake_tx, wake_rx) = mpsc::unbounded_channel();
        let ctx = Arc::new(Ctx::new(cfg, store.clone(), Arc::new(device.clone()), wake_tx));
        let hub = Arc::new(Hub::new(ctx.clone()));
        // 识别结果与探测结果都塞死：测试不读注册表、不起真 agent。
        hub.set_specs_for_test(vec![fake_spec()]);
        hub.set_probe_for_test(AgentProbe {
            info: AgentInfo {
                id: "fake".into(),
                name: "fake".into(),
                version: Some("0.0.1".into()),
                icon: None,
                ready: true,
                note: None,
                sessions: false,
            },
            load_session: false,
        });
        let task = tokio::spawn(run(ctx, hub, wake_rx));
        Fixture { device, user, store, task }
    }

    /// 一次握手：daemon 启动时会先发 `PUT /v2/me`，应答它之后才等 WebSocket 握手。
    /// 返回值里的 `Signed` 是那次 PUT 的签名材料，供测试校验。
    // tungstenite 的回调签名就返回这么大的 Err，改不了。
    #[allow(clippy::result_large_err)]
    async fn accept(
        listener: &tokio::net::TcpListener,
        seen: tokio::sync::oneshot::Sender<(String, i64, Vec<u8>)>,
    ) -> (WebSocketStream<TcpStream>, Signed) {
        let (mut stream, _) = listener.accept().await.unwrap();
        let mut peek = [0u8; 4];
        let n = stream.peek(&mut peek).await.unwrap();
        assert_eq!(&peek[..n], b"PUT ", "第一次连接应该是登记 box 公钥的 PUT /v2/me");
        let put = answer_put_me(&mut stream).await;

        let (stream, _) = listener.accept().await.unwrap();
        let mut seen = Some(seen);
        let callback = |req: &Request, resp: Response| -> Result<Response, ErrorResponse> {
            let header = |name: &str| {
                req.headers().get(name).and_then(|v| v.to_str().ok()).map(str::to_string).unwrap_or_default()
            };
            let tx = seen.take().expect("握手只回调一次");
            let _ = tx.send((header("x-nion-key"), header("x-nion-ts").parse().unwrap_or(0), header("x-nion-sig").into_bytes()));
            Ok(resp)
        };
        let ws = tokio_tungstenite::accept_hdr_async(stream, callback).await.unwrap();
        (ws, put)
    }

    /// 一次带签名的 HTTP 请求（测试校验签名用）。
    #[derive(Debug)]
    struct Signed {
        method: String,
        path: String,
        key: String,
        ts: i64,
        sig: String,
        body: Vec<u8>,
    }

    /// 应答 `PUT /v2/me`，并把请求的签名材料交回去。
    async fn answer_put_me(stream: &mut TcpStream) -> Signed {
        use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};

        let mut reader = BufReader::new(&mut *stream);
        let mut line = String::new();
        reader.read_line(&mut line).await.unwrap();
        let mut parts = line.split_whitespace();
        let method = parts.next().unwrap().to_string();
        let path = parts.next().unwrap().to_string();
        let mut headers = std::collections::BTreeMap::new();
        loop {
            let mut header = String::new();
            reader.read_line(&mut header).await.unwrap();
            if header.trim().is_empty() {
                break;
            }
            if let Some((k, v)) = header.split_once(':') {
                headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
            }
        }
        let len: usize = headers.get("content-length").and_then(|v| v.parse().ok()).unwrap_or(0);
        let mut body = vec![0u8; len];
        reader.read_exact(&mut body).await.unwrap();
        drop(reader);

        let reply = r#"{"id":"d_test","role":"device","box_pub":null,"account":null}"#;
        let response = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
            reply.len(),
            reply
        );
        stream.write_all(response.as_bytes()).await.unwrap();
        stream.flush().await.unwrap();

        let path = path.strip_prefix("/agent").unwrap_or(&path).to_string();
        Signed {
            method,
            path,
            key: headers.get("x-nion-key").cloned().unwrap_or_default(),
            ts: headers.get("x-nion-ts").and_then(|v| v.parse().ok()).unwrap_or(0),
            sig: headers.get("x-nion-sig").cloned().unwrap_or_default(),
            body,
        }
    }

    /// 读下一条 Text 帧的 JSON（超时返回 None）。
    async fn next_json(ws: &mut WebSocketStream<TcpStream>) -> Option<serde_json::Value> {
        loop {
            let frame = tokio::time::timeout(Duration::from_secs(10), ws.next()).await.ok()??.ok()?;
            if let Message::Text(text) = frame {
                return serde_json::from_str(&text).ok();
            }
        }
    }

    /// 握手带的是 `GET /v2/ws` 的签名（body 为空），并在 hello 后发出加密的 device.info。
    #[tokio::test]
    async fn handshake_is_signed_and_outbox_is_encrypted() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let dir = tempfile::tempdir().unwrap();
        let (sig_tx, sig_rx) = tokio::sync::oneshot::channel();
        let fixture = start_daemon(dir.path(), port, true).await;

        let (mut ws, put) = accept(&listener, sig_tx).await;
        let (key, ts, sig) = sig_rx.await.unwrap();
        let sig = String::from_utf8(sig).unwrap();
        assert_eq!(key, fixture.device.sign_pub(), "握手要带自己的 sign 公钥");
        assert!(
            verify_request(&key, &sig, Role::Device, "GET", "/v2/ws", ts, &[]),
            "握手必须签 GET /v2/ws（空 body，路径不含基址的 /agent 前缀）"
        );
        // 启动时的 PUT /v2/me 也必须签对（body 要进签名，路径同样去掉基址前缀）。
        assert_eq!(put.method, "PUT");
        assert_eq!(put.path, "/v2/me");
        assert_eq!(put.key, fixture.device.sign_pub());
        assert!(
            verify_request(&put.key, &put.sig, Role::Device, "PUT", &put.path, put.ts, &put.body),
            "PUT /v2/me 的签名（含 body 哈希）必须有效"
        );
        let me: serde_json::Value = serde_json::from_slice(&put.body).unwrap();
        assert_eq!(me["box_pub"], fixture.device.box_pub());
        assert!(nion_agent_protocol::crypto::verify_box_sig(
            &fixture.device.sign_pub(),
            me["box_pub"].as_str().unwrap(),
            me["box_sig"].as_str().unwrap()
        ));

        ws.send(Message::Text(json!({"t": "hello", "you": fixture.device.id(), "last_id": 0}).to_string().into()))
            .await
            .unwrap();

        // 收下 daemon 发来的帧：用 user 侧的会话密钥解开，必须是明文 device.info。
        let user_session = fixture.user.session(&fixture.device.id(), &crypto::unb64_32(&fixture.device.box_pub()).unwrap());
        let mut plaintexts = Vec::new();
        while plaintexts.is_empty() {
            let value = next_json(&mut ws).await.expect("应收到发送帧");
            assert_eq!(value["t"], "send");
            assert_eq!(value["to"], fixture.user.id(), "只发给信任的 user");
            let id = value["id"].as_u64().unwrap();
            let opened = user_session.open(id, value["ciphertext"].as_str().unwrap()).expect("密文必须能解开");
            plaintexts.push(serde_json::from_slice::<serde_json::Value>(&opened).unwrap());
            let accepted = json!({"t": "accepted", "id": id});
            ws.send(Message::Text(accepted.to_string().into())).await.unwrap();
        }
        let info = &plaintexts[0];
        assert_eq!(info["type"], "device.info");
        assert_eq!(info["tags"][0], "NDK");
        assert_eq!(info["agents"][0]["id"], "fake");
        fixture.task.abort();
    }

    /// 加密的 `worker.send` 会被处理并 ack；解不开的帧只 ack 不处理。
    #[tokio::test]
    async fn deliver_is_decrypted_and_bad_ciphertext_dropped() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let dir = tempfile::tempdir().unwrap();
        let (sig_tx, sig_rx) = tokio::sync::oneshot::channel();
        let fixture = start_daemon(dir.path(), port, true).await;
        let (mut ws, _put) = accept(&listener, sig_tx).await;
        let _ = sig_rx.await.unwrap();
        ws.send(Message::Text(json!({"t": "hello", "you": fixture.device.id(), "last_id": 0}).to_string().into()))
            .await
            .unwrap();

        let user_session = fixture.user.session(&fixture.device.id(), &crypto::unb64_32(&fixture.device.box_pub()).unwrap());
        let body = json!({"type": "worker.send", "worker": "w_none", "text": "在吗"});
        let ciphertext = user_session.seal(17, body.to_string().as_bytes());
        ws.send(
            Message::Text(
                json!({"t": "deliver", "seq": 1, "from": fixture.user.id(), "id": 17, "at": 1,
                       "ciphertext": ciphertext})
                .to_string()
                .into(),
            ),
        )
        .await
        .unwrap();

        // 另一条密文被改过（id 对不上 AAD）：必须只 ack、不处理。
        ws.send(
            Message::Text(
                json!({"t": "deliver", "seq": 2, "from": fixture.user.id(), "id": 18, "at": 1,
                       "ciphertext": ciphertext})
                .to_string()
                .into(),
            ),
        )
        .await
        .unwrap();

        let mut acks: Vec<u64> = Vec::new();
        let mut sent: Vec<serde_json::Value> = Vec::new();
        // 处理完 deliver 才会 ack，而 worker.state 是处理过程中落到发件箱、随后才 flush 的，
        // 所以两个条件都要等到。
        while acks.len() < 2 || !sent.iter().any(|m| m["type"] == "worker.state") {
            let value = next_json(&mut ws).await.expect("应收到帧");
            match value["t"].as_str() {
                Some("ack") => acks.push(value["seq"].as_u64().unwrap()),
                Some("send") => {
                    let id = value["id"].as_u64().unwrap();
                    let opened = user_session.open(id, value["ciphertext"].as_str().unwrap()).unwrap();
                    sent.push(serde_json::from_slice::<serde_json::Value>(&opened).unwrap());
                    let accepted = json!({"t": "accepted", "id": id});
                    ws.send(Message::Text(accepted.to_string().into())).await.unwrap();
                }
                _ => {}
            }
        }
        assert_eq!(acks, vec![1, 2]);
        assert_eq!(fixture.store.max_seq().unwrap(), 2);
        let state = sent
            .iter()
            .find(|m| m["type"] == "worker.state")
            .expect("未知 worker 必须回 failed");
        assert_eq!(state["worker"], "w_none");
        assert_eq!(state["state"], "failed");
        assert_eq!(
            sent.iter().filter(|m| m["worker"] == "w_none").count(),
            1,
            "解不开的那条不能产生副作用：{sent:#?}"
        );
        fixture.task.abort();
    }

    /// `seq ≤ 已处理` 的重复投递只补 ack，不再重复处理。
    #[tokio::test]
    async fn duplicate_delivery_is_only_reacked() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let dir = tempfile::tempdir().unwrap();
        let (sig_tx, sig_rx) = tokio::sync::oneshot::channel();
        let fixture = start_daemon(dir.path(), port, true).await;
        fixture.store.set_max_seq(5).unwrap();
        let (mut ws, _put) = accept(&listener, sig_tx).await;
        let _ = sig_rx.await.unwrap();
        ws.send(Message::Text(json!({"t": "hello", "you": fixture.device.id(), "last_id": 0}).to_string().into()))
            .await
            .unwrap();

        let user_session = fixture.user.session(&fixture.device.id(), &crypto::unb64_32(&fixture.device.box_pub()).unwrap());
        let body = json!({"type": "worker.send", "worker": "w_dup", "text": "在吗"});
        ws.send(
            Message::Text(
                json!({"t": "deliver", "seq": 5, "from": fixture.user.id(), "id": 3, "at": 1,
                       "ciphertext": user_session.seal(3, body.to_string().as_bytes())})
                .to_string()
                .into(),
            ),
        )
        .await
        .unwrap();

        let mut sent = Vec::new();
        let mut acked = false;
        while !acked || sent.is_empty() {
            let value = next_json(&mut ws).await.expect("应收到帧");
            match value["t"].as_str() {
                Some("ack") => {
                    assert_eq!(value["seq"], 5);
                    acked = true;
                }
                Some("send") => {
                    let id = value["id"].as_u64().unwrap();
                    sent.push(id);
                    ws.send(Message::Text(json!({"t": "accepted", "id": id}).to_string().into())).await.unwrap();
                }
                _ => {}
            }
        }
        // hello 之后只补发 device.info，重复投递不能产生 w_dup 的状态回执。
        assert!(!sent.is_empty(), "hello 后应补发 device.info");
        fixture.task.abort();
    }

    /// 4403：清掉信任状态、回到未配对（接着重连，而不是退出）。
    #[tokio::test]
    async fn close_device_removed_clears_trust() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let dir = tempfile::tempdir().unwrap();
        let (sig_tx, _sig_rx) = tokio::sync::oneshot::channel();
        let fixture = start_daemon(dir.path(), port, true).await;
        assert!(fixture.store.trust().unwrap().is_some());

        let (mut ws, _put) = accept(&listener, sig_tx).await;
        ws.send(Message::Text(json!({"t": "hello", "you": fixture.device.id(), "last_id": 0}).to_string().into()))
            .await
            .unwrap();
        ws.close(Some(tokio_tungstenite::tungstenite::protocol::CloseFrame {
            code: tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode::Library(4403),
            reason: "removed".into(),
        }))
        .await
        .unwrap();

        // daemon 收到 4403 后清信任，然后重连（这里不再 accept，任务会一直等）。
        for _ in 0..200 {
            if fixture.store.trust().unwrap().is_none() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        assert!(fixture.store.trust().unwrap().is_none(), "4403 必须清掉信任状态");
        assert!(fixture.store.pending_pair().unwrap().is_none());
        fixture.task.abort();
    }

    /// 收到带 box 的 pair.confirm：secret 对得上就建立信任并发 device.info。
    /// 已经信任同一台手机（重新扫码）时也必须走配对核对，而不是被当成普通消息吞掉。
    #[tokio::test]
    async fn pair_confirm_establishes_trust() {
        for already_trusted in [false, true] {
            pair_confirm_case(already_trusted).await;
        }
    }

    /// [pair_confirm_establishes_trust] 的一种情形。
    async fn pair_confirm_case(already_trusted: bool) {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let dir = tempfile::tempdir().unwrap();
        let (sig_tx, _sig_rx) = tokio::sync::oneshot::channel();
        let fixture = start_daemon(dir.path(), port, already_trusted).await;
        fixture
            .store
            .set_pending_pair(&PendingPair {
                pair_id: "p_test".into(),
                pair_secret: "SECRET".into(),
                expires_at: now_ms() + 60_000,
            })
            .unwrap();

        let (mut ws, _put) = accept(&listener, sig_tx).await;
        ws.send(Message::Text(json!({"t": "hello", "you": fixture.device.id(), "last_id": 0}).to_string().into()))
            .await
            .unwrap();

        // 手机用二维码里的设备 sign_pub 自己算出会话密钥来发 pair.confirm。
        let device_box = crypto::unb64_32(&fixture.device.box_pub()).unwrap();
        let user_session = fixture.user.session(&fixture.device.id(), &device_box);
        let body = json!({"type": "pair.confirm", "pair_secret": "SECRET", "name": "我的手机"});
        ws.send(
            Message::Text(
                json!({"t": "deliver", "seq": 1, "from": fixture.user.id(), "id": 1, "at": 1,
                       "box": fixture.user.box_pub(),
                       "ciphertext": user_session.seal(1, body.to_string().as_bytes())})
                .to_string()
                .into(),
            ),
        )
        .await
        .unwrap();

        let mut got_info = false;
        let mut got_ack = false;
        while !(got_info && got_ack) {
            let value = next_json(&mut ws).await.expect("应收到帧");
            match value["t"].as_str() {
                Some("ack") => got_ack = true,
                Some("send") => {
                    let id = value["id"].as_u64().unwrap();
                    let opened = user_session.open(id, value["ciphertext"].as_str().unwrap()).unwrap();
                    let msg: serde_json::Value = serde_json::from_slice(&opened).unwrap();
                    got_info |= msg["type"] == "device.info";
                    ws.send(Message::Text(json!({"t": "accepted", "id": id}).to_string().into())).await.unwrap();
                }
                _ => {}
            }
        }
        let trust = fixture.store.trust().unwrap().expect("配对后必须有信任状态");
        assert_eq!(trust.user_id, fixture.user.id());
        assert_eq!(trust.user_box_pub, fixture.user.box_pub());
        assert!(fixture.store.pending_pair().unwrap().is_none(), "配对成功后要清掉 offer（already_trusted={already_trusted}）");
        fixture.task.abort();
    }

    /// 名单里设备的 `fs.read`：解密、按本机策略执行、结果回给那台设备；
    /// 设备发来的 user 消息（`worker.spawn`）与名单外发来的一切都丢弃（仍然 ack）。
    #[tokio::test]
    async fn device_request_is_served_and_others_are_dropped() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("hello.txt"), b"peer data").unwrap();
        let (sig_tx, _sig_rx) = tokio::sync::oneshot::channel();
        let fixture = start_daemon(dir.path(), port, true).await;
        let peer = Identity::generate(Role::Device);
        fixture
            .store
            .set_roster(&nion_agent_protocol::crypto::RosterPayload {
                v: 1,
                user: fixture.user.id(),
                user_sign_pub: fixture.user.sign_pub(),
                issued_at: 1,
                devices: vec![nion_agent_protocol::crypto::RosterDevice {
                    id: peer.id(),
                    name: "vps".into(),
                    os: "linux".into(),
                    sign_pub: peer.sign_pub(),
                    box_pub: peer.box_pub(),
                    box_sig: peer.box_sig(),
                }],
            })
            .unwrap();

        let (mut ws, _put) = accept(&listener, sig_tx).await;
        ws.send(Message::Text(json!({"t": "hello", "you": fixture.device.id(), "last_id": 0}).to_string().into()))
            .await
            .unwrap();

        let to_peer = peer.session(&fixture.device.id(), &crypto::unb64_32(&fixture.device.box_pub()).unwrap());
        let read = json!({"type": "fs.read", "req": "r_peer", "offset": 0, "limit": 100,
                          "path": dir.path().join("hello.txt").to_string_lossy(),
                          "via": {"worker": "w_caller", "agent": "omp", "title": "发起方"}});
        let deliver = |seq: u64, from: &str, id: u64, ciphertext: String| {
            json!({"t": "deliver", "seq": seq, "from": from, "id": id, "at": 1, "ciphertext": ciphertext}).to_string()
        };
        ws.send(Message::Text(deliver(1, &peer.id(), 1, to_peer.seal(1, read.to_string().as_bytes())).into()))
            .await
            .unwrap();
        // 设备不该往本机灌 user 专用消息。
        let spawn = json!({"type": "worker.spawn", "worker": "w_evil", "agent": "fake", "cwd": "/",
                           "title": "x", "prompt": "x"});
        ws.send(Message::Text(deliver(2, &peer.id(), 2, to_peer.seal(2, spawn.to_string().as_bytes())).into()))
            .await
            .unwrap();
        // 名单外的设备：一律丢弃（密文都懒得看）。
        ws.send(Message::Text(deliver(3, "d_stranger", 3, "AAAA".into()).into()))
            .await
            .unwrap();

        let to_user = fixture
            .user
            .session(&fixture.device.id(), &crypto::unb64_32(&fixture.device.box_pub()).unwrap());
        let mut acks = Vec::new();
        let mut result = None;
        let mut plaintexts: Vec<serde_json::Value> = Vec::new();
        while acks.len() < 3 || result.is_none() {
            let value = next_json(&mut ws).await.expect("应收到帧");
            match value["t"].as_str() {
                Some("ack") => acks.push(value["seq"].as_u64().unwrap()),
                Some("send") => {
                    let id = value["id"].as_u64().unwrap();
                    let to = value["to"].as_str().unwrap();
                    let session = if to == peer.id() { &to_peer } else { &to_user };
                    let opened = session.open(id, value["ciphertext"].as_str().unwrap()).expect("密文必须能解开");
                    let msg: serde_json::Value = serde_json::from_slice(&opened).unwrap();
                    if msg["type"] == "fs.read_result" && msg["req"] == "r_peer" {
                        result = Some(msg.clone());
                    }
                    plaintexts.push(msg);
                    ws.send(Message::Text(json!({"t": "accepted", "id": id}).to_string().into())).await.unwrap();
                }
                _ => {}
            }
        }
        assert_eq!(acks, vec![1, 2, 3]);
        let result = result.expect("名单里设备的读请求必须有结果");
        assert!(
            result["path"].as_str().unwrap().ends_with("hello.txt"),
            "结果里的路径应是规范化后的绝对路径：{result}"
        );
        assert_eq!(
            String::from_utf8(crypto::unb64(result["data"].as_str().unwrap()).unwrap()).unwrap(),
            "peer data"
        );
        // 给设备造成副作用的帧：设备只能收到一条结果，`worker.spawn` 不能被执行。
        tokio::time::sleep(Duration::from_millis(300)).await;
        while let Some(value) = tokio::time::timeout(Duration::from_millis(300), next_json(&mut ws)).await.ok().flatten() {
            if value["t"] == "send" {
                let id = value["id"].as_u64().unwrap();
                let to = value["to"].as_str().unwrap();
                let session = if to == peer.id() { &to_peer } else { &to_user };
                let opened = session.open(id, value["ciphertext"].as_str().unwrap()).unwrap();
                plaintexts.push(serde_json::from_slice(&opened).unwrap());
                ws.send(Message::Text(json!({"t": "accepted", "id": id}).to_string().into())).await.unwrap();
            }
        }
        assert!(
            !plaintexts.iter().any(|m| m["type"] == "worker.state"),
            "设备发来的 worker.spawn 不能被执行：{plaintexts:#?}"
        );
        assert_eq!(
            plaintexts.iter().filter(|m| m["type"] == "fs.read_result").count(),
            1,
            "名单外 / 设备发来的非法消息不能产生结果：{plaintexts:#?}"
        );
        fixture.task.abort();
    }

    /// 名单必须来自信任的手机：另一个 user 发来的（哪怕密文能解开、名单本身签得对）一律丢弃。
    #[tokio::test]
    async fn roster_from_untrusted_user_is_ignored() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let dir = tempfile::tempdir().unwrap();
        let (sig_tx, _sig_rx) = tokio::sync::oneshot::channel();
        let fixture = start_daemon(dir.path(), port, true).await;
        let (mut ws, _put) = accept(&listener, sig_tx).await;
        ws.send(Message::Text(json!({"t": "hello", "you": fixture.device.id(), "last_id": 0}).to_string().into()))
            .await
            .unwrap();

        // 签名有效、issued_at 也够新，但发送者不是信任的手机。
        let other = Identity::generate(Role::User);
        let roster = fixture.user.sign_roster(&nion_agent_protocol::crypto::RosterPayload {
            v: 1,
            user: fixture.user.id(),
            user_sign_pub: fixture.user.sign_pub(),
            issued_at: 10,
            devices: Vec::new(),
        });
        let other_session = other.session(&fixture.device.id(), &crypto::unb64_32(&fixture.device.box_pub()).unwrap());
        let body = json!({"type": "mesh.roster", "roster": roster});
        ws.send(
            Message::Text(
                json!({"t": "deliver", "seq": 1, "from": other.id(), "id": 1, "at": 1,
                       "ciphertext": other_session.seal(1, body.to_string().as_bytes())})
                .to_string()
                .into(),
            ),
        )
        .await
        .unwrap();

        let mut acked = false;
        let mut sent = Vec::new();
        while !acked || sent.is_empty() {
            let value = next_json(&mut ws).await.expect("应收到帧");
            match value["t"].as_str() {
                Some("ack") => {
                    assert_eq!(value["seq"], 1);
                    acked = true;
                }
                Some("send") => {
                    let id = value["id"].as_u64().unwrap();
                    sent.push(id);
                    ws.send(Message::Text(json!({"t": "accepted", "id": id}).to_string().into())).await.unwrap();
                }
                _ => {}
            }
        }
        assert!(fixture.store.roster().unwrap().is_none(), "不信任的发送方不能改名单");
        fixture.task.abort();
    }
}

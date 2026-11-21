//! relay 客户端：WebSocket 长连接 + 可靠投递。
//!
//! 可靠投递的两段：
//! - 发：所有要发给 owner 的消息先进 SQLite 发件箱（id 持久化自增），收到 `accepted`/`rejected`
//!   才删；重连后从最小未确认 id 起按序重发（relay 按 id 幂等）。
//! - 收：持久化“已处理的最大 seq”，收到 deliver 先处理再累计 ack；`seq ≤ max_seq` 只补 ack。

use std::sync::Arc;
use std::time::Duration;

use anyhow::{Context, Result};
use futures_util::{SinkExt, StreamExt};
use nion_agent_protocol::{
    ClientFrame, Msg, ServerFrame, CLOSE_DEVICE_REMOVED, CLOSE_REPLACED, CLOSE_UNAUTHORIZED, OWNER_ID,
};
use tokio::net::TcpStream;
use tokio::sync::mpsc;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::HeaderValue;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{MaybeTlsStream, WebSocketStream};

use crate::config::Config;
use crate::hub::{Ctx, Hub};

/// 单次发送的批量上限。
const BATCH: usize = 200;
/// relay 每 25 秒 ping 一次；这么久连一个帧都没有就当断线。
const INACTIVITY: Duration = Duration::from_secs(90);
/// 退避上限。
const MAX_BACKOFF_SECS: u64 = 60;

type Ws = WebSocketStream<MaybeTlsStream<TcpStream>>;

/// 一次会话的结局。
enum Outcome {
    /// 不该再重连（4401 / 4403 / 4409）。
    Stop(String),
    /// 断线，按退避重连。
    Disconnected { was_connected: bool },
}

/// 主循环：连上 → 跑会话 → 断线按抖动指数退避重连，永不放弃。
pub async fn run(
    ctx: Arc<Ctx>,
    hub: Arc<Hub>,
    mut wake: mpsc::UnboundedReceiver<()>,
) -> Result<()> {
    let mut backoff = 1u64;
    loop {
        match session(&ctx, &hub, &mut wake).await {
            Ok(Outcome::Stop(reason)) => {
                eprintln!("[daemon] {reason}");
                return Ok(());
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

/// 一次连接的生命周期：发 hello 后重发发件箱，之后边收边发。
async fn session(ctx: &Arc<Ctx>, hub: &Arc<Hub>, wake: &mut mpsc::UnboundedReceiver<()>) -> Result<Outcome> {
    let (mut ws, _) = connect(&ctx.cfg.ws_url(), &ctx.cfg.device_token).await?;
    let mut cursor = 0u64;
    let mut hello = false;

    loop {
        // 这一轮的三种可能：有帧、有新消息要发、读超时。
        let ev = {
            let next = tokio::time::timeout(INACTIVITY, ws.next());
            tokio::select! {
                got = next => match got {
                    Err(_) => return Ok(Outcome::Disconnected { was_connected: hello }),
                    Ok(None) => return Ok(Outcome::Disconnected { was_connected: hello }),
                    Ok(Some(Err(e))) => return Err(e).context("WebSocket 读取失败"),
                    Ok(Some(Ok(frame))) => Frame::Got(frame),
                },
                _ = wake.recv() => Frame::Wake,
            }
        };

        match ev {
            Frame::Wake => {
                if hello {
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
                        // 新连接：从头重发所有未确认帧（relay 按 id 幂等）。
                        cursor = 0;
                        cursor = flush(ctx, &mut ws, cursor).await?;
                        let hub = hub.clone();
                        tokio::spawn(async move { hub.report_device().await });
                    }
                    ServerFrame::Accepted { id } => {
                        ctx.store.remove_out(id)?;
                    }
                    ServerFrame::Rejected { id, error } => {
                        eprintln!("[daemon] relay 拒绝发送帧 {id}：{error}");
                        ctx.store.remove_out(id)?;
                    }
                    ServerFrame::Deliver { seq, from, at: _, msg } => {
                        if seq <= ctx.store.max_seq()? {
                            // 重复投递：只补 ack，不再处理。
                            ack(&mut ws, seq).await?;
                            continue;
                        }
                        if from != OWNER_ID {
                            eprintln!("[daemon] 忽略来自 {from} 的投递");
                        }
                        match serde_json::from_value::<Msg>(msg) {
                            Ok(msg) => hub.handle(msg).await,
                            // 未知 type 向前兼容：忽略，但仍要 ack 掉。
                            Err(e) => eprintln!("[daemon] 忽略未知业务消息：{e}"),
                        }
                        ctx.store.set_max_seq(seq)?;
                        ack(&mut ws, seq).await?;
                    }
                    ServerFrame::Presence { .. } => {}
                }
            }
            Frame::Got(Message::Close(Some(frame))) => {
                return classify_close(frame.code.into(), ctx);
            }
            Frame::Got(Message::Close(None)) => {
                return Ok(Outcome::Disconnected { was_connected: hello });
            }
            // ping / pong / binary 由 tungstenite 自己处理。
            Frame::Got(_) => {}
        }
    }
}

/// 一帧事件或“有新消息待发”的唤醒。
enum Frame {
    Got(Message),
    Wake,
}

/// 按发件箱顺序把 `id > cursor` 的帧写出去。
async fn flush(ctx: &Ctx, ws: &mut Ws, mut cursor: u64) -> Result<u64> {
    loop {
        let batch = ctx.store.pending_out(cursor, BATCH)?;
        if batch.is_empty() {
            break;
        }
        for (id, payload) in batch {
            let msg: serde_json::Value =
                serde_json::from_str(&payload).context("发件箱内容不是合法 JSON")?;
            let frame = ClientFrame::Send { id, to: OWNER_ID.to_string(), msg };
            let text = serde_json::to_string(&frame).context("序列化发送帧失败")?;
            ws.send(Message::Text(text.into())).await.context("发送失败")?;
            cursor = id;
        }
    }
    Ok(cursor)
}

/// 累计确认。
async fn ack(ws: &mut Ws, seq: u64) -> Result<()> {
    let text = serde_json::to_string(&ClientFrame::Ack { seq }).context("序列化 ack 失败")?;
    ws.send(Message::Text(text.into())).await.context("发送 ack 失败")?;
    Ok(())
}

/// 连 relay：凭据放 `Authorization` 头，不放进 URL。
async fn connect(url: &str, token: &str) -> Result<(Ws, ())> {
    let mut request = url.into_client_request().context("构造 WebSocket 请求失败")?;
    let auth = HeaderValue::from_str(&format!("Bearer {token}")).context("凭据含非法字符")?;
    request.headers_mut().insert("authorization", auth);
    let (ws, _) = tokio_tungstenite::connect_async(request)
        .await
        .with_context(|| format!("连接 relay 失败：{url}"))?;
    Ok((ws, ()))
}

/// 按关闭码决定后续：4401 / 4403 / 4409 不再重连，其余照常退避。
fn classify_close(code: u16, ctx: &Ctx) -> Result<Outcome> {
    match code {
        CLOSE_UNAUTHORIZED => Ok(Outcome::Stop(
            "凭据无效（4401）：请检查 owner 密钥，或重新运行 nion-daemon pair".to_string(),
        )),
        CLOSE_DEVICE_REMOVED => {
            // 设备已被删除：清掉本地凭据，避免下次启动又连。
            let mut cfg = Config::load().unwrap_or_else(|_| Config::defaulted());
            cfg.device_id.clear();
            cfg.device_token.clear();
            if let Err(e) = cfg.save() {
                eprintln!("[daemon] 清除本地凭据失败：{e:#}");
            }
            let _ = ctx;
            Ok(Outcome::Stop(
                "设备已被删除（4403）：本地凭据已清除，请重新配对".to_string(),
            ))
        }
        CLOSE_REPLACED => Ok(Outcome::Stop(
            "被同身份的新连接顶掉（4409）：另一个 nion-daemon 正在运行".to_string(),
        )),
        _ => Ok(Outcome::Disconnected { was_connected: true }),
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

    use serde_json::json;
    use tokio_tungstenite::accept_async;

    use crate::config::AgentOverride;
    use crate::store::Store;

    /// 假 agent 脚本的绝对路径。
    fn fake_script() -> String {
        format!("{}/tests/fake_agent.py", env!("CARGO_MANIFEST_DIR"))
    }

    /// 三个内置 agent 都指向假脚本：探测不会碰真 agent，也不需要网络。
    fn test_config(relay: String, root: &Path) -> Config {
        let overrides = ["omp", "claude", "opencode"]
            .iter()
            .map(|id| AgentOverride {
                id: id.to_string(),
                name: Some(id.to_string()),
                command: vec!["python3".into(), fake_script(), "ok".into()],
                env: Default::default(),
            })
            .collect();
        Config {
            relay,
            device_id: "dev_test".into(),
            device_token: "devtok_test".into(),
            name: "测试".into(),
            roots: vec![root.to_string_lossy().into_owned()],
            tags: vec!["NDK".into()],
            agents: overrides,
        }
    }

    /// 起一套 daemon 侧组件，返回 Hub / Store 和已 spawn 的 relay 任务。
    async fn start_daemon(
        dir: &Path,
        port: u16,
    ) -> (Arc<Ctx>, Arc<Hub>, Arc<Store>, tokio::task::JoinHandle<Result<()>>) {
        let root = dir.to_path_buf();
        let cfg = test_config(format!("http://127.0.0.1:{port}/agent"), &root);
        let store = Arc::new(Store::open(&dir.join("daemon.db")).unwrap());
        let (wake_tx, wake_rx) = mpsc::unbounded_channel();
        let ctx = Arc::new(Ctx::new(cfg, store.clone(), wake_tx));
        let hub = Arc::new(Hub::new(ctx.clone()));
        let task = tokio::spawn(run(ctx.clone(), hub.clone(), wake_rx));
        (ctx, hub, store, task)
    }

    /// 连上 → hello → 重发发件箱 / device.info；deliver 处理后 ack，accepted 后发件箱清空。
    #[tokio::test]
    async fn hello_deliver_ack_and_outbox_drain() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let dir = tempfile::tempdir().unwrap();
        let (_ctx, _hub, store, task) = start_daemon(dir.path(), port).await;

        let (stream, _) = listener.accept().await.unwrap();
        let mut ws = accept_async(stream).await.unwrap();
        ws.send(Message::Text(json!({"t": "hello", "you": "dev_test"}).to_string().into()))
            .await
            .unwrap();
        // 一条指向未知 Worker 的消息：daemon 必须处理（回 failed）后才 ack。
        ws.send(
            Message::Text(
                json!({"t": "deliver", "seq": 1, "from": "owner", "at": 1,
                       "msg": {"type": "worker.send", "worker": "w_none", "text": "在吗"}})
                .to_string()
                .into(),
            ),
        )
        .await
        .unwrap();

        let mut acks = Vec::new();
        let mut sent = Vec::new();
        let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
        while tokio::time::Instant::now() < deadline {
            let Ok(Some(Ok(frame))) = tokio::time::timeout(Duration::from_secs(3), ws.next()).await
            else {
                break;
            };
            let Message::Text(text) = frame else { continue };
            let value: serde_json::Value = serde_json::from_str(&text).unwrap();
            match value["t"].as_str() {
                Some("send") => {
                    sent.push(value["msg"].clone());
                    let accepted = json!({"t": "accepted", "id": value["id"]});
                    ws.send(Message::Text(accepted.to_string().into())).await.unwrap();
                }
                Some("ack") => acks.push(value["seq"].as_u64().unwrap()),
                _ => {}
            }
            let drained = store.pending_out(0, 100).unwrap().is_empty();
            if !acks.is_empty() && drained && sent.iter().any(|m| m["type"] == "device.info") {
                break;
            }
        }

        assert_eq!(acks, vec![1], "处理完 deliver 必须累计 ack");
        assert_eq!(store.max_seq().unwrap(), 1);
        let info = sent.iter().find(|m| m["type"] == "device.info").expect("应上报 device.info");
        assert_eq!(info["tags"][0], "NDK");
        let state = sent
            .iter()
            .find(|m| m["type"] == "worker.state")
            .expect("未知 worker 必须回 failed");
        assert_eq!(state["worker"], "w_none");
        assert_eq!(state["state"], "failed");
        task.abort();
    }

    /// `seq ≤ 已处理` 的重复投递只补 ack，不再重复处理。
    #[tokio::test]
    async fn duplicate_delivery_is_only_reacked() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let dir = tempfile::tempdir().unwrap();
        let (_ctx, _hub, store, task) = start_daemon(dir.path(), port).await;
        store.set_max_seq(5).unwrap();

        let (stream, _) = listener.accept().await.unwrap();
        let mut ws = accept_async(stream).await.unwrap();
        ws.send(Message::Text(json!({"t": "hello", "you": "dev_test"}).to_string().into()))
            .await
            .unwrap();
        ws.send(
            Message::Text(
                json!({"t": "deliver", "seq": 5, "from": "owner", "at": 1,
                       "msg": {"type": "worker.send", "worker": "w_dup", "text": "在吗"}})
                .to_string()
                .into(),
            ),
        )
        .await
        .unwrap();

        let mut acks = Vec::new();
        let mut sent = Vec::new();
        let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
        while tokio::time::Instant::now() < deadline {
            let Ok(Some(Ok(frame))) = tokio::time::timeout(Duration::from_secs(3), ws.next()).await
            else {
                break;
            };
            let Message::Text(text) = frame else { continue };
            let value: serde_json::Value = serde_json::from_str(&text).unwrap();
            match value["t"].as_str() {
                Some("send") => {
                    sent.push(value["msg"].clone());
                    let accepted = json!({"t": "accepted", "id": value["id"]});
                    ws.send(Message::Text(accepted.to_string().into())).await.unwrap();
                }
                Some("ack") => {
                    acks.push(value["seq"].as_u64().unwrap());
                    break;
                }
                _ => {}
            }
        }

        assert_eq!(acks, vec![5]);
        assert!(
            !sent.iter().any(|m| m["worker"] == "w_dup"),
            "重复投递不该再处理：{sent:#?}"
        );
        task.abort();
    }
}

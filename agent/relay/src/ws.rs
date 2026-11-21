//! WebSocket 通道（协议 §3）：认证、hello、幂等 send、按 seq 补发、ack、presence、心跳。

use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::extract::ws::{CloseFrame, Message, WebSocket, WebSocketUpgrade};
use axum::extract::State;
use axum::http::HeaderMap;
use axum::response::IntoResponse;
use futures_util::stream::SplitSink;
use futures_util::{SinkExt, StreamExt};
use nion_agent_protocol::{
    now_ms, ClientFrame, ServerFrame, MAX_FRAME_BYTES, OWNER_ID,
};

use crate::db::SendOutcome;
use crate::hub::{channel, Out};
use crate::http::{authenticate, ApiError, Role};
use crate::AppState;

/// 心跳间隔：每 25 秒发一次 WS ping。
const PING_INTERVAL: Duration = Duration::from_secs(25);

/// 60 秒收不到任何帧就判定连接已死。
const IDLE_TIMEOUT: Duration = Duration::from_secs(60);

/// 心跳检查的节拍；5 秒一次足够细，也不会空转。
const TICK: Duration = Duration::from_secs(5);

/// 超限帧的关闭码（协议 §3：单帧 ≤ 1 MiB）。
const CLOSE_TOO_BIG: u16 = 1009;

/// 底层允许的最大帧（比协议上限宽 3 倍，好让超限由我们自己以 1009 关闭，而不是底层直接断）。
const SOCKET_FRAME_CEILING: usize = MAX_FRAME_BYTES * 4;

/// `GET /v1/ws`：先认证（未批准设备 401），再升级为 WebSocket。
pub async fn upgrade(
    ws: WebSocketUpgrade,
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, ApiError> {
    let role = authenticate(&state, &headers)?;
    Ok(ws
        .max_frame_size(SOCKET_FRAME_CEILING)
        .max_message_size(SOCKET_FRAME_CEILING)
        .on_upgrade(move |socket| run(socket, state, role)))
}

/// 一条连接的生命周期：注册 → hello → 补发积压 → 收发循环 → 注销。
pub async fn run(socket: WebSocket, state: Arc<AppState>, role: Role) {
    let (mut sink, mut stream) = socket.split();
    let (tx, mut rx) = channel();
    let id = role.id().to_string();
    let device = match &role {
        Role::Device(d) => Some(d.id.clone()),
        Role::Owner => None,
    };
    // 先记下进入前的在线状态，才能判断这次是不是"刚上线"，避免重复推 presence。
    let was_online = state.hub.is_online(&id);
    let generation = state.hub.register(&id, tx);

    // hello 必须是连接成功后的第一帧。
    let last_id = match state.db.sender_max_id(&id) {
        Ok(v) => v,
        Err(e) => {
            tracing::error!(identity = %id, error = %e, "读取已接受的最大 id 失败");
            disconnect(&state, &id, generation, device.as_deref());
            return;
        }
    };
    let hello = match &role {
        Role::Owner => ServerFrame::Hello { you: id.clone(), last_id, devices: Some(device_summaries(&state)) },
        Role::Device(_) => ServerFrame::Hello { you: id.clone(), last_id, devices: None },
    };
    if !write_frame(&mut sink, &hello).await {
        disconnect(&state, &id, generation, device.as_deref());
        return;
    }

    if let Some(dev) = &device {
        let at = now_ms();
        if let Err(e) = state.db.touch_device(dev, at) {
            tracing::error!(device = %dev, error = %e, "写入 last_seen 失败");
        }
        if !was_online {
            state.hub.push(OWNER_ID, ServerFrame::Presence { device: dev.clone(), online: true, at });
        }
    }

    // 连上先按 seq 补发所有未确认的消息。
    let mut sent_up_to = 0u64;
    if !flush(&mut sink, &state, &id, &mut sent_up_to).await {
        disconnect(&state, &id, generation, device.as_deref());
        return;
    }

    let mut ticker = tokio::time::interval(TICK);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    ticker.tick().await; // 第一拍立即返回，先吃掉
    let mut last_rx = Instant::now();
    let mut last_ping = Instant::now();

    loop {
        tokio::select! {
            // 本进程内其他任务塞给这条连接的东西（新消息提示 / presence / 关闭）。
            out = rx.recv() => {
                match out {
                    None => break,
                    Some(Out::Frame(frame)) => {
                        if !write_frame(&mut sink, &frame).await { break; }
                    }
                    Some(Out::Nudge) => {
                        if !flush(&mut sink, &state, &id, &mut sent_up_to).await { break; }
                    }
                    Some(Out::Close(code)) => {
                        close_with(&mut sink, code).await;
                        // 被顶掉（4409）时，连接表里已经是新连接，注销不能误删它。
                        state.hub.unregister(&id, generation);
                        return;
                    }
                }
            }
            incoming = stream.next() => {
                match incoming {
                    Some(Ok(Message::Text(text))) => {
                        last_rx = Instant::now();
                        if text.len() > MAX_FRAME_BYTES {
                            // 协议上限 1 MiB：明确以 1009 关闭，让客户端知道是帧太大。
                            close_with(&mut sink, CLOSE_TOO_BIG).await;
                            break;
                        }
                        handle_text(&mut sink, &state, &role, &text).await;
                    }
                    Some(Ok(Message::Binary(_))) => {
                        // 协议只用文本帧；二进制帧不计业务，但算作连接还活着。
                        last_rx = Instant::now();
                    }
                    Some(Ok(Message::Ping(_))) | Some(Ok(Message::Pong(_))) => {
                        last_rx = Instant::now();
                    }
                    Some(Ok(Message::Close(_))) | None => break,
                    Some(Err(e)) => {
                        tracing::debug!(you = %id, error = %e, "WebSocket 读取出错");
                        break;
                    }
                }
            }
            _ = ticker.tick() => {
                if last_rx.elapsed() > IDLE_TIMEOUT {
                    tracing::info!(you = %id, "60 秒无帧，关闭连接");
                    close_with(&mut sink, 1001).await;
                    break;
                }
                if last_ping.elapsed() >= PING_INTERVAL {
                    last_ping = Instant::now();
                    if sink.send(Message::Ping(Vec::new().into())).await.is_err() { break; }
                }
            }
        }
    }

    disconnect(&state, &id, generation, device.as_deref());
}

/// 连接收尾：注销连接表，设备离线时给 owner 推 presence，并记录 last_seen。
fn disconnect(state: &AppState, id: &str, generation: u64, device: Option<&str>) {
    let removed = state.hub.unregister(id, generation);
    if let Some(dev) = device {
        let at = now_ms();
        if let Err(e) = state.db.touch_device(dev, at) {
            tracing::error!(device = %dev, error = %e, "写入 last_seen 失败");
        }
        // 只有这条连接确实是当前登记的那条时才宣布离线（被顶掉时新连接还在线）。
        if removed {
            state.hub.push(OWNER_ID, ServerFrame::Presence { device: dev.to_string(), online: false, at });
        }
    }
}

/// 处理一帧客户端文本；未知/畸形帧直接忽略（向前兼容）。
async fn handle_text(sink: &mut SplitSink<WebSocket, Message>, state: &Arc<AppState>, role: &Role, text: &str) {
    let frame = match serde_json::from_str::<ClientFrame>(text) {
        Ok(frame) => frame,
        Err(e) => {
            tracing::warn!(you = %role.id(), error = %e, "无法解析的信封帧");
            return;
        }
    };
    match frame {
        ClientFrame::Ack { seq } => {
            if let Err(e) = state.db.ack(role.id(), seq) {
                tracing::error!(you = %role.id(), seq, error = %e, "写入 ack 失败");
            }
        }
        ClientFrame::Send { id, to, msg } => {
            // §3.2 第 5 条：owner 只能发给已配对设备，device 只能发给 owner。
            let allowed = match role {
                Role::Owner => match state.db.device_by_id(&to) {
                    Ok(Some(device)) => device.approved,
                    Ok(None) => false,
                    Err(e) => {
                        tracing::error!(to = %to, error = %e, "查询收件人失败");
                        false
                    }
                },
                Role::Device(_) => to == OWNER_ID,
            };
            if !allowed {
                write_frame(sink, &ServerFrame::Rejected { id, error: "unknown_recipient".to_string() }).await;
                return;
            }
            match state.db.accept_send(role.id(), id, &to, now_ms(), &msg, state.config.queue_limit) {
                Ok(SendOutcome::Duplicate) => {
                    // 重连后的重发：已经入过队，只回 accepted。
                    write_frame(sink, &ServerFrame::Accepted { id }).await;
                }
                Ok(SendOutcome::Enqueued) => {
                    write_frame(sink, &ServerFrame::Accepted { id }).await;
                    state.hub.notify(&to);
                }
                Err(e) => {
                    // 入队失败就不回 accepted，发送方重连后会重发这一条。
                    tracing::error!(you = %role.id(), id, to = %to, error = %e, "入队失败");
                }
            }
        }
    }
}

/// 把接收方 `sent_up_to` 之后的积压按 seq 顺序发完；返回连接是否还活着。
async fn flush(
    sink: &mut SplitSink<WebSocket, Message>,
    state: &Arc<AppState>,
    id: &str,
    sent_up_to: &mut u64,
) -> bool {
    let rows = match state.db.pending_rows(id, *sent_up_to) {
        Ok(rows) => rows,
        Err(e) => {
            tracing::error!(you = %id, error = %e, "读取待投递队列失败");
            return true;
        }
    };
    for row in rows {
        let frame = ServerFrame::Deliver { seq: row.seq, from: row.sender, at: row.at, msg: row.msg };
        if !write_frame(sink, &frame).await {
            return false;
        }
        *sent_up_to = row.seq;
    }
    true
}

/// 写一帧；连接已断时返回 false，由调用方收尾。
async fn write_frame(sink: &mut SplitSink<WebSocket, Message>, frame: &ServerFrame) -> bool {
    let text = serde_json::to_string(frame).expect("信封帧序列化不会失败");
    sink.send(Message::Text(text.into())).await.is_ok()
}

/// 发指定关闭码的 Close 帧并等对端/底层收尾。
async fn close_with(sink: &mut SplitSink<WebSocket, Message>, code: u16) {
    let frame = CloseFrame { code, reason: "".into() };
    let _ = sink.send(Message::Close(Some(frame))).await;
    let _ = sink.close().await;
}

/// owner hello 里带的设备列表（在线状态取自连接表）。
fn device_summaries(state: &Arc<AppState>) -> Vec<nion_agent_protocol::DeviceSummary> {
    match state.db.list_devices() {
        Ok(devices) => devices.into_iter().map(|d| d.summary(state.hub.is_online(&d.id))).collect(),
        Err(e) => {
            tracing::error!(error = %e, "读取设备列表失败");
            Vec::new()
        }
    }
}

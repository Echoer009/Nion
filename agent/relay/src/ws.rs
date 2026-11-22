//! WebSocket 通道（协议 §6）：认证、hello、幂等 send、按 seq 补发、ack、presence、心跳。
//!
//! 认证在升级前完成（[`crate::auth::Auth`]），失败直接 401、不升级。

use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::extract::ws::{CloseFrame, Message, WebSocket, WebSocketUpgrade};
use axum::response::IntoResponse;
use futures_util::stream::SplitSink;
use futures_util::{SinkExt, StreamExt};
use nion_agent_protocol::crypto::Role;
use nion_agent_protocol::{now_ms, ClientFrame, DeviceSummary, ServerFrame, MAX_FRAME_BYTES};

use crate::auth::Auth;
use crate::db::{Outgoing, Principal, SendOutcome};
use crate::error::ApiError;
use crate::hub::{channel, Out};
use crate::AppState;

/// 心跳间隔：每 25 秒发一次 WS ping。
const PING_INTERVAL: Duration = Duration::from_secs(25);

/// 60 秒收不到任何帧就判定连接已死。
const IDLE_TIMEOUT: Duration = Duration::from_secs(60);

/// 心跳检查的节拍；5 秒一次足够细，也不会空转。
const TICK: Duration = Duration::from_secs(5);

/// 超限帧的关闭码（协议 §6：单帧 ≤ 1 MiB）。
const CLOSE_TOO_BIG: u16 = 1009;

/// 底层允许的最大帧（比协议上限宽 4 倍，好让超限由我们自己以 1009 关闭，而不是底层直接断）。
const SOCKET_FRAME_CEILING: usize = MAX_FRAME_BYTES * 4;

/// `GET /v2/ws`：认证（失败 401）后升级为 WebSocket。
pub async fn upgrade(ws: WebSocketUpgrade, auth: Auth) -> Result<impl IntoResponse, ApiError> {
    Ok(ws
        .max_frame_size(SOCKET_FRAME_CEILING)
        .max_message_size(SOCKET_FRAME_CEILING)
        .on_upgrade(move |socket| run(socket, auth.state, auth.principal)))
}

/// 一条连接的生命周期：注册 → hello → 补发积压 → 收发循环 → 注销。
pub async fn run(socket: WebSocket, state: Arc<AppState>, principal: Principal) {
    let (mut sink, mut stream) = socket.split();
    let (tx, mut rx) = channel();
    let id = principal.id.clone();
    let owner = principal.owner_id.clone();
    // 先记下进入前的在线状态，才能判断这次是不是"刚上线"，避免重复推 presence。
    let was_online = state.hub.is_online(&id);
    let generation = state.hub.register(&id, tx);

    let last_id = match state.db.sender_max_id(&id) {
        Ok(value) => value,
        Err(e) => {
            tracing::error!(you = %id, error = %e, "读取已接受的最大 id 失败");
            disconnect(&state, &id, generation);
            return;
        }
    };
    // hello 必须是连接成功后的第一帧；user 的 hello 带设备列表。
    let devices = (principal.role == Role::User).then(|| device_summaries(&state, &id));
    let hello = ServerFrame::Hello { you: id.clone(), last_id, devices };
    if !write_frame(&mut sink, &hello).await {
        disconnect(&state, &id, generation);
        return;
    }

    if principal.role == Role::Device {
        let at = now_ms();
        if let Err(e) = state.db.touch_last_seen(&id, at) {
            tracing::error!(device = %id, error = %e, "写入 last_seen 失败");
        }
        if let Some(user) = &owner {
            if !was_online {
                state.hub.push(user, ServerFrame::Presence { device: id.clone(), online: true, at });
            }
        }
    }

    // 连上先按 seq 补发所有未确认的消息。
    let mut sent_up_to = 0u64;
    if !flush(&mut sink, &state, &id, &mut sent_up_to).await {
        disconnect(&state, &id, generation);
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
                        // 被顶掉（4409）或踢掉时连接表里可能已是别的连接，注销不能误删它。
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
                        handle_text(&mut sink, &state, &principal, &text).await;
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

    disconnect(&state, &id, generation);
}

/// 连接收尾：注销连接表；设备下线时通知它的 user 并记录 last_seen。
///
/// owner 从库里现查：设备可能在这条连接存活期间才被认领（或被解绑）。
fn disconnect(state: &AppState, id: &str, generation: u64) {
    let removed = state.hub.unregister(id, generation);
    let owner = match state.db.principal_by_id(id) {
        Ok(found) => found.and_then(|p| p.owner_id),
        Err(e) => {
            tracing::error!(you = %id, error = %e, "读取 owner 失败");
            return;
        }
    };
    let Some(owner) = owner.as_deref() else { return };
    let at = now_ms();
    if let Err(e) = state.db.touch_last_seen(id, at) {
        tracing::error!(device = %id, error = %e, "写入 last_seen 失败");
    }
    // 只有这条连接确实是当前登记的那条时才宣布离线（被顶掉时新连接还在线）。
    if removed {
        state.hub.push(owner, ServerFrame::Presence { device: id.to_string(), online: false, at });
    }
}

/// 处理一帧客户端文本；畸形帧直接忽略（向前兼容）。
async fn handle_text(sink: &mut SplitSink<WebSocket, Message>, state: &Arc<AppState>, principal: &Principal, text: &str) {
    let frame = match serde_json::from_str::<ClientFrame>(text) {
        Ok(frame) => frame,
        Err(e) => {
            tracing::warn!(you = %principal.id, error = %e, "无法解析的信封帧");
            return;
        }
    };
    match frame {
        ClientFrame::Ack { seq } => {
            if let Err(e) = state.db.ack(&principal.id, seq) {
                tracing::error!(you = %principal.id, seq, error = %e, "写入 ack 失败");
            }
        }
        ClientFrame::Send { id, to, box_pub, ciphertext } => {
            let allowed = match can_send(state, principal, &to) {
                Ok(allowed) => allowed,
                Err(e) => {
                    // 查不到路由就不回话，客户端重连后会重发这一条。
                    tracing::error!(you = %principal.id, to = %to, error = %e, "查询收件人失败");
                    return;
                }
            };
            if !allowed {
                write_frame(sink, &ServerFrame::Rejected { id, error: "unknown_recipient".to_string() }).await;
                return;
            }
            let outgoing = Outgoing {
                sender: &principal.id,
                send_id: id,
                to: &to,
                at: now_ms(),
                box_pub: box_pub.as_deref(),
                ciphertext: &ciphertext,
            };
            match state.db.accept_send(&outgoing, state.config.queue_limit) {
                Ok(SendOutcome::Duplicate) => {
                    // 重连后的重发：已经入过队，只回 accepted。
                    write_frame(sink, &ServerFrame::Accepted { id }).await;
                }
                Ok(SendOutcome::Enqueued(_)) => {
                    write_frame(sink, &ServerFrame::Accepted { id }).await;
                    state.hub.notify(&to);
                }
                Err(e) => {
                    // 入队失败就不回 accepted，发送方重连后会重发这一条。
                    tracing::error!(you = %principal.id, id, to = %to, error = %e, "入队失败");
                }
            }
        }
    }
}

/// 协议 §6.2：user 只能发给自己绑定的设备，device 只能发给绑定它的 user。
fn can_send(state: &AppState, principal: &Principal, to: &str) -> rusqlite::Result<bool> {
    match principal.role {
        Role::User => Ok(state
            .db
            .principal_by_id(to)?
            .is_some_and(|peer| peer.role == Role::Device && peer.owner_id.as_deref() == Some(principal.id.as_str()))),
        // 设备常常先连上再被认领：owner 以库里的为准，不用握手时缓存的那份。
        // 可发给自己的 owner，或同一 owner 名下的其他设备（§7.6）。
        Role::Device => {
            let Some(owner) = state.db.principal_by_id(&principal.id)?.and_then(|me| me.owner_id) else {
                return Ok(false);
            };
            Ok(owner == to
                || state.db.principal_by_id(to)?.is_some_and(|peer| {
                    peer.role == Role::Device && peer.id != principal.id && peer.owner_id.as_deref() == Some(owner.as_str())
                }))
        }
    }
}

/// 把接收方 `sent_up_to` 之后的积压按 seq 顺序发完；返回连接是否还活着。
async fn flush(sink: &mut SplitSink<WebSocket, Message>, state: &Arc<AppState>, id: &str, sent_up_to: &mut u64) -> bool {
    let rows = match state.db.pending_rows(id, *sent_up_to) {
        Ok(rows) => rows,
        Err(e) => {
            tracing::error!(you = %id, error = %e, "读取待投递队列失败");
            return true;
        }
    };
    for row in rows {
        let frame = match row.dropped {
            Some(dropped) => ServerFrame::Gap { seq: row.seq, dropped },
            None => ServerFrame::Deliver {
                seq: row.seq,
                from: row.from,
                id: row.send_id,
                at: row.at,
                box_pub: row.box_pub,
                ciphertext: row.ciphertext,
            },
        };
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

/// user hello 里带的设备列表（在线状态取自连接表）。
fn device_summaries(state: &Arc<AppState>, user_id: &str) -> Vec<DeviceSummary> {
    match state.db.devices_of(user_id) {
        Ok(devices) => devices.iter().map(|p| p.summary(state.hub.is_online(&p.id))).collect(),
        Err(e) => {
            tracing::error!(user = %user_id, error = %e, "读取设备列表失败");
            Vec::new()
        }
    }
}

//! MCP（协议 §8.4）：本机桥 + 给 agent 挂的 `nion_*` 工具 + `nion-daemon mcp` 的 stdio 服务。
//!
//! 桥在 `127.0.0.1` 的随机端口上只做一件事：`POST /call` 带着 Bearer token，body 是
//! `{"worker","tool","args"}`，回 `{"text","is_error"}`。stdio 侧（agent 子进程里的
//! `nion-daemon mcp`）只做转发，不碰身份、不碰数据库；真正干活的是桥这一侧。
//!
//! 本机就是“名单里的一台设备”：`device` 填本机 id / 名字时直接在本机执行，不审批。

use std::io::{BufRead, Write};
use std::sync::Arc;
use std::time::Duration;

use anyhow::{bail, Context, Result};
use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use nion_agent_protocol::crypto::{self, RosterDevice};
use nion_agent_protocol::{
    Msg, OpErrorCode, SettingsAction, Via, WorkerState, EXEC_TIMEOUT_MAX_MS, FS_CHUNK_MAX,
};
use serde_json::{json, Value};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};

use crate::hub::{Ctx, Hub};
use crate::mesh;
use crate::peer;

/// 回给 MCP 客户端的协议版本。
const PROTOCOL_VERSION: &str = "2025-06-18";
/// `nion_exec` 的默认超时（毫秒）。
const EXEC_TIMEOUT_DEFAULT_MS: u64 = 120_000;
/// `nion_ask` 的默认标题长度（字符，§8.4）。
const TITLE_CHARS: usize = 30;

/// 本机桥的地址与 token（只在内存里）。
#[derive(Clone)]
pub struct Bridge {
    /// 例如 `http://127.0.0.1:53421`。
    pub url: String,
    /// 32 字节随机值的 base64url。
    pub token: String,
}

/// 桥处理一次请求要的东西。
struct BridgeState {
    /// 请求必须带的 Bearer token。
    token: String,
    /// 共享上下文（名单、发件箱、等待表）。
    ctx: Arc<Ctx>,
    /// 本机执行 `nion_ask` 时要开 Worker。
    hub: Arc<Hub>,
}

/// 在 `127.0.0.1:0` 起本机桥，返回它的地址与 token。
pub async fn serve_bridge(ctx: Arc<Ctx>, hub: Arc<Hub>) -> Result<Bridge> {
    let listener = TcpListener::bind(("127.0.0.1", 0)).await.context("监听 MCP 桥端口失败")?;
    let port = listener.local_addr().context("读取 MCP 桥端口失败")?.port();
    let token = crypto::b64(&crypto::random32());
    let url = format!("http://127.0.0.1:{port}");
    let state = Arc::new(BridgeState { token: token.clone(), ctx, hub });
    tokio::spawn(async move {
        loop {
            let Ok((stream, _)) = listener.accept().await else { return };
            let state = state.clone();
            tokio::spawn(async move { handle_http(stream, state).await });
        }
    });
    Ok(Bridge { url, token })
}

/// 处理一个桥请求：只认 `POST /call` + 正确的 Bearer token。
async fn handle_http(stream: TcpStream, state: Arc<BridgeState>) {
    let (read, mut write) = stream.into_split();
    let mut reader = BufReader::new(read);
    let mut line = String::new();
    if reader.read_line(&mut line).await.is_err() {
        return;
    }
    let mut parts = line.split_whitespace();
    let method = parts.next().unwrap_or("");
    let path = parts.next().unwrap_or("");
    let mut length = 0usize;
    let mut authorized = false;
    let expected = format!("Bearer {}", state.token);
    loop {
        let mut header = String::new();
        if reader.read_line(&mut header).await.is_err() || header == "\r\n" || header == "\n" {
            break;
        }
        let Some((name, value)) = header.split_once(':') else { continue };
        let value = value.trim();
        match name.trim().to_ascii_lowercase().as_str() {
            "content-length" => length = value.parse().unwrap_or(0),
            "authorization" => authorized = value == expected,
            _ => {}
        }
    }
    if method != "POST" || path != "/call" {
        respond(&mut write, "404 Not Found", "").await;
        return;
    }
    if !authorized {
        respond(&mut write, "401 Unauthorized", "").await;
        return;
    }
    let mut body = vec![0u8; length];
    if let Err(e) = reader.read_exact(&mut body).await {
        eprintln!("[daemon] 读 MCP 桥请求失败：{e}");
        return;
    }
    let request: Value = match serde_json::from_slice(&body) {
        Ok(request) => request,
        Err(e) => {
            respond(&mut write, "400 Bad Request", &json!({"text": format!("请求不是 JSON：{e}"), "is_error": true}).to_string()).await;
            return;
        }
    };
    let worker = request["worker"].as_str().unwrap_or("");
    let tool = request["tool"].as_str().unwrap_or("");
    let args = request.get("args").cloned().unwrap_or_else(|| json!({}));
    let (text, is_error) = call(&state.ctx, &state.hub, worker, tool, &args).await;
    let reply = json!({ "text": text, "is_error": is_error }).to_string();
    respond(&mut write, "200 OK", &reply).await;
}

/// 写一个完整的 HTTP/1.1 响应（`Connection: close`，客户端读到底就是结束）。
async fn respond(write: &mut tokio::net::tcp::OwnedWriteHalf, status: &str, body: &str) {
    let head = format!(
        "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    );
    let _ = write.write_all(head.as_bytes()).await;
    let _ = write.write_all(body.as_bytes()).await;
    let _ = write.flush().await;
}

/// 桥这一侧真正执行一次 `nion_*` 工具调用，返回（给模型看的文本, 是否错误）。
pub async fn call(ctx: &Arc<Ctx>, hub: &Arc<Hub>, worker: &str, tool: &str, args: &Value) -> (String, bool) {
    match run_tool(ctx, hub, worker, tool, args).await {
        Ok(text) => (text, false),
        Err((text, is_error)) => (text, is_error),
    }
}

/// 工具分派。
async fn run_tool(
    ctx: &Arc<Ctx>,
    hub: &Arc<Hub>,
    worker: &str,
    tool: &str,
    args: &Value,
) -> Result<String, (String, bool)> {
    match tool {
        "nion_devices" => Ok(devices_text(ctx)),
        "nion_list" => {
            let target = resolve(ctx, arg(args, "device")?)?;
            let path = arg(args, "path")?;
            let message = Msg::FsList { req: peer::new_id("r_"), path: path.to_string(), via: None };
            let reply = send(ctx, &target, message, peer::with_approval(peer::FS_TIMEOUT), worker).await?;
            Ok(format_result(&reply).0)
        }
        "nion_read" => {
            let target = resolve(ctx, arg(args, "device")?)?;
            let path = arg(args, "path")?;
            let offset = args.get("offset").and_then(Value::as_u64).unwrap_or(0);
            let limit = args.get("limit").and_then(Value::as_u64).unwrap_or(FS_CHUNK_MAX as u64);
            let message = Msg::FsRead {
                req: peer::new_id("r_"),
                path: path.to_string(),
                offset,
                limit,
                via: None,
            };
            let reply = send(ctx, &target, message, peer::with_approval(peer::FS_TIMEOUT), worker).await?;
            Ok(format_result(&reply).0)
        }
        "nion_write" => {
            let target = resolve(ctx, arg(args, "device")?)?;
            let path = arg(args, "path")?;
            let content = arg(args, "content")?;
            let append = args.get("append").and_then(Value::as_bool).unwrap_or(false);
            write_content(ctx, &target, worker, path, content, append).await
        }
        "nion_exec" => {
            let target = resolve(ctx, arg(args, "device")?)?;
            let command = arg(args, "command")?;
            let cwd = args.get("cwd").and_then(Value::as_str).unwrap_or("~").to_string();
            let timeout_ms = args
                .get("timeout_ms")
                .and_then(Value::as_u64)
                .unwrap_or(EXEC_TIMEOUT_DEFAULT_MS)
                .min(EXEC_TIMEOUT_MAX_MS);
            let message = Msg::ShellExec {
                req: peer::new_id("r_"),
                cwd,
                command: command.to_string(),
                timeout_ms,
                via: None,
            };
            let reply = send(ctx, &target, message, peer::exec_timeout(timeout_ms), worker).await?;
            Ok(format_result(&reply).0)
        }
        "nion_ask" => {
            // 桥侧按 Worker 记录的 depth 兜底拒绝（stdio 侧已经过滤过一次）。
            // 调用方本机 Worker 的记录：默认 agent、深度与 via 都从这里取（§8.4）。
            let caller = ctx
                .store
                .load_worker(worker)
                .map_err(|e| (format!("读 Worker 记录失败：{e:#}"), true))?
                .ok_or_else(|| (format!("本机没有 Worker {worker} 的记录，无法派子 Worker"), true))?;
            if caller.depth >= 2 {
                return Err((
                    "你已经是最深一层 Worker（depth=2），不能再派子 Worker，请自己完成这件事。".to_string(),
                    true,
                ));
            }
            let prompt = arg(args, "prompt")?.to_string();
            // device 缺省是本机；agent 缺省和调用方相同（D9）。
            let target = match args.get("device").and_then(Value::as_str).map(str::trim) {
                Some(name) if !name.is_empty() => resolve(ctx, name)?,
                _ => Target::Local,
            };
            let agent = match args.get("agent").and_then(Value::as_str).map(str::trim) {
                Some(name) if !name.is_empty() => name.to_string(),
                _ => caller.agent.clone(),
            };
            let cwd = args.get("cwd").and_then(Value::as_str).map(str::to_string);
            let worker_id = args.get("worker").and_then(Value::as_str).map(str::to_string);
            let keep = args.get("keep").and_then(Value::as_bool).unwrap_or(true);
            let title = args
                .get("title")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|t| !t.is_empty())
                .map(str::to_string)
                .unwrap_or_else(|| title_of(&prompt));
            let via = via_for(ctx, worker)?;
            let req = peer::new_id("r_");
            let timeout = peer::with_approval(peer::ASK_TIMEOUT);
            let message = Msg::AgentAsk {
                req: req.clone(),
                agent,
                cwd,
                prompt,
                title,
                worker: worker_id,
                via,
                // 子 Worker 的层级：父 depth + 1（§7.10）
                depth: caller.depth + 1,
                keep,
            };
            let reply = match &target {
                Target::Local => {
                    let rx = ctx.pending.expect(&req);
                    if let Err((code, message)) = hub.local_ask(message).await {
                        ctx.pending.cancel(&req);
                        return Err((error_text(code, &message), true));
                    }
                    wait(ctx, &req, rx, timeout).await?
                }
                Target::Peer(device) => bridge_request(ctx, &device.id, message, timeout).await?,
            };
            match reply {
                Msg::AgentAskResult { worker, state, text, .. } => {
                    let failed = state == WorkerState::Failed;
                    let text = format!("Worker {worker}（{}）：\n{text}", state_text(state));
                    if failed {
                        Err((text, true))
                    } else {
                        Ok(text)
                    }
                }
                other => Err(format_result(&other)),
            }
        }
        "nion_settings" => {
            let action = match arg(args, "action")? {
                "list" => SettingsAction::List,
                "get" => SettingsAction::Get,
                "set" => SettingsAction::Set,
                other => return Err((format!("action 只能是 list / get / set，收到 {other}"), true)),
            };
            let trust = ctx
                .store
                .trust()
                .map_err(|e| (format!("读信任状态失败：{e:#}"), true))?
                .ok_or_else(|| ("这台设备还没和手机配对".to_string(), true))?;
            let msg = Msg::SettingsRequest {
                req: peer::new_id("r_"),
                action,
                id: args.get("id").and_then(Value::as_str).map(str::to_string),
                value: args.get("value").cloned(),
                reason: args.get("reason").and_then(Value::as_str).map(str::to_string),
                via: via_for(ctx, worker)?,
            };
            let reply = bridge_request(ctx, &trust.user_id, msg, peer::SETTINGS_TIMEOUT).await?;
            Ok(format_result(&reply).0)
        }
        other => Err((format!("没有这个工具：{other}"), true)),
    }
}

/// `nion_write`：文本超过一块上限时按字节分块（只在字符边界上切），首块 `append=false`。
async fn write_content(
    ctx: &Arc<Ctx>,
    target: &Target,
    worker: &str,
    path: &str,
    content: &str,
    append: bool,
) -> Result<String, (String, bool)> {
    let chunks = chunks(content);
    let mut size = 0;
    for (i, chunk) in chunks.iter().enumerate() {
        let message = Msg::FsWrite {
            req: peer::new_id("r_"),
            path: path.to_string(),
            data: STANDARD.encode(chunk.as_bytes()),
            append: append || i > 0,
            via: None,
        };
        let reply = send(ctx, target, message, peer::with_approval(peer::FS_TIMEOUT), worker).await?;
        match reply {
            Msg::FsWriteResult { size: written, .. } => size = written,
            other => return Err(format_result(&other)),
        }
    }
    Ok(format!("已写入 {path}，现在 {size} 字节（{} 块）", chunks.len()))
}

/// 按 `FS_CHUNK_MAX` 切文本；切点落在多字节字符中间时往前让，拼起来等于原文。
fn chunks(content: &str) -> Vec<&str> {
    let mut out = Vec::new();
    let mut start = 0;
    while start < content.len() {
        let mut end = (start + FS_CHUNK_MAX).min(content.len());
        while !content.is_char_boundary(end) {
            end -= 1;
        }
        out.push(&content[start..end]);
        start = end;
    }
    if out.is_empty() {
        out.push("");
    }
    out
}

/// 工具参数里的字符串。
fn arg<'a>(args: &'a Value, key: &str) -> Result<&'a str, (String, bool)> {
    args.get(key)
        .and_then(Value::as_str)
        .ok_or_else(|| (format!("缺少参数 {key}"), true))
}

/// `nion_ask` 的默认标题：prompt 前 `TITLE_CHARS` 个字（§8.4）。
fn title_of(prompt: &str) -> String {
    let title: String = prompt.trim().chars().take(TITLE_CHARS).collect();
    if title.is_empty() {
        "子任务".to_string()
    } else {
        title
    }
}

/// 本机 Worker 记录 → `via`（审批卡片与会话级放行要它）。
fn via_for(ctx: &Ctx, worker: &str) -> Result<Via, (String, bool)> {
    let row = ctx
        .store
        .load_worker(worker)
        .map_err(|e| (format!("读 Worker 记录失败：{e:#}"), true))?
        .ok_or_else(|| (format!("本机没有 Worker {worker} 的记录，无法发起设备间请求"), true))?;
    Ok(Via { worker: row.id, agent: row.agent, title: row.title })
}

/// `device` 参数指向谁：本机，或名单里的另一台设备。
#[derive(Debug)]
enum Target {
    /// 就是本机：不审批、不经 relay。
    Local,
    /// 名单里的另一台设备：经 relay、按它的策略与审批执行。
    Peer(RosterDevice),
}

/// 按 id 或名字（不区分大小写）找设备；找不到时报错并列出可用设备。
fn resolve(ctx: &Ctx, name: &str) -> Result<Target, (String, bool)> {
    let me = ctx.identity.id();
    if name == me || name.eq_ignore_ascii_case(&ctx.cfg().name) {
        return Ok(Target::Local);
    }
    let roster = match ctx.store.roster() {
        Ok(roster) => roster,
        Err(e) => return Err((format!("读设备名单失败：{e:#}"), true)),
    };
    let devices = roster.map(|r| r.devices).unwrap_or_default();
    devices
        .into_iter()
        .find(|d| d.id == name || d.name.eq_ignore_ascii_case(name))
        .map(Target::Peer)
        .ok_or_else(|| (format!("找不到设备「{name}」。\n{}", devices_text(ctx)), true))
}

/// `nion_devices`：名单里的设备，标出哪台是本机。
fn devices_text(ctx: &Ctx) -> String {
    let me = ctx.identity.id();
    let devices = match ctx.store.roster() {
        Ok(Some(roster)) => roster.devices,
        Ok(None) => Vec::new(),
        Err(e) => return format!("读设备名单失败：{e:#}"),
    };
    if devices.is_empty() {
        return format!("设备名单里还没有别的设备（本机 {}）。", ctx.cfg().name);
    }
    let mut text = String::from("可用设备：");
    for device in devices {
        text.push_str(&format!("\n- {}（{}，{}）", device.name, device.id, device.os));
        if device.id == me {
            text.push_str(" ← 本机");
        }
    }
    text
}

/// 把一条请求发给目标（本机直接跑，别的设备经 relay 等结果），统一成（文本, 错误）。
async fn send(
    ctx: &Arc<Ctx>,
    target: &Target,
    message: Msg,
    timeout: Duration,
    worker: &str,
) -> Result<Msg, (String, bool)> {
    match target {
        Target::Local => Ok(mesh::run(ctx, message).await),
        Target::Peer(device) => {
            let message = with_via(ctx, message, worker)?;
            bridge_request(ctx, &device.id, message, timeout).await
        }
    }
}

/// 给设备间请求补上 `via`（本机执行不需要）。
fn with_via(ctx: &Ctx, message: Msg, worker: &str) -> Result<Msg, (String, bool)> {
    let via = via_for(ctx, worker)?;
    Ok(match message {
        Msg::FsList { req, path, .. } => Msg::FsList { req, path, via: Some(via) },
        Msg::FsRead { req, path, offset, limit, .. } => Msg::FsRead { req, path, offset, limit, via: Some(via) },
        Msg::FsWrite { req, path, data, append, .. } => {
            Msg::FsWrite { req, path, data, append, via: Some(via) }
        }
        Msg::ShellExec { req, cwd, command, timeout_ms, .. } => {
            Msg::ShellExec { req, cwd, command, timeout_ms, via: Some(via) }
        }
        Msg::AgentAsk { req, agent, cwd, prompt, title, worker, depth, keep, .. } => {
            Msg::AgentAsk { req, agent, cwd, prompt, title, worker, via, depth, keep }
        }
        other => other,
    })
}

/// 经 relay 发一条设备间请求并等结果；超时按错误返回。
async fn bridge_request(
    ctx: &Arc<Ctx>,
    to: &str,
    message: Msg,
    timeout: Duration,
) -> Result<Msg, (String, bool)> {
    peer::request(ctx, to, message, timeout)
        .await
        .ok_or_else(|| ("目标设备没有及时回应（可能离线，或手机没批准这次请求）".to_string(), true))
}

/// 等本机 `agent.ask` 的结果；超时就把登记撤掉，免得等待表里留一条永远没人接的请求。
async fn wait(
    ctx: &Ctx,
    req: &str,
    rx: tokio::sync::oneshot::Receiver<Msg>,
    timeout: Duration,
) -> Result<Msg, (String, bool)> {
    match tokio::time::timeout(timeout, rx).await {
        Ok(Ok(reply)) => Ok(reply),
        _ => {
            ctx.pending.cancel(req);
            Err(("本机 Worker 没有在时限内结束这一轮".to_string(), true))
        }
    }
}

/// 结果 / 错误的简短中文文本；`is_error` 只对 `op.error` 为真。
fn format_result(msg: &Msg) -> (String, bool) {
    match msg {
        Msg::FsListResult { path, entries, truncated, .. } => {
            let mut text = format!(
                "目录 {path}（{} 项{}）",
                entries.len(),
                if *truncated { "，已截断" } else { "" }
            );
            for entry in entries {
                text.push_str(&format!("\n- {} {}", entry.name, kind_text(entry.kind)));
                if entry.kind != nion_agent_protocol::EntryKind::Dir {
                    text.push_str(&format!("，{} 字节", entry.size));
                }
            }
            (text, false)
        }
        Msg::FsReadResult { path, size, offset, data, eof, .. } => {
            let bytes = STANDARD.decode(data.as_bytes()).unwrap_or_default();
            (
                format!(
                    "文件 {path}：共 {size} 字节，本次从 {offset} 开始，{}：\n{}",
                    if *eof { "已到末尾" } else { "还有后续" },
                    String::from_utf8_lossy(&bytes)
                ),
                false,
            )
        }
        Msg::FsWriteResult { path, size, .. } => (format!("已写入 {path}，现在 {size} 字节"), false),
        Msg::ShellExecResult { exit_code, stdout, stderr, truncated, timed_out, .. } => {
            let code = exit_code.map(|c| c.to_string()).unwrap_or_else(|| "无（超时或被杀）".to_string());
            let mut text = format!("命令退出码 {code}");
            if *timed_out {
                text.push_str("，已超时");
            }
            if *truncated {
                text.push_str("，输出被截断");
            }
            text.push_str(&format!("\n--- stdout ---\n{stdout}"));
            if !stderr.is_empty() {
                text.push_str(&format!("\n--- stderr ---\n{stderr}"));
            }
            (text, false)
        }
        Msg::AgentAskResult { worker, state, text, .. } => {
            (format!("Worker {worker}（{}）：\n{text}", state_text(*state)), false)
        }
        Msg::SettingsResult { result, .. } => {
            let text = serde_json::to_string_pretty(result).unwrap_or_else(|_| result.to_string());
            (text, false)
        }
        Msg::OpError { code, message, .. } => (format!("目标设备返回错误 {}：{message}", error_code_text(*code)), true),
        other => (format!("没有预期的结果：{}", type_of(other)), true),
    }
}

/// `op.error` 的错误码文本。
fn error_code_text(code: OpErrorCode) -> String {
    serde_json::to_value(code)
        .ok()
        .and_then(|v| v.as_str().map(str::to_string))
        .unwrap_or_default()
}

/// 错误码 + 说明，给工具错误用。
fn error_text(code: OpErrorCode, message: &str) -> String {
    format!("{}：{message}", error_code_text(code))
}

/// 目录项种类的中文名。
fn kind_text(kind: nion_agent_protocol::EntryKind) -> &'static str {
    use nion_agent_protocol::EntryKind;
    match kind {
        EntryKind::File => "文件",
        EntryKind::Dir => "目录",
        EntryKind::Link => "链接",
        EntryKind::Other => "其他",
    }
}

/// Worker 状态的中文名。
fn state_text(state: WorkerState) -> &'static str {
    match state {
        WorkerState::Starting => "启动中",
        WorkerState::Running => "运行中",
        WorkerState::Waiting => "等待确认",
        WorkerState::Idle => "已完成",
        WorkerState::Archived => "已归档",
        WorkerState::Failed => "失败",
    }
}

/// 业务消息的 `type`（日志与兜底文本用）。
fn type_of(msg: &Msg) -> String {
    serde_json::to_value(msg)
        .ok()
        .and_then(|v| v.get("type").and_then(|t| t.as_str()).map(str::to_string))
        .unwrap_or_default()
}

/// `nion-daemon mcp`：换行分隔 JSON-RPC 的 MCP stdio 服务，只把调用转给本机桥。
pub fn stdio() -> Result<()> {
    let url = std::env::var("NION_MCP_URL").context("缺少 NION_MCP_URL")?;
    let token = std::env::var("NION_MCP_TOKEN").context("缺少 NION_MCP_TOKEN")?;
    let worker = std::env::var("NION_MCP_WORKER").context("缺少 NION_MCP_WORKER")?;
    // 调用方的层级：depth=2 时 tools/list 不返回 nion_ask（§8.4）
    let depth = std::env::var("NION_MCP_DEPTH").ok().and_then(|v| v.parse().ok()).unwrap_or(0);
    let stdin = std::io::stdin();
    let stdout = std::io::stdout();
    serve_stdio(stdin.lock(), stdout.lock(), &url, &token, &worker, depth)
}

/// stdio 主循环（独立出来是为了测试）。
pub fn serve_stdio(
    input: impl BufRead,
    mut output: impl Write,
    url: &str,
    token: &str,
    worker: &str,
    depth: u32,
) -> Result<()> {
    for line in input.lines() {
        let line = line.context("读 MCP 请求失败")?;
        if line.trim().is_empty() {
            continue;
        }
        let request: Value = match serde_json::from_str(&line) {
            Ok(request) => request,
            Err(e) => {
                eprintln!("[mcp] 忽略无法解析的请求：{e}");
                continue;
            }
        };
        // 通知（notifications/initialized 等没有 id）不回。
        let Some(id) = request.get("id").filter(|id| !id.is_null()).cloned() else { continue };
        let method = request.get("method").and_then(Value::as_str).unwrap_or("");
        let response = match method {
            "initialize" => json!({
                "jsonrpc": "2.0",
                "id": id,
                "result": {
                    "protocolVersion": PROTOCOL_VERSION,
                    "capabilities": { "tools": {} },
                    "serverInfo": { "name": "nion", "version": env!("CARGO_PKG_VERSION") },
                },
            }),
            "ping" => json!({ "jsonrpc": "2.0", "id": id, "result": {} }),
            "tools/list" => json!({ "jsonrpc": "2.0", "id": id, "result": { "tools": tools(depth) } }),
            "tools/call" => {
                let params = request.get("params").cloned().unwrap_or(Value::Null);
                let tool = params.get("name").and_then(Value::as_str).unwrap_or("");
                let args = params.get("arguments").cloned().unwrap_or_else(|| json!({}));
                // depth=2 的 Worker 没有派生工具：tools/list 里没列出来，强行调用也直接回工具错误。
                if tool == "nion_ask" && depth >= 2 {
                    let error = json!({
                        "jsonrpc": "2.0",
                        "id": id,
                        "result": {
                            "content": [{ "type": "text", "text": "你已经是最深一层 Worker（depth=2），不能再派子 Worker，请自己完成这件事。" }],
                            "isError": true,
                        },
                    });
                    writeln!(output, "{error}").context("写 MCP 响应失败")?;
                    output.flush().context("刷新 MCP 响应失败")?;
                    continue;
                }
                let body = json!({ "worker": worker, "tool": tool, "args": args }).to_string();
                let reply = match post(url, token, &body) {
                    Ok(reply) => reply,
                    Err(e) => json!({ "text": format!("本机桥不可用：{e:#}"), "is_error": true }),
                };
                json!({
                    "jsonrpc": "2.0",
                    "id": id,
                    "result": {
                        "content": [{
                            "type": "text",
                            "text": reply["text"].as_str().unwrap_or_default(),
                        }],
                        "isError": reply["is_error"].as_bool().unwrap_or(false),
                    },
                })
            }
            other => json!({
                "jsonrpc": "2.0",
                "id": id,
                "error": { "code": -32601, "message": format!("不支持的方法：{other}") },
            }),
        };
        writeln!(output, "{response}").context("写 MCP 响应失败")?;
        output.flush().context("刷新 MCP 响应失败")?;
    }
    Ok(())
}

/// 用最小 HTTP/1.1 客户端把一次调用投给本机桥（桥只监听 127.0.0.1，不值得为它拉一个 HTTP 客户端）。
fn post(url: &str, token: &str, body: &str) -> Result<Value> {
    use std::io::Read as _;
    use std::net::TcpStream as StdStream;

    let addr = url.strip_prefix("http://").context("NION_MCP_URL 必须是 http://127.0.0.1:<port>")?;
    let mut stream = StdStream::connect(addr).with_context(|| format!("连接本机桥失败：{addr}"))?;
    let request = format!(
        "POST /call HTTP/1.1\r\nHost: {addr}\r\nAuthorization: Bearer {token}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(request.as_bytes()).context("发送桥请求失败")?;
    let mut response = String::new();
    stream.read_to_string(&mut response).context("读桥响应失败")?;
    let (head, body) = response.split_once("\r\n\r\n").context("桥的响应不完整")?;
    if !head.starts_with("HTTP/1.1 200") {
        bail!("桥返回错误：{}", head.lines().next().unwrap_or(""));
    }
    serde_json::from_str(body).context("桥的响应不是 JSON")
}

/// 七个 `nion_*` 工具的定义（JSON Schema，描述给人看的中文）。
///
/// `depth=2` 的 Worker 拿不到 `nion_ask`：它已经是最深一层，再派就超过 3 层了。
fn tools(depth: u32) -> Value {
    let mut tools = json!([
        {
            "name": "nion_devices",
            "description": "列出这台电脑所属设备网里的设备（id、名字、系统），标出哪台是本机。",
            "inputSchema": { "type": "object", "properties": {}, "additionalProperties": false },
        },
        {
            "name": "nion_list",
            "description": "列出某台设备上的一个目录。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "device": { "type": "string", "description": "设备 id 或名字（名字不区分大小写）；本机也可以" },
                    "path": { "type": "string", "description": "绝对路径；~ 表示那台设备的 home" },
                },
                "required": ["device", "path"],
                "additionalProperties": false,
            },
        },
        {
            "name": "nion_read",
            "description": "读某台设备上一个文件的一段（最多 512 KiB），按 UTF-8 有损解码成文本。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "device": { "type": "string", "description": "设备 id 或名字" },
                    "path": { "type": "string", "description": "绝对路径；~ 表示那台设备的 home" },
                    "offset": { "type": "integer", "description": "从第几个字节开始读，默认 0" },
                    "limit": { "type": "integer", "description": "最多读多少字节，默认 524288" },
                },
                "required": ["device", "path"],
                "additionalProperties": false,
            },
        },
        {
            "name": "nion_write",
            "description": "把文本写到某台设备上的一个文件（超过 512 KiB 自动分块，可追加）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "device": { "type": "string", "description": "设备 id 或名字" },
                    "path": { "type": "string", "description": "绝对路径；~ 表示那台设备的 home" },
                    "content": { "type": "string", "description": "要写入的文本" },
                    "append": { "type": "boolean", "description": "true 追加，false（默认）创建或截断" },
                },
                "required": ["device", "path", "content"],
                "additionalProperties": false,
            },
        },
        {
            "name": "nion_exec",
            "description": "在某台设备上执行一条 shell 命令，拿回退出码与输出。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "device": { "type": "string", "description": "设备 id 或名字" },
                    "command": { "type": "string", "description": "要执行的命令" },
                    "cwd": { "type": "string", "description": "工作目录，默认那台设备的 home" },
                    "timeout_ms": { "type": "integer", "description": "超时毫秒，默认 120000，上限 600000" },
                },
                "required": ["device", "command"],
                "additionalProperties": false,
            },
        },
        {
            "name": "nion_ask",
            "description": "派一个子 Worker 去做一件独立的事，等它这一轮做完拿回输出。拆任务时给每个子任务各调一次（并行就同时多次调用），拿到结果后自己汇总。做一次就不需要的子任务用 keep=false，它交回结果后会自动归档；还要接着派活用 keep=true（默认）。续聊时把上次返回的 worker 传回来，只能续自己派出的子 Worker。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "prompt": { "type": "string", "description": "交给子 Worker 的任务" },
                    "title": { "type": "string", "description": "标题（给手机列表看），默认取 prompt 前 30 个字" },
                    "device": { "type": "string", "description": "在哪台设备上跑，默认本机" },
                    "agent": { "type": "string", "description": "agent id，默认和当前 Worker 相同" },
                    "cwd": { "type": "string", "description": "工作目录，默认那台设备的第一个 roots" },
                    "worker": { "type": "string", "description": "续聊时填上次返回的 worker id" },
                    "keep": { "type": "boolean", "description": "true（默认）做完回空闲可继续派活；false 结果交回后自动归档" },
                },
                "required": ["prompt"],
                "additionalProperties": false,
            },
        },
        {
            "name": "nion_settings",
            "description": "查看或修改手机上的设备设置（只能碰 device. 开头的项），会请用户在手机上确认。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["list", "get", "set"], "description": "list 列出、get 查询、set 修改" },
                    "id": { "type": "string", "description": "设置项 id（get / set 必填，必须以 device. 开头）" },
                    "value": { "description": "新值（set 用）" },
                    "reason": { "type": "string", "description": "为什么要改（给确认卡片看）" },
                },
                "required": ["action"],
                "additionalProperties": false,
            },
        },
    ]);
    if depth >= 2 {
        if let Some(list) = tools.as_array_mut() {
            list.retain(|tool| tool["name"] != "nion_ask");
        }
    }
    tools
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    use nion_agent_protocol::{Approve, EntryKind, Policy, Scope, SpawnApproval};
    use serde_json::json;

    use crate::config::Config;
    use crate::store::{Store, Trust};

    /// 一个已配对、配置目录固定的上下文（测试只用到名单与发件箱）。
    fn ctx_in(dir: &std::path::Path) -> Arc<Ctx> {
        let cfg = Config {
            relay: "http://127.0.0.1:9".into(),
            name: "本机".into(),
            roots: vec![dir.to_string_lossy().into_owned()],
            tags: Vec::new(),
            agents: Vec::new(),
            auto_update: false,
        };
        let store = Arc::new(Store::open(&dir.join("daemon.db")).unwrap());
        store
            .set_trust(&Trust { user_id: "u_test".into(), user_box_pub: "BOX".into() })
            .unwrap();
        let (wake, _rx) = tokio::sync::mpsc::unbounded_channel();
        Arc::new(Ctx::new(
            cfg,
            store,
            Arc::new(crypto::Identity::generate(crypto::Role::Device)),
            wake,
        ))
    }

    /// 一个只应答一次的假桥：返回（URL, 收到的请求）。
    fn fake_bridge(expected_token: &'static str) -> (String, std::thread::JoinHandle<String>) {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let task = std::thread::spawn(move || {
            use std::io::{Read as _, Write as _};
            let (mut stream, _) = listener.accept().unwrap();
            let mut request = Vec::new();
            let mut buf = [0u8; 4096];
            loop {
                let n = stream.read(&mut buf).unwrap();
                request.extend_from_slice(&buf[..n]);
                let text = String::from_utf8_lossy(&request).to_string();
                if let Some((head, body)) = text.split_once("\r\n\r\n") {
                    let length: usize = head
                        .lines()
                        .find_map(|l| l.strip_prefix("Content-Length: "))
                        .and_then(|v| v.trim().parse().ok())
                        .unwrap_or(0);
                    if body.len() >= length {
                        let authorization = head
                            .lines()
                            .find_map(|l| l.strip_prefix("Authorization: "))
                            .unwrap_or("")
                            .trim()
                            .to_string();
                        assert_eq!(authorization, format!("Bearer {expected_token}"));
                        let reply = json!({"text": "收到", "is_error": false}).to_string();
                        let response = format!(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                            reply.len(),
                            reply
                        );
                        stream.write_all(response.as_bytes()).unwrap();
                        return text;
                    }
                }
            }
        });
        (format!("http://127.0.0.1:{port}"), task)
    }

    /// stdio：initialize / tools/list / tools/call / ping 各回一条；tools/list 七个工具，
    /// tools/call 带着正确的 token 转给桥。
    #[test]
    fn stdio_lists_tools_and_forwards_calls() {
        let (url, bridge) = fake_bridge("TOK");
        let requests = [
            json!({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}}),
            json!({"jsonrpc": "2.0", "method": "notifications/initialized"}),
            json!({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}),
            json!({"jsonrpc": "2.0", "id": 3, "method": "tools/call",
                   "params": {"name": "nion_list", "arguments": {"device": "vps", "path": "~"}}}),
            json!({"jsonrpc": "2.0", "id": 4, "method": "ping"}),
        ]
        .iter()
        .map(|r| r.to_string())
        .collect::<Vec<_>>()
        .join("\n")
        + "\n";

        let mut output = Vec::new();
        serve_stdio(Cursor::new(requests), &mut output, &url, "TOK", "w_1", 0).unwrap();
        let lines: Vec<Value> =
            String::from_utf8(output).unwrap().lines().map(|l| serde_json::from_str(l).unwrap()).collect();
        assert_eq!(lines.len(), 4, "通知不能回：{lines:#?}");
        assert_eq!(lines[0]["result"]["protocolVersion"], "2025-06-18");
        assert_eq!(lines[0]["result"]["capabilities"]["tools"], json!({}));
        let tools = lines[1]["result"]["tools"].as_array().unwrap();
        assert_eq!(tools.len(), 7, "{tools:#?}");
        let names: Vec<&str> = tools.iter().map(|t| t["name"].as_str().unwrap()).collect();
        for expected in [
            "nion_devices", "nion_list", "nion_read", "nion_write", "nion_exec", "nion_ask", "nion_settings",
        ] {
            assert!(names.contains(&expected), "缺工具 {expected}：{names:?}");
        }
        assert_eq!(lines[2]["result"]["content"][0]["text"], "收到");
        assert_eq!(lines[2]["result"]["isError"], false);
        assert_eq!(lines[3]["result"], json!({}));

        let request = bridge.join().unwrap();
        assert!(request.starts_with("POST /call HTTP/1.1"), "{request}");
        let body: Value = serde_json::from_str(request.split_once("\r\n\r\n").unwrap().1).unwrap();
        assert_eq!(body["worker"], "w_1");
        assert_eq!(body["tool"], "nion_list");
        assert_eq!(body["args"]["device"], "vps");
    }

    /// 桥收到错误的 token 必须 401，不能执行工具。
    #[tokio::test]
    async fn bridge_rejects_wrong_token() {
        use tokio::io::AsyncReadExt as _;

        let dir = tempfile::tempdir().unwrap();
        let ctx = ctx_in(dir.path());
        let hub = Arc::new(Hub::new(ctx.clone()));
        let bridge = serve_bridge(ctx, hub).await.unwrap();

        let mut stream = tokio::net::TcpStream::connect(bridge.url.strip_prefix("http://").unwrap()).await.unwrap();
        let body = json!({"worker": "w_1", "tool": "nion_devices", "args": {}}).to_string();
        let request = format!(
            "POST /call HTTP/1.1\r\nAuthorization: Bearer wrong\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        stream.write_all(request.as_bytes()).await.unwrap();
        let mut response = String::new();
        stream.read_to_string(&mut response).await.unwrap();
        assert!(response.starts_with("HTTP/1.1 401"), "{response}");
    }

    /// `nion_write` 的分块：每块不超过上限、切点不切断多字节字符、拼起来还是原文；空内容也写一块。
    #[test]
    fn write_chunks_respect_limit_and_utf8() {
        let content = "中".repeat(FS_CHUNK_MAX / 3 + 100);
        let parts = chunks(&content);
        assert!(parts.len() >= 2);
        assert!(parts.iter().all(|part| part.len() <= FS_CHUNK_MAX && !part.is_empty()));
        assert_eq!(parts.concat(), content);
        assert!(chunks("").len() == 1 && chunks("")[0].is_empty());
    }

    /// `nion_devices` 列出名单并标出本机；`resolve` 认 id、认名字（不区分大小写）、认本机。
    #[tokio::test]
    async fn devices_text_and_resolve_cover_roster_and_self() {
        let dir = tempfile::tempdir().unwrap();
        let ctx = ctx_in(dir.path());
        let peer = crypto::Identity::generate(crypto::Role::Device);
        ctx.store
            .set_roster(&nion_agent_protocol::crypto::RosterPayload {
                v: 1,
                user: "u_test".into(),
                user_sign_pub: String::new(),
                issued_at: 1,
                devices: vec![
                    RosterDevice {
                        id: peer.id(),
                        name: "VPS".into(),
                        os: "linux".into(),
                        sign_pub: peer.sign_pub(),
                        box_pub: peer.box_pub(),
                        box_sig: peer.box_sig(),
                    },
                    RosterDevice {
                        id: ctx.identity.id(),
                        name: "本机".into(),
                        os: "macos".into(),
                        sign_pub: ctx.identity.sign_pub(),
                        box_pub: ctx.identity.box_pub(),
                        box_sig: ctx.identity.box_sig(),
                    },
                ],
            })
            .unwrap();
        let text = devices_text(&ctx);
        assert!(text.contains("VPS（") && text.contains("linux"), "{text}");
        assert!(text.contains("← 本机"), "{text}");

        assert!(matches!(resolve(&ctx, &peer.id()).unwrap(), Target::Peer(_)));
        assert!(matches!(resolve(&ctx, "vps").unwrap(), Target::Peer(_)), "名字不区分大小写");
        assert!(matches!(resolve(&ctx, &ctx.identity.id()).unwrap(), Target::Local));
        assert!(matches!(resolve(&ctx, "本机").unwrap(), Target::Local));
        let (message, is_error) = resolve(&ctx, "nope").unwrap_err();
        assert!(is_error && message.contains("VPS"), "{message}");

        // 本机写文件不需要 `via`，也不需要审批：直接在本机执行。
        ctx.store
            .set_policy(&Policy { scope: Scope::All, approve: Approve::Auto, spawn: SpawnApproval::Never })
            .unwrap();
        let file = dir.path().join("local.txt");
        let text = run_tool(
            &ctx,
            &Arc::new(Hub::new(ctx.clone())),
            "w_local",
            "nion_write",
            &json!({"device": "本机", "path": file.to_string_lossy(), "content": "本机写"}),
        )
        .await
        .unwrap();
        assert!(text.contains("已写入"), "{text}");
        assert_eq!(std::fs::read_to_string(&file).unwrap(), "本机写");
    }

    /// 结果文本要带 `op.error` 的 code；目录结果列出名字。
    #[test]
    fn formats_results_for_the_model() {
        let error = Msg::OpError {
            req: "r_1".into(),
            code: OpErrorCode::OutOfScope,
            message: "不在 roots 之下".into(),
        };
        let (text, is_error) = format_result(&error);
        assert!(is_error);
        assert!(text.contains("out_of_scope") && text.contains("不在 roots 之下"), "{text}");

        let list = Msg::FsListResult {
            req: "r_2".into(),
            path: "/tmp".into(),
            entries: vec![nion_agent_protocol::DirEntry {
                name: "a.txt".into(),
                kind: EntryKind::File,
                size: 12,
                mtime: None,
            }],
            truncated: false,
        };
        let (text, is_error) = format_result(&list);
        assert!(!is_error);
        assert!(text.contains("a.txt") && text.contains("12 字节"), "{text}");
    }

    /// 本机 `nion_ask`：不经 relay、不审批，开出的 Worker 带 origin（= 本机 + 调用方 Worker）上报手机，
    /// 工具拿回这一轮的输出；续聊把 worker 传回来也走本机。
    #[cfg(unix)]
    #[tokio::test]
    async fn local_ask_spawns_worker_with_self_origin() {
        use crate::agents::{AgentProbe, AgentSpec};
        use nion_agent_protocol::AgentInfo;

        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let cfg = Config {
            relay: "http://127.0.0.1:9".into(),
            name: "本机".into(),
            roots: vec![root.to_string_lossy().into_owned()],
            tags: Vec::new(),
            agents: Vec::new(),
            auto_update: false,
        };
        let store = Arc::new(Store::open(&dir.path().join("daemon.db")).unwrap());
        store
            .set_trust(&Trust { user_id: "u_test".into(), user_box_pub: "BOX".into() })
            .unwrap();
        store.set_policy(&Policy { scope: Scope::Roots, approve: Approve::Auto, spawn: SpawnApproval::Never }).unwrap();
        let (wake, _rx) = tokio::sync::mpsc::unbounded_channel();
        let ctx = Arc::new(Ctx::new(
            cfg,
            store.clone(),
            Arc::new(crypto::Identity::generate(crypto::Role::Device)),
            wake,
        ));
        let hub = Arc::new(Hub::new(ctx.clone()));
        hub.set_specs_for_test(vec![AgentSpec {
            id: "fake".into(),
            name: "fake".into(),
            command: vec![
                "python3".into(),
                format!("{}/tests/fake_agent.py", env!("CARGO_MANIFEST_DIR")),
                "ok".into(),
            ],
            env: Default::default(),
            version: None,
            icon: None,
            requires: None,
        }]);
        hub.set_probe_for_test(AgentProbe {
            info: AgentInfo {
                id: "fake".into(),
                name: "fake".into(),
                version: None,
                icon: None,
                ready: true,
                note: None,
                sessions: false,
            },
            load_session: false,
        });
        // 调用方 Worker 的记录（`via` 从这里取 agent 与 title）。
        store
            .save_worker(&crate::store::WorkerRow {
                id: "w_caller".into(),
                agent: "fake".into(),
                cwd: root.to_string_lossy().into_owned(),
                title: "调用方".into(),
                state: WorkerState::Idle,
                session_id: None,
                queue: Vec::new(),
                needs_reload: false,
                detail: None,
                origin: None,
                schedule: None,
                replay: false,
                parent: None,
                parent_device: None,
                depth: 0,
                keep: true,
                sort: 0,
                archived_at: None,
            })
            .unwrap();

        let text = call(
            &ctx,
            &hub,
            "w_caller",
            "nion_ask",
            &json!({"device": "本机", "agent": "fake", "prompt": "你好"}),
        )
        .await
        .0;
        assert!(text.contains("假 agent"), "{text}");
        let worker = text
            .split("Worker ")
            .nth(1)
            .and_then(|rest| rest.split('（').next())
            .expect("结果里要有 worker id")
            .to_string();

        let state = store
            .pending_out(0, 10_000)
            .unwrap()
            .into_iter()
            .map(|(_, _, payload)| serde_json::from_str::<Value>(&payload).unwrap())
            .find(|m| m["type"] == "worker.state" && m["worker"] == worker.as_str())
            .expect("开出的 Worker 要上报手机");
        assert_eq!(state["origin"]["device"], ctx.identity.id(), "origin 指向本机");
        assert_eq!(state["origin"]["worker"], "w_caller");
        assert!(
            !store.pending_out(0, 10_000).unwrap().iter().any(|(_, to, _)| to.as_deref() == Some(worker.as_str())),
            "本机调用不该经 relay 发给别的设备"
        );

        // 续聊：把 worker 传回来，本机继续跑同一轮。
        let text = call(
            &ctx,
            &hub,
            "w_caller",
            "nion_ask",
            &json!({"device": "本机", "agent": "fake", "prompt": "再说一句", "worker": worker}),
        )
        .await
        .0;
        assert!(text.contains(&worker), "续聊结果要带同一个 worker：{text}");
        assert!(text.contains("假 agent"), "{text}");
    }
    /// depth=2 的 Worker：tools/list 不返回 nion_ask，强行调用回工具错误（不过桥）。
    #[test]
    fn depth_two_worker_has_no_nion_ask() {
        let requests = [
            json!({"jsonrpc": "2.0", "id": 1, "method": "tools/list"}),
            json!({"jsonrpc": "2.0", "id": 2, "method": "tools/call",
                   "params": {"name": "nion_ask", "arguments": {"prompt": "再派一个"}}}),
        ]
        .iter()
        .map(|r| r.to_string())
        .collect::<Vec<_>>()
        .join("\n")
            + "\n";
        let mut output = Vec::new();
        // 桥地址故意不可用：depth=2 时根本不该发请求过去。
        serve_stdio(Cursor::new(requests), &mut output, "http://127.0.0.1:1", "TOK", "w_1", 2).unwrap();
        let lines: Vec<Value> =
            String::from_utf8(output).unwrap().lines().map(|l| serde_json::from_str(l).unwrap()).collect();
        let tools = lines[0]["result"]["tools"].as_array().unwrap();
        assert_eq!(tools.len(), 6, "{tools:#?}");
        let names: Vec<&str> = tools.iter().map(|t| t["name"].as_str().unwrap()).collect();
        assert!(!names.contains(&"nion_ask"), "{names:?}");
        assert_eq!(lines[1]["result"]["isError"], true);
        assert!(
            lines[1]["result"]["content"][0]["text"].as_str().unwrap().contains("depth=2"),
            "{}",
            lines[1]
        );
    }

}

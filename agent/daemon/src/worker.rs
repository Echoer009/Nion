//! Worker：一个 agent 子进程 + 一个 ACP 会话，负责把 ACP 的输出翻译成 `worker.event` 块。
//!
//! 一轮的生命周期：
//! `worker.send` → ensure_ready（initialize / session-new / session-load）→ `session/prompt`
//! → 期间收 `session/update`（可能夹权限请求）→ prompt 响应 → `turn_end` + `idle`。

use std::collections::{HashMap, VecDeque};
use std::sync::Arc;
use std::time::Duration;

use anyhow::{anyhow, bail, Context, Result};
use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use nion_agent_protocol::{
    now_ms, AskAnswer, AskQuestion, BlockOp, EventKind, ImageRef, Msg, PermissionOption, PlanEntry, WorkerState,
    ASK_TEXT_MAX,
};
use serde_json::{json, Value};
use tokio::sync::mpsc;
use tokio::time::Instant;

use crate::acp::{AcpChild, Incoming};
use crate::agents::AgentSpec;
use crate::hub::{Ctx, Hub};
use crate::store::WorkerRow;

/// 流式碎片合并窗口：1.5 秒。
const FLUSH_INTERVAL: Duration = Duration::from_millis(1500);
/// 单块攒到 4 KB 立刻冲刷。
const FLUSH_BYTES: usize = 4096;
/// summary 取最后一条 agent 消息的末尾字数。
const SUMMARY_CHARS: usize = 600;
/// initialize / session-new / session-load 的超时。
const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
/// 接入已有会话时，agent 重放历史两条通知之间最多等这么久。
const REPLAY_IDLE: Duration = Duration::from_secs(60);

/// 一张随 prompt 发出去的图片（手机已压成 JPEG 的原始字节，协议 §7.7）。
#[derive(Clone)]
pub struct ImageData {
    /// 手机生成的 blob id；回显 user 块时原样带回，手机据此找回本地文件
    pub blob: String,
    pub mime: String,
    pub data: Vec<u8>,
}

impl ImageData {
    /// ACP `session/prompt` 里的图片块（agent 声明 `promptCapabilities.image` 时用）。
    fn acp_block(&self) -> Value {
        json!({"type": "image", "mimeType": self.mime, "data": STANDARD.encode(&self.data)})
    }

    /// 落盘时用的扩展名（手机统一转成 JPEG，其余按 mime 兜底）。
    fn ext(&self) -> &'static str {
        match self.mime.as_str() {
            "image/png" => "png",
            "image/webp" => "webp",
            "image/gif" => "gif",
            _ => "jpg",
        }
    }
}

/// 手机发来的 Worker 指令。
#[derive(Clone)]
pub enum WorkerCmd {
    /// 发一句话（可以只发图，文字为空）；正在跑一轮时排队。
    Send { text: String, images: Vec<ImageData> },
    /// `agent.ask` 要的一轮：这一轮结束把输出回给这个 `req` 的发起方。
    Ask { req: String, text: String },
    /// 回答一次权限请求。
    Decide { request_id: String, option_id: String },
    /// 回答一次提问（`None` 表示拒绝回答 → decline）。
    Answer { request_id: String, answers: Option<Vec<AskAnswer>> },
    /// 取消当前这一轮。
    Cancel,
    /// 归档：撤掉待决请求、关进程树、状态变 archived（§7.10）。
    Archive,
    /// 删除前只退出、不落盘也不发状态（删完行之后不能再被写回来）。
    Release,
    /// 刚经 `worker.attach` 挂上：立刻拉起 agent、`session/load` 并重放历史，然后 idle（§7.8）。
    Attach,
}

/// 流式碎片的合并缓冲。
struct Buf {
    kind: EventKind,
    block: String,
    text: String,
    started: Instant,
}

/// 一个等待手机拍板的权限请求。
struct PendingPerm {
    jsonrpc_id: Value,
    request_id: String,
}

/// 一个等待手机回答的 elicitation 请求。
struct PendingAsk {
    jsonrpc_id: Value,
    request_id: String,
    /// 请求里的 schema，回答时用它把 label 换回真正的值。
    schema: Value,
}

/// 已发出、还没收到响应的请求。
#[derive(Clone, Copy, PartialEq, Eq)]
enum Inflight {
    Prompt,
}

/// 主循环的一轮事件。
enum Ev {
    Cmd(Option<WorkerCmd>),
    Msg(Option<Incoming>),
    Flush,
}

/// 一个 Worker 的运行时状态。
pub struct Worker {
    ctx: Arc<Ctx>,
    /// Hub 的句柄：一次性子 Worker 交回结果后要归档自己在意的子孙（§7.10）。测试里可以不传。
    hub: Option<Arc<Hub>>,
    row: WorkerRow,
    spec: AgentSpec,
    /// agent 是否支持 `session/load`（daemon 重启后恢复会话）。
    load_session_cap: bool,
    state: WorkerState,
    /// 已启动的 agent 进程；`None` 表示还没拉起 / 已退出。
    conn: Option<AcpChild>,
    inflight: HashMap<u64, Inflight>,
    next_req: u64,
    perm: Option<PendingPerm>,
    ask: Option<PendingAsk>,
    buf: Option<Buf>,
    /// 正在往里追加的文字块：(类别, ACP messageId, 块 id)。按 ACP 的分段规则：messageId 变了、
    /// 中间插进工具 / 计划、或换成另一类文字，都算新的一条消息，另开新块，轨迹才按发生顺序排。
    open_block: Option<(EventKind, Option<String>, String)>,
    running: bool,
    /// 这一轮最后一条回复消息的文字，交给伙伴当 summary。
    last_agent: String,
    fail_detail: Option<String>,
    /// toolCallId → 最近一次看到的标题。ACP 的 tool_call_update 常常只带 status，整块替换时要沿用之前的标题。
    tool_titles: HashMap<String, String>,
    /// 正在跑的这一轮对应的 `agent.ask`（不是 ask 来的轮次就是 None）。
    turn_ask: Option<String>,
    /// 和 `row.queue` 对齐的排队标记：哪一条排队消息是 `agent.ask` 的。
    queued_asks: VecDeque<Option<String>>,
    /// 和 `row.queue` 对齐的排队图片（协议 §7.7）；重启后队列里的图片丢失，文字照常发。
    queued_images: VecDeque<Vec<ImageData>>,
    /// 这个 agent 支持不支持图片 prompt（ACP initialize 的 `promptCapabilities.image`）；
    /// `None` 表示还没 initialize 过。
    image_capable: Option<bool>,
    /// 正在 `session/load` 里收 agent 重放的历史（只有接入已有会话时才重放，§7.8）。
    replaying: bool,
    /// 主循环该收尾退出了（一次性子 Worker 自动归档后）。
    done: bool,
}

impl Worker {
    /// 从持久化行恢复/新建一个 Worker。
    pub fn new(
        ctx: Arc<Ctx>,
        hub: Option<Arc<Hub>>,
        row: WorkerRow,
        spec: AgentSpec,
        load_session_cap: bool,
    ) -> Self {
        let state = row.state;
        // 上次留下的排队消息没有 `agent.ask` 标记（请求只活在发起方的内存里），图片只剩文字。
        let queued_asks = row.queue.iter().map(|_| None).collect();
        let queued_images = row.queue.iter().map(|_| Vec::new()).collect();
        Self {
            ctx,
            hub,
            row,
            spec,
            load_session_cap,
            state,
            conn: None,
            inflight: HashMap::new(),
            next_req: 1,
            perm: None,
            ask: None,
            buf: None,
            open_block: None,
            running: false,
            last_agent: String::new(),
            fail_detail: None,
            tool_titles: HashMap::new(),
            turn_ask: None,
            queued_asks,
            queued_images,
            image_capable: None,
            replaying: false,
            done: false,
        }
    }

    /// 主循环：同时等手机指令、agent 输出、碎片冲刷超时。
    pub async fn run(mut self, mut rx: mpsc::UnboundedReceiver<WorkerCmd>) {
        loop {
            let flush_at = self.buf.as_ref().map(|b| b.started + FLUSH_INTERVAL);
            let ev = if let Some(conn) = self.conn.as_mut() {
                tokio::select! {
                    cmd = rx.recv() => Ev::Cmd(cmd),
                    msg = conn.next_message() => Ev::Msg(msg),
                    _ = sleep_until_at(flush_at) => Ev::Flush,
                }
            } else {
                tokio::select! {
                    cmd = rx.recv() => Ev::Cmd(cmd),
                    _ = sleep_until_at(flush_at) => Ev::Flush,
                }
            };
            match ev {
                Ev::Flush => self.flush_buf(),
                Ev::Cmd(None) => break,
                Ev::Cmd(Some(cmd)) => {
                    if !self.handle_cmd(cmd).await {
                        break;
                    }
                }
                Ev::Msg(None) => self.on_process_exit().await,
                Ev::Msg(Some(msg)) => self.on_message(msg).await,
            }
            if self.done {
                break;
            }
        }
        self.shutdown();
    }

    /// 处理一条指令；返回 false 表示主循环该退出了。
    async fn handle_cmd(&mut self, cmd: WorkerCmd) -> bool {
        match cmd {
            WorkerCmd::Send { text, images } => self.on_send(text, images, None).await,
            WorkerCmd::Ask { req, text } => self.on_send(text, Vec::new(), Some(req)).await,
            WorkerCmd::Decide { request_id, option_id } => {
                self.on_decide(&request_id, &option_id).await
            }
            WorkerCmd::Answer { request_id, answers } => self.on_answer(&request_id, answers).await,
            WorkerCmd::Cancel => self.on_cancel().await,
            WorkerCmd::Archive => {
                self.on_archive().await;
                return false;
            }
            // 删除 Worker：直接退主循环，不发状态、不持久化（行马上就被删掉）。
            // 攒着的碎片也丢掉：行没了，分配事件序号会失败。
            WorkerCmd::Release => {
                self.buf = None;
                self.close_conn();
                return false;
            }
            WorkerCmd::Attach => match self.ensure_ready().await {
                // 历史已经重放完：停在 idle 等手机发言，summary 是历史里最后一条回复
                Ok(()) => {
                    let summary = self.summary();
                    self.emit_state(WorkerState::Idle, None, summary);
                }
                Err(e) => self.fail(format!("{e:#}")),
            },
        }
        true
    }

    /// `worker.send` / `agent.ask`：空闲就开一轮，跑着就排队（`ask_req` / 图片跟着那一条排队消息走）。
    async fn on_send(&mut self, text: String, images: Vec<ImageData>, ask_req: Option<String>) {
        if let Some(detail) = self.fail_detail.clone() {
            self.emit_state(WorkerState::Failed, Some(detail), None);
            // 已经失败的 Worker 不会再跑这一轮：等着的 `agent.ask` 立刻回失败，别让它干等。
            self.ctx.fail_asks(&self.row.id, WorkerState::Failed);
            return;
        }
        if self.running {
            self.row.queue.push(text);
            self.queued_asks.push_back(ask_req);
            self.queued_images.push_back(images);
            self.persist();
            return;
        }
        if let Err(e) = self.begin_turn(text, images, ask_req).await {
            self.fail(format!("{e:#}"));
        }
    }

    /// 开始一轮：确保 agent 就绪 → 记 user 块 → 发 `session/prompt`。
    async fn begin_turn(&mut self, text: String, images: Vec<ImageData>, ask_req: Option<String>) -> Result<()> {
        self.turn_ask = ask_req;
        self.ensure_ready().await?;
        self.flush_buf();
        self.open_block = None;
        // user 块回显图片引用（不回传字节）：手机用 blob id 找回自己发的那张
        let refs: Vec<ImageRef> =
            images.iter().map(|i| ImageRef { blob: i.blob.clone(), mime: i.mime.clone() }).collect();
        self.user_event(text.clone(), refs);
        self.running = true;
        // summary 只取这一轮最后的 agent 文本。
        self.last_agent.clear();
        self.emit_state(WorkerState::Running, None, None);

        let prompt = self.prompt_parts(text, images).await?;
        let id = self.next_req_id();
        let session = self.row.session_id.clone().ok_or_else(|| anyhow!("会话未建立"))?;
        let conn = self.conn.as_mut().ok_or_else(|| anyhow!("agent 进程未启动"))?;
        conn.request(id, "session/prompt", json!({"sessionId": session, "prompt": prompt})).await?;
        self.inflight.insert(id, Inflight::Prompt);
        Ok(())
    }

    /// 组装这一轮的 `prompt` 块数组。
    ///
    /// agent 在 `initialize` 里声明了 `agentCapabilities.promptCapabilities.image` 就直接塞
    /// `{type:"image", mimeType, data}`；不支持的 agent 拿不到图，把图片落到本机临时目录，
    /// 在文字前面补一句「用户发了图片：<绝对路径>」，由 agent 自己按路径读（协议 §7.7）。
    async fn prompt_parts(&mut self, text: String, images: Vec<ImageData>) -> Result<Value> {
        if images.is_empty() {
            return Ok(json!([{"type": "text", "text": text}]));
        }
        if self.image_capable == Some(true) {
            let mut parts = vec![json!({"type": "text", "text": text})];
            parts.extend(images.iter().map(ImageData::acp_block));
            return Ok(json!(parts));
        }
        let dir = std::env::temp_dir().join("nion-daemon-images").join(&self.row.id);
        tokio::fs::create_dir_all(&dir)
            .await
            .with_context(|| format!("建图片临时目录失败：{}", dir.display()))?;
        let mut notice = String::new();
        for (index, image) in images.iter().enumerate() {
            let path = dir.join(format!("image-{}.{}", index + 1, image.ext()));
            tokio::fs::write(&path, &image.data)
                .await
                .with_context(|| format!("写图片失败：{}", path.display()))?;
            notice.push_str(&format!("用户发了图片：{}\n", path.display()));
        }
        if !text.is_empty() {
            notice.push('\n');
            notice.push_str(&text);
        }
        Ok(json!([{"type": "text", "text": notice}]))
    }

    /// 发一条 user 块（可带图片引用）。
    fn user_event(&mut self, text: String, images: Vec<ImageRef>) {
        let block = self.new_block("u");
        let n = self.ctx.store.next_event_n(&self.row.id).expect("事件序号必须可持久化");
        self.ctx.emit(&Msg::WorkerEvent {
            worker: self.row.id.clone(),
            n,
            block,
            kind: EventKind::User,
            op: BlockOp::Set,
            text: Some(text),
            title: None,
            status: None,
            entries: None,
            images,
            at: now_ms(),
        });
    }

    /// 确保 agent 进程与会话就绪：拉起进程 → initialize →（恢复会话 / 新建会话）。
    async fn ensure_ready(&mut self) -> Result<()> {
        if self.conn.is_some() {
            return Ok(());
        }
        self.emit_state(WorkerState::Starting, None, None);
        let cwd = self.row.cwd.clone();
        let mut conn = AcpChild::spawn(&self.spec, std::path::Path::new(&cwd)).await?;

        let id = self.next_req_id();
        conn.request(id, "initialize", crate::acp::initialize_params()).await?;
        let init = conn.await_response(id, REQUEST_TIMEOUT).await?;
        // 只有声明了图片 prompt 能力的 agent 才塞 image 块，其余走临时文件（协议 §7.7）
        let image_capable = init
            .pointer("/agentCapabilities/promptCapabilities/image")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        self.image_capable = Some(image_capable);
        self.conn = Some(conn);

        if let Some(session) = self.row.session_id.clone() {
            if !self.load_session_cap {
                bail!("agent 不支持恢复会话");
            }
            let id = self.next_req_id();
            let params = json!({"sessionId": session, "cwd": cwd, "mcpServers": self.mcp_servers()});
            let conn = self.conn.as_mut().expect("刚放进连接");
            conn.request(id, "session/load", params).await?;
            let text = if self.row.replay {
                self.await_replay(id).await?;
                self.row.replay = false;
                "已接入电脑上的会话"
            } else {
                // daemon 重启后的恢复：手机已经有历史，重放的通知直接丢掉（await_response 只等响应）
                let conn = self.conn.as_mut().expect("刚放进连接");
                conn.await_response(id, REQUEST_TIMEOUT).await?;
                "已恢复上次的会话"
            };
            self.row.needs_reload = false;
            self.persist();
            let block = self.new_block("s");
            self.event(EventKind::System, block, BlockOp::Set, Some(text.to_string()), None, None, None);
        } else {
            let id = self.next_req_id();
            let params = json!({"cwd": cwd, "mcpServers": self.mcp_servers()});
            let conn = self.conn.as_mut().expect("刚放进连接");
            conn.request(id, "session/new", params).await?;
            let result = conn.await_response(id, REQUEST_TIMEOUT).await?;
            let session = result
                .get("sessionId")
                .and_then(Value::as_str)
                .ok_or_else(|| anyhow!("agent 没有返回 sessionId"))?
                .to_string();
            self.row.session_id = Some(session);
            self.persist();
        }
        Ok(())
    }

    /// 等 `session/load` 的响应，期间把 agent 重放的历史（`session/update`）转成块事件（§7.8）。
    ///
    /// 历史可能很长，不用 `REQUEST_TIMEOUT`：只要 agent 还在吐通知就接着等，两次之间超过
    /// [`REPLAY_IDLE`] 才算卡住。
    async fn await_replay(&mut self, id: u64) -> Result<()> {
        self.replaying = true;
        let result = loop {
            let conn = self.conn.as_mut().ok_or_else(|| anyhow!("agent 进程未启动"))?;
            let msg = match tokio::time::timeout(REPLAY_IDLE, conn.next_message()).await {
                Ok(Some(msg)) => msg,
                Ok(None) => break Err(anyhow!("agent 进程已退出")),
                Err(_) => break Err(anyhow!("等待 agent 重放会话超时（{} 秒没有输出）", REPLAY_IDLE.as_secs())),
            };
            if msg.is_response() {
                if msg.numeric_id() == Some(id) {
                    break match msg.error {
                        Some(err) => Err(anyhow!("agent 返回错误：{err}")),
                        None => Ok(()),
                    };
                }
                continue;
            }
            if msg.method.as_deref() == Some("session/update") {
                self.on_update(msg.params);
            } else if let Some(req_id) = msg.id {
                // 重放期间不该有权限请求 / 提问，一律回不支持，别让 agent 卡住
                let conn = self.conn.as_mut().expect("上面刚用过连接");
                conn.respond_error(&req_id, -32601, "nion-daemon 不提供该能力").await?;
            }
        };
        self.replaying = false;
        // 历史最后一块收口：之后手机发的第一句另开新块
        self.close_text_block();
        result
    }

    /// `session/new` / `session/load` 的 `mcpServers`：挂上本机桥，agent 由此拿到 `nion_*` 工具（§8.4）。
    fn mcp_servers(&self) -> Value {
        let Some(bridge) = self.ctx.mcp() else { return json!([]) };
        // 拿不到自己的可执行文件路径（例如二进制被删）时不挂 MCP，agent 照常可用。
        let Ok(exe) = std::env::current_exe() else { return json!([]) };
        json!([{
            "name": "nion",
            "command": exe.to_string_lossy(),
            "args": ["mcp"],
            "env": [
                {"name": "NION_MCP_URL", "value": bridge.url},
                {"name": "NION_MCP_TOKEN", "value": bridge.token},
                {"name": "NION_MCP_WORKER", "value": self.row.id},
                // depth=2 的 Worker 拿不到 nion_ask：mcp 子进程据此过滤 tools/list（§8.4）
                {"name": "NION_MCP_DEPTH", "value": self.row.depth.to_string()},
            ],
        }])
    }

    /// `worker.decide`：把选项回给 agent。
    async fn on_decide(&mut self, request_id: &str, option_id: &str) {
        let Some(perm) = self.perm.take() else {
            // 请求已失效（手机重试 / 迟到）：让手机撤掉那张卡片。
            self.emit_resolved(request_id, None);
            return;
        };
        if perm.request_id != request_id {
            self.perm = Some(perm);
            self.emit_resolved(request_id, None);
            return;
        }
        if let Some(conn) = self.conn.as_mut() {
            let _ = conn
                .respond_result(
                    &perm.jsonrpc_id,
                    json!({"outcome": {"outcome": "selected", "optionId": option_id}}),
                )
                .await;
        }
        self.emit_resolved(&perm.request_id, Some(option_id.to_string()));
        if self.state == WorkerState::Waiting {
            let next = if self.running { WorkerState::Running } else { WorkerState::Idle };
            self.emit_state(next, None, None);
        }
    }

    /// `worker.answer`：把手机的回答填回 elicitation 的 content 回 accept；`answers=None` 回 decline。
    async fn on_answer(&mut self, request_id: &str, answers: Option<Vec<AskAnswer>>) {
        let Some(ask) = self.ask.take() else {
            // 请求已失效（手机重试 / 迟到 / 已取消）：让手机收起这张提问卡。
            self.emit_ask_resolved(request_id);
            return;
        };
        if ask.request_id != request_id {
            self.ask = Some(ask);
            self.emit_ask_resolved(request_id);
            return;
        }
        let response = match answers {
            Some(answers) => json!({"action": "accept", "content": crate::ask::content(&ask.schema, &answers)}),
            None => json!({"action": "decline"}),
        };
        if let Some(conn) = self.conn.as_mut() {
            let _ = conn.respond_result(&ask.jsonrpc_id, response).await;
        }
        self.emit_ask_resolved(&ask.request_id);
        if self.state == WorkerState::Waiting {
            let next = if self.running { WorkerState::Running } else { WorkerState::Idle };
            self.emit_state(next, None, None);
        }
    }

    /// `worker.cancel`：撤掉待决的权限请求与提问，并给 agent 发 `session/cancel`。
    async fn on_cancel(&mut self) {
        if let Some(perm) = self.perm.take() {
            if let Some(conn) = self.conn.as_mut() {
                let _ = conn
                    .respond_result(&perm.jsonrpc_id, json!({"outcome": {"outcome": "cancelled"}}))
                    .await;
            }
            self.emit_resolved(&perm.request_id, None);
        }
        self.cancel_ask().await;
        if self.running {
            if let (Some(conn), Some(session)) = (self.conn.as_mut(), self.row.session_id.clone()) {
                let _ = conn.notify("session/cancel", json!({"sessionId": session})).await;
            }
        }
        if self.state == WorkerState::Waiting {
            let next = if self.running { WorkerState::Running } else { WorkerState::Idle };
            self.emit_state(next, None, None);
        }
    }

    /// `worker.archive`：撤权限、清队列、杀进程树、状态变 archived 并写归档时间（§7.10）。
    async fn on_archive(&mut self) {
        // 正在跑的一轮先请 agent 取消（尽力而为），再关进程树。
        if self.running {
            if let (Some(conn), Some(session)) = (self.conn.as_mut(), self.row.session_id.clone()) {
                let _ = conn.notify("session/cancel", json!({"sessionId": session})).await;
            }
        }
        self.running = false;
        if let Some(perm) = self.perm.take() {
            if let Some(conn) = self.conn.as_mut() {
                let _ = conn
                    .respond_result(&perm.jsonrpc_id, json!({"outcome": {"outcome": "cancelled"}}))
                    .await;
            }
            self.emit_resolved(&perm.request_id, None);
        }
        self.cancel_ask().await;
        self.flush_buf();
        self.row.queue.clear();
        self.close_conn();
        self.row.archived_at = Some(now_ms());
        self.emit_state(WorkerState::Archived, None, None);
        // 被归档的这一轮没有完整输出，结果里的 text 留空。
        self.turn_ask = None;
        self.ctx.fail_asks(&self.row.id, WorkerState::Archived);
    }

    /// 处理 agent 发来的一条消息（请求 / 通知 / 响应）。
    async fn on_message(&mut self, msg: Incoming) {
        if let Some(method) = msg.method.clone() {
            if method == "session/update" {
                self.on_update(msg.params);
            } else if method == "session/request_permission" {
                self.on_permission(msg.id, msg.params).await;
            } else if method == "elicitation/create" {
                self.on_elicitation(msg.id, msg.params).await;
            } else if let Some(id) = msg.id {
                // fs/*、terminal/* 等一律不支持（clientCapabilities 是空的）。
                if let Some(conn) = self.conn.as_mut() {
                    let _ = conn.respond_error(&id, -32601, "nion-daemon 不提供该能力").await;
                }
            }
            return;
        }

        let Some(id) = msg.numeric_id() else { return };
        let Some(kind) = self.inflight.remove(&id) else { return };
        match kind {
            Inflight::Prompt => {
                if let Some(error) = msg.error {
                    let text = error.to_string();
                    self.system_event(format!("agent 报错：{text}"));
                    self.on_turn_end(Some(json!({"stopReason": "error"}))).await;
                } else {
                    self.on_turn_end(msg.result).await;
                }
            }
        }
    }

    /// 一轮结束：冲刷碎片、写 `turn_end`、状态变 idle（带 summary），如果有排队就接着跑。
    async fn on_turn_end(&mut self, result: Option<Value>) {
        self.flush_buf();
        let reason = result
            .as_ref()
            .and_then(|r| r.get("stopReason"))
            .and_then(Value::as_str)
            .unwrap_or("end_turn")
            .to_string();
        self.running = false;
        let block = self.new_block("e");
        self.event(EventKind::TurnEnd, block, BlockOp::Set, Some(reason), None, None, None);
        let summary = self.summary();
        self.emit_state(WorkerState::Idle, None, summary);
        // 这一轮是 `agent.ask` 要的：把输出回给它（超过上限保留结尾）。
        let text = tail_bytes(&self.last_agent);
        if let Some(req) = self.turn_ask.take() {
            self.ctx.report_ask(&self.row.id, &req, WorkerState::Idle, text);
            // 一次性子 Worker（keep=false）：结果交回后自动归档，只它和它的子孙，不动父（§7.10）。
            if !self.row.keep {
                // 子孙在 Hub 的运行时表里，得让 Hub 去关；自己走归档。
                if let Some(hub) = self.hub.clone() {
                    hub.archive_descendants(&self.row.id);
                }
                self.on_archive().await;
                self.done = true;
                return;
            }
        }
        if let Some((next, images, ask_req)) = self.take_queued() {
            if let Err(e) = self.begin_turn(next, images, ask_req).await {
                self.fail(format!("{e:#}"));
            }
        }
    }

    /// ACP 的 `session/update` 通知 → 对应的块事件。
    fn on_update(&mut self, params: Option<Value>) {
        let Some(params) = params else { return };
        let Some(update) = params.get("update") else { return };
        let kind = update.get("sessionUpdate").and_then(Value::as_str).unwrap_or("");
        // ACP 可选的 messageId：同一个 id 的碎片属于同一条消息，id 变了就是新消息
        let message_id = update.get("messageId").and_then(Value::as_str).map(str::to_string);
        match kind {
            "agent_message_chunk" => {
                if let Some(text) = content_text(update.get("content")) {
                    self.push_chunk(EventKind::Agent, message_id, text);
                }
            }
            "agent_thought_chunk" => {
                if let Some(text) = content_text(update.get("content")) {
                    self.push_chunk(EventKind::Thought, message_id, text);
                }
            }
            "tool_call" | "tool_call_update" => self.on_tool(update),
            "plan" => self.on_plan(update),
            // 用户的话只在重放历史时要（正常一轮里 user 块由 daemon 自己记，agent 回显的会重复）
            "user_message_chunk" if self.replaying => {
                if let Some(text) = content_text(update.get("content")) {
                    self.push_chunk(EventKind::User, message_id, text);
                }
            }
            // user_message_chunk / available_commands_update 等：手机端已有或不需要。
            _ => {}
        }
    }

    /// 工具调用块：用 `toolCallId` 作为块 id，整块替换。
    fn on_tool(&mut self, update: &Value) {
        self.close_text_block();
        let call_id = update.get("toolCallId").and_then(Value::as_str).unwrap_or("unknown");
        let title = match update.get("title").and_then(Value::as_str) {
            Some(t) => {
                self.tool_titles.insert(call_id.to_string(), t.to_string());
                Some(t.to_string())
            }
            None => self
                .tool_titles
                .get(call_id)
                .cloned()
                .or_else(|| update.get("kind").and_then(Value::as_str).map(str::to_string)),
        };
        let status = update
            .get("status")
            .and_then(Value::as_str)
            .unwrap_or("pending")
            .to_string();
        self.event(
            EventKind::Tool,
            format!("t_{call_id}"),
            BlockOp::Set,
            None,
            title,
            Some(status),
            None,
        );
    }

    /// 计划块：整块替换。
    fn on_plan(&mut self, update: &Value) {
        self.close_text_block();
        let entries = update
            .get("entries")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(|e| {
                        Some(PlanEntry {
                            content: e.get("content")?.as_str()?.to_string(),
                            status: e
                                .get("status")
                                .and_then(Value::as_str)
                                .unwrap_or("pending")
                                .to_string(),
                        })
                    })
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default();
        self.event(
            EventKind::Plan,
            "plan".to_string(),
            BlockOp::Set,
            None,
            None,
            None,
            Some(entries),
        );
    }

    /// agent 请求权限 → `worker.permission`，等手机拍板。
    async fn on_permission(&mut self, id: Option<Value>, params: Option<Value>) {
        let Some(id) = id else { return };
        let params = params.unwrap_or(Value::Null);
        let tool = params.get("toolCall").cloned().unwrap_or(Value::Null);
        let title = tool
            .get("title")
            .and_then(Value::as_str)
            .or_else(|| tool.get("kind").and_then(Value::as_str))
            .map(str::to_string)
            .unwrap_or_else(|| "需要你的许可".to_string());
        let detail = tool.get("kind").and_then(Value::as_str).map(|k| format!("工具类型：{k}"));
        let options: Vec<PermissionOption> = params
            .get("options")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(|o| {
                        Some(PermissionOption {
                            option_id: o.get("optionId")?.as_str()?.to_string(),
                            name: o.get("name").and_then(Value::as_str).unwrap_or("").to_string(),
                            kind: o.get("kind").and_then(Value::as_str).unwrap_or("").to_string(),
                        })
                    })
                    .collect()
            })
            .unwrap_or_default();

        self.flush_buf();
        let request_id = match &id {
            Value::String(s) => s.clone(),
            other => other.to_string(),
        };
        self.perm = Some(PendingPerm { jsonrpc_id: id, request_id: request_id.clone() });
        self.ctx.emit(&Msg::WorkerPermission {
            worker: self.row.id.clone(),
            request_id,
            title,
            detail,
            options,
            at: now_ms(),
        });
        self.emit_state(WorkerState::Waiting, None, None);
    }

    /// agent 请求用户回答（`elicitation/create`）→ `worker.ask`，等手机作答。
    ///
    /// 只处理 `mode:"form"`：schema 归一成题目列表，答案再按同一份 schema 填回 content。
    async fn on_elicitation(&mut self, id: Option<Value>, params: Option<Value>) {
        let Some(id) = id else { return };
        let params = params.unwrap_or(Value::Null);
        let message = params.get("message").and_then(Value::as_str).unwrap_or("agent 需要你确认一下");
        let schema = params.get("requestedSchema").cloned().unwrap_or(Value::Null);
        let questions: Vec<AskQuestion> = crate::ask::questions(&schema, message);
        if questions.is_empty() {
            // agent 发了没有可问字段的 schema（例如只有 mode:"url"）：回 decline，别让这一轮卡住。
            if let Some(conn) = self.conn.as_mut() {
                let _ = conn.respond_result(&id, json!({"action": "decline"})).await;
            }
            return;
        }

        self.flush_buf();
        let request_id = match &id {
            Value::String(s) => format!("ask_{s}"),
            other => format!("ask_{other}"),
        };
        self.ask = Some(PendingAsk { jsonrpc_id: id, request_id: request_id.clone(), schema });
        self.ctx.emit(&Msg::WorkerAsk {
            worker: self.row.id.clone(),
            request_id,
            questions,
            at: now_ms(),
        });
        self.emit_state(WorkerState::Waiting, None, None);
    }

    /// 撤掉待决的提问：回 `{"action":"cancel"}` 并让手机收起卡片。
    async fn cancel_ask(&mut self) {
        let Some(ask) = self.ask.take() else { return };
        if let Some(conn) = self.conn.as_mut() {
            let _ = conn.respond_result(&ask.jsonrpc_id, json!({"action": "cancel"})).await;
        }
        self.emit_ask_resolved(&ask.request_id);
    }

    /// 追加一条流式碎片（同一块攒起来，到点或到 4 KB 才发）。
    fn push_chunk(&mut self, kind: EventKind, message_id: Option<String>, text: String) {
        if text.is_empty() {
            return;
        }
        let block = self.block_for(kind, message_id);
        if kind == EventKind::Agent {
            self.last_agent.push_str(&text);
        }
        let same = matches!(&self.buf, Some(b) if b.kind == kind && b.block == block);
        if same {
            if let Some(buf) = self.buf.as_mut() {
                buf.text.push_str(&text);
            }
        } else {
            self.flush_buf();
            self.buf = Some(Buf { kind, block, text, started: Instant::now() });
        }
        if self.buf.as_ref().map(|b| b.text.len() >= FLUSH_BYTES).unwrap_or(false) {
            self.flush_buf();
        }
    }

    /// 这片文字该进哪个块：和开着的块同类且 messageId 相同（都没带也算相同）就接着写，
    /// 否则按 ACP 规则视为新消息、开新块。新开回复块时 summary 重新计起，只留最后一条回复。
    fn block_for(&mut self, kind: EventKind, message_id: Option<String>) -> String {
        if let Some((open_kind, open_id, block)) = &self.open_block {
            if *open_kind == kind && *open_id == message_id {
                return block.clone();
            }
        }
        let block = self.new_block(match kind {
            EventKind::Thought => "r",
            EventKind::User => "u",
            _ => "a",
        });
        if kind == EventKind::Agent {
            self.last_agent.clear();
        }
        self.open_block = Some((kind, message_id, block.clone()));
        block
    }

    /// 收口当前文字块（中间插进工具 / 计划）：攒着的碎片先发出去，之后的文字另开新块。
    fn close_text_block(&mut self) {
        self.flush_buf();
        self.open_block = None;
    }

    /// 冲刷合并缓冲，发一个 append 事件。
    fn flush_buf(&mut self) {
        let Some(buf) = self.buf.take() else { return };
        self.event(buf.kind, buf.block, BlockOp::Append, Some(buf.text), None, None, None);
    }

    /// 进程退出 / stdout 关闭 → failed，detail 带上退出码和 stderr 末尾。
    async fn on_process_exit(&mut self) {
        let Some(mut conn) = self.conn.take() else { return };
        let status = conn.exit_status().await;
        let tail = conn.stderr_tail(6);
        conn.kill();
        drop(conn);
        let status_text = match status {
            Some(s) => match s.code() {
                Some(code) => format!("退出码 {code}"),
                None => "被信号结束".to_string(),
            },
            None => "退出状态未知".to_string(),
        };
        let detail = if tail.is_empty() {
            format!("agent 进程已退出（{status_text}）")
        } else {
            format!("agent 进程已退出（{status_text}）：{tail}")
        };
        self.fail(detail);
    }

    /// Worker 进入 failed：杀掉进程、清队列、状态落盘。
    fn fail(&mut self, detail: String) {
        if self.fail_detail.is_some() {
            return;
        }
        // 这一轮跑到一半才失败：已经产出的文本仍然要交给 `agent.ask` 的发起方。
        let turn_text = if self.running { tail_bytes(&self.last_agent) } else { String::new() };
        let turn_ask = self.turn_ask.take();
        self.flush_buf();
        self.running = false;
        self.fail_detail = Some(detail.clone());
        if let Some(perm) = self.perm.take() {
            self.emit_resolved(&perm.request_id, None);
        }
        if let Some(ask) = self.ask.take() {
            self.emit_ask_resolved(&ask.request_id);
        }
        self.close_conn();
        self.row.queue.clear();
        self.emit_state(WorkerState::Failed, Some(detail), None);
        if let Some(req) = turn_ask {
            self.ctx.report_ask(&self.row.id, &req, WorkerState::Failed, turn_text);
        }
        self.ctx.fail_asks(&self.row.id, WorkerState::Failed);
    }

    /// 主循环退出时收尾：杀进程。
    fn shutdown(&mut self) {
        self.flush_buf();
        self.close_conn();
    }

    /// 关掉 agent 进程（杀整棵进程树）。
    fn close_conn(&mut self) {
        if let Some(mut conn) = self.conn.take() {
            conn.kill();
        }
        // 进程没了，下一次 initialize 要重新问图片能力
        self.image_capable = None;
    }

    /// 从队列取下一条待发消息，连同它的图片与 `agent.ask` 标记。
    fn take_queued(&mut self) -> Option<(String, Vec<ImageData>, Option<String>)> {
        if self.row.queue.is_empty() {
            return None;
        }
        let next = self.row.queue.remove(0);
        let images = self.queued_images.pop_front().unwrap_or_default();
        let ask_req = self.queued_asks.pop_front().flatten();
        self.persist();
        Some((next, images, ask_req))
    }

    /// 最后一条 agent 消息的末尾（≤600 字）。
    fn summary(&self) -> Option<String> {
        if self.last_agent.trim().is_empty() {
            return None;
        }
        let chars: Vec<char> = self.last_agent.chars().collect();
        let start = chars.len().saturating_sub(SUMMARY_CHARS);
        let tail: String = chars[start..].iter().collect();
        Some(tail.trim().to_string())
    }

    /// 请求 id 自增（只在本次连接内有效）。
    fn next_req_id(&mut self) -> u64 {
        let id = self.next_req;
        self.next_req += 1;
        id
    }

    /// 分配一个新的块 id（持久化自增）。
    fn new_block(&mut self, prefix: &str) -> String {
        let k = self.ctx.store.next_block_k(&self.row.id).expect("块序号必须可持久化");
        format!("{prefix}{k}")
    }

    /// 发一个 `worker.event`（序号持久化，手机按 (worker, n) 去重）。
    // 参数就是 `worker.event` 的字段，拆成结构体只会让调用处更啰嗦。
    #[allow(clippy::too_many_arguments)]
    fn event(
        &mut self,
        kind: EventKind,
        block: String,
        op: BlockOp,
        text: Option<String>,
        title: Option<String>,
        status: Option<String>,
        entries: Option<Vec<PlanEntry>>,
    ) {
        let n = self.ctx.store.next_event_n(&self.row.id).expect("事件序号必须可持久化");
        self.ctx.emit(&Msg::WorkerEvent {
            worker: self.row.id.clone(),
            n,
            block,
            kind,
            op,
            text,
            title,
            status,
            entries,
            images: Vec::new(),
            at: now_ms(),
        });
    }

    /// 发一个 daemon 自己的提示块。
    fn system_event(&mut self, text: String) {
        let block = self.new_block("s");
        self.event(EventKind::System, block, BlockOp::Set, Some(text), None, None, None);
    }

    /// 发 `worker.state` 并落盘。
    fn emit_state(&mut self, state: WorkerState, detail: Option<String>, summary: Option<String>) {
        self.state = state;
        self.row.state = state;
        self.row.detail = detail.clone();
        self.persist();
        self.ctx.emit(&Msg::WorkerStateMsg {
            worker: self.row.id.clone(),
            state,
            agent: self.row.agent.clone(),
            cwd: self.row.cwd.clone(),
            title: self.row.title.clone(),
            session_id: self.row.session_id.clone(),
            detail,
            summary,
            origin: self.row.origin.clone(),
            schedule: self.row.schedule.clone(),
            parent: self.row.parent.clone(),
            parent_device: self.row.parent_device.clone(),
            depth: self.row.depth,
            keep: self.row.keep,
            sort: self.row.sort,
            archived_at: self.row.archived_at,
            at: now_ms(),
        });
    }

    /// 通知手机收起这张提问卡。
    fn emit_ask_resolved(&self, request_id: &str) {
        self.ctx.emit(&Msg::WorkerAskResolved {
            worker: self.row.id.clone(),
            request_id: request_id.to_string(),
        });
    }

    /// 通知手机撤掉权限卡片。
    fn emit_resolved(&self, request_id: &str, option_id: Option<String>) {
        self.ctx.emit(&Msg::WorkerPermissionResolved {
            worker: self.row.id.clone(),
            request_id: request_id.to_string(),
            option_id,
        });
    }

    /// 把 Worker 行写回 SQLite。
    fn persist(&self) {
        if let Err(e) = self.ctx.store.save_worker(&self.row) {
            eprintln!("[daemon] 保存 Worker 状态失败：{e:#}");
        }
    }
}

/// `agent.ask_result.text` 的上限处理：超过 `ASK_TEXT_MAX` 字节时保留结尾，且不切断 UTF-8 字符。
fn tail_bytes(text: &str) -> String {
    if text.len() <= ASK_TEXT_MAX {
        return text.to_string();
    }
    let mut start = text.len() - ASK_TEXT_MAX;
    while !text.is_char_boundary(start) {
        start += 1;
    }
    text[start..].to_string()
}

/// 取 ACP content 里的文本（只处理 `type: text`）。
fn content_text(content: Option<&Value>) -> Option<String> {
    let content = content?;
    if content.get("type").and_then(Value::as_str) != Some("text") {
        return None;
    }
    content.get("text").and_then(Value::as_str).map(str::to_string)
}

/// 等到指定时刻；没有缓冲时永远挂起（select 分支不触发）。
async fn sleep_until_at(at: Option<Instant>) {
    match at {
        Some(at) => tokio::time::sleep_until(at).await,
        None => std::future::pending::<()>().await,
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use serde_json::Value;

    use crate::agents::AgentSpec;
    use crate::config::Config;
    use crate::store::{Store, Trust};

    /// 假 agent 脚本的绝对路径。
    fn fake_script() -> String {
        format!("{}/tests/fake_agent.py", env!("CARGO_MANIFEST_DIR"))
    }

    /// Worker 测试用的设备身份（Worker 自己不碰网络，只需要一个 `Ctx`）。
    fn test_identity() -> Arc<nion_agent_protocol::crypto::Identity> {
        Arc::new(nion_agent_protocol::crypto::Identity::generate(
            nion_agent_protocol::crypto::Role::Device,
        ))
    }

    /// 一个跑起来的假 Worker（连同它的临时目录与数据库）。
    struct Fixture {
        /// 持有临时目录，drop 时清理。
        _dir: tempfile::TempDir,
        store: Arc<Store>,
        ctx: Arc<Ctx>,
        tx: mpsc::UnboundedSender<WorkerCmd>,
    }

    impl Fixture {
        /// 发一条指令。
        fn send(&self, cmd: WorkerCmd) {
            self.tx.send(cmd).unwrap();
        }

        /// 发一句纯文字（大多数测试只需要这个）。
        fn say(&self, text: &str) {
            self.send(WorkerCmd::Send { text: text.to_string(), images: Vec::new() });
        }

        /// 登记一次 `agent.ask`：结果会回到发件箱里的 `u_test`。
        fn expect_ask(&self, req: &str) {
            self.ctx.add_ask("w_test", req.to_string(), "u_test".to_string());
        }
    }

    /// 起一个假 agent 的 Worker，cwd 就是临时目录。
    async fn start(mode: &str) -> Fixture {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let cfg = Config {
            relay: "http://127.0.0.1:9".into(),
            name: "测试".into(),
            roots: vec![root.to_string_lossy().into_owned()],
            tags: Vec::new(),
            agents: Vec::new(),
            auto_update: false,
        };
        let store = Arc::new(Store::open(&dir.path().join("daemon.db")).unwrap());
        // 已配对：Worker 发的事件才会进发件箱。
        store
            .set_trust(&Trust { user_id: "u_test".into(), user_box_pub: "BOX".into() })
            .unwrap();
        let (wake, _wake_rx) = mpsc::unbounded_channel();
        let ctx = Arc::new(Ctx::new(cfg, store.clone(), test_identity(), wake));
        let spec = AgentSpec {
            id: "fake".into(),
            name: "fake".into(),
            command: vec!["python3".into(), fake_script(), mode.into()],
            env: Default::default(),
            version: None,
            icon: None,
            requires: None,
        };
        let row = WorkerRow {
            id: "w_test".into(),
            agent: "fake".into(),
            cwd: root.to_string_lossy().into_owned(),
            title: "测试".into(),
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
        };
        let (tx, rx) = mpsc::unbounded_channel();
        tokio::spawn(Worker::new(ctx.clone(), None, row, spec, false).run(rx));
        Fixture { _dir: dir, store, ctx, tx }
    }

    /// 发件箱里的全部业务消息（测试里没有 relay，所以不会有人删）。
    fn messages(store: &Store) -> Vec<Value> {
        store
            .pending_out(0, 10_000)
            .unwrap()
            .into_iter()
            .map(|(_, _, payload)| serde_json::from_str(&payload).unwrap())
            .collect()
    }

    /// 轮询到条件成立（最多 10 秒），超时把已有消息打出来。
    async fn wait_until(store: &Store, what: &str, pred: impl Fn(&[Value]) -> bool) -> Vec<Value> {
        for _ in 0..500 {
            let msgs = messages(store);
            if pred(&msgs) {
                return msgs;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        panic!("等待「{what}」超时，已收到：{:#?}", messages(store));
    }

    /// 按 kind 过滤 `worker.event`。
    fn events<'a>(msgs: &'a [Value], kind: &str) -> Vec<&'a Value> {
        msgs.iter()
            .filter(|m| m["type"] == "worker.event" && m["kind"] == kind)
            .collect()
    }

    /// 是否出现了某个 Worker 状态。
    fn has_state(msgs: &[Value], state: &str) -> bool {
        msgs.iter().any(|m| m["type"] == "worker.state" && m["state"] == state)
    }

    /// 一轮对话：user 块、合并后的 agent 块、turn_end、idle+summary，事件序号递增。
    #[tokio::test]
    async fn turn_maps_events_and_merges_chunks() {
        let f = start("ok").await;
        f.say("你好");
        let msgs = wait_until(&f.store, "idle", |m| has_state(m, "idle")).await;

        let user = events(&msgs, "user");
        assert_eq!(user.len(), 1);
        assert_eq!(user[0]["text"], "你好");
        assert_eq!(user[0]["op"], "set");

        let agent = events(&msgs, "agent");
        assert_eq!(agent.len(), 1, "碎片应合并成一个 append：{msgs:#?}");
        assert_eq!(agent[0]["op"], "append");
        assert_eq!(agent[0]["text"], "你好，我是假 agent");

        let end = events(&msgs, "turn_end");
        assert_eq!(end.len(), 1);
        assert_eq!(end[0]["text"], "end_turn");

        let idle = msgs
            .iter()
            .find(|m| m["type"] == "worker.state" && m["state"] == "idle")
            .unwrap();
        assert!(idle["summary"].as_str().unwrap().contains("假 agent"));

        let ns: Vec<u64> = msgs
            .iter()
            .filter(|m| m["type"] == "worker.event")
            .map(|m| m["n"].as_u64().unwrap())
            .collect();
        assert!(ns.windows(2).all(|w| w[0] < w[1]), "事件序号必须递增：{ns:?}");
    }

    /// thought / tool_call / tool_call_update / plan 都要映射成对应的块。
    #[tokio::test]
    async fn tool_and_plan_updates_map_to_blocks() {
        let f = start("tools").await;
        f.say("看看");
        let msgs = wait_until(&f.store, "idle", |m| has_state(m, "idle")).await;

        let thought = events(&msgs, "thought");
        assert_eq!(thought[0]["text"], "先想想");
        assert!(
            thought[0]["block"].as_str().unwrap().starts_with('r'),
            "thought 用 r<k> 块：{}",
            thought[0]["block"]
        );

        let tool = events(&msgs, "tool");
        assert_eq!(tool.len(), 2, "tool_call 与 tool_call_update 各一块：{msgs:#?}");
        assert_eq!(tool[0]["block"], "t_c1");
        assert_eq!(tool[0]["title"], "读文件");
        assert_eq!(tool[0]["status"], "in_progress");
        assert_eq!(tool[1]["status"], "completed");
        assert_eq!(tool[1]["title"], "读文件", "只带 status 的 update 不能把标题冲掉");

        let plan = events(&msgs, "plan");
        assert_eq!(plan[0]["block"], "plan");
        assert_eq!(plan[0]["entries"].as_array().unwrap().len(), 2);
        assert_eq!(plan[0]["entries"][1]["content"], "改代码");
    }

    /// 轨迹按 ACP 分段：工具之后的文字、换了 messageId 的文字都要另起一块，
    /// 块按出现先后排成「文字 → 工具 → 文字 → 甲 → 乙」；summary 只取最后一条回复。
    #[tokio::test]
    async fn text_after_tool_or_new_message_id_opens_new_block() {
        let f = start("segments").await;
        f.say("看看");
        let msgs = wait_until(&f.store, "idle", |m| has_state(m, "idle")).await;

        // 同一块可能分几次 append：按块首次出现的顺序把文字拼回去
        let mut order: Vec<(String, String)> = Vec::new();
        for m in msgs.iter().filter(|m| m["type"] == "worker.event" && m["kind"] != "user" && m["kind"] != "turn_end") {
            let block = m["block"].as_str().unwrap().to_string();
            let text = m["text"].as_str().or(m["title"].as_str()).unwrap_or("").to_string();
            match order.iter_mut().find(|(b, _)| *b == block) {
                Some((_, t)) => t.push_str(&text),
                None => order.push((block, text)),
            }
        }
        let texts: Vec<&str> = order.iter().map(|(_, t)| t.as_str()).collect();
        assert_eq!(texts, vec!["我先看看", "读文件", "看完了", "甲甲续", "乙"], "{msgs:#?}");

        let idle = msgs
            .iter()
            .find(|m| m["type"] == "worker.state" && m["state"] == "idle")
            .unwrap();
        assert_eq!(idle["summary"], "乙");
    }

    /// agent 声明 `promptCapabilities.image`：图片作为 image 块进 prompt，user 块只回显引用。
    #[tokio::test]
    async fn image_capable_agent_gets_image_block() {
        let f = start("images").await;
        let data = vec![0xFF, 0xD8, 0xFF, 0x01, 0x02];
        f.send(WorkerCmd::Send {
            text: "看图".into(),
            images: vec![ImageData { blob: "b_1".into(), mime: "image/jpeg".into(), data: data.clone() }],
        });
        let msgs = wait_until(&f.store, "idle", |m| has_state(m, "idle")).await;

        // user 块回显 blob 引用，不回传字节
        let user = events(&msgs, "user");
        assert_eq!(user.len(), 1);
        assert_eq!(user[0]["text"], "看图");
        assert_eq!(user[0]["images"][0]["blob"], "b_1");
        assert_eq!(user[0]["images"][0]["mime"], "image/jpeg");

        // prompt 里是 {type:image} 块（假 agent 回显 mime 与 base64 长度），不走临时文件
        let agent = events(&msgs, "agent");
        let text = agent[0]["text"].as_str().unwrap();
        assert!(text.ends_with("看图 | image:image/jpeg:8"), "{text}");
        assert!(!text.contains("用户发了图片"), "支持图片的 agent 不该收到路径说明：{text}");
    }

    /// 不声明图片能力的 agent：图片落到本机临时目录，文字前面追加绝对路径说明。
    #[tokio::test]
    async fn agent_without_image_capability_gets_temp_file_path() {
        let f = start("plain").await;
        let data = b"jpeg-bytes".to_vec();
        f.send(WorkerCmd::Send {
            text: "看图".into(),
            images: vec![ImageData { blob: "b_2".into(), mime: "image/jpeg".into(), data: data.clone() }],
        });
        let msgs = wait_until(&f.store, "idle", |m| has_state(m, "idle")).await;

        let agent = events(&msgs, "agent");
        let text = agent[0]["text"].as_str().unwrap();
        assert!(text.contains("用户发了图片："), "{text}");
        assert!(text.contains("看图"), "{text}");
        assert!(!text.contains("image:"), "不支持图片的 agent 不该收到 image 块：{text}");

        // 说明里的路径是绝对路径，文件内容就是原图字节
        let path = text
            .split("用户发了图片：")
            .nth(1)
            .and_then(|rest| rest.lines().next())
            .expect("说明里应有路径")
            .trim()
            .to_string();
        let path = std::path::PathBuf::from(path);
        assert!(path.is_absolute(), "{path:?}");
        assert_eq!(std::fs::read(&path).unwrap(), data);
        assert_eq!(path.extension().and_then(|e| e.to_str()), Some("jpg"));
        std::fs::remove_file(&path).ok();
    }

    /// 正在跑一轮时收到的话要排队，本轮结束后立刻发出去。
    #[tokio::test]
    async fn queued_message_starts_next_turn() {
        let f = start("slow").await;
        f.say("第一句");
        wait_until(&f.store, "running", |m| has_state(m, "running")).await;
        // 这一轮还在跑（假 agent 会睡 0.4 秒），第二句进队列。
        f.say("第二句");

        let msgs = wait_until(&f.store, "两轮都结束", |m| {
            m.iter()
                .filter(|x| x["type"] == "worker.state" && x["state"] == "idle")
                .count()
                == 2
        })
        .await;
        let users: Vec<&str> = events(&msgs, "user")
            .iter()
            .map(|e| e["text"].as_str().unwrap())
            .collect();
        assert_eq!(users, vec!["第一句", "第二句"]);
        assert_eq!(events(&msgs, "turn_end").len(), 2);
    }

    /// 权限请求 → worker.decide → 这一轮继续跑完。
    #[tokio::test]
    async fn permission_waits_for_decide_then_resumes() {
        let f = start("permission").await;
        f.say("跑一下");

        let msgs = wait_until(&f.store, "权限请求", |m| {
            m.iter().any(|x| x["type"] == "worker.permission")
        })
        .await;
        let perm = msgs.iter().find(|m| m["type"] == "worker.permission").unwrap();
        assert_eq!(perm["options"].as_array().unwrap().len(), 2);
        assert_eq!(perm["title"], "执行 rm -rf");
        let request_id = perm["request_id"].as_str().unwrap().to_string();
        wait_until(&f.store, "waiting", |m| has_state(m, "waiting")).await;

        f.send(WorkerCmd::Decide { request_id: request_id.clone(), option_id: "allow_once".into() });
        let msgs = wait_until(&f.store, "idle", |m| has_state(m, "idle")).await;

        let resolved = msgs
            .iter()
            .find(|m| m["type"] == "worker.permission_resolved")
            .expect("应有 permission_resolved");
        assert_eq!(resolved["option_id"], "allow_once");
        assert_eq!(resolved["request_id"], request_id.as_str());
        let agent = events(&msgs, "agent");
        assert!(agent[0]["text"].as_str().unwrap().contains("option=allow_once"));
    }

    /// worker.cancel → session/cancel → 这一轮以 cancelled 结束，Worker 保留可用。
    #[tokio::test]
    async fn cancel_ends_the_turn() {
        let f = start("hang").await;
        f.say("长任务");
        wait_until(&f.store, "running", |m| has_state(m, "running")).await;

        f.send(WorkerCmd::Cancel);
        let msgs = wait_until(&f.store, "idle", |m| has_state(m, "idle")).await;
        assert_eq!(events(&msgs, "turn_end")[0]["text"], "cancelled");
        assert_eq!(events(&msgs, "agent")[0]["text"], "开始");
    }

    /// 子进程崩溃 → failed，detail 里带退出码和 stderr 末尾。
    #[tokio::test]
    async fn crashed_agent_marks_failed_with_stderr() {
        let f = start("crash").await;
        f.say("随便");
        let msgs = wait_until(&f.store, "failed", |m| has_state(m, "failed")).await;

        let failed = msgs
            .iter()
            .find(|m| m["type"] == "worker.state" && m["state"] == "failed")
            .unwrap();
        let detail = failed["detail"].as_str().unwrap();
        assert!(detail.contains("退出码 3"), "{detail}");
        assert!(detail.contains("boom"), "{detail}");

        // 失败之后再发一句话，仍然回 failed，不会重新拉起进程。
        f.say("还在吗");
        let msgs = wait_until(&f.store, "第二次 failed", |m| {
            m.iter().filter(|x| x["type"] == "worker.state" && x["state"] == "failed").count() == 2
        })
        .await;
        assert!(msgs.iter().filter(|m| m["type"] == "worker.state").count() >= 2);
    }

    /// 归档必须杀掉整棵进程树（agent 起的子进程也要死）。
    #[tokio::test]
    async fn stop_kills_whole_process_tree() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let pid_file = dir.path().join("grandchild.pid");
        let cfg = Config {
            relay: "http://127.0.0.1:9".into(),
            name: "测试".into(),
            roots: vec![root.to_string_lossy().into_owned()],
            tags: Vec::new(),
            agents: Vec::new(),
            auto_update: false,
        };
        let store = Arc::new(Store::open(&dir.path().join("daemon.db")).unwrap());
        // 已配对：Worker 发的事件才会进发件箱。
        store
            .set_trust(&Trust { user_id: "u_test".into(), user_box_pub: "BOX".into() })
            .unwrap();
        let (wake, _wake_rx) = mpsc::unbounded_channel();
        let ctx = Arc::new(Ctx::new(cfg, store.clone(), test_identity(), wake));
        let mut env = std::collections::BTreeMap::new();
        env.insert(
            "GRANDCHILD_PID_FILE".to_string(),
            pid_file.to_string_lossy().into_owned(),
        );
        let spec = AgentSpec {
            id: "fake".into(),
            name: "fake".into(),
            command: vec!["python3".into(), fake_script(), "child".into()],
            env,
            version: None,
            icon: None,
            requires: None,
        };
        let row = WorkerRow {
            id: "w_tree".into(),
            agent: "fake".into(),
            cwd: root.to_string_lossy().into_owned(),
            title: "进程树".into(),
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
        };
        let (tx, rx) = mpsc::unbounded_channel();
        tokio::spawn(Worker::new(ctx, None, row, spec, false).run(rx));
        tx.send(WorkerCmd::Send { text: "起个子进程".into(), images: Vec::new() }).unwrap();

        // 等假 agent 把孙进程 pid 写出来。
        let mut grandchild = String::new();
        for _ in 0..250 {
            if let Ok(text) = std::fs::read_to_string(&pid_file) {
                grandchild = text.trim().to_string();
                if !grandchild.is_empty() {
                    break;
                }
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        assert!(!grandchild.is_empty(), "假 agent 没有写出子进程 pid");
        assert!(pid_alive(&grandchild), "子进程本来应该活着");

        tx.send(WorkerCmd::Archive).unwrap();
        // 整组 SIGKILL 后，子进程被 launchd/init 回收需要一点时间。
        let mut dead = false;
        for _ in 0..100 {
            if !pid_alive(&grandchild) {
                dead = true;
                break;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        assert!(dead, "归档之后子进程 {} 还活着", grandchild);
    }

    /// pid 是否还活着（`kill -0` 成功即活着）。
    fn pid_alive(pid: &str) -> bool {
        std::process::Command::new("kill")
            .args(["-0", pid])
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status()
            .map(|status| status.success())
            .unwrap_or(false)
    }

    /// `elicitation/create` → `worker.ask`；`worker.answer` 反向填 content 后 agent 收到 accept。
    #[tokio::test]
    async fn elicitation_becomes_ask_and_answer_fills_content() {
        let f = start("ask").await;
        f.say("问一下");

        let msgs = wait_until(&f.store, "提问", |m| m.iter().any(|x| x["type"] == "worker.ask")).await;
        let ask = msgs.iter().find(|m| m["type"] == "worker.ask").unwrap();
        let questions = ask["questions"].as_array().unwrap();
        assert_eq!(questions.len(), 2, "伴生字段不能单独成题：{ask}");
        assert_eq!(questions[0]["id"], "q1");
        assert_eq!(questions[0]["question"], "用哪个方案");
        assert_eq!(questions[0]["options"].as_array().unwrap().len(), 2);
        assert_eq!(questions[0]["recommended"], 0, "default 是方案甲");
        assert_eq!(questions[1]["id"], "q2");
        let request_id = ask["request_id"].as_str().unwrap().to_string();
        // 提问期间 Worker 处于 waiting（手机据此把输入框挂成提问态）。
        wait_until(&f.store, "waiting", |m| has_state(m, "waiting")).await;

        f.send(WorkerCmd::Answer {
            request_id: request_id.clone(),
            answers: Some(vec![
                AskAnswer {
                    id: "q1".into(),
                    selected: vec!["方案乙".into()],
                    custom: None,
                },
                AskAnswer {
                    id: "q2".into(),
                    selected: Vec::new(),
                    custom: Some("越快越好".into()),
                },
            ]),
        });
        let msgs = wait_until(&f.store, "idle", |m| has_state(m, "idle")).await;

        let resolved = msgs
            .iter()
            .find(|m| m["type"] == "worker.ask_resolved")
            .expect("回答完要收起提问卡");
        assert_eq!(resolved["request_id"], request_id.as_str());
        let agent = events(&msgs, "agent");
        assert!(
            agent[0]["text"]
                .as_str()
                .unwrap()
                .contains("action=accept content={\"q1\": \"方案乙\", \"q2\": \"越快越好\"}"),
            "{:?}",
            agent[0]["text"]
        );
        assert_eq!(events(&msgs, "turn_end")[0]["text"], "end_turn");
    }

    /// `answers=null` → decline；`worker.cancel` → cancel（agent 那一轮以 cancelled 结束）。
    #[tokio::test]
    async fn declining_and_cancelling_asks_reach_the_agent() {
        let f = start("ask").await;
        f.say("问一下");
        let msgs = wait_until(&f.store, "提问", |m| m.iter().any(|x| x["type"] == "worker.ask")).await;
        let request_id = msgs
            .iter()
            .find(|m| m["type"] == "worker.ask")
            .unwrap()["request_id"]
            .as_str()
            .unwrap()
            .to_string();
        f.send(WorkerCmd::Answer { request_id, answers: None });
        let msgs = wait_until(&f.store, "decline", |m| {
            events(m, "agent").iter().any(|e| e["text"].as_str().unwrap_or("").contains("action=decline"))
        })
        .await;
        assert!(msgs.iter().any(|m| m["type"] == "worker.ask_resolved"));
        wait_until(&f.store, "idle", |m| has_state(m, "idle")).await;

        // 第二轮：提问期间直接 cancel，agent 应该收到 action=cancel。
        let f2 = start("ask").await;
        f2.say("再问一次");
        wait_until(&f2.store, "提问", |m| m.iter().any(|x| x["type"] == "worker.ask")).await;
        f2.send(WorkerCmd::Cancel);
        let msgs = wait_until(&f2.store, "cancel", |m| {
            events(m, "agent").iter().any(|e| e["text"].as_str().unwrap_or("").contains("action=cancel"))
        })
        .await;
        assert_eq!(events(&msgs, "turn_end")[0]["text"], "cancelled");
        assert!(msgs.iter().any(|m| m["type"] == "worker.ask_resolved"));
    }

    /// 真机冒烟（手动跑）：直接对 `omp acp` 说一句话，确认能拿到文本和 idle。
    #[tokio::test]
    #[ignore = "需要本机安装 omp，手动执行：cargo test -p nion-daemon smoke_real_omp -- --ignored --nocapture"]
    async fn smoke_real_omp() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let cfg = Config {
            relay: "http://127.0.0.1:9".into(),
            name: "冒烟".into(),
            roots: vec![root.to_string_lossy().into_owned()],
            tags: Vec::new(),
            agents: Vec::new(),
            auto_update: false,
        };
        let store = Arc::new(Store::open(&dir.path().join("daemon.db")).unwrap());
        // 已配对：Worker 发的事件才会进发件箱。
        store
            .set_trust(&Trust { user_id: "u_test".into(), user_box_pub: "BOX".into() })
            .unwrap();
        let (wake, _wake_rx) = mpsc::unbounded_channel();
        let ctx = Arc::new(Ctx::new(cfg, store.clone(), test_identity(), wake));
        // 冒烟只跑本机真的装了的 omp（内置补充表的启动方式就是 `omp acp`）。
        let spec = AgentSpec {
            id: "omp".into(),
            name: "omp".into(),
            command: vec!["omp".into(), "acp".into()],
            env: Default::default(),
            version: None,
            icon: None,
            requires: None,
        };
        let row = WorkerRow {
            id: "w_smoke".into(),
            agent: "omp".into(),
            cwd: root.to_string_lossy().into_owned(),
            title: "冒烟".into(),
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
        };
        let (tx, rx) = mpsc::unbounded_channel();
        tokio::spawn(Worker::new(ctx, None, row, spec, false).run(rx));
        tx.send(WorkerCmd::Send { text: "只回复 OK 两个字".into(), images: Vec::new() }).unwrap();

        let msgs = wait_until_long(&store, "idle", |m| has_state(m, "idle")).await;
        for e in events(&msgs, "agent") {
            println!("[smoke] agent 文本：{}", e["text"]);
        }
        for m in msgs.iter().filter(|m| m["type"] == "worker.state") {
            println!("[smoke] 状态：{} summary={:?}", m["state"], m["summary"]);
        }
        assert!(!events(&msgs, "agent").is_empty(), "没有拿到 agent 文本");
    }

    /// 冒烟用：等得更久（真 agent 起进程较慢）。
    async fn wait_until_long(store: &Store, what: &str, pred: impl Fn(&[Value]) -> bool) -> Vec<Value> {
        for _ in 0..3000 {
            let msgs = messages(store);
            if pred(&msgs) {
                return msgs;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        panic!("等待「{what}」超时，已收到：{:#?}", messages(store));
    }

    /// `agent.ask` 的 Worker：这一轮结束把输出回给发起方，`req` 原样带回。
    #[tokio::test]
    async fn ask_result_reports_turn_text() {
        let f = start("ok").await;
        f.expect_ask("r_ask");
        f.send(WorkerCmd::Ask { req: "r_ask".into(), text: "帮我看一下".into() });
        let msgs = wait_until(&f.store, "ask_result", |m| {
            m.iter().any(|x| x["type"] == "agent.ask_result" && x["req"] == "r_ask")
        })
        .await;
        let result = msgs.iter().find(|m| m["type"] == "agent.ask_result").unwrap();
        assert_eq!(result["worker"], "w_test");
        assert_eq!(result["state"], "idle");
        assert!(result["text"].as_str().unwrap().contains("假 agent"), "{result}");
    }

    /// `agent.ask_result.text` 超过上限时保留结尾，并且不能切断 UTF-8 字符。
    #[test]
    fn ask_text_keeps_a_valid_utf8_tail() {
        let long = "一".repeat(ASK_TEXT_MAX);
        let tail = tail_bytes(&long);
        assert!(tail.len() <= ASK_TEXT_MAX);
        assert!(tail.ends_with('一'), "必须保留结尾");
        assert_eq!(tail.len() % 3, 0, "不能切断 3 字节的中文");

        // 切点正好落在 3 字节字符中间：要往后让，不能切出半个字符。
        let text = format!("{}{}", "x".repeat(4), "二".repeat(ASK_TEXT_MAX / 3 + 2));
        let tail = tail_bytes(&text);
        assert!(tail.len() <= ASK_TEXT_MAX);
        assert_eq!(tail.len() % 3, 0, "不能切断 3 字节的中文");
        assert!(tail.ends_with('二'), "必须保留结尾");

        assert_eq!(tail_bytes("短文本"), "短文本");
    }

    /// 手机自己发的话不会消耗挂着的 `agent.ask`：结果只回给对应那一轮。
    #[tokio::test]
    async fn phone_turn_does_not_answer_pending_ask() {
        let f = start("ok").await;
        f.expect_ask("r_ask");
        f.say("手机的话");
        let msgs = wait_until(&f.store, "idle", |m| has_state(m, "idle")).await;
        assert!(
            !msgs.iter().any(|m| m["type"] == "agent.ask_result"),
            "手机那一轮不能替 agent.ask 回结果：{msgs:#?}"
        );
    }

}

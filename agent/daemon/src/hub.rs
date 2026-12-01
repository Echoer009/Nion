//! Hub：把 relay 收到的业务消息分派给 Worker，并把 Worker / 设备信息写进发件箱。

use std::collections::{HashMap, VecDeque};
use std::sync::{Arc, Mutex, OnceLock, RwLock};

use anyhow::Result;
use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine as _;
use nion_agent_protocol::crypto::Identity;
use nion_agent_protocol::{
    now_ms, AgentInfo, EventKind, ImageRef, Msg, OpErrorCode, Origin, Policy, SpawnApproval, Via, WorkerState,
};
use tokio::sync::mpsc;

use crate::agents::{probe_all, AgentProbe, AgentSpec, Installed};
use crate::blob::Image;
use crate::config::{home_dir, host_name, os_name, AgentOverride, Config};
use crate::mcp::Bridge;
use crate::peer;
use crate::process;
use crate::registry;
use crate::store::{Store, WorkerRow};
use crate::worker::{ImageData, Worker, WorkerCmd};

/// 多久重查一次本机装了哪些 agent（[`Hub::watch_agents`]）。
const AGENT_WATCH_INTERVAL: std::time::Duration = std::time::Duration::from_secs(60);

mod attach;
mod schedule;

/// 一次还没回报的 `agent.ask`：结果回到哪台设备、用哪个 `req`。
struct AskWaiter {
    /// 发起方的 `req`，结果原样带回。
    req: String,
    /// 收件人：发起方的设备 id（本机发起时就是自己）。
    to: String,
}

/// 共享上下文：配置、持久化、身份、设备间等待表、外发唤醒。
pub struct Ctx {
    /// 手机可以整体改设备配置（`device.config.set`），所以要能写；读一律用 [`Ctx::cfg`]。
    pub cfg: RwLock<Config>,
    pub store: Arc<Store>,
    pub identity: Arc<Identity>,
    /// 设备间请求的等待表（§7.6）。
    pub pending: peer::Pending,
    /// 等手机拍板的审批（§7.6）。
    pub approvals: peer::Approvals,
    /// 经 `agent.ask` 开的 Worker 已经在跑的那一轮：worker id → 待回报的请求（先进先出）。
    asks: Mutex<HashMap<String, VecDeque<AskWaiter>>>,
    /// 手机发来的图片分片（§7.7），收齐后由 `worker.send` 取走。
    pub blobs: crate::blob::Blobs,
    /// 本机 MCP 桥（§8.4）；测试里也可以不设。
    mcp: OnceLock<Bridge>,
    /// 只是“有新消息待发”的唤醒信号；真正的内容在 SQLite 发件箱里。
    wake: mpsc::UnboundedSender<()>,
}

impl Ctx {
    /// 新建上下文。
    pub fn new(cfg: Config, store: Arc<Store>, identity: Arc<Identity>, wake: mpsc::UnboundedSender<()>) -> Self {
        Self {
            cfg: RwLock::new(cfg),
            store,
            identity,
            pending: peer::Pending::new(),
            approvals: peer::Approvals::new(),
            asks: Mutex::new(HashMap::new()),
            blobs: crate::blob::Blobs::new(),
            mcp: OnceLock::new(),
            wake,
        }
    }

    /// 当前配置的快照：后台任务拿一份就走，不跨 await 持有读锁。
    pub fn cfg(&self) -> Config {
        self.cfg.read().unwrap().clone()
    }

    /// 记下 MCP 桥（daemon 启动时调一次）。
    pub fn set_mcp(&self, bridge: Bridge) {
        let _ = self.mcp.set(bridge);
    }

    /// 本机 MCP 桥；没起桥（测试）时没有。
    pub fn mcp(&self) -> Option<&Bridge> {
        self.mcp.get()
    }

    /// 把一条发给信任手机的消息落进发件箱，并叫醒 relay 任务。
    pub fn emit(&self, msg: &Msg) {
        let Ok(Some(trust)) = self.store.trust() else { return };
        self.emit_to(&trust.user_id, msg);
    }

    /// 把一条发给 `to`（信任的 user 或名单里的设备）的消息落进发件箱。
    ///
    /// 还没配对时直接丢掉：没有信任的 user 就没有收件人，攒着只会把发件箱塞满永远发不出去的帧。
    /// 收件人是否还在名单里由 relay 发送时检查（名单会被手机换掉）。
    pub fn emit_to(&self, to: &str, msg: &Msg) {
        match self.store.trust() {
            Ok(Some(_)) => {}
            Ok(None) => return,
            Err(e) => {
                eprintln!("[daemon] 读信任状态失败：{e:#}");
                return;
            }
        }
        let value = serde_json::to_value(msg).expect("业务消息必须可序列化");
        if let Err(e) = self.store.enqueue_out(to, &value) {
            eprintln!("[daemon] 写发件箱失败：{e:#}");
            return;
        }
        let _ = self.wake.send(());
    }

    /// 登记一次 `agent.ask`：`worker` 的这一轮结束后把结果回给 `to`。
    pub fn add_ask(&self, worker: &str, req: String, to: String) {
        self.asks
            .lock()
            .unwrap()
            .entry(worker.to_string())
            .or_default()
            .push_back(AskWaiter { req, to });
    }

    /// 回报一次 `agent.ask` 的结果：本机发起的直接交给等待表，别的设备走发件箱。
    ///
    /// `req` 是这一轮对应的那个请求（只有它该拿到结果）。没有等着的请求时什么都不做。
    pub fn report_ask(&self, worker: &str, req: &str, state: WorkerState, text: String) {
        if let Some(waiter) = self.take_ask(worker, Some(req)) {
            self.deliver_ask(worker, waiter, state, text);
        }
    }

    /// Worker 停了 / 失败了：还没跑完的 `agent.ask` 全部回这个状态，
    /// 不然发起方只能白白等到超时。
    pub fn fail_asks(&self, worker: &str, state: WorkerState) {
        while let Some(waiter) = self.take_ask(worker, None) {
            self.deliver_ask(worker, waiter, state, String::new());
        }
    }

    /// 取这个 Worker 的一次还没回报的 `agent.ask`：给了 `req` 就精确找它，否则取最早的。
    fn take_ask(&self, worker: &str, req: Option<&str>) -> Option<AskWaiter> {
        let mut asks = self.asks.lock().unwrap();
        let queue = asks.get_mut(worker)?;
        match req {
            Some(req) => queue.iter().position(|waiter| waiter.req == req).and_then(|i| queue.remove(i)),
            None => queue.pop_front(),
        }
    }

    /// 把一次 `agent.ask` 的结果交给发起方。
    fn deliver_ask(&self, worker: &str, waiter: AskWaiter, state: WorkerState, text: String) {
        let msg = Msg::AgentAskResult { req: waiter.req, worker: worker.to_string(), state, text };
        if waiter.to == self.identity.id() {
            self.pending.resolve(&msg);
        } else {
            self.emit_to(&waiter.to, &msg);
        }
    }

}

/// 启动一个 Worker 需要的全部参数。
struct NewWorker {
    /// 手机或 `agent.ask` 生成的 `w_<uuid>`。
    worker: String,
    /// agent 标识。
    agent: String,
    /// 工作目录（启动前已校验在 roots 之下）。
    cwd: String,
    /// 标题。
    title: String,
    /// 首条 prompt。
    prompt: String,
    /// 经 `agent.ask` 开的时候才有：这一轮的输出回给这个 `req`。
    ask_req: Option<String>,
    /// 经 `agent.ask` 开的时候才有：来源设备与来源 Worker。
    origin: Option<Origin>,
    /// 定时任务开的时候才有：那条任务的 id。
    schedule: Option<String>,
    /// 父 Worker id；顶层为 None（§7.10）。
    parent: Option<String>,
    /// 父 Worker 所在设备 id；顶层为 None。
    parent_device: Option<String>,
    /// 层级 0 / 1 / 2。
    depth: u32,
    /// false = 一次性（结果交回后自动归档）。
    keep: bool,
}

/// daemon 的运行时中枢。
pub struct Hub {
    pub ctx: Arc<Ctx>,
    /// 活着的 Worker：id → 指令通道。
    workers: Mutex<HashMap<String, mpsc::UnboundedSender<WorkerCmd>>>,
    /// 识别结果（首次使用时算一次，`device.detect` 与重启时重算）。
    specs: Mutex<Option<Vec<AgentSpec>>>,
    /// 最近一次探测结果（含不可用的，spawn 时要看 note）。
    probes: Mutex<HashMap<String, AgentProbe>>,
    /// 串行化探测，避免 hello 与 device.detect 同时起一堆进程。
    probe_gate: tokio::sync::Mutex<()>,
    /// 定时任务有变化（新建 / 修改 / 删除）时叫醒调度循环重算下次时间。
    schedule_wake: tokio::sync::Notify,
}

impl Hub {
    /// 建 Hub（不探测，探测在 `restore` / `report_device` 里做）。
    pub fn new(ctx: Arc<Ctx>) -> Self {
        Self {
            ctx,
            workers: Mutex::new(HashMap::new()),
            specs: Mutex::new(None),
            probes: Mutex::new(HashMap::new()),
            probe_gate: tokio::sync::Mutex::new(()),
            schedule_wake: tokio::sync::Notify::new(),
        }
    }

    /// 本机可尝试的 agent 列表；第一次算的时候要读注册表（可能联网）。
    async fn specs(&self) -> Vec<AgentSpec> {
        if let Some(specs) = self.specs.lock().unwrap().clone() {
            return specs;
        }
        let installed = Installed::detect().await;
        let registry = registry::load().await;
        let specs = crate::agents::specs(&self.ctx.cfg(), &registry, &installed);
        *self.specs.lock().unwrap() = Some(specs.clone());
        specs
    }

    /// daemon 启动时整理上次留下的 Worker：能恢复的变 idle（下次发言时 loadSession），
    /// 不能恢复的标 failed。
    pub async fn restore(&self) -> Result<()> {
        let rows = self.ctx.store.load_workers()?;
        if rows.is_empty() {
            return Ok(());
        }
        self.probe_all_agents(false).await;
        for mut row in rows {
            let interrupted = matches!(
                row.state,
                WorkerState::Starting | WorkerState::Running | WorkerState::Waiting
            );
            if interrupted {
                if self.load_session(&row.agent) {
                    row.state = WorkerState::Idle;
                    row.needs_reload = true;
                    row.detail = None;
                    self.ctx.store.save_worker(&row)?;
                    self.system_event(&row.id, "daemon 重启，下次发言时恢复上次的会话");
                } else {
                    row.state = WorkerState::Failed;
                    row.needs_reload = false;
                    row.detail = Some("daemon 重启，agent 不支持恢复会话".to_string());
                    self.ctx.store.save_worker(&row)?;
                }
            }
        }
        Ok(())
    }

    /// 上报 `device.info`，并给每个已知 Worker 补一条 `worker.state`。
    /// `redetect` 为真时重新识别并重新探测（`device.detect`），否则复用缓存。
    pub async fn report_device(self: &Arc<Self>, redetect: bool) {
        if redetect {
            *self.specs.lock().unwrap() = None;
        }
        let _agents = self.probe_all_agents(redetect).await;
        self.ctx.emit(&self.device_info());
        self.emit_worker_states();
        self.emit_schedules(None);
    }

    /// 实时发现装上 / 卸掉的 agent：每 [`AGENT_WATCH_INTERVAL`] 重算一次识别结果（PATH、npm、uv，
    /// 注册表走缓存），连同每个 agent 的启动命令在 PATH 里找到的位置一起比较；
    /// 和上次不一样才重新握手探测并上报 `device.info`。没变化时不起 agent 进程。
    /// 只比识别结果不够：config.toml 里写死的 agent 不管装没装都在列表里，卸掉它只会让命令找不到。
    pub async fn watch_agents(self: Arc<Self>) {
        let mut tick = tokio::time::interval(AGENT_WATCH_INTERVAL);
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        let mut seen = None;
        loop {
            tick.tick().await;
            let installed = Installed::detect().await;
            let registry = registry::load().await;
            let fresh = crate::agents::specs(&self.ctx.cfg(), &registry, &installed);
            let found: Vec<_> = fresh
                .iter()
                .map(|s| s.command.first().and_then(|cmd| process::find_in_path(cmd, &installed.path)))
                .collect();
            let now = Some((fresh.clone(), found));
            // 第一次只记基线：启动时已经探测过一遍
            if seen.is_none() || seen == now {
                seen = now;
                continue;
            }
            seen = now;
            eprintln!("[daemon] 本机 agent 有变化，重新探测");
            *self.specs.lock().unwrap() = Some(fresh);
            self.probe_all_agents(true).await;
            self.ctx.emit(&self.device_info());
        }
    }

    /// 组装 `device.info`：已识别且可用的 agent 才上报（失败的手机用不了，不列）。
    fn device_info(&self) -> Msg {
        let cfg = self.ctx.cfg();
        let mut agents: Vec<AgentInfo> = Vec::new();
        if let Some(specs) = self.specs.lock().unwrap().clone() {
            let probes = self.probes.lock().unwrap();
            for spec in specs {
                if let Some(probe) = probes.get(&spec.id) {
                    if probe.info.ready {
                        agents.push(probe.info.clone());
                    }
                }
            }
        }
        let policy = match self.ctx.store.policy() {
            Ok(policy) => policy,
            Err(e) => {
                eprintln!("[daemon] 读设备策略失败：{e:#}");
                Policy::default()
            }
        };
        Msg::DeviceInfo {
            name: cfg.name,
            os: os_name().to_string(),
            arch: std::env::consts::ARCH.to_string(),
            hostname: host_name(),
            daemon_version: env!("CARGO_PKG_VERSION").to_string(),
            home: home_dir().to_string_lossy().into_owned(),
            roots: cfg.roots,
            tags: cfg.tags,
            agents,
            policy,
            agent_overrides: cfg.agents.into_iter().map(Into::into).collect(),
            image_input: true,
        }
    }

    /// 处理一条信任手机发来的业务消息。
    pub async fn handle(self: &Arc<Self>, msg: Msg) {
        match msg {
            Msg::DeviceRefresh => {
                let hub = self.clone();
                tokio::spawn(async move { hub.report_device(false).await });
            }
            Msg::DeviceDetect => {
                let hub = self.clone();
                tokio::spawn(async move { hub.report_device(true).await });
            }
            Msg::WorkerSpawn { worker, agent, cwd, title, prompt, parent } => {
                // 用户在主 Worker 详情页手动加子 Worker：只能同设备、父必须还活着且没到第 3 层（§7.10）。
                let (parent_device, depth) = match parent.clone() {
                    None => (None, 0),
                    Some(p) => match self.ctx.store.load_worker(&p) {
                        Ok(Some(row)) if row.state == WorkerState::Archived => {
                            self.failed_row(
                                worker,
                                agent,
                                cwd,
                                title,
                                format!("父 Worker {p} 已归档，取消归档后才能加子 Worker"),
                                None,
                                Some(p),
                                row.depth,
                            );
                            return;
                        }
                        Ok(Some(row)) if row.depth >= 2 => {
                            self.failed_row(
                                worker,
                                agent,
                                cwd,
                                title,
                                format!("父 Worker {p} 已经是第 {} 层，不能再往下加", row.depth),
                                None,
                                Some(p),
                                row.depth,
                            );
                            return;
                        }
                        Ok(Some(row)) => (Some(self.ctx.identity.id()), row.depth + 1),
                        Ok(None) => {
                            self.failed_row(
                                worker,
                                agent,
                                cwd,
                                title,
                                format!("没有父 Worker {p}"),
                                None,
                                Some(p),
                                0,
                            );
                            return;
                        }
                        Err(e) => {
                            self.failed_row(worker, agent, cwd, title, format!("读父 Worker 失败：{e:#}"), None, Some(p), 0);
                            return;
                        }
                    },
                };
                self.spawn(NewWorker {
                    worker,
                    agent,
                    cwd,
                    title,
                    prompt,
                    ask_req: None,
                    origin: None,
                    schedule: None,
                    parent,
                    parent_device,
                    depth,
                    keep: true,
                })
                .await;
            }
            Msg::WorkerAttach { worker, agent, session_id, cwd, title } => {
                self.attach(worker, agent, session_id, cwd, title).await;
            }
            // 要起 agent 进程、可能翻好几页，放后台，别挡住 relay 读循环
            Msg::SessionList { req, agent, cwd } => {
                let hub = self.clone();
                tokio::spawn(async move { hub.list_sessions(req, agent, cwd).await });
            }
            Msg::ScheduleSet { req, schedule } => {
                let result = self.set_schedule(schedule).await;
                self.answer_schedule(req, result);
            }
            Msg::ScheduleDelete { req, id } => {
                let result = self.delete_schedule(&id);
                self.answer_schedule(req, result);
            }
            Msg::ScheduleRun { req, id } => {
                let result = self.run_schedule_now(&id).await;
                self.answer_schedule(req, result);
            }
            Msg::WorkerSend { worker, text, images } => {
                // 图片字节在分片帧里：先等它们收齐（relay 按发送顺序投递，正常立刻就有；
                // 万一乱序最多等 2 秒），再和文字一起交给 Worker。
                let hub = self.clone();
                tokio::spawn(async move {
                    let mut attachments = Vec::new();
                    for image in images {
                        match hub.wait_blob(&worker, &image).await {
                            Some(data) => attachments.push(data),
                            None => eprintln!(
                                "[daemon] 图片 {} 的分片没收齐（或已过期），这一轮只发文字",
                                image.blob
                            ),
                        }
                    }
                    hub.dispatch(&worker, WorkerCmd::Send { text, images: attachments }).await;
                });
            }
            Msg::WorkerBlob { worker, blob, seq, total, mime, data } => {
                let decoded = match BASE64.decode(&data) {
                    Ok(bytes) => bytes,
                    Err(e) => {
                        eprintln!("[daemon] 图片分片 {blob}/{seq} 不是合法 base64：{e}");
                        return;
                    }
                };
                if let Err(e) = self.ctx.blobs.insert(&worker, &blob, seq, total, &mime, decoded) {
                    eprintln!("[daemon] 收图片分片失败：{e:#}");
                }
            }
            Msg::WorkerDecide { worker, request_id, option_id } => {
                self.dispatch(&worker, WorkerCmd::Decide { request_id, option_id }).await;
            }
            Msg::WorkerAnswer { worker, request_id, answers } => {
                self.dispatch(&worker, WorkerCmd::Answer { request_id, answers }).await;
            }
            Msg::WorkerCancel { worker } => {
                self.dispatch(&worker, WorkerCmd::Cancel).await;
            }
            Msg::WorkerArchive { worker } => self.archive(&worker),
            Msg::WorkerUnarchive { worker } => self.unarchive(&worker),
            Msg::WorkerDelete { worker } => self.delete(&worker),
            Msg::WorkerReorder { parent, workers } => self.reorder(parent, workers),
            // 文件与命令可能很慢（几百 MiB 的读写、几十秒的命令），不能挡住 relay 的读循环。
            Msg::FsList { .. } | Msg::FsRead { .. } | Msg::FsWrite { .. } | Msg::ShellExec { .. } => {
                tokio::spawn(crate::mesh::handle(self.ctx.clone(), msg));
            }
            Msg::MeshPolicySet { scope, approve, spawn } => {
                let policy = Policy { scope, approve, spawn };
                match self.ctx.store.set_policy(&policy) {
                    Ok(()) => {
                        let hub = self.clone();
                        tokio::spawn(async move { hub.report_device(false).await });
                    }
                    Err(e) => eprintln!("[daemon] 保存设备策略失败：{e:#}"),
                }
            }
            Msg::DeviceConfigSet { name, tags, roots, agents } => {
                let agents: Vec<AgentOverride> = agents.into_iter().map(Into::into).collect();
                let agents_changed = {
                    let mut cfg = self.ctx.cfg.write().unwrap();
                    let changed = cfg.agents != agents;
                    cfg.name = name;
                    cfg.tags = tags;
                    cfg.roots = roots;
                    cfg.agents = agents;
                    if let Err(e) = cfg.save() {
                        eprintln!("[daemon] 保存设备配置失败：{e:#}");
                        return;
                    }
                    changed
                };
                let hub = self.clone();
                tokio::spawn(async move { hub.report_device(agents_changed).await });
            }
            Msg::MeshRoster { roster } => {
                peer::accept_roster(&self.ctx, &roster);
            }
            Msg::MeshApprovalDecide { approval, allow } => {
                if !self.ctx.approvals.decide(&approval, allow) {
                    eprintln!("[daemon] 审批 {approval} 已经失效，忽略这次决定");
                }
            }
            Msg::SettingsResult { req, result } => {
                let msg = Msg::SettingsResult { req, result };
                if !self.ctx.pending.resolve(&msg) {
                    eprintln!("[daemon] 设置结果没有等着的请求，丢弃");
                }
            }
            // device → user 的类型不该从 user 来；未知类型前面已经被忽略。
            _ => {}
        }
    }

    /// 处理一条名单里设备发来的业务消息（§7.6）：只认请求、`agent.ask` 与它们的结果。
    pub async fn handle_device(self: &Arc<Self>, from: String, msg: Msg) {
        match msg {
            // 文件与命令可能很慢，不能挡住 relay 的读循环；审批的等待也在那个任务里。
            Msg::FsList { .. } | Msg::FsRead { .. } | Msg::FsWrite { .. } | Msg::ShellExec { .. } => {
                tokio::spawn(crate::mesh::handle_device(self.ctx.clone(), from, msg));
            }
            ask @ Msg::AgentAsk { .. } => {
                let hub = self.clone();
                tokio::spawn(async move { hub.peer_ask(from, ask).await });
            }
            Msg::FsListResult { .. }
            | Msg::FsReadResult { .. }
            | Msg::FsWriteResult { .. }
            | Msg::ShellExecResult { .. }
            | Msg::OpError { .. }
            | Msg::AgentAskResult { .. } => {
                if !self.ctx.pending.resolve(&msg) {
                    eprintln!("[daemon] 来自 {from} 的结果没有等着的请求，丢弃");
                }
            }
            // 设备只能发上表里的类型，其余（含 device → user 的消息）一律丢。
            other => eprintln!("[daemon] 忽略设备 {from} 发来的 {} 消息", type_of(&other)),
        }
    }

    /// 目标设备这一侧处理 `agent.ask`：只做策略外的转发，审批在 `run_ask` 里按 `spawn` 档位做（§7.10）。
    async fn peer_ask(self: &Arc<Self>, from: String, ask: Msg) {
        let req = peer::req_of(&ask).expect("agent.ask 带 req").to_string();
        let Some(via) = peer::via_of(&ask).cloned() else {
            self.ctx.emit_to(
                &from,
                &Msg::OpError {
                    req,
                    code: OpErrorCode::BadRequest,
                    message: "设备间请求必须带 via".to_string(),
                },
            );
            return;
        };
        let Msg::AgentAsk { agent, cwd, prompt, title, worker, depth, keep, .. } = ask else { return };
        let error_req = req.clone();
        if let Err((code, message)) =
            self.run_ask(req, from.clone(), agent, cwd, prompt, title, worker, via, depth, keep).await
        {
            self.ctx.emit_to(&from, &Msg::OpError { req: error_req, code, message });
        }
    }

    /// 本机 Worker 经 MCP 的 `nion_ask`：开新 Worker 或续一轮，结果同样回给本机等待表（§8.4）。
    pub async fn local_ask(self: &Arc<Self>, ask: Msg) -> Result<(), (OpErrorCode, String)> {
        let Msg::AgentAsk { req, agent, cwd, prompt, title, worker, via, depth, keep } = ask else {
            unreachable!("local_ask 只接受 agent.ask")
        };
        let me = self.ctx.identity.id();
        self.run_ask(req, me, agent, cwd, prompt, title, worker, via, depth, keep).await
    }

    /// `agent.ask` 的共用部分：校验 →（新 Worker 时按策略审批）→ 登记结果回调 → 开新 Worker / 续一轮。
    ///
    /// `from` 是发起方的设备 id；本机发起时就是自己。登记必须先于启动，否则一轮结束得比登记早，
    /// 结果就丢了。
    #[allow(clippy::too_many_arguments)]
    async fn run_ask(
        self: &Arc<Self>,
        req: String,
        from: String,
        agent: String,
        cwd: Option<String>,
        prompt: String,
        title: String,
        worker: Option<String>,
        via: Via,
        depth: u32,
        keep: bool,
    ) -> Result<(), (OpErrorCode, String)> {
        // 最多 3 层（depth 0/1/2）；发起方已经算好父 depth + 1（§7.10）。
        if depth > 2 {
            return Err((OpErrorCode::BadRequest, format!("最多 3 层 Worker，depth={depth} 超过上限")));
        }
        if let Some(worker) = worker {
            // 续一轮：只能续这个 Worker 自己派出的子 Worker（§7.10）。
            let row = match self.ctx.store.load_worker(&worker) {
                Ok(Some(row)) if row.parent.as_deref() == Some(via.worker.as_str()) => row,
                Ok(_) => {
                    return Err((
                        OpErrorCode::BadRequest,
                        format!("{worker} 不是 {} 派出的子 Worker", via.worker),
                    ))
                }
                Err(e) => return Err((OpErrorCode::Io, format!("读 Worker 失败：{e:#}"))),
            };
            self.ctx.add_ask(&row.id, req.clone(), from);
            self.dispatch(&row.id, WorkerCmd::Ask { req, text: prompt }).await;
            return Ok(());
        }
        // 新开子 Worker 前按本机策略的 spawn 档位决定要不要请手机确认（§7.10）。
        let me = self.ctx.identity.id();
        let policy = self
            .ctx
            .store
            .policy()
            .map_err(|e| (OpErrorCode::Io, format!("读设备策略失败：{e:#}")))?;
        let cross_device = from != me;
        let need_approval = match policy.spawn {
            SpawnApproval::Never => false,
            SpawnApproval::CrossDevice => cross_device,
            SpawnApproval::Always => true,
        };
        if need_approval {
            let op = serde_json::json!({
                "type": "agent.ask",
                "agent": agent,
                "cwd": cwd,
                "title": title,
                "prompt": prompt,
            });
            let approval = peer::new_id("a_");
            if !peer::ask_approval(&self.ctx, &approval, &from, &via, op).await {
                return Err((OpErrorCode::Denied, "手机没有允许这次派生".to_string()));
            }
        }
        let cwd = match cwd {
            Some(cwd) => cwd,
            None => self
                .ctx
                .cfg()
                .roots
                .first()
                .cloned()
                .ok_or((OpErrorCode::BadRequest, "本机没有配置 roots".to_string()))?,
        };
        let target = crate::mesh::check_dir(&self.ctx, &cwd)?;
        let cwd = crate::process::validate_cwd(&target.to_string_lossy(), &self.ctx.cfg().roots)
            .map_err(|e| (OpErrorCode::OutOfScope, format!("{e:#}")))?;
        if !self.specs().await.iter().any(|spec| spec.id == agent) {
            return Err((OpErrorCode::BadRequest, format!("未知 agent：{agent}")));
        }
        let worker = peer::new_id("w_");
        self.ctx.add_ask(&worker, req.clone(), from.clone());
        self.spawn(NewWorker {
            worker,
            agent,
            cwd: cwd.to_string_lossy().into_owned(),
            title,
            prompt,
            ask_req: Some(req),
            origin: Some(Origin { device: from.clone(), worker: via.worker.clone() }),
            schedule: None,
            parent: Some(via.worker),
            parent_device: Some(from),
            depth,
            keep,
        })
        .await;
        Ok(())
    }

    /// 启动一个 Worker：先做不依赖探测的校验（agent 在不在表里、cwd 边界）并落盘，
    /// 再交给后台任务等探测结果、拉起进程。这样 relay 读取任务不会被探测卡住。
    async fn spawn(self: &Arc<Self>, new: NewWorker) {
        let NewWorker { worker, agent, cwd, title, prompt, ask_req, origin, schedule, parent, parent_device, depth, keep } =
            new;
        // 幂等：relay 可能重投同一帧。
        let known = self.workers.lock().unwrap().contains_key(&worker)
            || self.ctx.store.load_worker(&worker).ok().flatten().is_some();
        if known {
            return;
        }
        let Some(spec) = self.specs().await.into_iter().find(|s| s.id == agent) else {
            self.failed_row(
                worker,
                agent.clone(),
                cwd,
                title,
                format!("未知 agent：{agent}"),
                origin,
                parent,
                depth,
            );
            return;
        };
        let cwd_path = match process::validate_cwd(&cwd, &self.ctx.cfg().roots) {
            Ok(path) => path,
            Err(e) => {
                self.failed_row(worker, agent, cwd, title, format!("{e:#}"), origin, parent, depth);
                return;
            }
        };
        // 新 Worker 排在同级末尾（§7.10）。
        let sort = self.ctx.store.next_sort(parent.as_deref()).unwrap_or(0);

        let row = WorkerRow {
            id: worker,
            agent,
            cwd: cwd_path.to_string_lossy().into_owned(),
            title,
            state: WorkerState::Starting,
            session_id: None,
            queue: Vec::new(),
            needs_reload: false,
            detail: None,
            origin,
            schedule,
            replay: false,
            parent,
            parent_device,
            depth,
            keep,
            sort,
            archived_at: None,
        };
        if let Err(e) = self.ctx.store.save_worker(&row) {
            eprintln!("[daemon] 保存 Worker 失败：{e:#}");
            return;
        }
        let hub = self.clone();
        tokio::spawn(async move { hub.start_worker(row, spec, prompt, ask_req).await });
    }

    /// 探测完 agent、确认可用后真正拉起 Worker，并把首条 prompt 交给它。
    async fn start_worker(
        self: Arc<Self>,
        mut row: WorkerRow,
        spec: AgentSpec,
        prompt: String,
        ask_req: Option<String>,
    ) {
        if self.probes.lock().unwrap().is_empty() {
            self.probe_all_agents(false).await;
        }
        let probe = self.probes.lock().unwrap().get(&row.agent).cloned();
        let not_ready = match probe {
            Some(p) if p.info.ready => None,
            Some(p) => Some(p.info.note.unwrap_or_else(|| "不可用".to_string())),
            None => Some("不可用".to_string()),
        };
        if let Some(note) = not_ready {
            self.fail_row(&mut row, format!("agent 不可用：{note}"));
            return;
        }

        let (tx, rx) = mpsc::unbounded_channel();
        self.workers.lock().unwrap().insert(row.id.clone(), tx.clone());
        let cap = self.load_session(&row.agent);
        tokio::spawn(Worker::new(self.ctx.clone(), Some(self.clone()), row, spec, cap).run(rx));
        // 首条 prompt 走和 worker.send 一样的路径：本轮结束后若还有排队则继续。
        let first = match ask_req {
            Some(req) => WorkerCmd::Ask { req, text: prompt },
            None => WorkerCmd::Send { text: prompt, images: Vec::new() },
        };
        let _ = tx.send(first);
    }

    /// 等一张图的分片收齐（正常一收到 `worker.send` 就已经齐了）。
    ///
    /// relay 对同一发送方按发送顺序投递，通常第一次就能取到；这里留 2 秒兜底乱序与重连重投，
    /// 超过时限只发文字（协议要求文字不能因为图片丢了而丢）。
    async fn wait_blob(&self, worker: &str, image: &ImageRef) -> Option<ImageData> {
        let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(2);
        loop {
            if let Some(Image { mime, data }) = self.ctx.blobs.take(worker, &image.blob) {
                return Some(ImageData { blob: image.blob.clone(), mime, data });
            }
            if tokio::time::Instant::now() >= deadline {
                return None;
            }
            tokio::time::sleep(std::time::Duration::from_millis(25)).await;
        }
    }

    /// 把指令交给对应 Worker；没有活着的运行时（daemon 重启过）就按磁盘状态重建。
    async fn dispatch(self: &Arc<Self>, worker: &str, cmd: WorkerCmd) {
        if let Some(tx) = self.workers.lock().unwrap().get(worker).cloned() {
            if tx.send(cmd.clone()).is_ok() {
                return;
            }
        }
        if matches!(cmd, WorkerCmd::Archive) {
            self.archive_row(worker);
            return;
        }
        if self.revive(worker, &cmd).await {
            return;
        }
        self.failed_unknown(worker);
    }

    /// 按磁盘上的 Worker 行重建运行时（daemon 重启后第一次收到消息时）。
    async fn revive(self: &Arc<Self>, worker: &str, cmd: &WorkerCmd) -> bool {
        let Ok(Some(row)) = self.ctx.store.load_worker(worker) else { return false };
        if !matches!(
            row.state,
            WorkerState::Idle | WorkerState::Starting | WorkerState::Running | WorkerState::Waiting
        ) {
            return false;
        }
        let Some(spec) = self.specs().await.into_iter().find(|s| s.id == row.agent) else {
            return false;
        };
        if row.session_id.is_some() && !self.load_session(&row.agent) {
            let mut row = row;
            self.fail_row(&mut row, "daemon 重启，agent 不支持恢复会话".to_string());
            return true;
        }
        let cap = self.load_session(&row.agent);
        let (tx, rx) = mpsc::unbounded_channel();
        self.workers.lock().unwrap().insert(worker.to_string(), tx.clone());
        tokio::spawn(Worker::new(self.ctx.clone(), Some(self.clone()), row, spec, cap).run(rx));
        let _ = tx.send(cmd.clone());
        true
    }

    /// 归档一个 Worker 和它在本机上的全部子孙（§7.10）：深的先。
    ///
    /// 活着的进程交给 Worker 自己走「取消这一轮 → 关进程 → 落 archived」（`WorkerCmd::Archive`）；
    /// daemon 重启后只剩磁盘状态的，直接改行。跨设备的子孙不在这台机器上，由手机分别下发。
    fn archive(&self, worker: &str) {
        let Ok(Some(_)) = self.ctx.store.load_worker(worker) else {
            eprintln!("[daemon] 归档不存在的 Worker {worker}，忽略");
            return;
        };
        self.archive_descendants(worker);
        let tx = self.workers.lock().unwrap().remove(worker);
        if let Some(tx) = tx {
            if tx.send(WorkerCmd::Archive).is_ok() {
                return;
            }
        }
        self.archive_row(worker);
    }

    /// 只归档本机子孙（一次性子 Worker 自己收尾时用，它自己由 Worker 走归档）。
    pub(super) fn archive_descendants(&self, worker: &str) {
        for id in self.ctx.store.descendants(worker).unwrap_or_default() {
            let tx = self.workers.lock().unwrap().remove(&id);
            if let Some(tx) = tx {
                if tx.send(WorkerCmd::Archive).is_ok() {
                    continue;
                }
            }
            self.archive_row(&id);
        }
    }

    /// 没有活着的运行时（daemon 重启过 / 进程早没了）：直接落成 archived。
    fn archive_row(&self, worker: &str) {
        let Ok(Some(mut row)) = self.ctx.store.load_worker(worker) else { return };
        row.state = WorkerState::Archived;
        row.archived_at = Some(now_ms());
        row.queue.clear();
        row.detail = None;
        if let Err(e) = self.ctx.store.save_worker(&row) {
            eprintln!("[daemon] 保存 Worker 失败：{e:#}");
        }
        self.ctx.emit(&state_msg(&row, WorkerState::Archived, None, None));
        self.ctx.fail_asks(&row.id, WorkerState::Archived);
    }

    /// 取消归档：只处理它自己（子孙不跟着拉起，避免一次开一堆进程）。
    fn unarchive(&self, worker: &str) {
        let Ok(Some(mut row)) = self.ctx.store.load_worker(worker) else { return };
        if row.state != WorkerState::Archived {
            return;
        }
        row.state = WorkerState::Idle;
        row.archived_at = None;
        row.needs_reload = true;
        // agent 不支持 loadSession 时仍然回空闲，但只能看记录（§7.10）
        let detail = if self.load_session(&row.agent) {
            None
        } else {
            Some("这个 agent 不能恢复会话，只能查看记录".to_string())
        };
        row.detail = detail.clone();
        if let Err(e) = self.ctx.store.save_worker(&row) {
            eprintln!("[daemon] 保存 Worker 失败：{e:#}");
        }
        self.ctx.emit(&state_msg(&row, WorkerState::Idle, detail, None));
    }

    /// 删除一个 Worker 和它在本机上的全部子孙（§7.10）：先关进程，再删行，每个回一条 `worker.deleted`。
    ///
    /// 关进程用 `WorkerCmd::Release`（只退出、不落盘不发状态），否则删完行之后 Worker 的
    /// 收尾持久化会把这一行又写回来。不存在的 id 也回 `worker.deleted`，手机据此清掉离线记录。
    fn delete(&self, worker: &str) {
        let mut ids = self.ctx.store.descendants(worker).unwrap_or_default();
        ids.push(worker.to_string());
        for id in &ids {
            if let Some(tx) = self.workers.lock().unwrap().remove(id) {
                let _ = tx.send(WorkerCmd::Release);
            }
        }
        for id in ids {
            if let Err(e) = self.ctx.store.delete_worker(&id) {
                eprintln!("[daemon] 删除 Worker {id} 失败：{e:#}");
                continue;
            }
            self.ctx.emit(&Msg::WorkerDeleted { worker: id.clone() });
            // 还没回报的 agent.ask 一律收尾，不然发起方只能等到超时。
            self.ctx.fail_asks(&id, WorkerState::Archived);
        }
    }

    /// 同一父级下重排（§7.10）：任何一个 id 不是本机 Worker 或父级对不上，整条忽略。
    /// 未列出的同级 Worker 排在后面，相对顺序不变。
    fn reorder(&self, parent: Option<String>, workers: Vec<String>) {
        let Ok(rows) = self.ctx.store.load_workers() else { return };
        let all_local_same_parent = workers
            .iter()
            .all(|id| rows.iter().any(|w| &w.id == id && w.parent == parent));
        if !all_local_same_parent {
            eprintln!("[daemon] worker.reorder 里有不属于父级 {parent:?} 的 Worker，整条忽略");
            return;
        }
        if let Err(e) = self.ctx.store.reorder(parent.as_deref(), &workers) {
            eprintln!("[daemon] 保存 Worker 顺序失败：{e:#}");
            return;
        }
        let Ok(rows) = self.ctx.store.load_workers() else { return };
        for id in &workers {
            if let Some(row) = rows.iter().find(|w| &w.id == id) {
                self.ctx.emit(&state_msg(row, row.state, row.detail.clone(), None));
            }
        }
    }

    /// 给一个不存在的 / 已结束的 Worker 回 failed。
    fn failed_unknown(&self, worker: &str) {
        let loaded = self.ctx.store.load_worker(worker).ok().flatten();
        let detail = match &loaded {
            Some(row) => match row.state {
                WorkerState::Archived => "Worker 已归档".to_string(),
                WorkerState::Failed => row
                    .detail
                    .clone()
                    .unwrap_or_else(|| "Worker 已失败，请重新 spawn".to_string()),
                _ => "未知 worker".to_string(),
            },
            None => "未知 worker".to_string(),
        };
        let mut row = loaded.unwrap_or_else(|| WorkerRow {
            id: worker.to_string(),
            agent: String::new(),
            cwd: String::new(),
            title: String::new(),
            state: WorkerState::Failed,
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
        });
        row.state = WorkerState::Failed;
        self.ctx.emit(&state_msg(&row, WorkerState::Failed, Some(detail), None));
        self.ctx.fail_asks(worker, WorkerState::Failed);
    }

    /// 把一个已有 Worker 行标成 failed 并通知手机。
    fn fail_row(&self, row: &mut WorkerRow, detail: String) {
        row.state = WorkerState::Failed;
        row.queue.clear();
        row.detail = Some(detail.clone());
        if let Err(e) = self.ctx.store.save_worker(row) {
            eprintln!("[daemon] 保存 Worker 失败：{e:#}");
        }
        self.ctx.emit(&state_msg(row, WorkerState::Failed, Some(detail), None));
        self.ctx.fail_asks(&row.id, WorkerState::Failed);
    }

    /// 为每个已知 Worker 发一次 `worker.state`（连上 relay / device.refresh 时）。
    fn emit_worker_states(&self) {
        let Ok(rows) = self.ctx.store.load_workers() else { return };
        for row in rows {
            self.ctx.emit(&state_msg(&row, row.state, row.detail.clone(), None));
        }
    }

    /// 记一条 system 事件（daemon 自己的提示）。
    fn system_event(&self, worker: &str, text: &str) {
        let Ok(n) = self.ctx.store.next_event_n(worker) else { return };
        let Ok(k) = self.ctx.store.next_block_k(worker) else { return };
        self.ctx.emit(&Msg::WorkerEvent {
            worker: worker.to_string(),
            n,
            block: format!("s{k}"),
            kind: EventKind::System,
            op: nion_agent_protocol::BlockOp::Set,
            text: Some(text.to_string()),
            title: None,
            status: None,
            entries: None,
            images: Vec::new(),
            at: now_ms(),
        });
    }

    /// 建一条 failed 状态的 Worker 记录并通知手机（启动前的校验失败都走这里）。
    fn failed_row(
        &self,
        worker: String,
        agent: String,
        cwd: String,
        title: String,
        detail: String,
        origin: Option<Origin>,
        parent: Option<String>,
        depth: u32,
    ) {
        let mut row = WorkerRow {
            id: worker,
            agent,
            cwd,
            title,
            state: WorkerState::Failed,
            session_id: None,
            queue: Vec::new(),
            needs_reload: false,
            detail: None,
            origin,
            schedule: None,
            replay: false,
            // 子 Worker 的手动创建失败时 parent_device 就是本机
            parent_device: parent.as_ref().map(|_| self.ctx.identity.id()),
            parent,
            depth,
            keep: true,
            sort: 0,
            archived_at: None,
        };
        self.fail_row(&mut row, detail);
    }

    /// 探测全部候选 agent；`redetect` 为假且已有缓存时直接复用（15 秒 × N 个进程，不能每次重跑）。
    async fn probe_all_agents(&self, redetect: bool) -> Vec<AgentInfo> {
        let _gate = self.probe_gate.lock().await;
        if !redetect && !self.probes.lock().unwrap().is_empty() {
            return self.ready_agents();
        }
        let specs = self.specs().await;
        let probes = probe_all(&specs).await;
        {
            let mut cache = self.probes.lock().unwrap();
            cache.clear();
            for probe in probes {
                cache.insert(probe.info.id.clone(), probe);
            }
            // 锁必须先放掉：下面的 ready_agents 还要读它。
        }
        self.ready_agents()
    }

    /// 缓存的探测结果里可用的那些（顺序同识别结果）。
    fn ready_agents(&self) -> Vec<AgentInfo> {
        let Some(specs) = self.specs.lock().unwrap().clone() else { return Vec::new() };
        let probes = self.probes.lock().unwrap();
        specs
            .iter()
            .filter_map(|spec| probes.get(&spec.id).filter(|p| p.info.ready).map(|p| p.info.clone()))
            .collect()
    }

    #[cfg(all(test, unix))]
    /// 测试用：固定识别结果，避免读注册表 / 联网。
    pub(crate) fn set_specs_for_test(&self, specs: Vec<AgentSpec>) {
        *self.specs.lock().unwrap() = Some(specs);
    }

    #[cfg(all(test, unix))]
    /// 测试用：直接塞一条探测结果，避免真的拉起本机 agent。
    pub(crate) fn set_probe_for_test(&self, probe: AgentProbe) {
        self.probes.lock().unwrap().insert(probe.info.id.clone(), probe);
    }

    #[cfg(all(test, unix))]
    /// 测试用：清掉预置的探测结果，让下一次上报真的走一遍探测。
    pub(crate) fn clear_probes_for_test(&self) {
        self.probes.lock().unwrap().clear();
    }

    /// 退出前放掉所有 Worker 的指令通道：Worker 主循环随之结束并杀掉自己的 agent 进程树。
    /// 磁盘上的状态不动，新进程按 §8.2 恢复。
    pub fn release_workers(&self) {
        self.workers.lock().unwrap().clear();
    }

    /// 某 agent 是否支持 `session/load`（未探测到就算不支持）。
    fn load_session(&self, agent: &str) -> bool {
        self.probes.lock().unwrap().get(agent).map(|p| p.load_session).unwrap_or(false)
    }
}

/// 一条 `worker.state`；`origin` 让手机知道这个 Worker 是别的哪台设备上的哪个 Worker 开的（§7.6）。
fn state_msg(row: &WorkerRow, state: WorkerState, detail: Option<String>, summary: Option<String>) -> Msg {
    Msg::WorkerStateMsg {
        worker: row.id.clone(),
        state,
        agent: row.agent.clone(),
        cwd: row.cwd.clone(),
        title: row.title.clone(),
        session_id: row.session_id.clone(),
        detail,
        summary,
        origin: row.origin.clone(),
        schedule: row.schedule.clone(),
        parent: row.parent.clone(),
        parent_device: row.parent_device.clone(),
        depth: row.depth,
        keep: row.keep,
        sort: row.sort,
        archived_at: row.archived_at,
        at: now_ms(),
    }
}

/// 业务消息的 `type`（日志用）。
fn type_of(msg: &Msg) -> String {
    serde_json::to_value(msg)
        .ok()
        .and_then(|value| value.get("type").and_then(|t| t.as_str()).map(str::to_string))
        .unwrap_or_default()
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::sync::Arc;

    use crate::config::{os_name, AgentOverride, Config};
    use crate::store::Trust;
    use nion_agent_protocol::crypto::{Identity as PeerIdentity, Role, RosterDevice, RosterPayload};
    use nion_agent_protocol::{Approve, Scope, Via};

    /// 假 agent 脚本的绝对路径。
    fn fake_script() -> String {
        format!("{}/tests/fake_agent.py", env!("CARGO_MANIFEST_DIR"))
    }

    /// 假 agent 的识别结果（`fake` 指向假脚本）。
    fn fake_spec(mode: &str) -> AgentSpec {
        AgentSpec {
            id: "fake".into(),
            name: "fake".into(),
            command: vec!["python3".into(), fake_script(), mode.into()],
            env: Default::default(),
            version: Some("0.0.1".into()),
            icon: None,
            requires: None,
        }
    }

    /// 建一个 Hub，`fake` agent 用假脚本实现（探测结果由测试直接塞进去）。
    fn hub_with_fake(dir: &std::path::Path, root: &std::path::Path) -> Arc<Hub> {
        hub_with_fake_mode(dir, root, "ok")
    }

    /// 同上，指定假 agent 的模式（`ok` / `load` …）。
    fn hub_with_fake_mode(dir: &std::path::Path, root: &std::path::Path, mode: &str) -> Arc<Hub> {
        let cfg = Config {
            relay: "http://127.0.0.1:9".into(),
            name: "测试".into(),
            roots: vec![root.to_string_lossy().into_owned()],
            tags: Vec::new(),
            agents: vec![AgentOverride {
                id: "fake".into(),
                name: Some("fake".into()),
                command: vec!["python3".into(), fake_script(), mode.into()],
                env: Default::default(),
            }],
            auto_update: false,
        };
        let store = Arc::new(Store::open(&dir.join("daemon.db")).unwrap());
        // 已配对：发件箱才有收件人，emit 不会被丢掉。
        store
            .set_trust(&Trust { user_id: "u_test".into(), user_box_pub: "BOX".into() })
            .unwrap();
        let (wake, _rx) = mpsc::unbounded_channel();
        let identity = Arc::new(Identity::generate(nion_agent_protocol::crypto::Role::Device));
        let hub = Arc::new(Hub::new(Arc::new(Ctx::new(cfg, store, identity, wake))));
        hub.set_specs_for_test(vec![fake_spec(mode)]);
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
        hub
    }

    /// 发件箱里的业务消息。
    fn messages(hub: &Hub) -> Vec<serde_json::Value> {
        hub.ctx
            .store
            .pending_out(0, 10_000)
            .unwrap()
            .into_iter()
            .map(|(_, _, payload)| serde_json::from_str(&payload).unwrap())
            .collect()
    }

    /// cwd 越界 → 状态 failed，detail 说明不在 roots 之下，且不会起进程。
    #[tokio::test]
    async fn spawn_outside_roots_fails_before_starting_agent() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("root");
        let outside = dir.path().join("outside");
        std::fs::create_dir_all(&root).unwrap();
        std::fs::create_dir_all(&outside).unwrap();
        let hub = hub_with_fake(dir.path(), &root);

        hub.handle(Msg::WorkerSpawn {
            worker: "w_bad".into(),
            agent: "fake".into(),
            cwd: outside.to_string_lossy().into_owned(),
            title: "越界".into(),
            prompt: "hi".into(),
            parent: None,
        })
        .await;

        let msgs = messages(&hub);
        let failed = msgs
            .iter()
            .find(|m| m["type"] == "worker.state" && m["state"] == "failed")
            .expect("cwd 越界必须回 failed");
        assert!(failed["detail"].as_str().unwrap().contains("roots"), "{failed}");
        // 没有起进程：不该有任何 starting / running。
        assert!(!msgs.iter().any(|m| m["state"] == "starting"));
        assert!(hub.ctx.store.load_worker("w_bad").unwrap().is_some());
    }

    /// 未知 agent → failed，并写清原因。
    #[tokio::test]
    async fn spawn_unknown_agent_fails() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);

        hub.handle(Msg::WorkerSpawn {
            worker: "w_x".into(),
            agent: "nope".into(),
            cwd: root.to_string_lossy().into_owned(),
            title: "未知".into(),
            prompt: "hi".into(),
            parent: None,
        })
        .await;

        let msgs = messages(&hub);
        let failed = msgs
            .iter()
            .find(|m| m["type"] == "worker.state" && m["state"] == "failed")
            .expect("未知 agent 必须回 failed");
        assert!(failed["detail"].as_str().unwrap().contains("未知 agent"), "{failed}");
    }

    /// 给已归档的 Worker 发消息 → failed；`device.info` 的字段齐全。
    #[tokio::test]
    async fn messages_to_archived_worker_report_failed() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        hub.ctx
            .store
            .save_worker(&WorkerRow {
                id: "w_old".into(),
                agent: "fake".into(),
                cwd: root.to_string_lossy().into_owned(),
                title: "旧的".into(),
                state: WorkerState::Archived,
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

        hub.handle(Msg::WorkerSend { worker: "w_old".into(), text: "还在吗".into(), images: Vec::new() }).await;
        // 带图片的 worker.send 走后台任务（等分片收齐），失败状态稍后才到
        let msgs = wait_until(&hub, "failed", |m| {
            m.iter().any(|x| x["type"] == "worker.state" && x["state"] == "failed")
        })
        .await;
        let failed = msgs
            .iter()
            .find(|m| m["type"] == "worker.state" && m["state"] == "failed")
            .expect("停止的 Worker 必须回 failed");
        assert_eq!(failed["detail"], "Worker 已归档");
    }

    /// 分片按 seq 重组后随 `worker.send` 进 prompt（乱序 + 重复片都能正确拼回）。
    #[tokio::test]
    async fn blob_chunks_reassemble_into_prompt_image() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake_mode(dir.path(), &root, "images");
        hub.handle(Msg::WorkerSpawn {
            worker: "w_img".into(),
            agent: "fake".into(),
            cwd: root.to_string_lossy().into_owned(),
            title: "图".into(),
            prompt: "hi".into(),
            parent: None,
        })
        .await;
        wait_until(&hub, "首轮结束", |m| {
            m.iter().any(|x| x["type"] == "worker.state" && x["state"] == "idle")
        })
        .await;

        // 后一片先到、第一片重复一次（内容不同也只认第一份）
        let first = BASE64.encode(b"AAA");
        let second = BASE64.encode(b"BBBB");
        for (seq, data) in [(1, second.clone()), (0, first.clone()), (0, BASE64.encode(b"ZZZ"))] {
            hub.handle(Msg::WorkerBlob {
                worker: "w_img".into(),
                blob: "b_x".into(),
                seq,
                total: 2,
                mime: "image/jpeg".into(),
                data,
            })
            .await;
        }
        hub.handle(Msg::WorkerSend {
            worker: "w_img".into(),
            text: "看图".into(),
            images: vec![ImageRef { blob: "b_x".into(), mime: "image/jpeg".into() }],
        })
        .await;

        let msgs = wait_until(&hub, "图片这一轮结束", |m| {
            m.iter().any(|x| x["type"] == "worker.event" && x["kind"] == "user" && x["text"] == "看图")
        })
        .await;
        let user = msgs
            .iter()
            .find(|m| m["type"] == "worker.event" && m["kind"] == "user" && m["text"] == "看图")
            .expect("应有这一轮的 user 块");
        assert_eq!(user["images"][0]["blob"], "b_x");
        // 重组后的字节是 AAA + BBBB（假 agent 回显 base64 长度）
        let expected = format!("image:image/jpeg:{}", BASE64.encode(b"AAABBBB").len());
        wait_until(&hub, "agent 收到图片块", |m| {
            m.iter().any(|x| x["type"] == "worker.event"
                && x["kind"] == "agent"
                && x["text"].as_str().is_some_and(|t| t.contains(&expected)))
        })
        .await;
    }

    /// 轮询到条件成立（最多 10 秒）。
    async fn wait_until(hub: &Hub, what: &str, pred: impl Fn(&[serde_json::Value]) -> bool) -> Vec<serde_json::Value> {
        for _ in 0..500 {
            let msgs = messages(hub);
            if pred(&msgs) {
                return msgs;
            }
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        }
        panic!("等待「{what}」超时，已收到：{:#?}", messages(hub));
    }

    /// 塞一条 ready 的探测结果（`load` 模式决定 loadSession 能力）。
    fn stub_probe(hub: &Hub, load_session: bool) {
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
            load_session,
        });
    }

    /// 能接入已有会话的假 agent（`sessions` 模式：声明 loadSession + sessionCapabilities.list）。
    fn stub_sessions_probe(hub: &Hub) {
        hub.set_probe_for_test(AgentProbe {
            info: AgentInfo {
                id: "fake".into(),
                name: "fake".into(),
                version: Some("0.0.1".into()),
                icon: None,
                ready: true,
                note: None,
                sessions: true,
            },
            load_session: true,
        });
    }

    /// `session.list` 翻页拿全、滤掉 roots 之外的；挂上之后同一会话标出所在 Worker。
    /// `worker.attach` 把 agent 在 `session/load` 里重放的历史（含用户的话）转成块事件，然后 idle；
    /// 同一会话再挂一次直接 failed。
    #[tokio::test]
    async fn attach_replays_history_and_list_marks_attached() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().canonicalize().unwrap();
        let hub = hub_with_fake_mode(dir.path(), &root, "sessions");
        stub_sessions_probe(&hub);
        let cwd = root.to_string_lossy().into_owned();

        hub.handle(Msg::SessionList { req: "r1".into(), agent: "fake".into(), cwd: Some(cwd.clone()) }).await;
        let msgs = wait_until(&hub, "会话列表", |m| m.iter().any(|x| x["type"] == "session.list_result")).await;
        let list = msgs.iter().find(|m| m["type"] == "session.list_result").unwrap();
        let sessions = list["sessions"].as_array().unwrap();
        assert_eq!(sessions.len(), 1, "roots 之外的会话不该返回：{sessions:?}");
        assert_eq!(sessions[0]["session_id"], "old1");
        assert_eq!(sessions[0]["title"], "旧会话");
        assert_eq!(sessions[0]["updated_at"], 1_795_161_600_000i64);
        assert!(sessions[0]["worker"].is_null());

        hub.handle(Msg::WorkerAttach {
            worker: "w_att".into(),
            agent: "fake".into(),
            session_id: "old1".into(),
            cwd: cwd.clone(),
            title: "旧会话".into(),
        })
        .await;
        let msgs = wait_until(&hub, "接入后 idle", |m| {
            m.iter().any(|x| x["type"] == "worker.state" && x["worker"] == "w_att" && x["state"] == "idle")
        })
        .await;
        let texts: Vec<(String, String)> = msgs
            .iter()
            .filter(|m| m["type"] == "worker.event" && m["worker"] == "w_att")
            .map(|m| (m["kind"].as_str().unwrap().to_string(), m["text"].as_str().unwrap_or("").to_string()))
            .collect();
        assert!(texts.contains(&("user".into(), "之前的问题".into())), "{texts:?}");
        assert!(texts.contains(&("agent".into(), "之前的回答".into())), "{texts:?}");
        assert!(texts.contains(&("system".into(), "已接入电脑上的会话".into())), "{texts:?}");
        assert!(msgs.iter().any(|m| m["type"] == "worker.event" && m["block"] == "t_c1"));
        let idle = msgs
            .iter()
            .find(|m| m["type"] == "worker.state" && m["worker"] == "w_att" && m["state"] == "idle")
            .unwrap();
        assert_eq!(idle["session_id"], "old1");
        assert_eq!(idle["summary"], "之前的回答");

        hub.handle(Msg::WorkerAttach {
            worker: "w_dup".into(),
            agent: "fake".into(),
            session_id: "old1".into(),
            cwd: cwd.clone(),
            title: "再挂一次".into(),
        })
        .await;
        let dup = messages(&hub)
            .into_iter()
            .find(|m| m["type"] == "worker.state" && m["worker"] == "w_dup")
            .expect("重复接入必须回 failed");
        assert_eq!(dup["state"], "failed");
        assert!(dup["detail"].as_str().unwrap().contains("w_att"));

        hub.handle(Msg::SessionList { req: "r2".into(), agent: "fake".into(), cwd: Some(cwd) }).await;
        let msgs = wait_until(&hub, "第二次会话列表", |m| {
            m.iter().any(|x| x["type"] == "session.list_result" && x["req"] == "r2")
        })
        .await;
        let list = msgs.iter().find(|m| m["type"] == "session.list_result" && m["req"] == "r2").unwrap();
        assert_eq!(list["sessions"][0]["worker"], "w_att");
    }

    /// 不支持 session/list 的 agent：列会话回 op.error，接入回 failed，都不起进程。
    #[tokio::test]
    async fn sessions_need_capability() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake_mode(dir.path(), &root, "load");
        stub_probe(&hub, true);

        hub.handle(Msg::SessionList { req: "r1".into(), agent: "fake".into(), cwd: None }).await;
        let msgs = wait_until(&hub, "op.error", |m| m.iter().any(|x| x["type"] == "op.error")).await;
        let err = msgs.iter().find(|m| m["type"] == "op.error").unwrap();
        assert_eq!(err["code"], "bad_request");
    }

    /// `schedule.set` 校验触发条件（坏 cron、过去的时刻）；合法的回带 req 的全量列表并算好下次时间；
    /// `schedule.run` 立刻开一个带 `schedule` 标记的 Worker，运行记录写回列表。
    #[tokio::test]
    async fn schedule_set_validates_and_run_spawns_tagged_worker() {
        use nion_agent_protocol::{Schedule, Trigger};
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().canonicalize().unwrap();
        let hub = hub_with_fake(dir.path(), &root);
        let schedule = Schedule {
            id: "s_1".into(),
            title: "晨报".into(),
            agent: "fake".into(),
            cwd: root.to_string_lossy().into_owned(),
            prompt: "hi".into(),
            trigger: Trigger::Cron { expr: "0 9 * * *".into() },
            enabled: true,
            worker: None,
            mode: nion_agent_protocol::ScheduleMode::New,
            keep: 3,
        };

        hub.handle(Msg::ScheduleSet {
            req: "r_past".into(),
            schedule: Schedule { trigger: Trigger::At { ms: now_ms() - 1_000 }, ..schedule.clone() },
        })
        .await;
        hub.handle(Msg::ScheduleSet {
            req: "r_cron".into(),
            schedule: Schedule { trigger: Trigger::Cron { expr: "61 * * * *".into() }, ..schedule.clone() },
        })
        .await;
        hub.handle(Msg::ScheduleSet { req: "r_ok".into(), schedule: schedule.clone() }).await;

        let msgs = messages(&hub);
        let error = |req: &str| msgs.iter().find(|m| m["type"] == "op.error" && m["req"] == req).cloned();
        assert_eq!(error("r_past").expect("过去的时刻必须报错")["code"], "bad_request");
        assert_eq!(error("r_cron").expect("坏 cron 必须报错")["code"], "bad_request");
        let ok = msgs.iter().find(|m| m["type"] == "schedule.list" && m["req"] == "r_ok").expect("应回列表");
        assert_eq!(ok["schedules"].as_array().unwrap().len(), 1);
        assert_eq!(ok["schedules"][0]["trigger"], serde_json::json!({"kind": "cron", "expr": "0 9 * * *"}));
        assert!(ok["schedules"][0]["next_run"].as_i64().unwrap() > now_ms());
        let next = ok["schedules"][0]["next_run"].clone();

        hub.handle(Msg::ScheduleRun { req: "r_run".into(), id: "s_1".into() }).await;
        let msgs = wait_until(&hub, "定时任务开的 Worker 跑完", |m| {
            m.iter().any(|x| x["type"] == "worker.state" && x["schedule"] == "s_1" && x["state"] == "idle")
        })
        .await;
        let state = msgs.iter().find(|m| m["type"] == "worker.state" && m["schedule"] == "s_1").unwrap();
        assert!(state["title"].as_str().unwrap().starts_with("晨报 · "));
        let run = msgs.iter().find(|m| m["type"] == "schedule.list" && m["req"] == "r_run").unwrap();
        assert_eq!(run["schedules"][0]["last_worker"], state["worker"]);
        assert!(run["schedules"][0]["last_error"].is_null());
        assert_eq!(run["schedules"][0]["next_run"], next, "手动跑不改下次时间");
    }

    /// `new` 模式（默认）每次触发新开一个 Worker，只保留最近 keep 个未归档的：
    /// 第 4 次触发后最早那个自动归档，剩下的 3 个都还活着。
    #[tokio::test]
    async fn schedule_new_mode_archives_workers_beyond_keep() {
        use nion_agent_protocol::{Schedule, ScheduleMode, Trigger};
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().canonicalize().unwrap();
        let hub = hub_with_fake(dir.path(), &root);
        hub.handle(Msg::ScheduleSet {
            req: "r_set".into(),
            schedule: Schedule {
                id: "s_new".into(),
                title: "巡检".into(),
                agent: "fake".into(),
                cwd: root.to_string_lossy().into_owned(),
                prompt: "hi".into(),
                trigger: Trigger::Cron { expr: "0 9 * * *".into() },
                enabled: true,
                worker: None,
                mode: ScheduleMode::New,
                keep: 3,
            },
        })
        .await;

        // 连跑 4 次，每次都等这一轮结束再跑下一次，Archive 就不会撞上还在启动的 Worker。
        let mut spawned = Vec::new();
        for i in 0..4 {
            let req = format!("r_run_{i}");
            hub.handle(Msg::ScheduleRun { req: req.clone(), id: "s_new".into() }).await;
            let msgs = messages(&hub);
            let run = msgs
                .iter()
                .find(|m| m["type"] == "schedule.list" && m["req"] == req)
                .expect("每次手动触发都应回任务列表");
            let worker = run["schedules"][0]["last_worker"].as_str().expect("new 模式应开新 Worker").to_string();
            let wait_id = worker.clone();
            wait_until(&hub, "这一轮跑完", move |m| {
                m.iter().any(|x| x["type"] == "worker.state" && x["worker"] == wait_id && x["state"] == "idle")
            })
            .await;
            spawned.push(worker);
        }

        // 第 4 次触发把最早的归档掉，留下最近 3 个。
        let first = spawned[0].clone();
        let wait_id = first.clone();
        wait_until(&hub, "最早的 Worker 被自动归档", move |m| {
            m.iter().any(|x| x["type"] == "worker.state" && x["worker"] == wait_id && x["state"] == "archived")
        })
        .await;

        let rows = hub.ctx.store.load_workers().unwrap();
        let mut mine: Vec<_> = rows.iter().filter(|w| w.schedule.as_deref() == Some("s_new")).collect();
        mine.sort_by(|a, b| a.sort.cmp(&b.sort).then_with(|| a.id.cmp(&b.id)));
        let active: Vec<_> = mine.iter().filter(|w| w.state != WorkerState::Archived).map(|w| w.id.as_str()).collect();
        assert_eq!(active.len(), 3, "new 模式只保留最近 keep 个未归档 Worker");
        assert_eq!(active, spawned[1..].iter().map(String::as_str).collect::<Vec<_>>());
        let oldest = mine.iter().find(|w| w.id == spawned[0]).expect("最早的 Worker 行还在");
        assert_eq!(oldest.state, WorkerState::Archived);
    }

    /// `same` 模式：`schedule.set` 不带 worker 时立刻建一个任务标题的默认 Worker（idle、无 session、不起进程），
    /// `schedule.list` 带回它的 id，之后两次触发都发到它。
    #[tokio::test]
    async fn schedule_same_mode_creates_and_reuses_default_worker() {
        use nion_agent_protocol::{Schedule, ScheduleMode, Trigger};
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().canonicalize().unwrap();
        let hub = hub_with_fake(dir.path(), &root);
        hub.handle(Msg::ScheduleSet {
            req: "r_set".into(),
            schedule: Schedule {
                id: "s_same".into(),
                title: "晨报".into(),
                agent: "fake".into(),
                cwd: root.to_string_lossy().into_owned(),
                prompt: "hi".into(),
                trigger: Trigger::Cron { expr: "0 9 * * *".into() },
                enabled: true,
                worker: None,
                mode: ScheduleMode::Same,
                keep: 3,
            },
        })
        .await;

        let msgs = messages(&hub);
        let list = msgs
            .iter()
            .find(|m| m["type"] == "schedule.list" && m["req"] == "r_set")
            .expect("schedule.set 应回任务列表");
        let default = list["schedules"][0]["worker"].as_str().expect("same 模式必须带回默认 Worker").to_string();
        assert_eq!(list["schedules"][0]["mode"], "same");
        assert_eq!(list["schedules"][0]["keep"], 3);
        let state = msgs
            .iter()
            .find(|m| m["type"] == "worker.state" && m["worker"] == default)
            .expect("默认 Worker 要立刻发一条 worker.state");
        assert_eq!(state["state"], "idle");
        assert_eq!(state["schedule"], "s_same");
        assert_eq!(state["title"], "晨报");
        assert!(state["session_id"].is_null(), "默认 Worker 只是空行，不建会话");

        // 两次触发都落到同一个 Worker：用 user 块计数确认 prompt 真的发了两次。
        for round in 1usize..=2 {
            let req = format!("r_run_{round}");
            hub.handle(Msg::ScheduleRun { req: req.clone(), id: "s_same".into() }).await;
            let msgs = messages(&hub);
            let run = msgs
                .iter()
                .find(|m| m["type"] == "schedule.list" && m["req"] == req)
                .expect("手动触发应回任务列表");
            assert_eq!(run["schedules"][0]["last_worker"], default);
            let wait_id = default.clone();
            wait_until(&hub, "默认 Worker 收到这一轮的 prompt", move |m| {
                m.iter()
                    .filter(|x| {
                        x["type"] == "worker.event"
                            && x["worker"] == wait_id
                            && x["kind"] == "user"
                            && x["text"] == "hi"
                    })
                    .count()
                    >= round
            })
            .await;
        }
        // 第一次触发时才拉起进程并 session/new。
        let row = hub.ctx.store.load_worker(&default).unwrap().expect("默认 Worker 行还在");
        assert!(row.session_id.is_some());
    }

    /// `same` 模式用空 worker 再次 `set`（比如只改标题）：沿用旧任务还在的默认 Worker，
    /// workers 表里属于这条任务的行仍只有 1 条、`schedule.list` 的 worker 不变；
    /// 只有旧 Worker 被删掉后才新建一个。
    #[tokio::test]
    async fn schedule_same_mode_reuses_existing_default_worker() {
        use nion_agent_protocol::{Schedule, ScheduleMode, Trigger};
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().canonicalize().unwrap();
        let hub = hub_with_fake(dir.path(), &root);
        let base = Schedule {
            id: "s_reuse".into(),
            title: "晨报".into(),
            agent: "fake".into(),
            cwd: root.to_string_lossy().into_owned(),
            prompt: "hi".into(),
            trigger: Trigger::Cron { expr: "0 9 * * *".into() },
            enabled: true,
            worker: None,
            mode: ScheduleMode::Same,
            keep: 3,
        };
        hub.handle(Msg::ScheduleSet { req: "r1".into(), schedule: base.clone() }).await;
        let msgs = messages(&hub);
        let first = msgs
            .iter()
            .find(|m| m["type"] == "schedule.list" && m["req"] == "r1")
            .unwrap()["schedules"][0]["worker"]
            .as_str()
            .expect("第一次 set 应建默认 Worker")
            .to_string();

        // 第二次 set：worker 仍为空，只改标题 —— 必须沿用同一个 Worker。
        hub.handle(Msg::ScheduleSet {
            req: "r2".into(),
            schedule: Schedule { title: "晨报（改）".into(), ..base.clone() },
        })
        .await;
        let msgs = messages(&hub);
        let second = msgs
            .iter()
            .find(|m| m["type"] == "schedule.list" && m["req"] == "r2")
            .expect("第二次 set 应回任务列表");
        assert_eq!(second["schedules"][0]["worker"], first, "worker 留空时必须沿用旧默认 Worker");
        assert_eq!(second["schedules"][0]["title"], "晨报（改）");
        let rows: Vec<_> =
            hub.ctx.store.load_workers().unwrap().into_iter().filter(|w| w.schedule.as_deref() == Some("s_reuse")).collect();
        assert_eq!(rows.len(), 1, "重复 set 不能多建默认 Worker");
        assert_eq!(rows[0].id, first);

        // 默认 Worker 被删掉（用户在手机上删了它）后再 set：这次才新建。
        hub.ctx.store.delete_worker(&first).unwrap();
        hub.handle(Msg::ScheduleSet { req: "r3".into(), schedule: base }).await;
        let msgs = messages(&hub);
        let third = msgs
            .iter()
            .find(|m| m["type"] == "schedule.list" && m["req"] == "r3")
            .unwrap()["schedules"][0]["worker"]
            .as_str()
            .expect("旧 Worker 已删时应新建默认 Worker")
            .to_string();
        assert_ne!(third, first);
        let rows = hub.ctx.store.load_workers().unwrap();
        let mine: Vec<_> = rows.iter().filter(|w| w.schedule.as_deref() == Some("s_reuse")).collect();
        assert_eq!(mine.len(), 1);
        assert_eq!(mine[0].id, third);
    }

    /// `keep` 只接受 1..=50，越界在 `schedule.set` 就回 `bad_request`，不会落库。
    #[tokio::test]
    async fn schedule_keep_out_of_range_is_bad_request() {
        use nion_agent_protocol::{Schedule, ScheduleMode, Trigger};
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().canonicalize().unwrap();
        let hub = hub_with_fake(dir.path(), &root);
        let schedule = Schedule {
            id: "s_keep".into(),
            title: "巡检".into(),
            agent: "fake".into(),
            cwd: root.to_string_lossy().into_owned(),
            prompt: "hi".into(),
            trigger: Trigger::Cron { expr: "0 9 * * *".into() },
            enabled: true,
            worker: None,
            mode: ScheduleMode::New,
            keep: 3,
        };
        for (req, keep) in [("r_zero", 0u32), ("r_big", 51u32)] {
            hub.handle(Msg::ScheduleSet { req: req.into(), schedule: Schedule { keep, ..schedule.clone() } }).await;
            let msgs = messages(&hub);
            let error = msgs
                .iter()
                .find(|m| m["type"] == "op.error" && m["req"] == req)
                .expect("keep 越界必须回 op.error");
            assert_eq!(error["code"], "bad_request");
        }
        assert!(hub.ctx.store.load_schedules().unwrap().is_empty(), "校验失败不落库");
    }

    /// 模拟 daemon 重启后留下的 Worker 行。
    fn save_old_worker(hub: &Hub, root: &std::path::Path) {
        hub.ctx
            .store
            .save_worker(&WorkerRow {
                id: "w_old".into(),
                agent: "fake".into(),
                cwd: root.to_string_lossy().into_owned(),
                title: "旧的".into(),
                state: WorkerState::Idle,
                session_id: Some("s1".into()),
                queue: Vec::new(),
                needs_reload: true,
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
    }

    /// daemon 重启后 `worker.send` 会重新拉起进程并 `session/load`，这一轮照常跑完。
    #[tokio::test]
    async fn restart_resumes_session_when_agent_supports_load() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake_mode(dir.path(), &root, "load");
        stub_probe(&hub, true);
        save_old_worker(&hub, &root);

        hub.handle(Msg::WorkerSend { worker: "w_old".into(), text: "继续".into(), images: Vec::new() }).await;
        let msgs = wait_until(&hub, "idle", |m| {
            m.iter().any(|x| x["type"] == "worker.state" && x["state"] == "idle")
        })
        .await;

        // 恢复会话前先有一条 system 事件，然后是 user 块和 agent 文本。
        assert!(msgs.iter().any(|m| m["kind"] == "system" && m["text"] == "已恢复上次的会话"));
        assert!(msgs.iter().any(|m| m["kind"] == "agent" && m["text"] == "你好，我是假 agent"));
    }

    /// agent 不支持 `session/load` 时，重启后的 Worker 直接 failed。
    #[tokio::test]
    async fn restart_fails_when_agent_cannot_load() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake_mode(dir.path(), &root, "ok");
        stub_probe(&hub, false);
        save_old_worker(&hub, &root);

        hub.handle(Msg::WorkerSend { worker: "w_old".into(), text: "继续".into(), images: Vec::new() }).await;
        let msgs = wait_until(&hub, "failed", |m| {
            m.iter().any(|x| x["type"] == "worker.state" && x["state"] == "failed")
        })
        .await;
        let failed = msgs
            .iter()
            .find(|m| m["type"] == "worker.state" && m["state"] == "failed")
            .expect("不支持恢复会话必须 failed");
        assert_eq!(failed["detail"], "daemon 重启，agent 不支持恢复会话");
        assert_eq!(
            hub.ctx.store.load_worker("w_old").unwrap().unwrap().state,
            WorkerState::Failed
        );
    }

    /// 对没有活着的运行时的 Worker 发 `worker.archive`：直接落成 archived 并写归档时间。
    #[tokio::test]
    async fn archive_without_runtime_marks_archived() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        save_old_worker(&hub, &root);

        hub.handle(Msg::WorkerArchive { worker: "w_old".into() }).await;
        let msgs = messages(&hub);
        let state = msgs
            .iter()
            .find(|m| m["type"] == "worker.state" && m["state"] == "archived")
            .expect("应回 archived");
        assert!(state["archived_at"].is_i64(), "{state}");
        let row = hub.ctx.store.load_worker("w_old").unwrap().unwrap();
        assert_eq!(row.state, WorkerState::Archived);
        assert!(row.archived_at.is_some());
    }

    /// `device.info` 的设备字段来自配置，只带可用的 agent；没有识别结果时列表为空。
    #[tokio::test]
    async fn device_info_reports_config_and_ready_agents() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        hub.ctx.emit(&hub.device_info());

        let msgs = messages(&hub);
        let info = msgs
            .iter()
            .find(|m| m["type"] == "device.info")
            .expect("应发 device.info");
        assert_eq!(info["os"], os_name());
        assert_eq!(info["roots"][0], root.to_string_lossy().as_ref());
        assert_eq!(info["tags"].as_array().unwrap().len(), 0);
        assert_eq!(info["name"], "测试");
        assert!(!info["home"].as_str().unwrap().is_empty());
        assert!(!info["daemon_version"].as_str().unwrap().is_empty());
        let fake = &info["agents"][0];
        assert_eq!(fake["id"], "fake");
        assert_eq!(fake["ready"], true);
        assert_eq!(fake["version"], "0.0.1");

        // 不可用的 agent 不上报（手机只看到真能用的）。
        hub.set_probe_for_test(AgentProbe {
            info: AgentInfo {
                id: "fake".into(),
                name: "fake".into(),
                version: None,
                icon: None,
                ready: false,
                note: Some("未找到命令 omp".into()),
                sessions: false,
            },
            load_session: false,
        });
        let info = hub.device_info();
        assert!(matches!(info, Msg::DeviceInfo { agents, .. } if agents.is_empty()));
    }

    /// 真走一遍探测（假 agent 的 initialize 成功）：只有成功的 agent 会出现在 device.info 里。
    ///
    /// 这条同时守住“探测后仍持有探测缓存锁”的死锁回归：真死锁时这里会超时变红。
    #[tokio::test]
    async fn report_device_probes_and_reports_only_ready_agents() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        hub.clear_probes_for_test();

        tokio::time::timeout(std::time::Duration::from_secs(30), hub.report_device(false))
            .await
            .expect("探测路径死锁了");

        let msgs = messages(&hub);
        let info = msgs
            .iter()
            .find(|m| m["type"] == "device.info")
            .expect("探测完必须上报 device.info");
        let agents = info["agents"].as_array().unwrap();
        assert_eq!(agents.len(), 1, "{info}");
        assert_eq!(agents[0]["id"], "fake");
        assert_eq!(agents[0]["version"], "0.0.1");
    }

    /// 还没配对时发件箱不该攒任何东西（没有收件人，攒着只会无限增长）。
    #[tokio::test]
    async fn nothing_is_queued_without_trust() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        hub.ctx.store.clear_trust().unwrap();
        hub.ctx.emit(&hub.device_info());
        assert!(messages(&hub).is_empty());
    }

    /// 手机下发 `mesh.policy.set` 后 `device.info` 立刻带新策略；解除配对后回到默认值。
    #[tokio::test]
    async fn policy_set_shows_up_in_device_info_until_unpair() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);

        // 新配对设备的默认值：只开放 roots，写和执行要确认。
        let Msg::DeviceInfo { policy, .. } = hub.device_info() else { panic!("必须是 device.info") };
        assert_eq!(policy, Policy::default());

        hub.handle(Msg::MeshPolicySet { scope: Scope::All, approve: Approve::Auto, spawn: SpawnApproval::Never }).await;
        let msgs = wait_until(&hub, "带新策略的 device.info", |msgs| {
            msgs.iter().any(|m| m["type"] == "device.info" && m["policy"]["scope"] == "all")
        })
        .await;
        let info = msgs.iter().rev().find(|m| m["type"] == "device.info").unwrap();
        assert_eq!(info["policy"]["scope"], "all");
        assert_eq!(info["policy"]["approve"], "auto");

        // 解除配对：策略回到默认值，不能留着上一个手机放开的口子。
        hub.ctx.store.clear_trust().unwrap();
        let Msg::DeviceInfo { policy, .. } = hub.device_info() else { panic!("必须是 device.info") };
        assert_eq!(policy, Policy::default());
    }

    /// 手机下发 `device.config.set`：写回 `config.toml`（relay 不变），`device.info` 立刻用新值。
    #[tokio::test]
    async fn config_set_writes_config_file_and_updates_device_info() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("root");
        let new_root = dir.path().join("new_root");
        std::fs::create_dir_all(&root).unwrap();
        std::fs::create_dir_all(&new_root).unwrap();
        // `Config::save` 会真的写文件：把配置目录指到临时目录。
        crate::config::set_dir_for_test(dir.path().join("cfg"));
        let hub = hub_with_fake(dir.path(), &root);
        // agents 不变就不会触发重新识别（这里不联网、不起真进程）。
        let agents: Vec<nion_agent_protocol::AgentOverride> =
            hub.ctx.cfg().agents.into_iter().map(Into::into).collect();

        hub.handle(Msg::DeviceConfigSet {
            name: "新名字".into(),
            tags: vec!["NDP".into()],
            roots: vec![new_root.to_string_lossy().into_owned()],
            agents,
        })
        .await;

        let loaded = Config::load().unwrap();
        assert_eq!(loaded.name, "新名字");
        assert_eq!(loaded.tags, vec!["NDP".to_string()]);
        assert_eq!(loaded.roots, vec![new_root.to_string_lossy().into_owned()]);
        assert_eq!(loaded.relay, "http://127.0.0.1:9", "relay 不该被手机改掉");
        assert_eq!(loaded.agents.len(), 1);
        assert_eq!(loaded.agents[0].id, "fake");
        assert_eq!(loaded.agents[0].name.as_deref(), Some("fake"));

        let Msg::DeviceInfo { name, roots, agent_overrides, .. } = hub.device_info() else {
            panic!("必须是 device.info")
        };
        assert_eq!(name, "新名字");
        assert_eq!(roots, vec![new_root.to_string_lossy().into_owned()]);
        assert_eq!(agent_overrides.len(), 1);
        assert_eq!(agent_overrides[0].id, "fake");
    }

    /// 发件箱里的（收件人, 业务消息）。
    fn outbox(hub: &Hub) -> Vec<(Option<String>, serde_json::Value)> {
        hub.ctx
            .store
            .pending_out(0, 10_000)
            .unwrap()
            .into_iter()
            .map(|(_, to, payload)| (to, serde_json::from_str(&payload).unwrap()))
            .collect()
    }

    /// 等到发件箱里出现满足条件的消息（最多 10 秒），返回它的收件人与内容。
    async fn wait_outbox(
        hub: &Hub,
        what: &str,
        pred: impl Fn(Option<&str>, &serde_json::Value) -> bool,
    ) -> (Option<String>, serde_json::Value) {
        for _ in 0..500 {
            for (to, msg) in outbox(hub) {
                if pred(to.as_deref(), &msg) {
                    return (to, msg);
                }
            }
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        }
        panic!("等待「{what}」超时，发件箱：{:#?}", outbox(hub));
    }

    /// 名单只认信任手机签的、而且 `issued_at` 必须比已存的更新；重新配对清空名单。
    #[tokio::test]
    async fn roster_takes_only_newer_from_the_trusted_user() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        let user = PeerIdentity::generate(Role::User);
        let peer = PeerIdentity::generate(Role::Device);
        hub.ctx
            .store
            .set_trust(&Trust { user_id: user.id(), user_box_pub: user.box_pub() })
            .unwrap();
        let payload = |signer: &PeerIdentity, issued_at: i64| RosterPayload {
            v: 1,
            user: signer.id(),
            user_sign_pub: signer.sign_pub(),
            issued_at,
            devices: vec![RosterDevice {
                id: peer.id(),
                name: "vps".into(),
                os: "linux".into(),
                sign_pub: peer.sign_pub(),
                box_pub: peer.box_pub(),
                box_sig: peer.box_sig(),
            }],
        };
        let stored_at = |hub: &Hub| hub.ctx.store.roster().unwrap().unwrap().issued_at;

        hub.handle(Msg::MeshRoster { roster: user.sign_roster(&payload(&user, 2_000)) }).await;
        assert_eq!(stored_at(&hub), 2_000);

        // 旧名单（比如重放）不能把新名单顶掉。
        hub.handle(Msg::MeshRoster { roster: user.sign_roster(&payload(&user, 1_000)) }).await;
        assert_eq!(stored_at(&hub), 2_000);

        // 别的 user 签的名单整份丢弃。
        let other = PeerIdentity::generate(Role::User);
        hub.handle(Msg::MeshRoster { roster: other.sign_roster(&payload(&other, 3_000)) }).await;
        assert_eq!(stored_at(&hub), 2_000);

        // 重新配对（替换信任）清空上一个手机签的名单。
        hub.ctx
            .store
            .set_trust(&Trust { user_id: other.id(), user_box_pub: other.box_pub() })
            .unwrap();
        assert!(hub.ctx.store.roster().unwrap().is_none());
    }

    /// 别的设备 `agent.ask`：开出的 Worker 带 origin 上报手机，结果回给发起方；`worker` 续一轮；
    /// 不是 `agent.ask` 开的 Worker 续聊是 `bad_request`。
    #[tokio::test]
    async fn peer_ask_spawns_worker_with_origin_and_returns_text() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        hub.ctx
            .store
            .set_policy(&Policy { scope: Scope::All, approve: Approve::Auto, spawn: SpawnApproval::Never })
            .unwrap();
        let via = Via { worker: "w_caller".into(), agent: "fake".into(), title: "调用方".into() };
        let ask = |req: &str, worker: Option<String>, prompt: &str| Msg::AgentAsk {
            req: req.into(),
            agent: "fake".into(),
            cwd: None,
            prompt: prompt.into(),
            title: "远程".into(),
            worker,
            via: via.clone(),
            depth: 1,
            keep: true,
        };

        hub.handle_device("d_peer".into(), ask("r_1", None, "你好")).await;
        let (to, result) = wait_outbox(&hub, "第一条 ask_result", |_, m| {
            m["type"] == "agent.ask_result" && m["req"] == "r_1"
        })
        .await;
        assert_eq!(to.as_deref(), Some("d_peer"), "结果必须回给发起的设备");
        assert_eq!(result["state"], "idle");
        assert!(result["text"].as_str().unwrap().contains("假 agent"), "{result}");
        let worker = result["worker"].as_str().unwrap().to_string();
        assert!(worker.starts_with("w_"), "{worker}");

        let (_, state) = wait_outbox(&hub, "带 origin 的 worker.state", |to, m| {
            to == Some("u_test") && m["type"] == "worker.state" && m["worker"] == worker.as_str()
        })
        .await;
        assert_eq!(state["origin"]["device"], "d_peer");
        assert_eq!(state["origin"]["worker"], "w_caller");

        // 续一轮：同一个 Worker，结果按新的 req 回给发起方。
        hub.handle_device("d_peer".into(), ask("r_2", Some(worker.clone()), "再说一句")).await;
        let (_, second) = wait_outbox(&hub, "第二条 ask_result", |_, m| {
            m["type"] == "agent.ask_result" && m["req"] == "r_2"
        })
        .await;
        assert_eq!(second["worker"], worker.as_str());
        assert_eq!(second["state"], "idle");

        // 手机开的 Worker（没有 origin）不能经 agent.ask 续聊。
        hub.ctx
            .store
            .save_worker(&WorkerRow {
                id: "w_phone".into(),
                agent: "fake".into(),
                cwd: root.to_string_lossy().into_owned(),
                title: "手机开的".into(),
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
        hub.handle_device("d_peer".into(), ask("r_3", Some("w_phone".into()), "接着聊")).await;
        let (to, error) = wait_outbox(&hub, "bad_request", |_, m| {
            m["type"] == "op.error" && m["req"] == "r_3"
        })
        .await;
        assert_eq!(to.as_deref(), Some("d_peer"));
        assert_eq!(error["code"], "bad_request", "{error}");
    }
    /// 直接落一行 Worker（带层级字段），不起进程；`parent` 非空时 parent_device 记成本机。
    fn save_hub_row(hub: &Hub, id: &str, parent: Option<&str>, depth: u32, keep: bool, sort: i64) {
        hub.ctx
            .store
            .save_worker(&WorkerRow {
                id: id.into(),
                agent: "fake".into(),
                cwd: hub.ctx.cfg().roots[0].clone(),
                title: id.into(),
                state: WorkerState::Idle,
                session_id: None,
                queue: Vec::new(),
                needs_reload: false,
                detail: None,
                origin: None,
                schedule: None,
                replay: false,
                parent: parent.map(str::to_string),
                parent_device: parent.map(|_| hub.ctx.identity.id()),
                depth,
                keep,
                sort,
                archived_at: None,
            })
            .unwrap();
    }

    /// 归档父 Worker：本机全部子孙一起归档（写 archived_at），挂着的 agent.ask 回 archived。
    #[tokio::test]
    async fn archive_cascades_to_descendants_and_fails_pending_asks() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        save_hub_row(&hub, "w_root", None, 0, true, 0);
        save_hub_row(&hub, "w_c1", Some("w_root"), 1, true, 0);
        save_hub_row(&hub, "w_c2", Some("w_root"), 1, true, 10);
        save_hub_row(&hub, "w_g1", Some("w_c1"), 2, true, 0);
        // 孙 Worker 上还挂着一轮没回报的 agent.ask
        hub.ctx.add_ask("w_g1", "r_g".into(), "u_test".into());

        hub.handle(Msg::WorkerArchive { worker: "w_root".into() }).await;

        for id in ["w_root", "w_c1", "w_c2", "w_g1"] {
            let row = hub.ctx.store.load_worker(id).unwrap().unwrap();
            assert_eq!(row.state, WorkerState::Archived, "{id} 必须跟着归档");
            assert!(row.archived_at.is_some(), "{id} 要写归档时间");
        }
        let msgs = messages(&hub);
        for id in ["w_root", "w_c1", "w_c2", "w_g1"] {
            assert!(
                msgs.iter().any(|m| m["type"] == "worker.state" && m["worker"] == id && m["state"] == "archived"),
                "{id} 要发一条 archived：{msgs:#?}"
            );
        }
        let result = msgs
            .iter()
            .find(|m| m["type"] == "agent.ask_result" && m["req"] == "r_g")
            .expect("挂着的 agent.ask 必须回结果");
        assert_eq!(result["state"], "archived");
    }

    /// 删除：连子孙一起删行，每个回一条 worker.deleted；不存在的 id 也回。
    #[tokio::test]
    async fn delete_removes_rows_and_reports_deleted() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        save_hub_row(&hub, "w_root", None, 0, true, 0);
        save_hub_row(&hub, "w_c1", Some("w_root"), 1, true, 0);

        hub.handle(Msg::WorkerDelete { worker: "w_root".into() }).await;
        assert!(hub.ctx.store.load_worker("w_root").unwrap().is_none());
        assert!(hub.ctx.store.load_worker("w_c1").unwrap().is_none());
        let msgs = messages(&hub);
        for id in ["w_root", "w_c1"] {
            assert!(
                msgs.iter().any(|m| m["type"] == "worker.deleted" && m["worker"] == id),
                "{id} 要发 worker.deleted：{msgs:#?}"
            );
        }

        // 手机离线时留下的记录：不存在的 id 也要回 deleted，手机才清得掉。
        hub.handle(Msg::WorkerDelete { worker: "w_nope".into() }).await;
        assert!(messages(&hub)
            .iter()
            .any(|m| m["type"] == "worker.deleted" && m["worker"] == "w_nope"));
    }

    /// 排序：列出的 id 里有不是这个父级的，整条忽略；合法时重写 sort 并发状态。
    #[tokio::test]
    async fn reorder_ignores_foreign_parent_and_rewrites_sort() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        save_hub_row(&hub, "w_root", None, 0, true, 0);
        save_hub_row(&hub, "w_a", Some("w_root"), 1, true, 0);
        save_hub_row(&hub, "w_b", Some("w_root"), 1, true, 10);
        save_hub_row(&hub, "w_x", None, 0, true, 10);
        let sort_of = |id: &str| hub.ctx.store.load_worker(id).unwrap().unwrap().sort;

        // w_x 是顶层，不属于 w_root：整条忽略，顺序不动。
        hub.handle(Msg::WorkerReorder { parent: Some("w_root".into()), workers: vec!["w_b".into(), "w_x".into()] })
            .await;
        assert_eq!((sort_of("w_a"), sort_of("w_b")), (0, 10), "跨父级的 reorder 必须整条忽略");

        hub.handle(Msg::WorkerReorder { parent: Some("w_root".into()), workers: vec!["w_b".into(), "w_a".into()] })
            .await;
        assert_eq!((sort_of("w_b"), sort_of("w_a")), (0, 10));
        assert!(messages(&hub)
            .iter()
            .any(|m| m["type"] == "worker.state" && m["worker"] == "w_b"));
    }

    /// agent.ask 算出来的层级超过 2：新 Worker 不开，回 bad_request。
    #[tokio::test]
    async fn ask_beyond_depth_two_is_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        let via = Via { worker: "w_p2".into(), agent: "fake".into(), title: "第 3 层".into() };
        hub.handle_device(
            "d_peer".into(),
            Msg::AgentAsk {
                req: "r_deep".into(),
                agent: "fake".into(),
                cwd: None,
                prompt: "再派一个".into(),
                title: "再派一个".into(),
                worker: None,
                via,
                depth: 3,
                keep: true,
            },
        )
        .await;
        let (to, error) = wait_outbox(&hub, "depth 超限的 op.error", |_, m| {
            m["type"] == "op.error" && m["req"] == "r_deep"
        })
        .await;
        assert_eq!(to.as_deref(), Some("d_peer"));
        assert_eq!(error["code"], "bad_request", "{error}");
        assert!(hub.ctx.store.load_workers().unwrap().is_empty(), "被拒的派生不该开 Worker");
    }

    /// keep=false 的一次性子 Worker：这一轮结果交回后自动归档，父不动。
    #[tokio::test]
    async fn one_shot_child_archives_after_turn() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let hub = hub_with_fake(dir.path(), &root);
        save_hub_row(&hub, "w_parent", None, 0, true, 0);
        hub.local_ask(Msg::AgentAsk {
            req: "r_shot".into(),
            agent: "fake".into(),
            cwd: None,
            prompt: "一次性任务".into(),
            title: "一次性".into(),
            worker: None,
            via: Via { worker: "w_parent".into(), agent: "fake".into(), title: "父".into() },
            depth: 1,
            keep: false,
        })
        .await
        .unwrap();

        let mut child = String::new();
        for _ in 0..500 {
            if let Ok(rows) = hub.ctx.store.load_workers() {
                if let Some(row) = rows.iter().find(|w| w.parent.as_deref() == Some("w_parent")) {
                    child = row.id.clone();
                    if row.state == WorkerState::Archived {
                        break;
                    }
                }
            }
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        }
        assert!(!child.is_empty(), "子 Worker 没开出来");
        let row = hub.ctx.store.load_worker(&child).unwrap().unwrap();
        assert_eq!(row.state, WorkerState::Archived, "keep=false 交回结果后要自动归档");
        assert_eq!(row.depth, 1);
        assert_eq!(row.parent.as_deref(), Some("w_parent"));
        assert_eq!(
            hub.ctx.store.load_worker("w_parent").unwrap().unwrap().state,
            WorkerState::Idle,
            "归档子 Worker 不能连累父"
        );
    }

}

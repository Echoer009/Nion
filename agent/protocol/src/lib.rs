//! Nion Super Agent 线协议 v2 类型（见 docs/super-agent/protocol.md）。
//!
//! relay 只用 HTTP 类型和 [`ClientFrame`] / [`ServerFrame`] 信封；业务消息 [`Msg`] 在密文里，由端点解析。
//! 密码学在 [`crypto`]。

pub mod crypto;

use serde::{Deserialize, Serialize};

/// 协议版本，随 `/v2` 前缀一起变化。
pub const PROTOCOL_VERSION: u32 = 2;

/// 单帧上限（字节）。
pub const MAX_FRAME_BYTES: usize = 1024 * 1024;

/// 每个 user 最多绑定的设备数。
pub const MAX_DEVICES_PER_USER: usize = 10;

/// 签名时间戳允许的最大偏差（毫秒）。
pub const MAX_CLOCK_SKEW_MS: i64 = 5 * 60 * 1000;

/// 配对 offer 的有效期（毫秒）。
pub const PAIR_OFFER_TTL_MS: i64 = 10 * 60 * 1000;

/// Team 邀请的有效期（毫秒）。
pub const TEAM_INVITE_TTL_MS: i64 = 7 * 24 * 60 * 60 * 1000;

/// 关闭码：设备已被删除或转移。
pub const CLOSE_DEVICE_REMOVED: u16 = 4403;
/// 关闭码：被同身份的新连接顶掉。
pub const CLOSE_REPLACED: u16 = 4409;

// ---------------------------------------------------------------- HTTP

/// 错误响应体 `{"error":"<code>"}`。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ApiError {
    pub error: String,
}

/// `GET /v2/health`。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Health {
    pub ok: bool,
    pub version: String,
    /// 是否配置了 nion-auth 公钥（决定 App 是否显示 Team）
    pub login: bool,
}

/// `PUT /v2/me` 请求体。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PutMe {
    pub box_pub: String,
    pub box_sig: String,
}

/// 已登录账号。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Account {
    pub id: String,
    /// `email` / `discord`
    pub provider: String,
    pub display: String,
}

/// `GET /v2/me` / `PUT /v2/me` 响应。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Me {
    pub id: String,
    pub role: crypto::Role,
    pub box_pub: Option<String>,
    pub account: Option<Account>,
}

/// `POST /v2/pair/offer` 响应。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PairOffer {
    pub pair_id: String,
    pub expires_at: i64,
}

/// `POST /v2/pair/claim` 请求体。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PairClaim {
    pub pair_id: String,
}

/// 设备摘要（user 看到的设备列表项）。名字、系统等都在密文的 `device.info` 里。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DeviceSummary {
    pub id: String,
    pub sign_pub: String,
    pub box_pub: String,
    pub box_sig: String,
    pub online: bool,
    pub last_seen: Option<i64>,
    pub paired_at: i64,
}

/// `POST /v2/pair/claim` 响应。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Claimed {
    pub device: DeviceSummary,
}

/// `GET /v2/devices` 响应。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Devices {
    pub devices: Vec<DeviceSummary>,
}

/// `POST /v2/login/redeem` 请求体。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Redeem {
    pub assertion: String,
}

/// `POST /v2/login/redeem` 响应。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Redeemed {
    pub account: Account,
}

/// Team 里的角色。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TeamRole {
    Owner,
    Member,
}

/// 调用者视角的 Team。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Team {
    pub id: String,
    pub name: String,
    pub role: TeamRole,
    pub created_at: i64,
}

/// `GET /v2/teams` 响应。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Teams {
    pub teams: Vec<Team>,
}

/// `POST /v2/teams` 请求体。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct NewTeam {
    pub name: String,
}

/// `POST /v2/teams/{id}/invites` 响应。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TeamInvite {
    pub token: String,
    pub url: String,
    pub expires_at: i64,
}

/// `POST /v2/teams/join` 请求体。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct JoinTeam {
    pub token: String,
}

/// Team 成员。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Member {
    pub account_id: String,
    pub display: String,
    pub provider: String,
    pub role: TeamRole,
    pub joined_at: i64,
}

/// `GET /v2/teams/{id}/members` 响应。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Members {
    pub members: Vec<Member>,
}

// ---------------------------------------------------------------- WebSocket

/// 客户端发给 relay 的信封帧。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum ClientFrame {
    /// 发送一条密文给 `to`。`id` 是发送方自增序号（幂等 + AAD）；`box` 只有 `pair.confirm` 带。
    Send {
        id: u64,
        to: String,
        #[serde(default, rename = "box", skip_serializing_if = "Option::is_none")]
        box_pub: Option<String>,
        ciphertext: String,
    },
    /// 累计确认：`seq` 及之前的投递都已处理。
    Ack { seq: u64 },
}

/// relay 发给客户端的信封帧。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum ServerFrame {
    /// 连接成功后的第一帧。user 带设备列表。
    /// `last_id`：relay 已接受的该身份最大发送 id；大于本地计数时，未确认帧要重新编号并重新加密。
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
    /// 投递一条密文。`id` 是发送方 send 帧的 id，用来拼 AAD。
    Deliver {
        seq: u64,
        from: String,
        id: u64,
        at: i64,
        #[serde(default, rename = "box", skip_serializing_if = "Option::is_none")]
        box_pub: Option<String>,
        ciphertext: String,
    },
    /// 队列溢出，丢了 `dropped` 条。占一个 seq，要 ack。
    Gap { seq: u64, dropped: u64 },
    /// 设备上下线（只发给 user）。
    Presence { device: String, online: bool, at: i64 },
}

// ---------------------------------------------------------------- 业务消息（密文里）

/// 一个已识别、可用的 agent。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AgentInfo {
    /// ACP 注册表 id 或内置补充表 id（omp、dsh）
    pub id: String,
    pub name: String,
    pub version: Option<String>,
    pub icon: Option<String>,
    pub ready: bool,
    pub note: Option<String>,
    /// 能列出并接入本机已有会话（`loadSession` + `sessionCapabilities.list`，§7.8）；旧 daemon 不带
    #[serde(default)]
    pub sessions: bool,
}

/// `session.list_result` 的一项：agent 在本机已有的一个会话（§7.8）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SessionInfo {
    pub session_id: String,
    pub cwd: String,
    pub title: Option<String>,
    /// 最后活动时间，Unix 毫秒
    pub updated_at: Option<i64>,
    /// 已经挂成本机的哪个 Worker（活着的）；没挂过是 None
    pub worker: Option<String>,
}

/// 定时任务什么时候跑（§7.9）。按 `kind` 区分；以后的事件触发会是新的 kind。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum Trigger {
    /// 5 段 cron，电脑本地时区
    Cron { expr: String },
    /// 一次性触发时刻，Unix 毫秒
    At { ms: i64 },
}

/// 定时任务每次触发怎么开跑（§7.9）。
///
/// 只有两种语义，手机用 `mode` 字段下发；旧手机不带这个字段时按 [`ScheduleMode::New`] 处理。
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ScheduleMode {
    /// 每次触发开一个新 Worker，只保留最近 `keep` 个未归档的，更早的自动归档。
    #[default]
    New,
    /// 每次触发都发到同一个 Worker（`worker` 指向它；`schedule.set` 时为空会建默认 Worker）。
    Same,
}

/// `keep` 的缺省值：新开的定时任务保留最近 3 个 Worker。
fn default_keep() -> u32 {
    3
}

/// 一条定时任务（手机下发的部分，§7.9）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Schedule {
    /// 手机生成的 `s_<uuid>`
    pub id: String,
    pub title: String,
    pub agent: String,
    pub cwd: String,
    pub prompt: String,
    pub trigger: Trigger,
    pub enabled: bool,
    /// 非空：`same` 模式下每次往这个 Worker 续一轮；`new` 模式下无意义
    #[serde(default)]
    pub worker: Option<String>,
    /// 触发方式；旧手机不带时按 `new`（每次新开 Worker）处理
    #[serde(default)]
    pub mode: ScheduleMode,
    /// `new` 模式保留的最近 Worker 数，范围 1..=50；只对 `new` 有意义
    #[serde(default = "default_keep")]
    pub keep: u32,
}

/// `schedule.list` 的一项：定时任务 + daemon 维护的运行情况。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ScheduleInfo {
    #[serde(flatten)]
    pub schedule: Schedule,
    pub next_run: Option<i64>,
    pub last_run: Option<i64>,
    pub last_worker: Option<String>,
    pub last_error: Option<String>,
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

/// 提问的一个选项。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AskOption {
    pub label: String,
    #[serde(default)]
    pub description: Option<String>,
}

/// 一道题（与伙伴 ask_user 同形）。`options` 为空表示纯文本题。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AskQuestion {
    pub id: String,
    pub question: String,
    pub options: Vec<AskOption>,
    pub multi: bool,
    /// 推荐选项的下标
    #[serde(default)]
    pub recommended: Option<usize>,
}

/// 一道题的回答。`selected` 是选中的 label；两者都空表示跳过。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AskAnswer {
    pub id: String,
    pub selected: Vec<String>,
    #[serde(default)]
    pub custom: Option<String>,
}

/// 设备开放范围（§7.5）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Scope {
    /// 只开放 roots 下的路径
    Roots,
    /// 整台机器
    All,
}

/// 写文件、执行命令是否需要用户确认（§7.5）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Approve {
    Ask,
    Auto,
}

/// 派生子 Worker 前要不要用户确认（§7.5 / §7.10）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SpawnApproval {
    /// 不问
    Never,
    /// 只有子 Worker 跑在别的设备上才问
    CrossDevice,
    /// 每次都问（含本机派生）
    Always,
}

/// 设备权限。新配对设备默认 `roots + ask + 派生不问`。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct Policy {
    pub scope: Scope,
    pub approve: Approve,
    /// 缺省 `never`：旧手机不带这个字段时不打断派生。
    #[serde(default)]
    pub spawn: SpawnApproval,
}

impl Default for Policy {
    /// 默认最保守：只开放 roots，写和执行要确认；派生子 Worker 不额外确认。
    fn default() -> Self {
        Self { scope: Scope::Roots, approve: Approve::Ask, spawn: SpawnApproval::Never }
    }
}

impl Default for SpawnApproval {
    fn default() -> Self {
        Self::Never
    }
}

/// `config.toml` 的一条 `[[agents]]`（`device.config.set` / `device.info.agent_overrides` 里的形状）。
#[derive(Debug, Clone, PartialEq, Default, Serialize, Deserialize)]
pub struct AgentOverride {
    pub id: String,
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub command: Vec<String>,
    #[serde(default)]
    pub env: std::collections::BTreeMap<String, String>,
}

/// 目录项种类。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EntryKind {
    File,
    Dir,
    Link,
    Other,
}

/// `fs.list_result` 的一项。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DirEntry {
    pub name: String,
    pub kind: EntryKind,
    /// 字节；目录为 0
    pub size: u64,
    /// Unix 毫秒
    pub mtime: Option<i64>,
}

/// `op.error` 的错误码（§7.4）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum OpErrorCode {
    OutOfScope,
    NotFound,
    NotDir,
    IsDir,
    TooLarge,
    BadRequest,
    Io,
    /// 用户在手机上拒绝了设备间请求（§7.6）
    Denied,
}

/// 设备间请求的发起者：发起方设备上的哪个 Worker（§7.6）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Via {
    pub worker: String,
    pub agent: String,
    pub title: String,
}

/// `worker.state.origin`：这个 Worker 是哪台设备的哪个 Worker 经 `agent.ask` 开的。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Origin {
    pub device: String,
    pub worker: String,
}

/// `settings.request` 的动作。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SettingsAction {
    List,
    Get,
    Set,
}

/// `agent.ask_result.text` 的上限（字节），超出保留结尾。
pub const ASK_TEXT_MAX: usize = 64 * 1024;

/// `fs.list_result` 最多返回的条数。
pub const FS_LIST_MAX: usize = 2000;
/// `fs.read` / `fs.write` 单块上限（字节，解码后）。
pub const FS_CHUNK_MAX: usize = 512 * 1024;
/// `shell.exec` 超时上限（毫秒）。
pub const EXEC_TIMEOUT_MAX_MS: u64 = 600_000;
/// `shell.exec` stdout / stderr 各自保留的字节数。
pub const EXEC_OUTPUT_MAX: usize = 256 * 1024;

/// Worker 状态。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WorkerState {
    Starting,
    Running,
    Waiting,
    Idle,
    /// 已归档：agent 进程已关，取消归档后可续聊（§7.10）
    Archived,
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

/// 一张图片的引用（手机 → 设备：字节另用 `worker.blob` 分片传；设备回显时只带引用）。
///
/// `blob` 由手机生成（`b_<uuid 去横线>`），同一张图的所有分片共用一个 blob id。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ImageRef {
    pub blob: String,
    /// IANA 媒体类型；手机统一压成 JPEG，所以基本总是 `image/jpeg`
    pub mime: String,
}

/// 业务消息（加密前的明文 JSON）。未知 type 由调用方忽略。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type")]
pub enum Msg {
    // ---- user -> device ----
    #[serde(rename = "pair.confirm")]
    PairConfirm { pair_secret: String, name: String },
    #[serde(rename = "device.refresh")]
    DeviceRefresh,
    #[serde(rename = "device.detect")]
    DeviceDetect,
    /// `parent` 非空时是用户在主 Worker 详情页手动加的子 Worker（§7.10）。
    #[serde(rename = "worker.spawn")]
    WorkerSpawn {
        worker: String,
        agent: String,
        cwd: String,
        title: String,
        prompt: String,
        #[serde(default)]
        parent: Option<String>,
    },
    #[serde(rename = "worker.send")]
    WorkerSend {
        worker: String,
        text: String,
        /// 随这句话一起发的图片（协议 §7.7）；旧 daemon 会忽略这个字段，文字照常送达
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        images: Vec<ImageRef>,
    },
    /// 图片分片（协议 §7.7）：`data` 是原始字节的一段标准 base64，解码后 ≤ 512 KiB。
    /// 分片必须在引用它的 `worker.send` 之前发出；设备按 blob id 重组，重复分片幂等。
    #[serde(rename = "worker.blob")]
    WorkerBlob { worker: String, blob: String, seq: u32, total: u32, mime: String, data: String },
    #[serde(rename = "worker.decide")]
    WorkerDecide { worker: String, request_id: String, option_id: String },
    /// `answers=None` 表示拒绝回答。
    #[serde(rename = "worker.answer")]
    WorkerAnswer { worker: String, request_id: String, answers: Option<Vec<AskAnswer>> },
    #[serde(rename = "worker.cancel")]
    WorkerCancel { worker: String },
    /// 归档它和本机上的全部子孙（§7.10）。
    #[serde(rename = "worker.archive")]
    WorkerArchive { worker: String },
    /// 只取消归档它自己（§7.10）。
    #[serde(rename = "worker.unarchive")]
    WorkerUnarchive { worker: String },
    /// 删除它和本机上的全部子孙（§7.10）。
    #[serde(rename = "worker.delete")]
    WorkerDelete { worker: String },
    /// 同一父级下的新顺序；`parent=None` 表示顶层（§7.10）。
    #[serde(rename = "worker.reorder")]
    WorkerReorder { parent: Option<String>, workers: Vec<String> },
    /// 把 agent 已有的会话挂成 Worker（§7.8）。
    #[serde(rename = "worker.attach")]
    WorkerAttach { worker: String, agent: String, session_id: String, cwd: String, title: String },
    #[serde(rename = "session.list")]
    SessionList {
        req: String,
        agent: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        cwd: Option<String>,
    },
    #[serde(rename = "schedule.set")]
    ScheduleSet { req: String, schedule: Schedule },
    #[serde(rename = "schedule.delete")]
    ScheduleDelete { req: String, id: String },
    #[serde(rename = "schedule.run")]
    ScheduleRun { req: String, id: String },
    #[serde(rename = "fs.list")]
    FsList {
        req: String,
        path: String,
        /// 只有设备间请求带（§7.6）
        #[serde(default, skip_serializing_if = "Option::is_none")]
        via: Option<Via>,
    },
    #[serde(rename = "fs.read")]
    FsRead {
        req: String,
        path: String,
        offset: u64,
        limit: u64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        via: Option<Via>,
    },
    /// `data` 标准 base64；`append=false` 创建或截断。
    #[serde(rename = "fs.write")]
    FsWrite {
        req: String,
        path: String,
        data: String,
        append: bool,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        via: Option<Via>,
    },
    #[serde(rename = "shell.exec")]
    ShellExec {
        req: String,
        cwd: String,
        command: String,
        timeout_ms: u64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        via: Option<Via>,
    },
    #[serde(rename = "mesh.policy.set")]
    MeshPolicySet {
        scope: Scope,
        approve: Approve,
        #[serde(default)]
        spawn: SpawnApproval,
    },
    /// 整体替换 config.toml 的 name / tags / roots / [[agents]]。
    #[serde(rename = "device.config.set")]
    DeviceConfigSet { name: String, tags: Vec<String>, roots: Vec<String>, agents: Vec<AgentOverride> },
    /// 手机签发的设备名单（`crypto::verify_roster` 的输入）。
    #[serde(rename = "mesh.roster")]
    MeshRoster { roster: String },
    #[serde(rename = "mesh.approval.decide")]
    MeshApprovalDecide { approval: String, allow: bool },
    /// `result` 是手机 settings 工具返回的 JSON 对象原样。
    #[serde(rename = "settings.result")]
    SettingsResult { req: String, result: serde_json::Value },

    // ---- device -> device（§7.6）----
    /// `worker` 为空开新 Worker，否则往它续一轮。
    #[serde(rename = "agent.ask")]
    AgentAsk {
        req: String,
        agent: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        cwd: Option<String>,
        prompt: String,
        title: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        worker: Option<String>,
        via: Via,
        /// 子 Worker 的层级：发起方已经算好父 depth + 1（§7.10）。
        depth: u32,
        /// 结果交回后要不要自动归档（§7.10）。
        keep: bool,
    },
    #[serde(rename = "agent.ask_result")]
    AgentAskResult { req: String, worker: String, state: WorkerState, text: String },

    // ---- device -> user ----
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
        /// 旧 daemon 不带，按默认值解析
        #[serde(default)]
        policy: Policy,
        #[serde(default)]
        agent_overrides: Vec<AgentOverride>,
        /// 这台 daemon 收不收图片（协议 §7.7）；旧 daemon 不带按 false 解析
        #[serde(default)]
        image_input: bool,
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
        /// 经 `agent.ask` 开的 Worker 才有（§7.6）
        #[serde(default, skip_serializing_if = "Option::is_none")]
        origin: Option<Origin>,
        /// 定时任务开的 Worker 才有（§7.9）
        #[serde(default, skip_serializing_if = "Option::is_none")]
        schedule: Option<String>,
        /// 父 Worker id；顶层为 null（§7.10）
        #[serde(default)]
        parent: Option<String>,
        /// 父 Worker 所在设备；顶层为 null
        #[serde(default)]
        parent_device: Option<String>,
        /// 0 / 1 / 2
        #[serde(default)]
        depth: u32,
        /// false = 一次性：本轮结果交回后自动归档
        #[serde(default = "default_true")]
        keep: bool,
        /// 同设备同父级内的顺序，小的在前
        #[serde(default)]
        sort: i64,
        /// 归档时间（毫秒），未归档为 null
        #[serde(default, skip_serializing_if = "Option::is_none")]
        archived_at: Option<i64>,
        at: i64,
    },
    /// 这个 Worker 已从设备上删掉（§7.10）。
    #[serde(rename = "worker.deleted")]
    WorkerDeleted { worker: String },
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
        /// user 块的图片引用（协议 §7.7）：只带 blob id 与 mime，不重复传字节
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        images: Vec<ImageRef>,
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
    #[serde(rename = "worker.ask")]
    WorkerAsk { worker: String, request_id: String, questions: Vec<AskQuestion>, at: i64 },
    #[serde(rename = "worker.ask_resolved")]
    WorkerAskResolved { worker: String, request_id: String },
    #[serde(rename = "fs.list_result")]
    FsListResult { req: String, path: String, entries: Vec<DirEntry>, truncated: bool },
    #[serde(rename = "fs.read_result")]
    FsReadResult { req: String, path: String, size: u64, offset: u64, data: String, eof: bool },
    #[serde(rename = "fs.write_result")]
    FsWriteResult { req: String, path: String, size: u64 },
    /// `exit_code=None` 表示超时被杀或被信号终止。
    #[serde(rename = "shell.exec_result")]
    ShellExecResult {
        req: String,
        exit_code: Option<i32>,
        stdout: String,
        stderr: String,
        truncated: bool,
        timed_out: bool,
    },
    #[serde(rename = "op.error")]
    OpError { req: String, code: OpErrorCode, message: String },
    #[serde(rename = "session.list_result")]
    SessionListResult { req: String, agent: String, sessions: Vec<SessionInfo> },
    /// 全部定时任务；回答 `schedule.*` 请求时带 `req`（§7.9）。
    #[serde(rename = "schedule.list")]
    ScheduleList {
        #[serde(default, skip_serializing_if = "Option::is_none")]
        req: Option<String>,
        schedules: Vec<ScheduleInfo>,
    },
    /// `op` 是原请求去掉 `req`、`via`（`fs.write` 的 `data` 换成 `size`）。
    #[serde(rename = "mesh.approval")]
    MeshApproval { approval: String, from: String, via: Via, op: serde_json::Value, at: i64 },
    #[serde(rename = "settings.request")]
    SettingsRequest {
        req: String,
        action: SettingsAction,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        id: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        value: Option<serde_json::Value>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        reason: Option<String>,
        via: Via,
    },
}

/// serde 默认值：一次性标记的默认值是 true（老手机不带 keep 时按可复用处理）。
fn default_true() -> bool {
    true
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
        let f = ClientFrame::Send { id: 1, to: "d_x".into(), box_pub: Some("B".into()), ciphertext: "C".into() };
        assert_eq!(serde_json::to_value(&f).unwrap(), serde_json::json!({"t":"send","id":1,"to":"d_x","box":"B","ciphertext":"C"}));

        let d: ServerFrame = serde_json::from_value(serde_json::json!({
            "t":"deliver","seq":41,"from":"u_x","id":17,"at":5,"ciphertext":"C"
        }))
        .unwrap();
        assert_eq!(d, ServerFrame::Deliver { seq: 41, from: "u_x".into(), id: 17, at: 5, box_pub: None, ciphertext: "C".into() });

        let a = Msg::WorkerAnswer {
            worker: "w_1".into(),
            request_id: "r1".into(),
            answers: Some(vec![AskAnswer { id: "q1".into(), selected: vec!["是".into()], custom: None }]),
        };
        assert_eq!(
            serde_json::to_value(&a).unwrap(),
            serde_json::json!({"type":"worker.answer","worker":"w_1","request_id":"r1","answers":[{"id":"q1","selected":["是"],"custom":null}]})
        );

        let q: Msg = serde_json::from_value(serde_json::json!({
            "type":"worker.ask","worker":"w_1","request_id":"r1","at":1,
            "questions":[{"id":"q1","question":"选哪个","options":[{"label":"A"}],"multi":false}]
        }))
        .unwrap();
        assert!(matches!(q, Msg::WorkerAsk { ref questions, .. } if questions[0].recommended.is_none()));

        let me = Me { id: "u_x".into(), role: crypto::Role::User, box_pub: None, account: None };
        assert_eq!(serde_json::to_value(&me).unwrap(), serde_json::json!({"id":"u_x","role":"user","box_pub":null,"account":null}));

        let p = Msg::MeshPolicySet { scope: Scope::All, approve: Approve::Auto, spawn: SpawnApproval::Never };
        assert_eq!(
            serde_json::to_value(&p).unwrap(),
            serde_json::json!({"type":"mesh.policy.set","scope":"all","approve":"auto","spawn":"never"})
        );
        // 不带 spawn 的旧形状按 never 解析。
        let p: Msg = serde_json::from_value(serde_json::json!({
            "type":"mesh.policy.set","scope":"roots","approve":"ask"
        }))
        .unwrap();
        assert!(matches!(p, Msg::MeshPolicySet { spawn: SpawnApproval::Never, .. }));

        let e = Msg::OpError { req: "r_1".into(), code: OpErrorCode::OutOfScope, message: "m".into() };
        assert_eq!(serde_json::to_value(&e).unwrap(), serde_json::json!({"type":"op.error","req":"r_1","code":"out_of_scope","message":"m"}));

        let x = Msg::ShellExecResult {
            req: "r_2".into(),
            exit_code: None,
            stdout: String::new(),
            stderr: String::new(),
            truncated: false,
            timed_out: true,
        };
        assert_eq!(
            serde_json::to_value(&x).unwrap(),
            serde_json::json!({"type":"shell.exec_result","req":"r_2","exit_code":null,"stdout":"","stderr":"","truncated":false,"timed_out":true})
        );

        // 旧 daemon 的 device.info 没有 policy / agent_overrides，按默认值解析。
        let old: Msg = serde_json::from_value(serde_json::json!({
            "type":"device.info","name":"M","os":"macos","arch":"aarch64","hostname":"h","daemon_version":"0.1.0",
            "home":"/h","roots":[],"tags":[],"agents":[]
        }))
        .unwrap();
        assert!(matches!(old, Msg::DeviceInfo { policy, ref agent_overrides, .. } if policy == Policy::default() && agent_overrides.is_empty()));

        // 手机发出的 fs.* 不带 via；设备间请求带。
        let r: Msg = serde_json::from_value(serde_json::json!({"type":"fs.list","req":"r_1","path":"~"})).unwrap();
        assert!(matches!(r, Msg::FsList { via: None, .. }));
        let via = Via { worker: "w_1".into(), agent: "omp".into(), title: "t".into() };
        let ask = Msg::AgentAsk {
            req: "r_3".into(),
            agent: "opencode".into(),
            cwd: None,
            prompt: "p".into(),
            title: "t".into(),
            worker: None,
            via: via.clone(),
            depth: 1,
            keep: true,
        };
        assert_eq!(
            serde_json::to_value(&ask).unwrap(),
            serde_json::json!({"type":"agent.ask","req":"r_3","agent":"opencode","prompt":"p","title":"t",
                "via":{"worker":"w_1","agent":"omp","title":"t"},"depth":1,"keep":true})
        );
        let s = Msg::SettingsRequest { req: "r_4".into(), action: SettingsAction::List, id: None, value: None, reason: None, via };
        assert_eq!(
            serde_json::to_value(&s).unwrap(),
            serde_json::json!({"type":"settings.request","req":"r_4","action":"list","via":{"worker":"w_1","agent":"omp","title":"t"}})
        );

        // 图片（§7.7）：worker.send 只带引用，字节走 worker.blob 分片。
        let img = ImageRef { blob: "b_1".into(), mime: "image/jpeg".into() };
        let send = Msg::WorkerSend { worker: "w_1".into(), text: "看图".into(), images: vec![img.clone()] };
        assert_eq!(
            serde_json::to_value(&send).unwrap(),
            serde_json::json!({"type":"worker.send","worker":"w_1","text":"看图",
                "images":[{"blob":"b_1","mime":"image/jpeg"}]})
        );
        // 不带图片时线上没有 images 键；旧手机发来的 worker.send 也能解析。
        assert_eq!(
            serde_json::to_value(Msg::WorkerSend { worker: "w_1".into(), text: "文字".into(), images: vec![] }).unwrap(),
            serde_json::json!({"type":"worker.send","worker":"w_1","text":"文字"})
        );
        let plain: Msg = serde_json::from_value(serde_json::json!({"type":"worker.send","worker":"w_1","text":"旧版"})).unwrap();
        assert!(matches!(plain, Msg::WorkerSend { ref text, ref images, .. } if text == "旧版" && images.is_empty()));

        let blob = Msg::WorkerBlob {
            worker: "w_1".into(),
            blob: "b_1".into(),
            seq: 0,
            total: 2,
            mime: "image/jpeg".into(),
            data: "AAAA".into(),
        };
        assert_eq!(
            serde_json::to_value(&blob).unwrap(),
            serde_json::json!({"type":"worker.blob","worker":"w_1","blob":"b_1","seq":0,"total":2,
                "mime":"image/jpeg","data":"AAAA"})
        );

        // user 块回显图片引用；其余 kind 不带 images 键。
        let ev = Msg::WorkerEvent {
            worker: "w_1".into(),
            n: 1,
            block: "u1".into(),
            kind: EventKind::User,
            op: BlockOp::Set,
            text: Some("看图".into()),
            title: None,
            status: None,
            entries: None,
            images: vec![img],
            at: 5,
        };
        assert_eq!(
            serde_json::to_value(&ev).unwrap(),
            serde_json::json!({"type":"worker.event","worker":"w_1","n":1,"block":"u1","kind":"user","op":"set",
                "text":"看图","images":[{"blob":"b_1","mime":"image/jpeg"}],"at":5})
        );
        let old_ev: Msg = serde_json::from_value(serde_json::json!({
            "type":"worker.event","worker":"w_1","n":1,"block":"u1","kind":"user","op":"set","text":"旧","at":5
        }))
        .unwrap();
        assert!(matches!(old_ev, Msg::WorkerEvent { ref images, .. } if images.is_empty()));

        // 旧 daemon 的 device.info 没有 image_input，按 false 解析。
        let old_info: Msg = serde_json::from_value(serde_json::json!({
            "type":"device.info","name":"M","os":"macos","arch":"aarch64","hostname":"h","daemon_version":"0.1.0",
            "home":"/h","roots":[],"tags":[],"agents":[]
        }))
        .unwrap();
        assert!(matches!(old_info, Msg::DeviceInfo { image_input: false, .. }));

        // worker.state 带全层级字段；archived 取代 stopped（§7.10）。
        let state = Msg::WorkerStateMsg {
            worker: "w_1".into(),
            state: WorkerState::Archived,
            agent: "omp".into(),
            cwd: "/r".into(),
            title: "t".into(),
            session_id: None,
            detail: None,
            summary: None,
            origin: None,
            schedule: None,
            parent: Some("w_p".into()),
            parent_device: Some("d_x".into()),
            depth: 1,
            keep: false,
            sort: 10,
            archived_at: Some(7),
            at: 5,
        };
        assert_eq!(
            serde_json::to_value(&state).unwrap(),
            serde_json::json!({"type":"worker.state","worker":"w_1","state":"archived","agent":"omp","cwd":"/r","title":"t",
                "parent":"w_p","parent_device":"d_x","depth":1,"keep":false,"sort":10,"archived_at":7,"at":5})
        );
        // 顶层 Worker 不带 parent / parent_device / archived_at；缺 keep / sort 时按 true / 0 解析。
        let top: Msg = serde_json::from_value(serde_json::json!({
            "type":"worker.state","worker":"w_1","state":"idle","agent":"a","cwd":"/","title":"t","at":1
        }))
        .unwrap();
        assert!(matches!(top, Msg::WorkerStateMsg {
            parent: None, parent_device: None, depth: 0, keep: true, sort: 0, archived_at: None, ..
        }));

        // 归档 / 取消归档 / 删除 / 排序 / 已删除的线上形状。
        let archive = Msg::WorkerArchive { worker: "w_1".into() };
        assert_eq!(
            serde_json::to_value(&archive).unwrap(),
            serde_json::json!({"type":"worker.archive","worker":"w_1"})
        );
        let unarchive = Msg::WorkerUnarchive { worker: "w_1".into() };
        assert_eq!(
            serde_json::to_value(&unarchive).unwrap(),
            serde_json::json!({"type":"worker.unarchive","worker":"w_1"})
        );
        let delete = Msg::WorkerDelete { worker: "w_1".into() };
        assert_eq!(
            serde_json::to_value(&delete).unwrap(),
            serde_json::json!({"type":"worker.delete","worker":"w_1"})
        );
        let reorder = Msg::WorkerReorder { parent: None, workers: vec!["w_1".into(), "w_2".into()] };
        assert_eq!(
            serde_json::to_value(&reorder).unwrap(),
            serde_json::json!({"type":"worker.reorder","parent":null,"workers":["w_1","w_2"]})
        );
        let deleted = Msg::WorkerDeleted { worker: "w_1".into() };
        assert_eq!(
            serde_json::to_value(&deleted).unwrap(),
            serde_json::json!({"type":"worker.deleted","worker":"w_1"})
        );
        // 不带 parent 的 worker.spawn 按顶层解析，序列化时不带 parent 键。
        let spawn: Msg = serde_json::from_value(serde_json::json!({
            "type":"worker.spawn","worker":"w_1","agent":"a","cwd":"/","title":"t","prompt":"p"
        }))
        .unwrap();
        assert!(matches!(spawn, Msg::WorkerSpawn { parent: None, .. }));
        assert_eq!(
            serde_json::to_value(Msg::WorkerSpawn {
                worker: "w_1".into(), agent: "a".into(), cwd: "/".into(), title: "t".into(),
                prompt: "p".into(), parent: None,
            })
            .unwrap(),
            serde_json::json!({"type":"worker.spawn","worker":"w_1","agent":"a","cwd":"/","title":"t","prompt":"p","parent":null})
        );
    }

    /// 定时任务的 mode / keep（§7.9）：旧手机不发这两个字段时按 new / 3 解析；
    /// 新手机显式下发时原样往返。
    #[test]
    fn schedule_mode_and_keep_are_backward_compatible() {
        let old: Msg = serde_json::from_value(serde_json::json!({
            "type":"schedule.set","req":"r_old",
            "schedule":{"id":"s_1","title":"晨报","agent":"a","cwd":"/","prompt":"p",
                        "trigger":{"kind":"cron","expr":"0 9 * * *"},"enabled":true,"worker":"w_1"}
        }))
        .unwrap();
        let Msg::ScheduleSet { schedule, .. } = old else { panic!("应是 schedule.set") };
        assert_eq!(schedule.mode, ScheduleMode::New, "旧手机缺 mode 按 new 解析");
        assert_eq!(schedule.keep, 3, "旧手机缺 keep 按 3 解析");
        assert_eq!(schedule.worker.as_deref(), Some("w_1"));

        let same = Schedule {
            id: "s_2".into(),
            title: "晨报".into(),
            agent: "a".into(),
            cwd: "/".into(),
            prompt: "p".into(),
            trigger: Trigger::Cron { expr: "0 9 * * *".into() },
            enabled: true,
            worker: Some("w_2".into()),
            mode: ScheduleMode::Same,
            keep: 5,
        };
        let wire = serde_json::to_value(&same).unwrap();
        assert_eq!(wire["mode"], "same");
        assert_eq!(wire["keep"], 5);
        let back: Schedule = serde_json::from_value(wire).unwrap();
        assert_eq!(back, same);
    }
}

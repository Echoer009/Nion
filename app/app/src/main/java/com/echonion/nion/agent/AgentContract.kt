package com.echonion.nion.agent

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/*
 * Super Agent 的 Android 侧契约（协议见 docs/super-agent/protocol.md）。
 *
 * 实现：AgentHub（agent/AgentHub.kt），在 NionApp.onCreate 里创建并赋给 [AgentHubRegistry.api]。
 * UI 与伙伴工具只依赖本文件里的接口和数据类。
 */

/** 默认服务器（relay 基址，不带末尾 /）。 */
const val DEFAULT_SERVER_URL = "https://echonion.org/agent"

/** 一条消息最多带几张图片（UI 的选图上限，超出的按钮会提示）。 */
const val MAX_IMAGES_PER_MESSAGE = 4

/** 与 relay 的连接状态。UNAUTHORIZED：签名被拒（多半是手机时间差太多）。 */
enum class ConnState { CONNECTING, ONLINE, OFFLINE, UNAUTHORIZED }

/** 本机身份（首次进 Agent 页自动生成，不需要注册）。 */
data class AgentIdentity(
    /** u_ 开头的 principal id */
    val userId: String,
)

/** 扫码配对失败的原因，与 relay 错误码及本地核对一一对应。 */
enum class PairError {
    /** 二维码 / 链接不是 nion://pair，或缺参数 */
    INVALID_LINK,
    /** 二维码里的服务器和当前服务器不同 */
    OTHER_SERVER,
    /** relay 返回的设备 id 或 box 背书和二维码里的公钥对不上（可能被掉包） */
    KEY_MISMATCH,
    NOT_FOUND,
    EXPIRED,
    CLAIMED,
    /** 已经绑满 10 台 */
    DEVICE_LIMIT,
    NETWORK,
}

/** 配对失败时 [AgentHubApi.pair] 返回的异常。 */
class PairException(val error: PairError) : Exception(error.name)

/** 登录方式。 */
enum class LoginProvider { EMAIL, DISCORD }

/** 已登录账号（只用于 Team）。 */
data class AgentAccount(
    val id: String,
    val provider: LoginProvider,
    /** 邮箱或 Discord 用户名 */
    val display: String,
)

/** Team 里的角色。 */
enum class TeamRole { OWNER, MEMBER }

/** 我所在的一个 Team。 */
data class AgentTeam(
    val id: String,
    val name: String,
    val role: TeamRole,
    val createdAt: Long,
)

/** Team 成员。 */
data class TeamMember(
    val accountId: String,
    val display: String,
    val provider: LoginProvider,
    val role: TeamRole,
    val joinedAt: Long,
)

/** 邀请链接。 */
data class TeamInvite(
    val token: String,
    /** https://echonion.org/t/<token> */
    val url: String,
    val expiresAt: Long,
)

/** 提问的一个选项。 */
data class AskOption(val label: String, val description: String?)

/** 一道题（伙伴 ask_user 与 Worker 提问同形）。options 为空表示纯文本题。 */
data class AskQuestion(
    val id: String,
    val question: String,
    val options: List<AskOption>,
    val multi: Boolean,
    /** 推荐选项的下标 */
    val recommended: Int?,
)

/** 一道题的回答。selected 是选中的 label；custom 是用户打的字。两者都空表示跳过。 */
data class AskAnswer(
    val id: String,
    val selected: List<String>,
    val custom: String?,
)

/** Worker 发来的一次提问，等你回答。 */
data class PendingAsk(
    val workerId: String,
    val requestId: String,
    val questions: List<AskQuestion>,
    val at: Long,
)

/** 设备上一个已识别、可用的 agent。 */
data class AgentInfo(
    /** ACP 注册表 id 或内置 id（omp、dsh） */
    val id: String,
    val name: String,
    val version: String?,
    /** 图标 URL（来自 ACP 注册表） */
    val icon: String?,
    val ready: Boolean,
    val note: String?,
    /**
     * 这个 agent 能不能把本机已有会话挂成 Worker（协议 §7.2 的 `sessions`）。
     *
     * 只有它在 ACP `initialize` 里同时声明了 `loadSession` 与 `sessionCapabilities.list` 才为 true；
     * 旧 daemon 不带这个字段，按 false 处理 —— 手机只对 true 的 agent 显示「接入已有会话」。
     */
    val sessions: Boolean = false,
)

/** 设备开放范围（protocol §7.5）。 */
enum class MeshScope { ROOTS, ALL }

/** 写文件、执行命令是否要用户确认（protocol §7.5）。 */
enum class MeshApprove { ASK, AUTO }

/**
 * 派生子 Worker 前要不要问用户（protocol §7.5 `spawn`、§7.10）。
 * NEVER 不问；CROSS_DEVICE 只在子 Worker 跑在别的设备上时问；ALWAYS 每次都问。
 */
enum class SpawnApproval { NEVER, CROSS_DEVICE, ALWAYS }

/**
 * 设备权限。旧 daemon 不上报时按默认值 ROOTS + ASK + NEVER。
 *
 * @property spawn 设备上生效的派生审批档位：手机用「全局默认 + 这台设备的覆盖」合成后下发
 */
data class DevicePolicy(
    val scope: MeshScope,
    val approve: MeshApprove,
    val spawn: SpawnApproval = SpawnApproval.NEVER,
)

/** config.toml 的一条 [[agents]]：覆盖识别结果或追加自定义 agent。 */
data class AgentOverride(
    val id: String,
    val name: String?,
    val command: List<String>,
    val env: Map<String, String>,
)

/** 手机可整体替换的设备配置（device.config.set）。 */
data class DeviceConfig(
    val name: String,
    val tags: List<String>,
    val roots: List<String>,
    val agents: List<AgentOverride>,
)

/** daemon 申报的设备详情（device.info，密文里来的，relay 看不到）。 */
data class DeviceInfo(
    val name: String,
    /** macos / windows / linux */
    val os: String,
    val arch: String,
    val hostname: String,
    val daemonVersion: String,
    val home: String,
    val roots: List<String>,
    val tags: List<String>,
    val agents: List<AgentInfo>,
    val policy: DevicePolicy,
    /** 当前 config.toml 的 [[agents]] 原样，编辑配置时以它为底 */
    val agentOverrides: List<AgentOverride>,
    /** 这台 daemon 收不收图片（协议 §7.7）；旧 daemon 不带该字段，按 false 处理 */
    val supportsImages: Boolean = false,
)

/**
 * 待发送的一张图片：手机已经压好的 JPEG 字节（长边 ≤ [AgentImageCache.MAX_EDGE]）。
 *
 * 发送时由 [AgentHubApi.send] 切成 `worker.blob` 分片，轨迹里只留 blob id。
 */
class OutgoingImage(val bytes: ByteArray)

/** 目录里的一项。kind：file / dir / link / other。 */
data class DirEntry(val name: String, val kind: String, val size: Long, val mtime: Long?)

/** fs.list 的结果。path 是设备规范化后的绝对路径。 */
data class DirListing(val path: String, val entries: List<DirEntry>, val truncated: Boolean)

/** fs.read 读到的一段。size 是文件总长。 */
class FileChunk(val path: String, val size: Long, val offset: Long, val bytes: ByteArray, val eof: Boolean)

/** shell.exec 的结果。exitCode 为 null 表示超时被杀或被信号终止。 */
data class ExecResult(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val truncated: Boolean,
    val timedOut: Boolean,
)

/**
 * 设备文件 / 命令请求失败。
 *
 * @property code 协议 op.error 的 code（out_of_scope / not_found / not_dir / is_dir / too_large / bad_request / io），
 *   或手机侧的 `timeout`（等结果超时）、`unknown_device`（没有这台设备）
 */
class DeviceOpException(val code: String, message: String) : Exception(message)

/**
 * 一台已配对设备。info 为空表示刚配对、还没收到过 device.info（UI 显示「正在连接…」）。
 * signPub / boxPub 是配对时从二维码与 relay 拿到并验过背书的公钥。
 */
data class AgentDevice(
    val id: String,
    val signPub: String,
    val boxPub: String,
    val online: Boolean,
    val lastSeen: Long?,
    val pairedAt: Long,
    val info: DeviceInfo?,
)

/**
 * Worker 状态，与协议 state 取值一一对应（protocol §7.2）。
 * ARCHIVED：agent 进程已关、卡片在归档区；取消归档后回 IDLE，下次发言时恢复会话。
 */
enum class WorkerState { STARTING, RUNNING, WAITING, IDLE, FAILED, ARCHIVED }

/** Worker 是谁开的：用户在 Agent 页手动开，还是伙伴（Router）派的。 */
enum class WorkerOrigin { USER, ROUTER }

/** 经 agent.ask 开的 Worker 的发起者：哪台设备上的哪个 Worker（协议 worker.state.origin）。 */
data class WorkerRequester(val deviceId: String, val workerId: String)

/** 一个 Worker（中间那一栏的一张卡）。 */
data class AgentWorker(
    val id: String,
    val deviceId: String,
    val agent: String,
    val cwd: String,
    val title: String,
    val state: WorkerState,
    /** 最近一轮结束时 agent 最后一条消息的末尾（≤ 600 字） */
    val summary: String?,
    /** 失败原因等 */
    val detail: String?,
    val origin: WorkerOrigin,
    /** 别的设备上的 agent 经 agent.ask 开的才有 */
    val requestedBy: WorkerRequester?,
    val createdAt: Long,
    val updatedAt: Long,
    /**
     * 这个 Worker 是哪条定时任务开的（协议 §7.2 `worker.state.schedule`，`s_…`）。
     *
     * 定时任务每次触发新开 Worker 时带上；普通 Worker 为 null。UI 用它给卡片加「定时」标识，
     * 标题按 id 去 [AgentHubApi.schedules] 里找。
     */
    val schedule: String? = null,
    /** 父 Worker id（protocol §7.10）；顶层为 null */
    val parentId: String? = null,
    /** 父 Worker 所在设备；跨设备子 Worker 与 [deviceId] 不同，列表按它放进父的分组。顶层为 null */
    val parentDeviceId: String? = null,
    /** 层级：顶层 0，最多 2 */
    val depth: Int = 0,
    /** false = 一次性子 Worker：结果交回后 daemon 自动归档 */
    val keep: Boolean = true,
    /** 同设备、同父级内的手动顺序，小的在前 */
    val sort: Long = 0,
    /** 归档时间（毫秒）；未归档为 null，归档区按它倒序 */
    val archivedAt: Long? = null,
) {
    /** 列表里归到哪台设备的分组：跨设备子 Worker 跟着父走（D13），其余就是自己的设备。 */
    val groupDeviceId: String get() = parentDeviceId ?: deviceId
}

/**
 * 收集一批 Worker 和它们在本地已知的全部子孙（归档 / 删除连带子孙，协议 §7.10）。
 * 跨设备的子孙也算：它们的 parent 链指回选中的 Worker。
 *
 * @param roots 选中的 Worker id
 * @param all 全部 Worker
 * @return 去重后的 Worker，父在前（广度优先）
 */
fun workersWithDescendants(roots: Collection<String>, all: List<AgentWorker>): List<AgentWorker> {
    val byParent = all.groupBy { it.parentId }
    val byId = all.associateBy { it.id }
    val out = LinkedHashMap<String, AgentWorker>()
    val queue = ArrayDeque(roots.mapNotNull { byId[it] })
    while (queue.isNotEmpty()) {
        val w = queue.removeFirst()
        if (out.put(w.id, w) != null) continue
        queue.addAll(byParent[w.id].orEmpty())
    }
    return out.values.toList()
}

/**
 * 电脑上 agent 已有的一条会话（协议 §7.8 `session.list_result.sessions[]`）。
 *
 * @property sessionId agent 自己的会话 id，挂成 Worker 时原样传给 `worker.attach`
 * @property cwd 会话的工作目录（绝对路径，一定在某台设备的 root 之下，否则设备不会返回它）
 * @property title 会话标题（agent 没给过标题时为 null，UI 用 cwd 末段兜底）
 * @property updatedAt 最后更新时间（Unix 毫秒）；agent 不提供时为 null
 * @property worker 这个会话已经挂成了本机的哪个 Worker；非空说明它正开着，直接跳过去即可，不要重复挂
 */
data class AgentSession(
    val sessionId: String,
    val cwd: String,
    val title: String?,
    val updatedAt: Long?,
    val worker: String?,
)

/**
 * 定时任务的触发方式（协议 §7.9 的 `trigger` 对象）。
 *
 * 用密封接口而不是"cron/at 两个可空字段"：协议规定恰好一种触发方式，类型上就保证不会两个都空。
 * 以后 daemon 加 `event` 之类的新 kind 时，旧手机解析不出具体子类 → 整条任务跳过（[AgentProtocol.parseSchedule]），
 * 不会因为不认识新字段把任务显示成"没有触发方式"或误当成 cron 去改。
 */
sealed interface ScheduleTrigger {
    /**
     * 周期触发：5 段标准 cron（分 时 日 月 周），按**电脑的本地时区**。
     *
     * @property expr cron 表达式，例如 `0 9 * * 1-5`（工作日 9:00）
     */
    data class Cron(val expr: String) : ScheduleTrigger

    /**
     * 一次性触发。
     *
     * @property ms Unix 毫秒；已经过去的时间会被设备拒绝（`op.error bad_request`）
     */
    data class At(val ms: Long) : ScheduleTrigger
}

/**
 * 定时任务的运行方式（协议 §7.9 的 `mode`）。
 *
 * 旧手机不发 `mode`，设备按 [NEW] 处理；手机解析缺字段的任务时也按 [NEW]。
 */
enum class ScheduleMode {
    /**
     * 每次触发新开一个 Worker（默认）。
     *
     * 只保留最近 [DeviceSchedule.keep] 个这条任务开出来、未归档的 Worker，更早的由设备自动归档。
     */
    NEW,

    /**
     * 每次触发都发到同一个 Worker。
     *
     * `worker` 为空时设备在 `schedule.set` 时建一个默认 Worker（标题 = 任务标题），把 id 写回任务。
     */
    SAME,
}

/**
 * 一条定时任务（协议 §7.9）。
 *
 * 手机生成 [id]，`schedule.set` 用同一个 id 整体替换；任务存在 daemon 的库里，
 * 由 daemon 到点触发 —— 手机关机、断网都照常跑，只要电脑开着。
 *
 * @property id 任务 id（`s_<uuid 去横线>`，手机生成）
 * @property title 任务标题；`new` 模式新开 Worker 时卡片标题是「<title> · MM-dd HH:mm」
 * @property agent 用哪个 agent（`device.info.agents[].id`，必须是 ready 的）
 * @property cwd 工作目录（必须在设备 roots 之下，协议 §7.8 同样的检查）
 * @property prompt 每次触发交给 agent 的指令
 * @property trigger 触发方式：cron（周期）或 at（一次性）；协议里恰好一种
 * @property enabled false 时保留但不触发
 * @property worker `same` 模式的固定目标 Worker；设备建好默认 Worker 后会把 id 写回这里。
 *   `new` 模式下无意义
 * @property mode 每次触发新开 Worker（默认）还是固定一个 Worker
 * @property keep `new` 模式保留最近几个 Worker（1..=50，默认 3）；只对 `new` 有意义
 * @property nextRun 下次触发时间（设备算的，只在设备 → 手机的 `schedule.list` 里有）
 * @property lastRun 上次触发时间
 * @property lastWorker 上次触发开的 Worker（发到已有 Worker 的方式为 null）
 * @property lastError 上次触发失败的原因；成功会被设备清掉
 */
data class DeviceSchedule(
    val id: String,
    val title: String,
    val agent: String,
    val cwd: String,
    val prompt: String,
    val trigger: ScheduleTrigger,
    val enabled: Boolean = true,
    val worker: String? = null,
    val mode: ScheduleMode = ScheduleMode.NEW,
    val keep: Int = 3,
    val nextRun: Long? = null,
    val lastRun: Long? = null,
    val lastWorker: String? = null,
    val lastError: String? = null,
)

/** Worker 会话里的一个块，按 [order] 升序显示。kind 取协议 kind 值：user/agent/thought/tool/plan/turn_end/system。 */
data class WorkerBlock(
    val workerId: String,
    val block: String,
    val kind: String,
    val text: String?,
    val title: String?,
    val status: String?,
    /** plan 条目：content 与 status */
    val entries: List<Pair<String, String>>?,
    val at: Long,
    /** 块第一次出现时分配的顺序号 */
    val order: Long,
    /** user 块的图片 blob id（协议 §7.7）；本机用 [AgentImageCache] 按 id 取图 */
    val images: List<String> = emptyList(),
)

/** 权限选项。kind: allow_once / allow_always / reject_once / reject_always */
data class PermissionOption(val optionId: String, val name: String, val kind: String)

/** 一条等你拍板的权限请求。 */
data class PendingPermission(
    val workerId: String,
    val requestId: String,
    val title: String,
    val detail: String?,
    val options: List<PermissionOption>,
    val at: Long,
)

/**
 * 设备上的 agent 在发起请求时的身份（协议 via）：发起方设备上的哪个 Worker。
 *
 * @property worker 发起方设备上的 Worker id
 * @property agent agent id（如 omp）
 * @property title 那个 Worker 的标题
 */
data class MeshVia(val worker: String, val agent: String, val title: String)

/** 设备间审批的种类：别的设备要在这台设备上动手（mesh.approval），或设备上的 agent 要改设置（settings.request 的确认项）。 */
enum class MeshApprovalKind { DEVICE_OP, SETTING }

/**
 * 一条等你拍板的设备间请求，显示在 Agent 页「待你拍板」里，同时发系统通知。
 *
 * @property id 审批 id（mesh.approval 的 approval；设置确认由手机自己生成）
 * @property kind 种类
 * @property fromDeviceId 发起请求的设备
 * @property targetDeviceId 要被操作的设备（SETTING 时为设置项所属设备）
 * @property via 发起方 Worker
 * @property title 一句话，例如「MacBook 上的 omp 想在 VPS 执行命令」
 * @property detail 命令原文、路径与大小、设置项「旧值 → 新值」与理由等
 */
data class MeshApproval(
    val id: String,
    val kind: MeshApprovalKind,
    val fromDeviceId: String,
    val targetDeviceId: String,
    val via: MeshVia,
    val title: String,
    val detail: String?,
    val at: Long,
)

/** 对设备间请求的回答。ALLOW_SESSION：同一个发起 Worker 之后的同类请求自动放行，Worker 结束即失效。 */
enum class MeshDecision { ALLOW, ALLOW_SESSION, DENY }

/**
 * 设备上 agent 的设置请求（settings.request），由 [AgentHubRegistry.settingsHandler] 执行。
 *
 * @property deviceId 发起请求的设备
 * @property action list / get / set
 * @property id 设置项 id（只认 `device.` 开头）
 * @property value 新值（JSON 值原样）
 * @property reason agent 给的理由
 */
data class DeviceSettingsRequest(
    val deviceId: String,
    val via: MeshVia,
    val action: String,
    val id: String?,
    val value: Any?,
    val reason: String?,
)

/** 伙伴派出的 Worker 一轮结束（idle / failed）时发给伙伴的汇报。 */
data class WorkerReport(
    val workerId: String,
    val title: String,
    val deviceName: String,
    val agent: String,
    val state: WorkerState,
    val summary: String?,
    val detail: String?,
)

/** Super Agent 中枢：身份、连接、设备、Worker、权限、提问、登录与 Team 的唯一来源。 */
interface AgentHubApi {
    /** 本机身份。首次访问时生成并持久化，之后不变。 */
    val identity: StateFlow<AgentIdentity>
    /** 当前服务器（relay 基址），默认 [DEFAULT_SERVER_URL]。 */
    val serverUrl: StateFlow<String>
    val connection: StateFlow<ConnState>
    val devices: StateFlow<List<AgentDevice>>
    /** 按 updatedAt 降序 */
    val workers: StateFlow<List<AgentWorker>>
    /**
     * 每台设备最近一次的定时任务列表（协议 §7.9），按设备 id 分组、组内按任务 id 升序。
     *
     * 设备每次触发后都会推一份不带 `req` 的 `schedule.list`，所以这里会随时更新；
     * 同时落本地库，App 重启、电脑离线时仍能看到上次已知的任务。
     * 没有任务、或还没收到过该设备的列表时没有这个 key。
     */
    val schedules: StateFlow<Map<String, List<DeviceSchedule>>>
    /** 按 at 升序 */
    val permissions: StateFlow<List<PendingPermission>>
    /** Worker 的提问，按 at 升序 */
    val asks: StateFlow<List<PendingAsk>>
    /** 设备间请求与设备 agent 设置确认，按 at 升序 */
    val meshApprovals: StateFlow<List<MeshApproval>>
    /** 伙伴派出的 Worker 的汇报 */
    val reports: SharedFlow<WorkerReport>

    /** 服务器是否开放登录（/v2/health 的 login）；false 时不显示 Team 入口。 */
    val loginAvailable: StateFlow<Boolean>
    /** 已登录账号；null 表示未登录 */
    val account: StateFlow<AgentAccount?>
    /** 我所在的 Team；未登录时为空 */
    val teams: StateFlow<List<AgentTeam>>

    /** 某个 Worker 的全部块，按 order 升序。 */
    fun blocks(workerId: String): Flow<List<WorkerBlock>>

    /** 换服务器（高级设置）。已配对的设备属于旧服务器，会被清空。 */
    suspend fun setServerUrl(url: String)

    /** 用二维码内容或 nion://pair 深链配对一台电脑。失败时是 [PairException]。 */
    suspend fun pair(uri: String): Result<AgentDevice>

    /** 删除设备（relay 侧解绑），本地连同其 Worker 一起删掉。 */
    suspend fun removeDevice(deviceId: String): Result<Unit>

    /**
     * 设备抽屉拖拽排序：顺序只存在手机本地，不发给 relay 或设备。
     *
     * @param orderedIds 全部设备 id 的新顺序
     */
    suspend fun reorderDevices(orderedIds: List<String>)

    /** 让设备重新识别本机 agent（device.detect）。 */
    suspend fun detectAgents(deviceId: String)

    /** 改设备权限（mesh.policy.set）。设备生效后会重发 device.info，[devices] 随之更新。 */
    suspend fun setPolicy(deviceId: String, policy: DevicePolicy)

    /** 整体替换设备配置（device.config.set）。设备生效后会重发 device.info。 */
    suspend fun setConfig(deviceId: String, config: DeviceConfig)

    /** 列目录。失败是 [DeviceOpException]。 */
    suspend fun listDir(deviceId: String, path: String): Result<DirListing>

    /** 读文件一段，limit ≤ 512 KiB。失败是 [DeviceOpException]。 */
    suspend fun readFile(deviceId: String, path: String, offset: Long, limit: Int): Result<FileChunk>

    /** 写整个文件（内部按 512 KiB 分块，首块覆盖、其余追加），返回写后的规范路径与长度。失败是 [DeviceOpException]。 */
    suspend fun writeFile(deviceId: String, path: String, bytes: ByteArray): Result<Pair<String, Long>>

    /** 在设备上执行一条命令，timeoutMs ≤ 600000。失败（如 cwd 越界）是 [DeviceOpException]。 */
    suspend fun exec(deviceId: String, cwd: String, command: String, timeoutMs: Long): Result<ExecResult>

    /** 在设备上开一个 Worker，立即返回 worker id（消息进发件箱，离线也能排队）。 */
    suspend fun spawn(deviceId: String, agent: String, cwd: String, title: String, prompt: String, origin: WorkerOrigin): String

    /**
     * 在主 Worker 下手动加一个子 Worker（protocol §7.10，`worker.spawn` 带 `parent`）。
     *
     * 子 Worker 跑在父 Worker 所在设备上；父已归档或已是第 3 层时 daemon 会让新 Worker 直接 failed。
     *
     * @param parentId 父 Worker id
     * @return 新 Worker id
     */
    suspend fun spawnChild(parentId: String, agent: String, cwd: String, title: String, prompt: String): String

    /**
     * 列出这个 agent 在电脑上已有的会话（协议 §7.8 `session.list`）。
     *
     * 设备会临时拉起 agent 做一次 `session/list`（最多 30 秒），手机再等最多 60 秒。
     *
     * @param deviceId 目标设备
     * @param agent agent id；必须在该设备上 `ready && sessions`，否则设备回 `op.error bad_request`
     * @param cwd 只看这个目录下的会话；null 表示不过滤（给了必须落在设备 roots 之下）
     * @return 会话列表（设备已按 `updated_at` 倒序），失败是 [DeviceOpException]（`timeout` / `unknown_device` / 设备侧 code）
     */
    suspend fun listSessions(deviceId: String, agent: String, cwd: String?): Result<List<AgentSession>>

    /**
     * 把电脑上 agent 已有的会话挂成一个 Worker（协议 §7.8 `worker.attach`）。
     *
     * 与 [spawn] 一样先在本地建一张 STARTING 卡再发帧；daemon 回放历史时用普通 `worker.event`
     * 把整段会话推上来，[blocks] 随之补齐。
     *
     * @param deviceId 目标设备
     * @param agent agent id（必须 `ready && sessions`）
     * @param sessionId [listSessions] 里那一项的 `sessionId`
     * @param cwd 会话的工作目录（原样回传，必须仍在 roots 之下）
     * @param title 手机侧卡片标题
     * @return 新 Worker id（`w_<uuid 去横线>`）
     */
    suspend fun attachSession(deviceId: String, agent: String, sessionId: String, cwd: String, title: String): String

    /**
     * 生成一个定时任务 id（`s_<uuid 去横线>`，协议 §7.9）—— 新建任务时用它，编辑时沿用原 id。
     *
     * @return 新的任务 id
     */
    fun newScheduleId(): String

    /**
     * 新建或整体替换一条定时任务（协议 §7.9 `schedule.set`）。
     *
     * 成功 = 设备回了带同一个 `req` 的 `schedule.list`（该设备的完整列表，已同步进 [schedules]）；
     * 失败是 [DeviceOpException]，`message` 就是设备 `op.error` 的原话（如 cron 解析不了、cwd 越界）。
     *
     * @param deviceId 目标设备（任务存在这台电脑的 daemon 里）
     * @param schedule 任务；`cron` 与 `at` 必须恰好给一个
     * @return 设备上该设备的全部定时任务
     */
    suspend fun setSchedule(deviceId: String, schedule: DeviceSchedule): Result<List<DeviceSchedule>>

    /**
     * 删一条定时任务（协议 §7.9 `schedule.delete`）。
     *
     * @param deviceId 目标设备
     * @param id 任务 id
     * @return 删除后该设备的全部定时任务，失败原因同 [setSchedule]
     */
    suspend fun deleteSchedule(deviceId: String, id: String): Result<List<DeviceSchedule>>

    /**
     * 立刻跑一次，不改下次触发时间（协议 §7.9 `schedule.run`）。
     *
     * @param deviceId 目标设备
     * @param id 任务 id
     * @return 该设备的全部定时任务（`last_run` 可能还没变：触发是异步的），失败原因同 [setSchedule]
     */
    suspend fun runSchedule(deviceId: String, id: String): Result<List<DeviceSchedule>>

    /**
     * 给 Worker 发一句话（可以只发图，文字为空）。
     *
     * 图片先按 ≤ 384 KiB 切成分片（每条 `worker.blob`）进发件箱，再发带图片引用的
     * `worker.send`；relay 对同一发送方按顺序投递，daemon 侧按 blob id 重组。
     *
     * @param workerId Worker id
     * @param text 文本
     * @param images 已压缩的图片；daemon 不支持图片时抛 [IllegalStateException]
     */
    suspend fun send(workerId: String, text: String, images: List<OutgoingImage> = emptyList())

    /** 回答一次权限请求。 */
    suspend fun decide(workerId: String, requestId: String, optionId: String)

    /** 回答一次提问；answers 为 null 表示拒绝回答。 */
    suspend fun answer(workerId: String, requestId: String, answers: List<AskAnswer>?)

    /** 打断当前这一轮（ACP session/cancel），Worker 回空闲。 */
    suspend fun cancel(workerId: String)

    /**
     * 归档这些 Worker 和它们的全部子孙（protocol §7.10 `worker.archive`）。
     *
     * 本地先乐观标 ARCHIVED；子孙在别的设备上时分别给那台设备发一条。
     */
    suspend fun archive(workerIds: Collection<String>)

    /** 取消归档（只处理给出的这些，不带子孙），回 IDLE，下次发言时恢复会话。 */
    suspend fun unarchive(workerIds: Collection<String>)

    /**
     * 删除这些 Worker 和它们的全部子孙（protocol §7.10 `worker.delete`），设备与手机两边都删。
     *
     * 本地先隐藏，收到设备的 `worker.deleted` 再真正删掉记录。
     */
    suspend fun delete(workerIds: Collection<String>)

    /**
     * 同设备、同父级内重排（protocol §7.10 `worker.reorder`）。
     *
     * @param deviceId Worker 所在设备
     * @param parentId 父 Worker；顶层为 null
     * @param orderedIds 这个父级下的新顺序
     */
    suspend fun reorder(deviceId: String, parentId: String?, orderedIds: List<String>)

    /** 派生审批的全局默认（只存在手机上，合成后随 mesh.policy.set 下发）。 */
    val spawnApprovalDefault: StateFlow<SpawnApproval>

    /** 每台设备的派生审批覆盖；没有 key = 跟随全局。 */
    val spawnApprovalOverrides: StateFlow<Map<String, SpawnApproval>>

    /** 改全局默认，并把新的生效值下发给所有跟随全局的设备。 */
    suspend fun setSpawnApprovalDefault(value: SpawnApproval)

    /** 改某台设备的覆盖（null = 跟随全局），并下发生效值。 */
    suspend fun setSpawnApprovalOverride(deviceId: String, value: SpawnApproval?)

    /** 回答一条 [MeshApproval]。DEVICE_OP 回 mesh.approval.decide；SETTING 唤醒等它的 [confirmForDevice]。 */
    suspend fun decideMesh(approvalId: String, decision: MeshDecision)

    /**
     * 设备上的 agent 要改一项确认级设置：生成一条 SETTING 审批并挂起到用户回答。
     * 同一 (deviceId, via.worker) 点过「本次会话都允许」时直接返回 ALLOW。全局「模型改设置无需确认」由调用方先判。
     *
     * @param targetDeviceId 设置项所属设备
     * @param title 一句话说明，例如「把 VPS 的开放范围从 只开放工作目录 改成 整台电脑」
     * @param detail 理由等
     */
    suspend fun confirmForDevice(deviceId: String, via: MeshVia, targetDeviceId: String, title: String, detail: String?): MeshDecision

    /** 登录页地址（在浏览器打开，完成后经 nion://agentauth 回到 App）。 */
    fun loginUrl(provider: LoginProvider): String

    /** 兑换 nion://agentauth 带回来的断言。 */
    suspend fun redeemLogin(assertion: String): Result<AgentAccount>

    /** 退出登录。 */
    suspend fun logout()

    /** 重新拉取我所在的 Team。 */
    suspend fun refreshTeams(): Result<Unit>

    /** 建 Team，我是 owner。 */
    suspend fun createTeam(name: String): Result<AgentTeam>

    /** 生成邀请链接（仅 owner）。 */
    suspend fun createInvite(teamId: String): Result<TeamInvite>

    /** 用邀请 token 加入 Team（来自 https://echonion.org/t/<token> 或 nion://team?token=）。 */
    suspend fun joinTeam(token: String): Result<AgentTeam>

    /** Team 成员列表。 */
    suspend fun members(teamId: String): Result<List<TeamMember>>

    /** 移除成员；移除自己即退出。 */
    suspend fun removeMember(teamId: String, accountId: String): Result<Unit>

    /** 解散 Team（仅 owner）。 */
    suspend fun deleteTeam(teamId: String): Result<Unit>
}

/** 全局入口。NionApp.onCreate 里赋值。 */
object AgentHubRegistry {
    lateinit var api: AgentHubApi

    /**
     * 执行设备 agent 的设置请求，返回结果 JSON（即伙伴 settings 工具的返回值）。
     * 由伙伴设置工具一侧在 NionApp.onCreate 注册；中枢收到 settings.request 时调用，结果原样回 settings.result。
     */
    lateinit var settingsHandler: suspend (DeviceSettingsRequest) -> org.json.JSONObject
}

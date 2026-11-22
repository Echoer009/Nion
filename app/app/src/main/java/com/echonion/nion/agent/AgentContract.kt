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
    /** 已经绑满 5 台 */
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
)

/** 设备开放范围（protocol §7.5）。 */
enum class MeshScope { ROOTS, ALL }

/** 写文件、执行命令是否要用户确认（protocol §7.5）。 */
enum class MeshApprove { ASK, AUTO }

/** 设备权限。旧 daemon 不上报时按默认值 ROOTS + ASK。 */
data class DevicePolicy(val scope: MeshScope, val approve: MeshApprove)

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
)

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

/** Worker 状态，与协议 state 取值一一对应。 */
enum class WorkerState { STARTING, RUNNING, WAITING, IDLE, STOPPED, FAILED }

/** Worker 是谁开的：用户在 Agent 页手动开，还是伙伴（Router）派的。 */
enum class WorkerOrigin { USER, ROUTER }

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
    val createdAt: Long,
    val updatedAt: Long,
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
    /** 按 at 升序 */
    val permissions: StateFlow<List<PendingPermission>>
    /** Worker 的提问，按 at 升序 */
    val asks: StateFlow<List<PendingAsk>>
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

    /** 给 Worker 发一句话。 */
    suspend fun send(workerId: String, text: String)

    /** 回答一次权限请求。 */
    suspend fun decide(workerId: String, requestId: String, optionId: String)

    /** 回答一次提问；answers 为 null 表示拒绝回答。 */
    suspend fun answer(workerId: String, requestId: String, answers: List<AskAnswer>?)

    /** 取消当前这一轮。 */
    suspend fun cancel(workerId: String)

    /** 结束 Worker。 */
    suspend fun stop(workerId: String)

    /** 从列表里删除一个已结束（stopped / failed）的 Worker 及其块。 */
    suspend fun forget(workerId: String)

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
}

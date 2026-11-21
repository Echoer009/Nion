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

/** relay 连接配置。 */
data class HubConfig(
    /** relay 基址，例如 https://echonion.org/agent（不带末尾 /） */
    val relayUrl: String,
    /** owner 密钥 */
    val ownerSecret: String,
)

/** 与 relay 的连接状态。 */
enum class ConnState { UNCONFIGURED, CONNECTING, ONLINE, OFFLINE, UNAUTHORIZED }

/** 设备上一个 agent 的可用情况。 */
data class AgentInfo(
    val id: String,
    val name: String,
    val version: String?,
    val ready: Boolean,
    val note: String?,
)

/** daemon 申报的设备详情（device.info）。 */
data class DeviceInfo(
    val arch: String,
    val hostname: String,
    val daemonVersion: String,
    val home: String,
    val roots: List<String>,
    val tags: List<String>,
    val agents: List<AgentInfo>,
)

/** 一台已配对设备。info 为空表示还没收到过 device.info。 */
data class AgentDevice(
    val id: String,
    val name: String,
    /** macos / windows / linux */
    val os: String,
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

/** Super Agent 中枢：连接、设备、Worker、权限的唯一来源。 */
interface AgentHubApi {
    val config: StateFlow<HubConfig?>
    val connection: StateFlow<ConnState>
    val devices: StateFlow<List<AgentDevice>>
    /** 按 updatedAt 降序 */
    val workers: StateFlow<List<AgentWorker>>
    /** 按 at 升序 */
    val permissions: StateFlow<List<PendingPermission>>
    /** 伙伴派出的 Worker 的汇报 */
    val reports: SharedFlow<WorkerReport>

    /** 某个 Worker 的全部块，按 order 升序。 */
    fun blocks(workerId: String): Flow<List<WorkerBlock>>

    /** 保存配置并（重新）连接。 */
    suspend fun configure(relayUrl: String, ownerSecret: String)

    /** 用配对码批准一台新设备。 */
    suspend fun claimPairCode(code: String): Result<AgentDevice>

    /** 删除设备（relay 侧吊销），本地连同其 Worker 一起删掉。 */
    suspend fun removeDevice(deviceId: String): Result<Unit>

    /** 在设备上开一个 Worker，立即返回 worker id（消息进发件箱，离线也能排队）。 */
    suspend fun spawn(deviceId: String, agent: String, cwd: String, title: String, prompt: String, origin: WorkerOrigin): String

    /** 给 Worker 发一句话。 */
    suspend fun send(workerId: String, text: String)

    /** 回答一次权限请求。 */
    suspend fun decide(workerId: String, requestId: String, optionId: String)

    /** 取消当前这一轮。 */
    suspend fun cancel(workerId: String)

    /** 结束 Worker。 */
    suspend fun stop(workerId: String)

    /** 从列表里删除一个已结束（stopped / failed）的 Worker 及其块。 */
    suspend fun forget(workerId: String)
}

/** 全局入口。NionApp.onCreate 里赋值。 */
object AgentHubRegistry {
    lateinit var api: AgentHubApi
}

package com.echonion.nion.agent

/**
 * relay 的设备摘要（`hello.devices` 与 `pair/claim` 的响应）。
 *
 * @property id 设备 id（`dev_...`）
 * @property name 用户在配对时起的名字
 * @property os macos / windows / linux
 * @property online relay 判定的在线状态
 * @property lastSeen 最后一次在线的 Unix 毫秒，从未在线为 null
 * @property pairedAt 配对完成时间（Unix 毫秒）
 */
data class DeviceSummary(
    val id: String,
    val name: String,
    val os: String,
    val online: Boolean,
    val lastSeen: Long?,
    val pairedAt: Long,
)

/**
 * relay 发来的信封帧。未知 `t` 解码为 null，由调用方忽略（向前兼容）。
 * 帧格式见 `docs/super-agent/protocol.md` §3.1。
 */
sealed interface ServerFrame {
    /** 连接成功后的第一帧。owner 连接时 devices 非空，device 连接时为 null。lastId：relay 已接受的我方最大发送 id。 */
    data class Hello(val you: String, val lastId: Long, val devices: List<DeviceSummary>?) : ServerFrame

    /** 我发出的 id 已入队，可以删掉本地发件箱里的这条。 */
    data class Accepted(val id: Long) : ServerFrame

    /** 我发出的 id 被永久拒绝，也要删掉本地发件箱里的这条。 */
    data class Rejected(val id: Long, val error: String) : ServerFrame

    /** relay 投递一条消息，seq 是该接收方队列的自增序号。 */
    data class Deliver(val seq: Long, val from: String, val at: Long, val msg: Map<String, Any?>) : ServerFrame

    /** 设备上下线（只发给 owner）。 */
    data class Presence(val device: String, val online: Boolean, val at: Long) : ServerFrame
}

/**
 * 一个块的当前内容 —— 与 [WorkerBlock] 同形，但去掉了 workerId/order 等存储字段，
 * 便于在纯 JVM 单测里验证 set/append 规则。
 *
 * @property block 块 id（协议里的 block 字段）
 * @property kind user / agent / thought / tool / plan / turn_end / system
 * @property text 文本内容
 * @property title tool 块的标题
 * @property status tool 块的状态
 * @property entries plan 块的分条内容
 */
data class BlockData(
    val block: String,
    val kind: String,
    val text: String? = null,
    val title: String? = null,
    val status: String? = null,
    val entries: List<Pair<String, String>>? = null,
)

/**
 * 解析后的 `worker.event`。
 *
 * @property worker Worker id
 * @property n 该 Worker 的事件序号（从 1 自增，用于去重）
 * @property block 目标块 id
 * @property kind 块类型
 * @property op `set` 或 `append`
 * @property text 文本内容
 * @property title tool 块的标题
 * @property status tool 块的状态
 * @property entries plan 块的分条内容
 * @property at 事件时间（Unix 毫秒）
 */
data class BlockEvent(
    val worker: String,
    val n: Long,
    val block: String,
    val kind: String,
    val op: String,
    val text: String? = null,
    val title: String? = null,
    val status: String? = null,
    val entries: List<Pair<String, String>>? = null,
    val at: Long = 0L,
)

/**
 * `device.info` 消息的解析结果：设备展示信息 + 详细信息。
 *
 * @property name 设备名
 * @property os 操作系统
 * @property info 详细信息（arch/hostname/roots/agents…）
 */
data class DeviceInfoMsg(val name: String, val os: String, val info: DeviceInfo)

/**
 * 投递确认器 —— 保证 relay 的重复投递不重复处理，并把 ack 做成累计语义（协议 §3.2 第 2、3 条）。
 *
 * relay 按 seq 顺序投递，因此"已处理的最大 seq"就代表 seq 及之前的全部消息都已处理：
 * - `seq <= maxProcessed` 的 deliver 只需再 ack 一次，不再处理；
 * - 处理完一条新消息后把 maxProcessed 推进到它的 seq，ack 时带上这个值即可累计确认。
 *
 * @param maxProcessed 上次运行已处理的最大 seq（从本地库读回，重装/重启后仍然有效）
 */
class InboxTracker(maxProcessed: Long = 0L) {

    /** 已处理的最大 seq，ack 直接用它 */
    var maxProcessed: Long = maxProcessed
        private set

    /**
     * 判断这条投递是否需要处理。
     *
     * @param seq relay 分配的投递序号
     * @return true 表示新消息，需要处理；false 表示重复投递，只需再 ack
     */
    fun isNew(seq: Long): Boolean = seq > maxProcessed

    /**
     * 处理完成后登记序号：seq 及之前的投递都算已处理。
     *
     * @param seq 刚处理完的投递序号
     */
    fun markProcessed(seq: Long) {
        if (seq > maxProcessed) maxProcessed = seq
    }
}

/**
 * 协议编解码与块合并规则 —— 全部是纯 Kotlin，可被 JVM 单测直接覆盖。
 */
object AgentProtocol {

    /** owner（手机）在 relay 上的固定身份 id */
    const val OWNER_ID = "owner"

    /** 关闭码：凭据无效，停止重连 */
    const val CLOSE_UNAUTHORIZED = 4401

    /** 关闭码：设备已被删除，删掉本地凭据并停止重连 */
    const val CLOSE_DEVICE_REMOVED = 4403

    /** 关闭码：被同身份新连接顶掉，不自动重连 */
    const val CLOSE_REPLACED = 4409

    /**
     * 解码 relay 发来的信封帧。
     *
     * @param text WebSocket 文本帧原文
     * @return 解析出的帧；不是合法 JSON 或 `t` 未知时返回 null（调用方忽略）
     */
    fun decodeServerFrame(text: String): ServerFrame? {
        val root = runCatching { AgentJson.parse(text) }.getOrNull() as? Map<String, Any?> ?: return null
        return when (root.str("t")) {
            "hello" -> ServerFrame.Hello(
                you = root.str("you") ?: "",
                lastId = root.long("last_id") ?: 0L,
                devices = root.arr("devices")?.mapNotNull { parseDeviceSummary(it) },
            )
            "accepted" -> root.long("id")?.let { ServerFrame.Accepted(it) }
            "rejected" -> {
                val id = root.long("id") ?: return null
                ServerFrame.Rejected(id, root.str("error") ?: "")
            }
            "deliver" -> {
                val seq = root.long("seq") ?: return null
                ServerFrame.Deliver(seq, root.str("from") ?: "", root.long("at") ?: 0L, root.obj("msg") ?: emptyMap())
            }
            "presence" -> {
                val device = root.str("device") ?: return null
                ServerFrame.Presence(device, root.bool("online") ?: false, root.long("at") ?: 0L)
            }
            else -> null
        }
    }

    /**
     * 组装 send 信封。`msgJson` 是业务消息的 JSON 文本，原样嵌入（不重新解析，避免多余拷贝）。
     *
     * @param id 发送方自增序号
     * @param to 收件身份（device id）
     * @param msgJson 业务消息 JSON
     * @return 可直接写进 WebSocket 的文本
     */
    fun encodeSend(id: Long, to: String, msgJson: String): String =
        "{\"t\":\"send\",\"id\":$id,\"to\":${AgentJson.stringify(to)},\"msg\":$msgJson}"

    /**
     * 组装累计 ack 信封。
     *
     * @param seq 已处理的最大 seq
     * @return 可直接写进 WebSocket 的文本
     */
    fun encodeAck(seq: Long): String = "{\"t\":\"ack\",\"seq\":$seq}"

    /**
     * 解析设备摘要（`hello.devices[]`、`pair/claim` 响应）。
     *
     * @param value 原始 JSON 值
     * @return 解析结果；缺少 id 时返回 null
     */
    fun parseDeviceSummary(value: Any?): DeviceSummary? {
        val m = value.asStringMap() ?: return null
        val id = m.str("id") ?: return null
        return DeviceSummary(
            id = id,
            name = m.str("name") ?: id,
            os = m.str("os") ?: "",
            online = m.bool("online") ?: false,
            lastSeen = m.long("last_seen"),
            pairedAt = m.long("paired_at") ?: 0L,
        )
    }

    /**
     * 解析 `device.info` 业务消息。
     *
     * @param msg 业务消息
     * @return 解析结果；缺字段时用空串/空列表兜底
     */
    fun parseDeviceInfoMsg(msg: Map<String, Any?>): DeviceInfoMsg = DeviceInfoMsg(
        name = msg.str("name") ?: "",
        os = msg.str("os") ?: "",
        info = DeviceInfo(
            arch = msg.str("arch") ?: "",
            hostname = msg.str("hostname") ?: "",
            daemonVersion = msg.str("daemon_version") ?: "",
            home = msg.str("home") ?: "",
            roots = msg.arr("roots").orEmpty().mapNotNull { it as? String },
            tags = msg.arr("tags").orEmpty().mapNotNull { it as? String },
            agents = msg.arr("agents").orEmpty().mapNotNull { parseAgentInfo(it) },
        ),
    )

    /**
     * 解析一个 agent 的可用情况。
     *
     * @param value 原始 JSON 值
     * @return 解析结果；缺少 id 时返回 null
     */
    fun parseAgentInfo(value: Any?): AgentInfo? {
        val map = value.asStringMap() ?: return null
        val id = map.str("id") ?: return null
        return AgentInfo(
            id = id,
            name = map.str("name") ?: id,
            version = map.str("version"),
            ready = map.bool("ready") ?: false,
            note = map.str("note"),
        )
    }

    /**
     * 解析一个权限选项。
     *
     * @param value 原始 JSON 值
     * @return 解析结果；缺少 option_id 时返回 null
     */
    fun parsePermissionOption(value: Any?): PermissionOption? {
        val map = value.asStringMap() ?: return null
        val optionId = map.str("option_id") ?: return null
        return PermissionOption(
            optionId = optionId,
            name = map.str("name") ?: optionId,
            kind = map.str("kind") ?: "",
        )
    }

    /**
     * 解析 `worker.event` 业务消息。
     *
     * @param msg 业务消息
     * @return 解析结果；缺少 worker/block/kind/op/n 之一时返回 null
     */
    fun parseBlockEvent(msg: Map<String, Any?>): BlockEvent? {
        val worker = msg.str("worker") ?: return null
        val block = msg.str("block") ?: return null
        val kind = msg.str("kind") ?: return null
        val op = msg.str("op") ?: return null
        val n = msg.long("n") ?: return null
        return BlockEvent(
            worker = worker,
            n = n,
            block = block,
            kind = kind,
            op = op,
            text = msg.str("text"),
            title = msg.str("title"),
            status = msg.str("status"),
            entries = parsePlanEntries(msg.arr("entries")),
            at = msg.long("at") ?: 0L,
        )
    }

    /**
     * 解析 plan 块的分条内容。
     *
     * @param values 原始 JSON 数组
     * @return content 与 status 组成的列表；没有数组时返回 null
     */
    fun parsePlanEntries(values: List<Any?>?): List<Pair<String, String>>? {
        if (values == null) return null
        return values.mapNotNull { item ->
            val map = item.asStringMap() ?: return@mapNotNull null
            val content = map.str("content") ?: return@mapNotNull null
            content to (map.str("status") ?: "")
        }
    }

    /**
     * 把协议里的 state 字符串转成枚举。
     *
     * @param raw starting / running / waiting / idle / stopped / failed
     * @return 对应枚举；未知取值返回 null（调用方忽略该消息）
     */
    fun parseWorkerState(raw: String?): WorkerState? = when (raw) {
        "starting" -> WorkerState.STARTING
        "running" -> WorkerState.RUNNING
        "waiting" -> WorkerState.WAITING
        "idle" -> WorkerState.IDLE
        "stopped" -> WorkerState.STOPPED
        "failed" -> WorkerState.FAILED
        else -> null
    }

    /**
     * 把枚举转成协议里的 state 字符串（落库用，保证与线协议一致）。
     *
     * @param state Worker 状态
     * @return 小写 state 字符串
     */
    fun workerStateName(state: WorkerState): String = state.name.lowercase()

    /**
     * 判断一个 worker.event 是否应被应用 —— 按 (worker, n) 去重。
     *
     * @param lastAppliedN 该 Worker 已应用的最大事件序号
     * @param n 本次事件序号
     * @return true 表示新事件；false 表示重复（丢弃）
     */
    fun shouldApplyEvent(lastAppliedN: Long, n: Long): Boolean = n > lastAppliedN

    /**
     * 把 worker.event 应用到已有块上（协议 §4.3）：
     * - `set`：整块替换，未提供的字段变成空；
     * - `append`：只把 text 追加到末尾，其他字段保持原值。
     *
     * @param prev 已有块内容；块还不存在时为 null
     * @param event 本次事件
     * @return 合并后的块内容
     */
    fun applyBlockEvent(prev: BlockData?, event: BlockEvent): BlockData {
        val append = event.op == "append"
        return BlockData(
            block = event.block,
            kind = event.kind,
            text = if (append) (prev?.text ?: "") + (event.text ?: "") else event.text,
            title = if (append && event.title == null) prev?.title else event.title,
            status = if (append && event.status == null) prev?.status else event.status,
            entries = if (append && event.entries == null) prev?.entries else event.entries,
        )
    }
}

/**
 * 把 JSON 解析出来的 Map<*, *> 收敛成 Map<String, Any?>。
 *
 * @return 字符串键的对象；不是对象时返回 null
 */
@Suppress("UNCHECKED_CAST")
private fun Any?.asStringMap(): Map<String, Any?>? = this as? Map<String, Any?>

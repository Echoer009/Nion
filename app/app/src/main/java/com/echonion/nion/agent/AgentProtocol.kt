package com.echonion.nion.agent

import java.util.Base64

/**
 * relay 的设备摘要（`hello.devices` 与 `pair/claim` 的响应）。
 *
 * 设备名、系统、agent 列表都在密文的 `device.info` 里，relay 只知道下面这些。
 *
 * @property id 设备 id（`d_…`，由 sign 公钥推出）
 * @property signPub 设备 sign 公钥（b64）
 * @property boxPub 设备 box 公钥（b64）
 * @property boxSig sign 公钥对 box 公钥的背书（b64）
 * @property online relay 判定的在线状态
 * @property lastSeen 最后一次在线的 Unix 毫秒，从未在线为 null
 * @property pairedAt 配对完成时间（Unix 毫秒）
 */
data class DeviceSummary(
    val id: String,
    val signPub: String,
    val boxPub: String,
    val boxSig: String,
    val online: Boolean,
    val lastSeen: Long?,
    val pairedAt: Long,
)

/**
 * relay 发来的信封帧（协议 §6.1）。未知 `t` 解码为 null，由调用方忽略（向前兼容）。
 */
sealed interface ServerFrame {
    /** 连接成功后的第一帧。user 连接时 devices 非空；lastId 是 relay 已接受的我方最大发送 id。 */
    data class Hello(val you: String, val lastId: Long, val devices: List<DeviceSummary>?) : ServerFrame

    /** 我发出的 id 已入队，可以删掉本地发件箱里的这条。 */
    data class Accepted(val id: Long) : ServerFrame

    /** 我发出的 id 被永久拒绝，也要删掉本地发件箱里的这条。 */
    data class Rejected(val id: Long, val error: String) : ServerFrame

    /** relay 投递一条密文。`id` 是发送方 send 帧的 id（拼 AAD 用）；`box` 只有 pair.confirm 带。 */
    data class Deliver(
        val seq: Long,
        val from: String,
        val id: Long,
        val at: Long,
        val box: String?,
        val ciphertext: String,
    ) : ServerFrame

    /** 队列溢出，丢了 `dropped` 条；占一个 seq，要 ack。 */
    data class Gap(val seq: Long, val dropped: Long) : ServerFrame

    /** 设备上下线（只发给 user）。 */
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
    /** user 块的图片 blob id（协议 §7.7） */
    val images: List<String> = emptyList(),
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
    /** user 块的图片 blob id（协议 §7.7） */
    val images: List<String> = emptyList(),
)

/**
 * `device.info` 消息的解析结果：设备名与系统（relay 看不到，只在密文里）+ 详细信息。
 *
 * @property name 设备名
 * @property os macos / windows / linux
 * @property info 详细信息（arch/hostname/roots/agents…，已带上 name/os）
 */
data class DeviceInfoMsg(val name: String, val os: String, val info: DeviceInfo)

/**
 * 解析后的 `mesh.approval`（协议 §7.6）：别的设备请求在目标设备上动手，等手机审批。
 *
 * @property approval 审批 id，回答时原样带回
 * @property from 发起请求的设备
 * @property via 发起方设备上的那个 Worker
 * @property op 原请求去掉 `req` 与 `via`（fs.write 的 data 换成 size）
 * @property at 请求时间（Unix 毫秒）
 */
data class MeshApprovalMsg(
    val approval: String,
    val from: String,
    val via: MeshVia,
    val op: Map<String, Any?>,
    val at: Long,
)

/**
 * 解析后的 `settings.request`（协议 §7.6）：设备上的 agent 经 MCP 查看或修改设置。
 *
 * @property req 请求 id，回答时原样带回
 * @property action list / get / set
 * @property id 设置项 id（只认 `device.` 开头）
 * @property value 新值（JSON 值原样）
 * @property reason agent 给的理由
 * @property via 发起方设备上的那个 Worker
 */
data class SettingsRequestMsg(
    val req: String,
    val action: String,
    val id: String?,
    val value: Any?,
    val reason: String?,
    val via: MeshVia,
)

/**
 * 投递确认器 —— 保证 relay 的重复投递不重复处理，并把 ack 做成累计语义（协议 §6.3 第 2、3 条）。
 *
 * relay 按 seq 顺序投递，因此「已处理的最大 seq」就代表 seq 及之前的全部消息都已处理：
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

    /**
     * 换服务器后把游标清零（新服务器有自己的队列）。
     */
    fun reset() {
        maxProcessed = 0L
    }
}

/**
 * 协议编解码与块合并规则 —— 全部是纯 Kotlin，可被 JVM 单测直接覆盖。
 */
object AgentProtocol {

    /** 关闭码：设备已被删除 / 转移（收到后清掉信任，等重新配对） */
    const val CLOSE_DEVICE_REMOVED = 4403

    /** 关闭码：被同身份新连接顶掉，不自动重连 */
    const val CLOSE_REPLACED = 4409

    /** 设备间审批卡片里 prompt 摘录的最大字数 */
    private const val MESH_DETAIL_MAX = 300

    /**
     * 解码 relay 发来的信封帧。
     *
     * @param text WebSocket 文本帧原文
     * @return 解析出的帧；不是合法 JSON、`t` 未知或字段不全时返回 null（调用方忽略）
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
                val ciphertext = root.str("ciphertext") ?: return null
                ServerFrame.Deliver(
                    seq = seq,
                    from = root.str("from") ?: "",
                    id = root.long("id") ?: 0L,
                    at = root.long("at") ?: 0L,
                    box = root.str("box"),
                    ciphertext = ciphertext,
                )
            }
            "gap" -> {
                val seq = root.long("seq") ?: return null
                ServerFrame.Gap(seq, root.long("dropped") ?: 0L)
            }
            "presence" -> {
                val device = root.str("device") ?: return null
                ServerFrame.Presence(device, root.bool("online") ?: false, root.long("at") ?: 0L)
            }
            else -> null
        }
    }

    /**
     * 组装 send 信封（协议 §6.1）。`ciphertext` 已加密好，这里只拼 JSON。
     *
     * @param id 发送方自增序号（也是 AAD 里的序号）
     * @param to 收件身份（device id）
     * @param ciphertext `b64(nonce || 密文)`
     * @param box 只有 `pair.confirm` 才带：发送方 box 公钥
     * @return 可直接写进 WebSocket 的文本
     */
    fun encodeSend(id: Long, to: String, ciphertext: String, box: String?): String = buildString {
        append("{\"t\":\"send\",\"id\":").append(id)
        append(",\"to\":").append(AgentJson.stringify(to))
        if (box != null) append(",\"box\":").append(AgentJson.stringify(box))
        append(",\"ciphertext\":").append(AgentJson.stringify(ciphertext))
        append('}')
    }

    /**
     * 组装累计 ack 信封。
     *
     * @param seq 已处理的最大 seq
     * @return 可直接写进 WebSocket 的文本
     */
    fun encodeAck(seq: Long): String = "{\"t\":\"ack\",\"seq\":$seq}"

    /**
     * 解析设备摘要（`hello.devices[]`、`pair/claim`、`GET /v2/devices`）。
     *
     * @param value 原始 JSON 值
     * @return 解析结果；缺 id 或公钥字段时返回 null
     */
    fun parseDeviceSummary(value: Any?): DeviceSummary? {
        val m = value.asStringMap() ?: return null
        return DeviceSummary(
            id = m.str("id") ?: return null,
            signPub = m.str("sign_pub") ?: return null,
            boxPub = m.str("box_pub") ?: return null,
            boxSig = m.str("box_sig") ?: return null,
            online = m.bool("online") ?: false,
            lastSeen = m.long("last_seen"),
            pairedAt = m.long("paired_at") ?: 0L,
        )
    }

    /**
     * 解析带 `devices` 数组的响应（`GET /v2/devices`）。
     *
     * @param root 响应根对象
     * @return 设备列表；没有数组时为空
     */
    fun parseDeviceList(root: Map<String, Any?>): List<DeviceSummary> =
        root.arr("devices").orEmpty().mapNotNull { parseDeviceSummary(it) }

    /**
     * 解析 `device.info` 业务消息。
     *
     * @param msg 业务消息
     * @return 解析结果；缺字段时用空串/空列表兜底
     */
    fun parseDeviceInfoMsg(msg: Map<String, Any?>): DeviceInfoMsg {
        val name = msg.str("name") ?: ""
        val os = msg.str("os") ?: ""
        return DeviceInfoMsg(
            name = name,
            os = os,
            info = DeviceInfo(
                name = name,
                os = os,
                arch = msg.str("arch") ?: "",
                hostname = msg.str("hostname") ?: "",
                daemonVersion = msg.str("daemon_version") ?: "",
                home = msg.str("home") ?: "",
                roots = msg.arr("roots").orEmpty().mapNotNull { it as? String },
                tags = msg.arr("tags").orEmpty().mapNotNull { it as? String },
                agents = msg.arr("agents").orEmpty().mapNotNull { parseAgentInfo(it) },
                // 旧 daemon 不带这两个字段：按协议 §7.5 的默认值处理
                policy = msg.obj("policy")?.let { parseDevicePolicy(it) }
                    ?: DevicePolicy(MeshScope.ROOTS, MeshApprove.ASK),
                agentOverrides = msg.arr("agent_overrides").orEmpty().mapNotNull { parseAgentOverride(it) },
                // 旧 daemon 不带：这台电脑收不了图片，UI 禁用回形针
                supportsImages = msg.bool("image_input") ?: false,
            ),
        )
    }

    /**
     * 解析发起方 Worker（协议 §7.6 的 `via`）。
     *
     * @param value 原始 JSON 值
     * @return 发起方；缺 worker 或 agent 时返回 null
     */
    fun parseVia(value: Any?): MeshVia? {
        val map = value.asStringMap() ?: return null
        return MeshVia(
            worker = map.str("worker") ?: return null,
            agent = map.str("agent") ?: return null,
            title = map.str("title") ?: "",
        )
    }

    /**
     * 解析 `worker.state.origin`（协议 §7.2）：这个 Worker 是别的设备上哪个 Worker 开的。
     *
     * @param value 原始 JSON 值
     * @return 发起者；没有该字段、缺 device 或 worker 时返回 null
     */
    fun parseWorkerRequester(value: Any?): WorkerRequester? {
        val map = value.asStringMap() ?: return null
        return WorkerRequester(
            deviceId = map.str("device") ?: return null,
            workerId = map.str("worker") ?: return null,
        )
    }

    /**
     * 解析 `mesh.approval`（协议 §7.6）。
     *
     * @param msg 业务消息
     * @return 解析结果；缺 approval / from / via / op.type 时返回 null
     */
    fun parseMeshApproval(msg: Map<String, Any?>): MeshApprovalMsg? {
        val op = msg.obj("op") ?: return null
        if (op.str("type") == null) return null
        return MeshApprovalMsg(
            approval = msg.str("approval") ?: return null,
            from = msg.str("from") ?: return null,
            via = parseVia(msg.obj("via")) ?: return null,
            op = op,
            at = msg.long("at") ?: 0L,
        )
    }

    /**
     * 解析 `settings.request`（协议 §7.6）。
     *
     * @param from 消息来源设备（即发起请求的设备）
     * @param msg 业务消息
     * @return 解析结果；缺 req / action / via 时返回 null
     */
    fun parseSettingsRequest(from: String, msg: Map<String, Any?>): SettingsRequestMsg? = SettingsRequestMsg(
        req = msg.str("req") ?: return null,
        action = msg.str("action") ?: return null,
        id = msg.str("id"),
        value = msg["value"],
        reason = msg.str("reason"),
        via = parseVia(msg.obj("via")) ?: return null,
    )

    /**
     * 设备间审批卡片的一句话：「<来源设备名> 上的 <agent> 想在 <目标设备名> 执行命令 / 写文件 / 开 Worker」。
     *
     * @param fromName 发起设备名
     * @param via 发起方 Worker
     * @param targetName 目标设备名
     * @param op 原始操作（`mesh.approval.op`）
     * @return 标题
     */
    fun meshApprovalTitle(fromName: String, via: MeshVia, targetName: String, op: Map<String, Any?>): String {
        val action = when (op.str("type")) {
            "shell.exec" -> "执行命令"
            "fs.write" -> "写文件"
            else -> "开 Worker"
        }
        return "$fromName 上的 ${via.agent} 想在 $targetName $action"
    }

    /**
     * 设备间审批卡片的详情：命令原文与工作目录、路径与大小、agent 与 prompt 摘录。
     *
     * @param op 原始操作（`mesh.approval.op`）
     * @return 详情；缺字段时尽量拼出已有部分
     */
    fun meshApprovalDetail(op: Map<String, Any?>): String = when (op.str("type")) {
        "shell.exec" -> {
            val command = op.str("command").orEmpty()
            val cwd = op.str("cwd").orEmpty()
            if (cwd.isBlank()) command else "$command\n\n工作目录：$cwd"
        }
        "fs.write" -> {
            val path = op.str("path").orEmpty()
            val size = op.long("size") ?: 0L
            "$path（$size 字节）"
        }
        else -> {
            val agent = op.str("agent").orEmpty()
            val cwd = op.str("cwd").orEmpty()
            val prompt = op.str("prompt").orEmpty().take(MESH_DETAIL_MAX)
            if (cwd.isBlank()) "agent：$agent\n$prompt" else "agent：$agent\n工作目录：$cwd\n$prompt"
        }
    }

    /**
     * 解析设备权限（`device.info.policy`，协议 §7.5）。
     *
     * @param value 原始 JSON 值
     * @return 权限；scope / approve 未知时按 roots / ask 处理（协议只定义了这四个取值）
     */
    fun parseDevicePolicy(value: Any?): DevicePolicy {
        val map = value.asStringMap() ?: return DevicePolicy(MeshScope.ROOTS, MeshApprove.ASK)
        return DevicePolicy(
            scope = if (map.str("scope") == "all") MeshScope.ALL else MeshScope.ROOTS,
            approve = if (map.str("approve") == "auto") MeshApprove.AUTO else MeshApprove.ASK,
            spawn = parseSpawnApproval(map.str("spawn")) ?: SpawnApproval.NEVER,
        )
    }

    /**
     * 解析派生审批档位（协议 §7.5 `spawn`）。
     *
     * @param raw never / cross_device / always
     * @return 对应枚举；缺省或未知返回 null
     */
    fun parseSpawnApproval(raw: String?): SpawnApproval? = when (raw) {
        "never" -> SpawnApproval.NEVER
        "cross_device" -> SpawnApproval.CROSS_DEVICE
        "always" -> SpawnApproval.ALWAYS
        else -> null
    }

    /**
     * 派生审批档位的线上取值（也用于手机本地存储）。
     *
     * @param value 档位
     * @return never / cross_device / always
     */
    fun spawnApprovalName(value: SpawnApproval): String = when (value) {
        SpawnApproval.NEVER -> "never"
        SpawnApproval.CROSS_DEVICE -> "cross_device"
        SpawnApproval.ALWAYS -> "always"
    }

    /**
     * 解析一条 `[[agents]]` 覆盖（`device.info.agent_overrides[]` 与 `device.config.set.agents[]`）。
     *
     * @param value 原始 JSON 值
     * @return 覆盖项；缺少 id 时返回 null
     */
    fun parseAgentOverride(value: Any?): AgentOverride? {
        val map = value.asStringMap() ?: return null
        return AgentOverride(
            id = map.str("id") ?: return null,
            name = map.str("name"),
            command = map.arr("command").orEmpty().mapNotNull { it as? String },
            env = map.obj("env").orEmpty().mapNotNull { (key, item) -> (item as? String)?.let { key to it } }.toMap(),
        )
    }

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
            icon = map.str("icon"),
            ready = map.bool("ready") ?: false,
            note = map.str("note"),
            // 旧 daemon 不带这个字段：按协议 §7.2 当作 false（不显示「接入已有会话」）
            sessions = map.bool("sessions") ?: false,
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
        return BlockEvent(
            worker = msg.str("worker") ?: return null,
            n = msg.long("n") ?: return null,
            block = msg.str("block") ?: return null,
            kind = msg.str("kind") ?: return null,
            op = msg.str("op") ?: return null,
            text = msg.str("text"),
            title = msg.str("title"),
            status = msg.str("status"),
            entries = parsePlanEntries(msg.arr("entries")),
            at = msg.long("at") ?: 0L,
            images = msg.arr("images").orEmpty().mapNotNull { it.asStringMap()?.str("blob") },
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
     * 解析一道提问。
     *
     * @param value 原始 JSON 值
     * @return 解析结果；缺少 id 时返回 null
     */
    fun parseAskQuestion(value: Any?): AskQuestion? {
        val map = value.asStringMap() ?: return null
        return AskQuestion(
            id = map.str("id") ?: return null,
            question = map.str("question") ?: "",
            options = map.arr("options").orEmpty().mapNotNull { item ->
                val option = item.asStringMap() ?: return@mapNotNull null
                AskOption(option.str("label") ?: return@mapNotNull null, option.str("description"))
            },
            multi = map.bool("multi") ?: false,
            recommended = map.long("recommended")?.toInt(),
        )
    }

    /**
     * 把回答编成 `worker.answer` 的 `answers` 字段。
     *
     * @param answers 回答；null 表示拒绝回答，线上协议里就是 JSON null
     * @return 可交给 [AgentJson.stringify] 的值
     */
    fun encodeAnswers(answers: List<AskAnswer>?): Any? = answers?.map { answer ->
        mapOf(
            "id" to answer.id,
            "selected" to answer.selected,
            "custom" to answer.custom,
        )
    }

    /**
     * 编 `mesh.roster` 请求（协议 §7.6）：把手机签好的设备名单发给一台设备。
     *
     * @param roster `b64(payload_json).b64(sig)` 形式的名单
     * @return 业务消息
     */
    fun encodeMeshRoster(roster: String): Map<String, Any?> = mapOf(
        "type" to "mesh.roster",
        "roster" to roster,
    )

    /**
     * 编 `mesh.approval.decide` 请求（协议 §7.6）：回答一次设备间审批。
     *
     * @param approval 审批 id（来自 `mesh.approval`）
     * @param allow true 才允许目标设备执行
     * @return 业务消息
     */
    fun encodeMeshApprovalDecide(approval: String, allow: Boolean): Map<String, Any?> = mapOf(
        "type" to "mesh.approval.decide",
        "approval" to approval,
        "allow" to allow,
    )

    /**
     * 编 `settings.result` 请求（协议 §7.6）：把设置请求的执行结果回给设备。
     *
     * @param req 设备发来的请求 id
     * @param result 伙伴 settings 工具返回的 JSON 对象原样
     * @return 业务消息
     */
    fun encodeSettingsResult(req: String, result: Any?): Map<String, Any?> = mapOf(
        "type" to "settings.result",
        "req" to req,
        "result" to result,
    )

    /**
     * 编 `session.list` 请求（协议 §7.8）：列这个 agent 在电脑上已有的会话。
     *
     * @param req 手机生成的请求 id（`r_<uuid 去横线>`），设备原样带回
     * @param agent agent id（必须 `ready && sessions`）
     * @param cwd 只看这个目录下的会话；null / 空串表示不过滤（设备不拿它做 roots 检查，也不传给 ACP）
     * @return 业务消息
     */
    fun encodeSessionList(req: String, agent: String, cwd: String?): Map<String, Any?> = buildMap {
        put("type", "session.list")
        put("req", req)
        put("agent", agent)
        // 协议里 cwd 是可选的：不给就不过滤，避免设备拿空路径去过 roots 检查而报 out_of_scope
        if (!cwd.isNullOrBlank()) put("cwd", cwd)
    }

    /**
     * 编 `worker.spawn`（协议 §7.1）。
     *
     * @param parent 父 Worker id：用户在主 Worker 详情页手动加子 Worker 时带（§7.10）；普通新建为 null，不带这个键
     * @return 业务消息
     */
    fun encodeWorkerSpawn(
        worker: String,
        agent: String,
        cwd: String,
        title: String,
        prompt: String,
        parent: String? = null,
    ): Map<String, Any?> = buildMap {
        put("type", "worker.spawn")
        put("worker", worker)
        put("agent", agent)
        put("cwd", cwd)
        put("title", title)
        put("prompt", prompt)
        if (parent != null) put("parent", parent)
    }

    /**
     * 编只带一个 Worker id 的指令（`worker.archive` / `worker.unarchive` / `worker.delete` / `worker.cancel`，协议 §7.10）。
     *
     * @param type 消息类型
     * @param worker Worker id
     * @return 业务消息
     */
    fun encodeWorkerCommand(type: String, worker: String): Map<String, Any?> =
        mapOf("type" to type, "worker" to worker)

    /**
     * 编 `worker.reorder`（协议 §7.10）：同一父级下的新顺序。
     *
     * @param parent 父 Worker；顶层为 null（键照样带上，值为 null）
     * @param workers 新顺序
     * @return 业务消息
     */
    fun encodeWorkerReorder(parent: String?, workers: List<String>): Map<String, Any?> =
        mapOf("type" to "worker.reorder", "parent" to parent, "workers" to workers)

    /**
     * `worker.state` 里的层级字段（协议 §7.10）。daemon 每次都带全，所以直接覆盖本地值。
     *
     * @property parent 父 Worker id
     * @property parentDevice 父 Worker 所在设备
     * @property depth 层级 0..2
     * @property keep false = 一次性
     * @property sort 同父级内顺序
     * @property archivedAt 归档时间
     */
    data class WorkerHierarchy(
        val parent: String?,
        val parentDevice: String?,
        val depth: Int,
        val keep: Boolean,
        val sort: Long,
        val archivedAt: Long?,
    )

    /**
     * 从 `worker.state` 里取层级字段。
     *
     * @param msg 业务消息
     * @return 层级字段；缺省按顶层、保留、排序 0 处理
     */
    fun parseWorkerHierarchy(msg: Map<String, Any?>): WorkerHierarchy = WorkerHierarchy(
        parent = msg.str("parent"),
        parentDevice = msg.str("parent_device"),
        depth = (msg.long("depth") ?: 0L).toInt(),
        keep = msg["keep"] as? Boolean ?: true,
        sort = msg.long("sort") ?: 0L,
        archivedAt = msg.long("archived_at"),
    )

    /**
     * 编 `worker.attach` 请求（协议 §7.8）：把电脑上 agent 已有的会话挂成一个 Worker。
     *
     * @param worker 手机生成的 Worker id（`w_<uuid 去横线>`）；同 id 重投设备侧幂等
     * @param agent agent id（必须 `ready && sessions`）
     * @param sessionId [AgentSession.sessionId] 原样
     * @param cwd 会话的工作目录（必须仍在设备 roots 之下）
     * @param title 手机侧卡片标题
     * @return 业务消息
     */
    fun encodeWorkerAttach(
        worker: String,
        agent: String,
        sessionId: String,
        cwd: String,
        title: String,
    ): Map<String, Any?> = mapOf(
        "type" to "worker.attach",
        "worker" to worker,
        "agent" to agent,
        "session_id" to sessionId,
        "cwd" to cwd,
        "title" to title,
    )

    /**
     * 编 `schedule.set` 请求（协议 §7.9）：新建或整体替换一条定时任务（同 id 替换）。
     *
     * 触发方式编成 `trigger` 对象（`{"kind":"cron","expr":…}` / `{"kind":"at","ms":…}`）：
     * 以后加 `event` 之类的新 kind 时只多一个分支，不必再改 `schedule` 的其它字段。
     *
     * `mode` / `keep`（协议 §7.9）总是显式下发：`new` 模式的自动归档靠 `keep`，
     * `same` 模式的默认 Worker 由设备在 `worker` 为空时建。
     *
     * @param req 手机生成的请求 id，设备原样带回
     * @param schedule 任务（`next_run` / `last_*` 这些设备侧字段不发给设备）
     * @return 业务消息
     */
    fun encodeScheduleSet(req: String, schedule: DeviceSchedule): Map<String, Any?> = mapOf(
        "type" to "schedule.set",
        "req" to req,
        "schedule" to mapOf(
            "id" to schedule.id,
            "title" to schedule.title,
            "agent" to schedule.agent,
            "cwd" to schedule.cwd,
            "prompt" to schedule.prompt,
            "trigger" to encodeScheduleTrigger(schedule.trigger),
            "enabled" to schedule.enabled,
            "worker" to schedule.worker,
            // 协议取值是小写：new = 每次新开，same = 固定一个 Worker
            "mode" to when (schedule.mode) {
                ScheduleMode.NEW -> "new"
                ScheduleMode.SAME -> "same"
            },
            "keep" to schedule.keep,
        ),
    )

    /**
     * 把触发方式编成协议里的 `trigger` 对象（协议 §7.9）。
     *
     * 手机 → 设备的 `schedule.set` 与落库的 JSON 列共用它，保证两边形状永远一致。
     *
     * @param trigger 触发方式
     * @return `{"kind":"cron","expr":…}` 或 `{"kind":"at","ms":…}`
     */
    fun encodeScheduleTrigger(trigger: ScheduleTrigger): Map<String, Any?> = when (trigger) {
        is ScheduleTrigger.Cron -> mapOf("kind" to "cron", "expr" to trigger.expr)
        is ScheduleTrigger.At -> mapOf("kind" to "at", "ms" to trigger.ms)
    }

    /**
     * 解析 `trigger` 对象（协议 §7.9）。
     *
     * 不认识的 `kind`（比如以后 daemon 加的 `event`）返回 null，由 [parseSchedule] 丢掉整条任务 ——
     * 旧手机没有编辑这种任务的能力，显示出来只会让用户改坏它。
     *
     * @param value 原始 JSON 值
     * @return 触发方式；kind 未知或字段缺失时返回 null
     */
    fun parseScheduleTrigger(value: Any?): ScheduleTrigger? {
        val map = value.asStringMap() ?: return null
        return when (map.str("kind")) {
            "cron" -> map.str("expr")?.let { ScheduleTrigger.Cron(it) }
            "at" -> map.long("ms")?.let { ScheduleTrigger.At(it) }
            else -> null
        }
    }

    /**
     * 编 `schedule.delete` 请求（协议 §7.9）。
     *
     * @param req 手机生成的请求 id
     * @param id 要删的任务 id
     * @return 业务消息
     */
    fun encodeScheduleDelete(req: String, id: String): Map<String, Any?> = mapOf(
        "type" to "schedule.delete",
        "req" to req,
        "id" to id,
    )

    /**
     * 编 `schedule.run` 请求（协议 §7.9）：立刻跑一次，不改下次触发时间。
     *
     * @param req 手机生成的请求 id
     * @param id 要跑的任务 id
     * @return 业务消息
     */
    fun encodeScheduleRun(req: String, id: String): Map<String, Any?> = mapOf(
        "type" to "schedule.run",
        "req" to req,
        "id" to id,
    )

    /**
     * 编 `fs.list` 请求（协议 §7.4）。
     *
     * @param req 手机生成的请求 id（`r_<uuid 去横线>`），设备原样带回
     * @param path 绝对路径，或相对 home 的路径
     * @return 业务消息
     */
    fun encodeFsList(req: String, path: String): Map<String, Any?> = mapOf(
        "type" to "fs.list",
        "req" to req,
        "path" to path,
    )

    /**
     * 编 `fs.read` 请求（协议 §7.4）。
     *
     * @param req 手机生成的请求 id
     * @param path 绝对路径，或相对 home 的路径
     * @param offset 起始偏移
     * @param limit 最多读多少字节（设备上限 512 KiB）
     * @return 业务消息
     */
    fun encodeFsRead(req: String, path: String, offset: Long, limit: Int): Map<String, Any?> = mapOf(
        "type" to "fs.read",
        "req" to req,
        "path" to path,
        "offset" to offset,
        "limit" to limit,
    )

    /**
     * 编 `fs.write` 请求（协议 §7.4）。
     *
     * @param req 手机生成的请求 id
     * @param path 绝对路径，或相对 home 的路径
     * @param data 这一块的原始字节，编码成标准 base64（带 padding）
     * @param append false 创建或截断后写，true 追加
     * @return 业务消息
     */
    fun encodeFsWrite(req: String, path: String, data: ByteArray, append: Boolean): Map<String, Any?> = mapOf(
        "type" to "fs.write",
        "req" to req,
        "path" to path,
        "data" to Base64.getEncoder().encodeToString(data),
        "append" to append,
    )

    /**
     * 编一条 `worker.blob` 分片（协议 §7.7）。
     *
     * 一张图按 [AgentHub] 固定的片长切开，`blob` 由手机生成；同片重发幂等，
     * 顺序不影响设备侧按 `seq` 重组。
     *
     * @param worker Worker id
     * @param blob blob id（`b_<uuid 去横线>`）
     * @param seq 这一片的序号（0 起）
     * @param total 总片数
     * @param mime 媒体类型（手机统一 `image/jpeg`）
     * @param data 这一片的原始字节，编码成标准 base64（带 padding）
     * @return 业务消息
     */
    fun encodeWorkerBlob(
        worker: String,
        blob: String,
        seq: Int,
        total: Int,
        mime: String,
        data: ByteArray,
    ): Map<String, Any?> = mapOf(
        "type" to "worker.blob",
        "worker" to worker,
        "blob" to blob,
        "seq" to seq,
        "total" to total,
        "mime" to mime,
        "data" to Base64.getEncoder().encodeToString(data),
    )

    /**
     * 编 `shell.exec` 请求（协议 §7.4）。
     *
     * @param req 手机生成的请求 id
     * @param cwd 执行目录（设备按其 scope 检查）
     * @param command 要执行的命令
     * @param timeoutMs 超时毫秒（设备上限 600000）
     * @return 业务消息
     */
    fun encodeShellExec(req: String, cwd: String, command: String, timeoutMs: Long): Map<String, Any?> = mapOf(
        "type" to "shell.exec",
        "req" to req,
        "cwd" to cwd,
        "command" to command,
        "timeout_ms" to timeoutMs,
    )

    /**
     * 编 `mesh.policy.set` 请求（协议 §7.5）。
     *
     * @param policy 新的设备权限
     * @return 业务消息
     */
    fun encodeMeshPolicySet(policy: DevicePolicy): Map<String, Any?> = mapOf(
        "type" to "mesh.policy.set",
        "scope" to policy.scope.wire(),
        "approve" to policy.approve.wire(),
        "spawn" to spawnApprovalName(policy.spawn),
    )

    /**
     * 把设备权限编成协议里的形状（`mesh.policy.set` 与 `device.info.policy` 同形，协议 §7.5）。
     *
     * @param policy 设备权限
     * @return `{"scope","approve","spawn"}`
     */
    fun encodeDevicePolicy(policy: DevicePolicy): Map<String, Any?> = mapOf(
        "scope" to policy.scope.wire(),
        "approve" to policy.approve.wire(),
        "spawn" to spawnApprovalName(policy.spawn),
    )

    /**
     * 编 `device.config.set` 请求（协议 §7.5）。
     *
     * @param config 整体替换的设备配置
     * @return 业务消息
     */
    fun encodeDeviceConfigSet(config: DeviceConfig): Map<String, Any?> = mapOf(
        "type" to "device.config.set",
        "name" to config.name,
        "tags" to config.tags,
        "roots" to config.roots,
        "agents" to config.agents.map { encodeAgentOverride(it) },
    )

    /**
     * 把一条 `[[agents]]` 覆盖编成协议里的形状（协议 §7.5）。
     *
     * @param override 覆盖项
     * @return 可交给 [AgentJson.stringify] 的对象
     */
    fun encodeAgentOverride(override: AgentOverride): Map<String, Any?> = mapOf(
        "id" to override.id,
        "name" to override.name,
        "command" to override.command,
        "env" to override.env,
    )

    /**
     * 解析 `fs.list_result`（协议 §7.4）。
     *
     * @param msg 业务消息
     * @return 目录列表；path 缺失时为空串（协议里设备必定带回它）
     */
    fun parseFsListResult(msg: Map<String, Any?>): DirListing = DirListing(
        path = msg.str("path") ?: "",
        entries = msg.arr("entries").orEmpty().mapNotNull { parseDirEntry(it) },
        truncated = msg.bool("truncated") ?: false,
    )

    /**
     * 解析目录里的一项。
     *
     * @param value 原始 JSON 值
     * @return 目录项；缺少 name 时返回 null
     */
    fun parseDirEntry(value: Any?): DirEntry? {
        val map = value.asStringMap() ?: return null
        return DirEntry(
            name = map.str("name") ?: return null,
            kind = map.str("kind") ?: "other",
            size = map.long("size") ?: 0L,
            mtime = map.long("mtime"),
        )
    }

    /**
     * 解析 `fs.read_result`（协议 §7.4），`data` 按标准 base64（带 padding）解码。
     *
     * @param msg 业务消息
     * @return 读到的一段
     * @throws DeviceOpException `data` 不是合法 base64（协议里对应 bad_request）
     */
    fun parseFsReadResult(msg: Map<String, Any?>): FileChunk {
        val data = msg.str("data") ?: ""
        val bytes = try {
            Base64.getDecoder().decode(data)
        } catch (e: IllegalArgumentException) {
            throw DeviceOpException("bad_request", "fs.read_result 的 data 不是合法 base64")
        }
        return FileChunk(
            path = msg.str("path") ?: "",
            size = msg.long("size") ?: 0L,
            offset = msg.long("offset") ?: 0L,
            bytes = bytes,
            eof = msg.bool("eof") ?: false,
        )
    }

    /**
     * 解析 `fs.write_result`（协议 §7.4）。
     *
     * @param msg 业务消息
     * @return 规范化后的绝对路径与写后文件长度
     */
    fun parseFsWriteResult(msg: Map<String, Any?>): Pair<String, Long> =
        (msg.str("path") ?: "") to (msg.long("size") ?: 0L)

    /**
     * 解析 `shell.exec_result`（协议 §7.4）。
     *
     * @param msg 业务消息
     * @return 执行结果；`exit_code` 为 null 表示超时被杀或被信号终止
     */
    fun parseShellExecResult(msg: Map<String, Any?>): ExecResult = ExecResult(
        exitCode = msg.long("exit_code")?.toInt(),
        stdout = msg.str("stdout") ?: "",
        stderr = msg.str("stderr") ?: "",
        truncated = msg.bool("truncated") ?: false,
        timedOut = msg.bool("timed_out") ?: false,
    )

    /**
     * 解析 `session.list_result`（协议 §7.8）。
     *
     * @param msg 业务消息
     * @return 会话列表；元素缺 `session_id` 时丢弃该条
     */
    fun parseSessionListResult(msg: Map<String, Any?>): List<AgentSession> =
        msg.arr("sessions").orEmpty().mapNotNull { parseSession(it) }

    /**
     * 解析一条已有会话（协议 §7.8 `sessions[]`）。
     *
     * @param value 原始 JSON 值
     * @return 会话；缺 `session_id` 时返回 null
     */
    fun parseSession(value: Any?): AgentSession? {
        val map = value.asStringMap() ?: return null
        return AgentSession(
            sessionId = map.str("session_id") ?: return null,
            cwd = map.str("cwd") ?: "",
            title = map.str("title"),
            updatedAt = map.long("updated_at"),
            worker = map.str("worker"),
        )
    }

    /**
     * 解析 `schedule.list`（协议 §7.9）：带 `req` 时是某个请求的回应，不带时是设备触发后的整体推送。
     *
     * @param msg 业务消息
     * @return 该设备的全部任务（设备已按 `id` 排序）；元素缺 `id` 时丢弃该条
     */
    fun parseScheduleList(msg: Map<String, Any?>): List<DeviceSchedule> =
        msg.arr("schedules").orEmpty().mapNotNull { parseSchedule(it) }

    /**
     * 解析一条定时任务（协议 §7.9 的 schedule 对象 + `next_run` / `last_*`）。
     *
     * 手机 → 设备的方向也用它（[encodeScheduleSet] 反向），编辑表单回显时字段一一对应。
     * `trigger.kind` 不认识（例如以后才有的事件触发）时返回 null，由调用方丢掉整条 ——
     * 这是 **整条跳过** 而不是"当作没有触发方式"，避免把不认识的任务显示成可编辑的空任务。
     *
     * @param value 原始 JSON 值
     * @return 任务；缺 `id` 或缺/不认识 `trigger` 时返回 null
     */
    fun parseSchedule(value: Any?): DeviceSchedule? {
        val map = value.asStringMap() ?: return null
        return DeviceSchedule(
            id = map.str("id") ?: return null,
            title = map.str("title") ?: "",
            agent = map.str("agent") ?: "",
            cwd = map.str("cwd") ?: "",
            prompt = map.str("prompt") ?: "",
            trigger = parseScheduleTrigger(map.obj("trigger")) ?: return null,
            // 设备一定会带 enabled；缺了按"启用"处理，免得界面把任务显示成关掉的
            enabled = map.bool("enabled") ?: true,
            worker = map.str("worker"),
            // 旧 daemon 不带 mode：按 new（每次新开 Worker）解析；不认识的新取值同样按 new 兜底
            mode = when (map.str("mode")) {
                "same" -> ScheduleMode.SAME
                else -> ScheduleMode.NEW
            },
            // 旧 daemon 不带 keep：按 3 解析（协议缺省值）
            keep = map.long("keep")?.toInt() ?: 3,
            nextRun = map.long("next_run"),
            lastRun = map.long("last_run"),
            lastWorker = map.str("last_worker"),
            lastError = map.str("last_error"),
        )
    }

    /**
     * 解析 `op.error`（协议 §7.4 的失败回应）。
     *
     * @param msg 业务消息
     * @return 带设备侧 code 与 message 的失败
     */
    fun parseOpError(msg: Map<String, Any?>): DeviceOpException =
        DeviceOpException(msg.str("code") ?: "", msg.str("message") ?: "")

    /**
     * 把协议里的 state 字符串转成枚举。
     *
     * @param raw starting / running / waiting / idle / failed / archived
     * @return 对应枚举；未知取值返回 null（调用方忽略该消息）
     */
    fun parseWorkerState(raw: String?): WorkerState? = when (raw) {
        "starting" -> WorkerState.STARTING
        "running" -> WorkerState.RUNNING
        "waiting" -> WorkerState.WAITING
        "idle" -> WorkerState.IDLE
        "failed" -> WorkerState.FAILED
        "archived" -> WorkerState.ARCHIVED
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
     * 把 worker.event 应用到已有块上（协议 §9）：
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
            // 图片只在 set 时写入（assistant 的 append 不该把图片清掉）
            images = if (event.images.isNotEmpty()) event.images else prev?.images.orEmpty(),
        )
    }

    /**
     * 解析已登录账号（`Me.account` 与 `POST /v2/login/redeem` 的响应）。
     *
     * @param value 原始 JSON 值
     * @return 账号；null 值、缺字段或 provider 未知时返回 null
     */
    fun parseAccount(value: Any?): AgentAccount? {
        val map = value.asStringMap() ?: return null
        val provider = when (map.str("provider")) {
            "email" -> LoginProvider.EMAIL
            "discord" -> LoginProvider.DISCORD
            else -> return null
        }
        return AgentAccount(
            id = map.str("id") ?: return null,
            provider = provider,
            display = map.str("display") ?: "",
        )
    }

    /**
     * 解析一个 Team。
     *
     * @param value 原始 JSON 值
     * @return Team；缺 id 时返回 null
     */
    fun parseTeam(value: Any?): AgentTeam? {
        val map = value.asStringMap() ?: return null
        return AgentTeam(
            id = map.str("id") ?: return null,
            name = map.str("name") ?: "",
            role = if (map.str("role") == "owner") TeamRole.OWNER else TeamRole.MEMBER,
            createdAt = map.long("created_at") ?: 0L,
        )
    }

    /**
     * 解析一个 Team 成员。
     *
     * @param value 原始 JSON 值
     * @return 成员；缺 account_id 时返回 null
     */
    fun parseTeamMember(value: Any?): TeamMember? {
        val map = value.asStringMap() ?: return null
        val provider = when (map.str("provider")) {
            "email" -> LoginProvider.EMAIL
            "discord" -> LoginProvider.DISCORD
            else -> return null
        }
        return TeamMember(
            accountId = map.str("account_id") ?: return null,
            display = map.str("display") ?: "",
            provider = provider,
            role = if (map.str("role") == "owner") TeamRole.OWNER else TeamRole.MEMBER,
            joinedAt = map.long("joined_at") ?: 0L,
        )
    }

    /**
     * 解析邀请链接（`POST /v2/teams/{id}/invites` 的响应）。
     *
     * @param value 原始 JSON 值
     * @return 邀请；缺 token 时返回 null
     */
    fun parseTeamInvite(value: Any?): TeamInvite? {
        val map = value.asStringMap() ?: return null
        return TeamInvite(
            token = map.str("token") ?: return null,
            url = map.str("url") ?: "",
            expiresAt = map.long("expires_at") ?: 0L,
        )
    }
}

/**
 * 权限范围的线上取值（协议 §7.5）。
 *
 * @return `roots` / `all`
 */
private fun MeshScope.wire(): String = when (this) {
    MeshScope.ROOTS -> "roots"
    MeshScope.ALL -> "all"
}

/**
 * 确认策略的线上取值（协议 §7.5）。
 *
 * @return `ask` / `auto`
 */
private fun MeshApprove.wire(): String = when (this) {
    MeshApprove.ASK -> "ask"
    MeshApprove.AUTO -> "auto"
}

/**
 * 把 JSON 解析出来的 Map<*, *> 收敛成 Map<String, Any?>。
 *
 * @return 字符串键的对象；不是对象时返回 null
 */
@Suppress("UNCHECKED_CAST")
internal fun Any?.asStringMap(): Map<String, Any?>? = this as? Map<String, Any?>

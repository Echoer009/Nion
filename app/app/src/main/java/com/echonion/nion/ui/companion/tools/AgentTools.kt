package com.echonion.nion.ui.companion.tools

import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentHubRegistry
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.DeviceInfo
import com.echonion.nion.agent.DeviceOpException
import com.echonion.nion.agent.DeviceSchedule
import com.echonion.nion.agent.MeshApprove
import com.echonion.nion.agent.MeshScope
import com.echonion.nion.agent.ScheduleMode
import com.echonion.nion.agent.ScheduleTrigger
import com.echonion.nion.agent.WorkerOrigin
import com.echonion.nion.agent.WorkerState
import org.json.JSONArray
import org.json.JSONObject
import uniffi.nion_core.NionCore

/**
 * Super Agent 工具组 —— 让伙伴成为 Router，把电脑上的活派给 Worker。
 *
 * 1.0 起 Super Agent 是正式功能，Agent tab 常驻，这套工具一直注入给 LLM。
 *
 * 设计要点：
 * - Worker 列表 / 设备列表都通过工具实时获取，**不**放进系统提示词，
 *   避免每次 Worker 状态变化就把提示词前缀打乱、丢掉 API 前缀缓存。
 * - 设备、Worker 的唯一数据来源是 [AgentHubRegistry.api]（AgentContract.kt），
 *   本文件不碰 relay / 网络 / daemon。
 * - 派活（spawn）前在本地做三项校验（设备已配对、agent 就绪、cwd 在 roots 下），
 *   不满足时返回 `{"error": "..."}` 让模型自己改参数重试，而不是抛出异常。
 */
object AgentTools {

    /** 本工具组全部工具，按 Router 的决策顺序排列：看设备 → 直接读写/执行 → 看 Worker → 派活 → 传话 → 接入已有会话 → 定时 → 停掉 */
    val all: List<Tool> = listOf(
        AgentDevicesTool,
        DeviceFsTool,
        DeviceExecTool,
        AgentWorkersTool,
        AgentSpawnTool,
        AgentSendTool,
        AgentSessionsTool,
        AgentAttachTool,
        AgentScheduleTool,
        AgentStopTool,
    )
}

/**
 * 设备名 —— 唯一来源是密文里的 `device.info`；还没收到 `device.info` 时用设备 id。
 *
 * @return 给模型看/给用户看的设备名
 */
private fun AgentDevice.displayName(): String = info?.name ?: id

/**
 * 把字符串列表转成 JSONArray（避免依赖 org.json 的 Collection 构造函数重载差异）。
 *
 * @param items 字符串列表
 * @return 对应的 JSON 数组
 */
private fun stringArray(items: List<String>): JSONArray = JSONArray().apply {
    for (item in items) put(item)
}

/**
 * Worker 状态转成协议里的小写取值（starting / running / waiting / idle / failed / archived）。
 * 回传给 LLM 的 JSON 与协议文档保持同一套词汇，模型才能真正理解 `waiting` 的含义。
 *
 * @param state Worker 状态枚举
 * @return 协议中的小写状态字符串
 */
private fun WorkerState.wire(): String = name.lowercase()

/**
 * 判断 cwd 是否落在某台设备允许的根目录之下。
 *
 * 只做字符串层面的规范化：统一成 `/`、去掉末尾斜杠；
 * windows / macos 按不区分大小写比较（这两套文件系统通常不区分），linux 按区分大小写比较。
 * 真正能否开工由 daemon 校验（见协议 5：cwd 不存在或不在 roots 下会 failed），
 * 这里只是提前拦下明显写错的 cwd，让模型改参数。
 *
 * @param cwd   模型给出的工作目录
 * @param roots 设备申报的允许根目录
 * @param os    设备系统（macos / windows / linux）
 * @return true 表示 cwd 在某个 root 之下（或等于该 root）
 */
private fun isCwdUnderRoots(cwd: String, roots: List<String>, os: String): Boolean {
    fun normalize(path: String): String {
        var p = path.replace('\\', '/').trimEnd('/')
        // 盘符路径统一成小写再比较（windows 不区分大小写；C:/ 与 c:/ 是同一个位置）
        if (os == "windows" || os == "macos") p = p.lowercase()
        return p
    }

    val target = normalize(cwd)
    if (target.isEmpty()) return false
    return roots.any { root ->
        val r = normalize(root)
        r.isNotEmpty() && (target == r || target.startsWith("$r/"))
    }
}

/**
 * 按 id 找设备；找不到时给出可用设备清单，方便模型下一轮直接选对。
 *
 * @param devices 全部已配对设备
 * @param deviceId 模型给出的设备 id
 * @return 命中的设备，未命中返回 null
 */
private fun findDevice(devices: List<AgentDevice>, deviceId: String): AgentDevice? =
    devices.firstOrNull { it.id == deviceId }

/**
 * 生成"没找到设备"的错误 JSON，附带当前设备 id / 名字 / 在线状态。
 *
 * @param devices 全部已配对设备
 * @param deviceId 模型给出的设备 id
 * @return 错误 JSON 字符串
 */
private fun deviceNotFound(devices: List<AgentDevice>, deviceId: String): String {
    val available = JSONArray().apply {
        for (d in devices) {
            put(JSONObject().apply {
                put("id", d.id)
                put("name", d.displayName())
                put("online", d.online)
            })
        }
    }
    return JSONObject().apply {
        put("error", "没有 id 为 $deviceId 的已配对设备，先调用 agent_devices 看可用设备")
        put("devices", available)
    }.toString()
}

/**
 * 设备上的文件/命令操作失败（[DeviceOpException]）转成给模型的错误 JSON。
 *
 * 越界（out_of_scope）改写成人话，并把出路告诉模型（用 settings 工具申请改成 all）；
 * 其余错误（not_found / is_dir / too_large / io / timeout …）直接用 daemon 的原话，
 * 里面往往带着系统错误原文，模型照着改参数或如实告诉用户。
 *
 * @param e      设备操作异常（协议 op.error，或手机侧的 timeout / unknown_device）
 * @param device 目标设备
 * @param target 本次操作的对象（文件工具传路径，命令工具传 cwd），用于拼越界提示
 * @return {"error": "...", "code": "..."}
 */
private fun deviceOpError(e: DeviceOpException, device: AgentDevice, target: String): String {
    val name = device.displayName()
    val message = if (e.code == "out_of_scope") {
        val roots = device.info?.roots.orEmpty().joinToString(", ").ifEmpty { "无" }
        "$target 不在 $name 允许的范围内（roots：$roots）。" +
            "需要的话可以用 settings 工具申请把 device.${device.id}.scope 改成 all"
    } else {
        e.message.orEmpty()
    }
    return JSONObject().apply {
        put("error", message)
        put("code", e.code)
    }.toString()
}

/**
 * agent_devices —— 列出用户的电脑/服务器。
 *
 * 返回每台设备的 id、名字、系统、在线状态、**只列 ready 的** agent id、允许工作的根目录、标签。
 * Router 派活前必须调用它：确认哪台设备在线、上面有哪些 agent 可用、cwd 能落在哪个 root 下。
 */
object AgentDevicesTool : Tool {

    override val name = "agent_devices"

    override val affectsData = emptySet<DataType>()

    override val description =
        "列出用户的电脑/服务器（每台都跑着 nion-daemon）：id、名字、系统、是否在线、" +
            "可用的 agent（只列 ready 的）、允许工作的根目录 roots、标签 tags、策略 policy、home。" +
            "policy.scope=roots 表示这台设备的文件读写/命令只能在 roots 之下操作，" +
            "scope=all 才不限；policy.approve=ask 表示写文件、执行命令每次都要用户确认。" +
            "你是路由器：需要电脑干的活（写代码、跑命令、处理文件、长时间盯着）派给 Worker 之前，" +
            "先调用本工具确认设备在线、agent 就绪、cwd 落在 roots 下。" +
            "离线但已配对的设备也能派活（消息会排队，等它上线再发）。"

    /** 无参数：设备清单本身就是全量快照 */
    private val schema = """
    {
        "type": "object",
        "properties": {},
        "required": []
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 读取 hub 里的设备快照并转成 JSON。
     *
     * @param params 空参数对象
     * @param core   NionCore 单例（本工具不读本地数据，接口要求传入）
     * @return 设备清单 JSON：{"devices":[{id,name,os,online,last_seen,agents:[id],roots:[],tags:[],home,policy:{scope,approve}}]}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val api = AgentHubRegistry.api
        val devices = JSONArray().apply {
            for (device in api.devices.value) {
                put(JSONObject().apply {
                    put("id", device.id)
                    put("name", device.displayName())
                    // 系统决定 cwd 路径大小写敏感与否，只在 device.info 里
                    put("os", device.info?.os.orEmpty())
                    put("online", device.online)
                    put("last_seen", device.lastSeen ?: JSONObject.NULL)
                    // 只把 ready 的 agent 给模型，未就绪的（没装 / initialize 失败）不暴露
                    put("agents", stringArray(device.info?.agents.orEmpty().filter { it.ready }.map { it.id }))
                    put("roots", stringArray(device.info?.roots.orEmpty()))
                    put("tags", stringArray(device.info?.tags.orEmpty()))
                    // home 和 policy 也只在 device.info 里；没收到就整块不给，避免模型把默认值当真
                    device.info?.let { info ->
                        put("home", info.home)
                        put("policy", JSONObject().apply {
                            put("scope", if (info.policy.scope == MeshScope.ROOTS) "roots" else "all")
                            put("approve", if (info.policy.approve == MeshApprove.ASK) "ask" else "auto")
                        })
                    }
                })
            }
        }
        return JSONObject().apply { put("devices", devices) }.toString()
    }
}

/**
 * device_fs —— 在用户的电脑上直接列目录 / 读文件 / 写文件，不经过 Worker。
 *
 * 设备范围与确认都由设备策略决定（protocol §7.5）：
 * - scope=roots 时 daemon 只放行 roots 之下的路径，越界返回 out_of_scope，
 *   这里把它翻译成「可以用 settings 工具申请改成 all」，让模型有下一步可走；
 * - approve=ask 时写文件前先让用户确认一次（[ConfirmGate]）。
 *
 * 失败一律是 JSON 错误而不是异常：模型改参数就能重试。
 */
object DeviceFsTool : Tool {

    override val name = "device_fs"

    override val affectsData = emptySet<DataType>()

    override val description =
        "在用户已配对的电脑/服务器上直接列目录、读文件、写文件（不开 Worker）。" +
            "适合看一眼配置、读一段日志、改一行内容这种一步就能做完的小事。" +
            "设备策略 scope=roots 时只能操作 roots 之下的路径（roots 见 agent_devices）；" +
            "approve=ask 时写文件会让用户确认一次。" +
            "路径写绝对路径，~ 表示 home；读大文件用 offset 分块，next_offset 为 null 表示读完；" +
            "读到二进制文件（前 8 KB 有 0x00）只返回 binary=true 不返回内容。" +
            "要长时间、多步的活请改用 agent_spawn 派给 Worker。"

    /** 一次最多读 200 KiB（协议 fs.read 的上限是 512 KiB，留出编码余量） */
    private const val READ_LIMIT = 200 * 1024

    /** 前 8 KB 出现 0x00 就判定为二进制 */
    private const val BINARY_PROBE = 8 * 1024

    /** 确认框里展示的内容预览最多 200 字 */
    private const val CONFIRM_PREVIEW = 200

    /** 必填：设备、动作、路径；offset 只对 read 有意义，content 只对 write 有意义 */
    private val schema = """
    {
        "type": "object",
        "properties": {
            "device": {
                "type": "string",
                "description": "设备 id（来自 agent_devices）"
            },
            "action": {
                "type": "string",
                "enum": ["list", "read", "write"],
                "description": "list 列目录 / read 读文件一段 / write 写整个文件（覆盖原内容）"
            },
            "path": {
                "type": "string",
                "description": "绝对路径，~ 表示 home，如 ~/code/proj/README.md"
            },
            "offset": {
                "type": "integer",
                "description": "read 的起始字节偏移，默认 0"
            },
            "content": {
                "type": "string",
                "description": "write 的完整文件内容；action=write 时必填"
            }
        },
        "required": ["device", "action", "path"]
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 校验设备状态后按 action 分派。
     *
     * @param params device / action / path / offset / content
     * @param core   NionCore 单例（写文件确认时要读会话 id）
     * @return list / read / write 各自的结果 JSON；失败 {"error","code"}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val devices = AgentHubRegistry.api.devices.value
        val deviceId = params.optString("device", "")
        val device = findDevice(devices, deviceId) ?: return deviceNotFound(devices, deviceId)
        val name = device.displayName()
        if (!device.online) {
            return JSONObject().apply { put("error", "$name 离线，等它上线再试") }.toString()
        }
        val info = device.info
            ?: return JSONObject().apply { put("error", "还没收到 $name 的设备信息，稍后再试") }.toString()

        val path = params.optString("path", "").trim()
        return when (params.optString("action", "")) {
            "list" -> list(device, path)
            "read" -> read(device, path, params.optLong("offset", 0L))
            "write" -> write(device, info, path, params, core)
            else -> """{"error":"action 只能是 list / read / write"}"""
        }
    }

    /**
     * 列目录（daemon 已按名字排序，最多 2000 条）。
     *
     * @param device 目标设备（已确认在线且有 device.info）
     * @param path   目录路径
     * @return {"path","entries":[{name,kind,size}],"truncated"}
     */
    private suspend fun list(device: AgentDevice, path: String): String {
        val listing = AgentHubRegistry.api.listDir(device.id, path)
            .getOrElse { return deviceOpError(it as DeviceOpException, device, path) }
        return JSONObject().apply {
            put("path", listing.path)
            put("entries", JSONArray().apply {
                for (entry in listing.entries) {
                    put(JSONObject().apply {
                        put("name", entry.name)
                        put("kind", entry.kind)
                        put("size", entry.size)
                    })
                }
            })
            put("truncated", listing.truncated)
        }.toString()
    }

    /**
     * 读文件一段：二进制只报告不放内容，文本按 UTF-8 有损解码。
     *
     * @param device 目标设备（已确认在线且有 device.info）
     * @param path   文件路径
     * @param offset 起始字节偏移
     * @return 二进制 {"path","size","binary":true}；文本 {"path","size","offset","content","next_offset"}
     */
    private suspend fun read(device: AgentDevice, path: String, offset: Long): String {
        val chunk = AgentHubRegistry.api.readFile(device.id, path, offset, READ_LIMIT)
            .getOrElse { return deviceOpError(it as DeviceOpException, device, path) }
        val bytes = chunk.bytes
        // 前 8 KB 有 0x00 就按二进制处理：乱码进上下文既没用又贵
        if ((0 until minOf(bytes.size, BINARY_PROBE)).any { bytes[it] == 0.toByte() }) {
            return JSONObject().apply {
                put("path", chunk.path)
                put("size", chunk.size)
                put("binary", true)
            }.toString()
        }
        return JSONObject().apply {
            put("path", chunk.path)
            put("size", chunk.size)
            put("offset", chunk.offset)
            put("content", String(bytes, Charsets.UTF_8))
            put("next_offset", if (chunk.eof) JSONObject.NULL else chunk.offset + bytes.size)
        }.toString()
    }

    /**
     * 写整个文件；approve=ask 时先让用户确认，拒绝则把用户原话带回去。
     *
     * @param device 目标设备（已确认在线且有 device.info）
     * @param info   设备信息，读 approve 策略
     * @param path   文件路径
     * @param params 参数对象，取 content
     * @param core   NionCore 单例（确认闸门要读当前会话）
     * @return 成功 {"ok":true,"path","size"}；拒绝 {"denied":true,"note"}；失败 {"error","code"}
     */
    private suspend fun write(
        device: AgentDevice,
        info: DeviceInfo,
        path: String,
        params: JSONObject,
        core: NionCore,
    ): String {
        if (params.isNull("content")) {
            return """{"error":"action=write 时必须给 content（整个文件内容，会覆盖原文件）"}"""
        }
        val content = params.optString("content", "")
        val bytes = content.toByteArray()

        if (info.policy.approve == MeshApprove.ASK) {
            val preview = content.take(CONFIRM_PREVIEW) + if (content.length > CONFIRM_PREVIEW) "…" else ""
            val decision = ConfirmGate.confirm(
                core = core,
                kind = ConfirmKind.DEVICE_OP,
                title = "在 ${device.displayName()} 上写入 $path",
                detail = "${bytes.size} 字节：$preview",
            )
            if (!decision.allowed) {
                return JSONObject().apply {
                    put("denied", true)
                    put("note", decision.note.orEmpty())
                }.toString()
            }
        }

        val (writtenPath, size) = AgentHubRegistry.api.writeFile(device.id, path, bytes)
            .getOrElse { return deviceOpError(it as DeviceOpException, device, path) }
        return JSONObject().apply {
            put("ok", true)
            put("path", writtenPath)
            put("size", size)
        }.toString()
    }
}

/**
 * device_exec —— 在用户的电脑上直接执行一条命令（读信息、看状态这类一次性的活）。
 *
 * 一次调用就是一条命令，适合快速查看；多步、长时间的重活仍然派 Worker。
 * approve=ask 时执行前让用户确认，拒绝就把用户原话带回去；
 * cwd 默认落在第一个 root（没配 roots 用 home），越界由 daemon 判定并翻译成人话。
 */
object DeviceExecTool : Tool {

    override val name = "device_exec"

    override val affectsData = emptySet<DataType>()

    override val description =
        "在用户的电脑/服务器上直接执行一条命令（快速查看文件、状态、跑一次小脚本这种小事）。" +
            "长任务、多步的活仍然用 agent_spawn 派给 Worker，不要在这里硬扛。" +
            "写文件和执行命令是否要用户确认取决于设备策略（approve=ask 时每次都会问）。" +
            "cwd 必须在设备 roots 之下，不传就用第一个 root。" +
            "stdout / stderr 各只保留末尾 20000 字（truncated=true 表示被截断），要看全的请改用读文件。"

    /** stdout / stderr 各自最多回给模型 20000 字，超出留末尾（报错通常在最后） */
    private const val OUTPUT_KEEP = 20000

    /** 默认超时 120 秒，上限 600 秒（协议 timeout_ms 上限 600000） */
    private const val TIMEOUT_DEFAULT_SEC = 120
    private const val TIMEOUT_MAX_SEC = 600

    /** 必填：设备 + 命令；cwd 与超时可选 */
    private val schema = """
    {
        "type": "object",
        "properties": {
            "device": {
                "type": "string",
                "description": "设备 id（来自 agent_devices）"
            },
            "command": {
                "type": "string",
                "description": "要执行的命令，如 ls -la 或 git status"
            },
            "cwd": {
                "type": "string",
                "description": "工作目录，必须在设备 roots 之下；不传用第一个 root（没配 roots 用 home）"
            },
            "timeout_sec": {
                "type": "integer",
                "description": "超时秒数，默认 120，最大 600"
            }
        },
        "required": ["device", "command"]
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 校验设备状态与参数后执行命令。
     *
     * @param params device / command / cwd / timeout_sec
     * @param core   NionCore 单例（执行前确认要读当前会话）
     * @return 成功 {"exit_code","stdout","stderr","timed_out","truncated"}；拒绝 {"denied":true,"note"}；失败 {"error","code"}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val api = AgentHubRegistry.api
        val devices = api.devices.value
        val deviceId = params.optString("device", "")
        val device = findDevice(devices, deviceId) ?: return deviceNotFound(devices, deviceId)
        val name = device.displayName()
        if (!device.online) {
            return JSONObject().apply { put("error", "$name 离线，等它上线再试") }.toString()
        }
        val info = device.info
            ?: return JSONObject().apply { put("error", "还没收到 $name 的设备信息，稍后再试") }.toString()

        val command = params.optString("command", "").trim()
        if (command.isEmpty()) {
            return """{"error":"command 不能为空"}"""
        }
        // cwd 默认第一个 root：roots 就是用户授权的工作范围，没有才退到 home
        val cwd = params.optString("cwd", "").trim().ifEmpty { info.roots.firstOrNull() ?: info.home }
        val timeoutSec = params.optInt("timeout_sec", TIMEOUT_DEFAULT_SEC).coerceIn(1, TIMEOUT_MAX_SEC)

        if (info.policy.approve == MeshApprove.ASK) {
            val decision = ConfirmGate.confirm(
                core = core,
                kind = ConfirmKind.DEVICE_OP,
                title = "在 $name 上执行命令",
                detail = "$command\n目录：$cwd",
            )
            if (!decision.allowed) {
                return JSONObject().apply {
                    put("denied", true)
                    put("note", decision.note.orEmpty())
                }.toString()
            }
        }

        val result = api.exec(device.id, cwd, command, timeoutSec * 1000L)
            .getOrElse { return deviceOpError(it as DeviceOpException, device, cwd) }
        val stdout = result.stdout.takeLast(OUTPUT_KEEP)
        val stderr = result.stderr.takeLast(OUTPUT_KEEP)
        return JSONObject().apply {
            put("exit_code", result.exitCode ?: JSONObject.NULL)
            put("stdout", stdout)
            put("stderr", stderr)
            put("timed_out", result.timedOut)
            // 设备侧（前 262144 字节）或这里（末尾 20000 字）任一被截断都告诉模型
            put("truncated", result.truncated || stdout.length < result.stdout.length || stderr.length < result.stderr.length)
        }.toString()
    }
}

/**
 * agent_workers —— 列出 Worker（真正在电脑上干活的会话）。
 *
 * 返回 id、标题、设备名、agent、状态、summary（截 200 字）、cwd。
 * 默认只列未结束的；用户问进展、或要把新要求转给已有 Worker 时用它。
 */
object AgentWorkersTool : Tool {

    override val name = "agent_workers"

    override val affectsData = emptySet<DataType>()

    override val description =
        "列出 Worker（真正在电脑上干活的会话）：id、标题、设备名、agent、状态、最近的 summary、工作目录 cwd。" +
            "用户问进展、或同一件事/同一个项目已经有 Worker 想把新要求转过去时，先调用它找到那个 Worker。" +
            "默认只列未结束的（starting/running/waiting/idle），include_ended=true 才包含已停止/失败的。" +
            "status=waiting 表示它卡在权限请求上，需要提醒用户去 Agent 页点一下。"

    /** 可选参数：按设备过滤 + 是否包含已结束的 Worker */
    private val schema = """
    {
        "type": "object",
        "properties": {
            "device_id": {
                "type": "string",
                "description": "只看某台设备上的 Worker（设备 id 来自 agent_devices），不传则看全部"
            },
            "include_ended": {
                "type": "boolean",
                "description": "是否包含已停止/失败的 Worker，默认 false"
            }
        },
        "required": []
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 过滤并序列化 Worker 列表。
     *
     * @param params device_id / include_ended 可选参数
     * @param core   NionCore 单例（本工具不读本地数据）
     * @return Worker 清单 JSON：{"workers":[{id,title,device_id,device,agent,state,summary,cwd}]}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val api = AgentHubRegistry.api
        val deviceId = params.optString("device_id", "")
        val includeEnded = params.optBoolean("include_ended", false)
        // 设备 id → 名字，用于把 device 名一并给模型（它要告诉用户"派给了哪台设备"）
        val deviceNames = api.devices.value.associate { it.id to it.displayName() }

        val workers = api.workers.value
            .filter { deviceId.isEmpty() || it.deviceId == deviceId }
            .filter {
                includeEnded || (it.state != WorkerState.ARCHIVED && it.state != WorkerState.FAILED)
            }

        val arr = JSONArray().apply {
            for (worker in workers) {
                put(worker.toJson(deviceNames[worker.deviceId]))
            }
        }
        return JSONObject().apply { put("workers", arr) }.toString()
    }

    /**
     * Worker 转成回传模型精简 JSON。
     *
     * @param deviceName 所在设备名（设备已被移除时为 null）
     * @return Worker 的 JSON 表示
     */
    private fun AgentWorker.toJson(deviceName: String?): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("device_id", deviceId)
        put("device", deviceName ?: "")
        put("agent", agent)
        put("state", state.wire())
        // summary 最长 600 字，截到 200 字避免刷爆上下文
        put("summary", summary?.take(200) ?: "")
        put("cwd", cwd)
    }
}

/**
 * agent_spawn —— 在用户电脑上开一个新 Worker 派活（origin=ROUTER，结束后汇报回伙伴）。
 *
 * 执行前校验：设备已配对（离线也可，消息进发件箱排队）、agent 在该设备 ready、cwd 在 roots 下。
 * 任一不满足就返回错误 JSON，让模型改参数再来，而不是建一个必然 failed 的 Worker。
 */
object AgentSpawnTool : Tool {

    override val name = "agent_spawn"

    override val affectsData = emptySet<DataType>()

    override val description =
        "在用户的电脑/服务器上开一个新的 Worker 派活。你是路由器：写代码、改项目、跑命令、处理文件、" +
            "长时间盯着的事，用本工具派给合适的设备和 agent，不要自己硬答。" +
            "派之前先 agent_devices 确认设备在线、agent 就绪、cwd 在 roots 下。" +
            "【重要】同一件事/同一个项目已经有 Worker 时，用 agent_send 转给它，不要新开一个。" +
            "本工具立刻返回 worker_id，不会等结果：拿到 id 后直接告诉用户派给了哪台设备的哪个 agent，" +
            "不要假装知道结果，结果会由 Worker 自己汇报回来。"

    /** 必填：设备、agent、工作目录、标题、首轮指令 */
    private val schema = """
    {
        "type": "object",
        "properties": {
            "device_id": {
                "type": "string",
                "description": "设备 id（来自 agent_devices）"
            },
            "agent": {
                "type": "string",
                "description": "设备上 ready 的 agent id，如 omp / claude / opencode"
            },
            "cwd": {
                "type": "string",
                "description": "Worker 的工作目录，必须在设备 roots 之下，如 /Users/me/code/proj"
            },
            "title": {
                "type": "string",
                "description": "给用户看的一句话标题，如「修复登录页白屏」"
            },
            "prompt": {
                "type": "string",
                "description": "交给 Worker 的完整指令：目标、相关路径、验收标准。Worker 看不到你们的聊天记录"
            }
        },
        "required": ["device_id", "agent", "cwd", "title", "prompt"]
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 校验参数后调用 hub.spawn 开 Worker。
     *
     * @param params device_id / agent / cwd / title / prompt
     * @param core   NionCore 单例（本工具不读本地数据）
     * @return 成功 {"worker_id","device","agent","cwd","title"}；失败 {"error": "..."}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val api = AgentHubRegistry.api
        val devices = api.devices.value
        val deviceId = params.optString("device_id", "")
        val agentId = params.optString("agent", "")
        val cwd = params.optString("cwd", "").trim()
        val title = params.optString("title", "").trim()
        val prompt = params.optString("prompt", "").trim()

        val device = findDevice(devices, deviceId) ?: return deviceNotFound(devices, deviceId)

        // 校验 1：agent 必须在该设备上 ready（daemon 没报过 device.info 时也拦下，让模型等设备上线）
        val info = device.info
            ?: return JSONObject().apply {
                put("error", "设备「${device.displayName()}」还没上报过信息（没连上 relay），现在不知道上面有哪些 agent；" +
                    "等它上线，或换一台设备")
            }.toString()
        val readyAgents = info.agents.filter { it.ready }
        if (readyAgents.none { it.id == agentId }) {
            return JSONObject().apply {
                put("error", "设备「${device.displayName()}」上没有就绪的 agent「$agentId」，可用的是 " +
                    readyAgents.joinToString(", ") { it.id }.ifEmpty { "无（这台设备暂时不能派活）" })
                put("ready_agents", stringArray(readyAgents.map { it.id }))
            }.toString()
        }

        // 校验 2：cwd 必须在 roots 之下（daemon 会再校验一次，这里提前让模型改）
        if (!isCwdUnderRoots(cwd, info.roots, info.os)) {
            return JSONObject().apply {
                put("error", "cwd「$cwd」不在设备「${device.displayName()}」允许的根目录下，roots 是 " +
                    info.roots.joinToString(", ").ifEmpty { "空（这台设备没配 roots，不能派活）" })
                put("roots", stringArray(info.roots))
            }.toString()
        }

        // 校验 3：标题和指令不能为空——空指令会让 Worker 启动后立刻空转
        if (title.isEmpty()) {
            return """{"error":"title 不能为空，给用户一句话标题"}"""
        }
        if (prompt.isEmpty()) {
            return """{"error":"prompt 不能为空，要给 Worker 完整的指令（它看不到你们的聊天记录）"}"""
        }

        // 派活：立即拿到 worker id，消息已进发件箱（设备离线也会排队）
        val workerId = api.spawn(
            deviceId = device.id,
            agent = agentId,
            cwd = cwd,
            title = title,
            prompt = prompt,
            origin = WorkerOrigin.ROUTER,
        )

        return JSONObject().apply {
            put("worker_id", workerId)
            put("device", device.displayName())
            put("agent", agentId)
            put("cwd", cwd)
            put("title", title)
            put("note", "已派出，不要等结果；直接告诉用户派给了哪台设备的哪个 agent")
        }.toString()
    }
}

/**
 * agent_send —— 给已有 Worker 追加一句话/新要求。
 *
 * 同一件事的后续需求、修 bug、继续下一步都走这里，避免 Worker 泛滥。
 */
object AgentSendTool : Tool {

    override val name = "agent_send"

    override val affectsData = emptySet<DataType>()

    override val description =
        "给已有的 Worker 发一句话（补充要求、纠正方向、继续下一步）。" +
            "同一件事/同一个项目已经有 Worker 时用本工具转给它，不要用 agent_spawn 新开。" +
            "worker_id 先用 agent_workers 查出来；发出去后立即返回，不要等结果。"

    /** 必填：目标 Worker + 文本 */
    private val schema = """
    {
        "type": "object",
        "properties": {
            "worker_id": {
                "type": "string",
                "description": "Worker id（来自 agent_workers 或 agent_spawn 的返回）"
            },
            "text": {
                "type": "string",
                "description": "要发给 Worker 的话；它看不到你们的聊天记录，要求写完整"
            }
        },
        "required": ["worker_id", "text"]
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 校验 Worker 存在后投递消息。
     *
     * @param params worker_id / text
     * @param core   NionCore 单例（本工具不读本地数据）
     * @return 成功 {"worker_id","sent":true}；失败 {"error": "..."}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val api = AgentHubRegistry.api
        val workerId = params.optString("worker_id", "")
        val text = params.optString("text", "").trim()

        val worker = api.workers.value.firstOrNull { it.id == workerId }
            ?: return JSONObject().apply {
                put("error", "没有 id 为 $workerId 的 Worker，先 agent_workers 查一下现有 Worker")
                put("workers", JSONArray().apply {
                    for (w in api.workers.value) {
                        put(JSONObject().apply {
                            put("id", w.id)
                            put("title", w.title)
                            put("state", w.state.wire())
                        })
                    }
                })
            }.toString()

        if (text.isEmpty()) {
            return """{"error":"text 不能为空"}"""
        }
        if (worker.state == WorkerState.ARCHIVED || worker.state == WorkerState.FAILED) {
            return JSONObject().apply {
                put("error", "Worker「${worker.title}」已结束（${worker.state.wire()}），不能再发消息；" +
                    "要接着做请 agent_spawn 新开一个")
            }.toString()
        }

        api.send(workerId, text)
        return JSONObject().apply {
            put("worker_id", workerId)
            put("sent", true)
            put("note", "已投递，不要等结果；结果会由 Worker 自己汇报回来")
        }.toString()
    }
}

/**
 * agent_stop —— 结束一个 Worker：把它连同子 Worker 归档（协议 §7.10）。
 *
 * 用户说"别干了/停掉"时调用；归档后 agent 进程关掉、卡片进归档区，用户仍可在手机上取消归档接着聊。
 */
object AgentStopTool : Tool {

    override val name = "agent_stop"

    override val affectsData = emptySet<DataType>()

    override val description =
        "结束一个 Worker：连同它的子 Worker 一起归档（用户说别干了、停掉、取消时用）。" +
            "worker_id 先用 agent_workers 查出来。已归档的不用再调用。"

    /** 必填：目标 Worker */
    private val schema = """
    {
        "type": "object",
        "properties": {
            "worker_id": {
                "type": "string",
                "description": "要结束的 Worker id（来自 agent_workers）"
            }
        },
        "required": ["worker_id"]
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 校验 Worker 存在后结束它。
     *
     * @param params worker_id
     * @param core   NionCore 单例（本工具不读本地数据）
     * @return 成功 {"worker_id","archived":true}；失败 {"error": "..."}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val api = AgentHubRegistry.api
        val workerId = params.optString("worker_id", "")

        val worker = api.workers.value.firstOrNull { it.id == workerId }
            ?: return """{"error":"没有 id 为 $workerId 的 Worker，先 agent_workers 查一下现有 Worker"}"""

        if (worker.state == WorkerState.ARCHIVED) {
            return JSONObject().apply {
                put("worker_id", workerId)
                put("archived", true)
                put("note", "它已经归档了，无需再停")
            }.toString()
        }

        // 失败的也归档：从活跃列表里收起来
        api.archive(listOf(workerId))
        return JSONObject().apply {
            put("worker_id", workerId)
            put("archived", true)
        }.toString()
    }
}

/**
 * agent_schedule —— 电脑上的定时任务（协议 §7.9）：列、建/改、删、立刻跑。
 *
 * 任务真身在 daemon 的库里，到点由 daemon 触发：手机关机、断网都照常跑，只要电脑开着。
 * 与 agent_spawn 一样不做二次确认（定时任务改的是电脑上的计划，不直接动文件），
 * 参数不合法就以 `{"error":...}` 返回，让模型改参数重试。
 */
object AgentScheduleTool : Tool {

    override val name = "agent_schedule"

    override val affectsData = emptySet<DataType>()

    override val description =
        "管理用户电脑上的定时任务（存在电脑的 daemon 里，到点自己跑；手机离线也照常触发）。" +
            "action=list 列出现有任务（含下次/上次运行时间与上次错误）；set 新建或整体替换一条（同 id 替换）；" +
            "delete 删一条；run 立刻跑一次（不改下次触发时间）。" +
            "set 的触发方式用 trigger_kind 指定：trigger_kind=cron 再给 cron（5 段标准 cron：分 时 日 月 周；" +
            "周 0 或 7 都是周日，支持 * , - /，按【电脑的本地时区】）；trigger_kind=at 再给 at（一次性触发的 Unix 毫秒，已过去会被拒绝）。" +
            "常用 cron：每天 9:00 → 0 9 * * *；工作日 9:00 → 0 9 * * 1-5；每周一 8:30 → 30 8 * * 1；每 6 小时 → 0 */6 * * *。" +
            "mode 决定每次触发怎么跑：mode=new（默认）每次新开一个 Worker（标题是「任务标题 · MM-dd HH:mm」），" +
            "只保留最近 keep 个（默认 3，范围 1..50）这条任务还没归档的 Worker，更早的由电脑自动归档；" +
            "mode=same 每次把 prompt 发到同一个 Worker，worker 留空时设备会自动建一个默认 Worker（标题就是任务标题，" +
            "再次保存时沿用已有的默认 Worker；第一次触发才真正启动），之后一直续在它上面。worker 指定已有 Worker 只在 same 模式下有意义；" +
            "目标 Worker 已结束的话这次就不跑并记 last_error。" +
            "改已有任务时先 list 拿到 id 和现有字段（trigger.kind 就是 trigger_kind，mode / keep / worker 也在里面），" +
            "再带齐全部字段 set —— set 是整体替换。"

    /** 可选参数全在一处声明：action 必填，其余按 action 取用 */
    private val schema = """
    {
        "type": "object",
        "properties": {
            "action": {
                "type": "string",
                "enum": ["list", "set", "delete", "run"],
                "description": "list 列出 / set 新建或整体替换 / delete 删除 / run 立刻跑一次"
            },
            "device_id": {
                "type": "string",
                "description": "设备 id（来自 agent_devices）；list 不传则列出全部设备"
            },
            "id": {
                "type": "string",
                "description": "任务 id（s_ 开头）。delete / run 必填；set 不传则新建一条"
            },
            "title": {
                "type": "string",
                "description": "任务标题，如「晨报」；action=set 必填"
            },
            "agent": {
                "type": "string",
                "description": "用哪个 agent（设备上 ready 的 id），action=set 必填"
            },
            "cwd": {
                "type": "string",
                "description": "工作目录，必须在设备 roots 之下；action=set 必填"
            },
            "prompt": {
                "type": "string",
                "description": "每次触发交给 agent 的完整指令（它看不到你们的聊天记录）；action=set 必填"
            },
            "trigger_kind": {
                "type": "string",
                "enum": ["cron", "at"],
                "description": "触发方式：cron 周期（再给 cron）/ at 一次性（再给 at）；action=set 必填"
            },
            "cron": {
                "type": "string",
                "description": "5 段 cron（分 时 日 月 周），按电脑本地时区；trigger_kind=cron 时必填"
            },
            "at": {
                "type": "integer",
                "description": "一次性触发的 Unix 毫秒时间戳；trigger_kind=at 时必填"
            },
            "enabled": {
                "type": "boolean",
                "description": "是否启用，默认 true；false 时保留任务但不触发"
            },
            "mode": {
                "type": "string",
                "enum": ["new", "same"],
                "description": "每次触发的方式：new（默认）每次新开一个 Worker 并只保留最近 keep 个；same 每次都发到同一个 Worker（worker 留空时设备自动建默认 Worker）"
            },
            "keep": {
                "type": "integer",
                "minimum": 1,
                "maximum": 50,
                "description": "mode=new 时保留最近几个 Worker，默认 3；只对 new 有意义"
            },
            "worker": {
                "type": "string",
                "description": "mode=same 时发到哪个已有 Worker（来自 agent_workers）；不传则让设备建默认 Worker。mode=new 时忽略"
            }
        },
        "required": ["action"]
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 按 action 分派。
     *
     * @param params action / device_id / id / title / agent / cwd / prompt / trigger_kind / cron / at / enabled / mode / keep / worker
     * @param core   NionCore 单例（本工具只走 hub，不读本地库）
     * @return list 的结果或变更后的任务列表；失败 {"error","code"}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val api = AgentHubRegistry.api
        val devices = api.devices.value
        return when (params.optString("action", "")) {
            "list" -> list(api, devices, params.optString("device_id", ""))
            "set" -> set(api, devices, params)
            "delete" -> mutate(api, devices, params, run = false)
            "run" -> mutate(api, devices, params, run = true)
            else -> """{"error":"action 只能是 list / set / delete / run"}"""
        }
    }

    /**
     * 列出现有任务（跨设备时每项都带 device_id 与设备名）。
     *
     * 数据来自 [com.echonion.nion.agent.AgentHubApi.schedules]（每台设备最近一次的 schedule.list 快照），
     * 所以电脑离线时也能看到上次已知的任务。
     *
     * @param api     中枢
     * @param devices 已配对设备（拼设备名）
     * @param deviceId 只列这台设备；空串表示全部
     * @return {"schedules":[{id,title,device_id,device,agent,cwd,prompt,trigger,enabled,worker,mode,keep,next_run,last_run,last_error}]}
     */
    private fun list(api: AgentHubApi, devices: List<AgentDevice>, deviceId: String): String {
        val names = devices.associate { it.id to it.displayName() }
        val arr = JSONArray().apply {
            for ((id, schedules) in api.schedules.value) {
                if (deviceId.isNotEmpty() && id != deviceId) continue
                for (schedule in schedules) put(schedule.toJson(id, names[id]))
            }
        }
        return JSONObject().apply { put("schedules", arr) }.toString()
    }

    /**
     * 新建或整体替换一条任务。
     *
     * 先在手机上做设备侧也会做的检查（agent 就绪、cwd 在 roots 下、cron/at 恰好一个），
     * 明显错误直接回 JSON 让模型改，不用等 60 秒超时；真正的校验仍以 daemon 的 `op.error` 为准。
     *
     * @param api     中枢
     * @param devices 已配对设备
     * @param params  参数
     * @return 成功 {"ok":true,"device","schedules"}；失败 {"error","code"}
     */
    private suspend fun set(api: AgentHubApi, devices: List<AgentDevice>, params: JSONObject): String {
        val deviceId = params.optString("device_id", "")
        val device = findDevice(devices, deviceId) ?: return deviceNotFound(devices, deviceId)
        val info = device.info
            ?: return JSONObject().apply { put("error", "还没收到 ${device.displayName()} 的设备信息，稍后再试") }.toString()

        val agentId = params.optString("agent", "")
        val readyAgents = info.agents.filter { it.ready }
        if (readyAgents.none { it.id == agentId }) {
            return JSONObject().apply {
                put("error", "设备「${device.displayName()}」上没有就绪的 agent「$agentId」，可用的是 " +
                    readyAgents.joinToString(", ") { it.id }.ifEmpty { "无" })
                put("ready_agents", stringArray(readyAgents.map { it.id }))
            }.toString()
        }

        val cwd = params.optString("cwd", "").trim()
        if (!isCwdUnderRoots(cwd, info.roots, info.os)) {
            return JSONObject().apply {
                put("error", "cwd「$cwd」不在设备「${device.displayName()}」允许的根目录下，roots 是 " +
                    info.roots.joinToString(", ").ifEmpty { "空（这台设备没配 roots）" })
                put("roots", stringArray(info.roots))
            }.toString()
        }

        val title = params.optString("title", "").trim()
        val prompt = params.optString("prompt", "").trim()
        if (title.isEmpty()) return """{"error":"title 不能为空"}"""
        if (prompt.isEmpty()) return """{"error":"prompt 不能为空，要给 agent 每次触发的完整指令"}"""

        // 触发方式由 trigger_kind 决定用哪个字段（协议 §7.9 的 trigger 对象）；不给 kind 就别猜
        val trigger = when (params.optString("trigger_kind", "").trim()) {
            "cron" -> {
                val expr = params.optString("cron", "").trim()
                if (expr.isEmpty()) {
                    return """{"error":"trigger_kind=cron 时必须给 cron（5 段：分 时 日 月 周，电脑本地时区）"}"""
                }
                ScheduleTrigger.Cron(expr)
            }
            "at" -> {
                // at 是 Unix 毫秒；JSON null 按"没给"处理
                val at = if (params.has("at") && !params.isNull("at")) params.optLong("at", 0L) else null
                if (at == null) {
                    return """{"error":"trigger_kind=at 时必须给 at（一次性触发的 Unix 毫秒时间戳）"}"""
                }
                ScheduleTrigger.At(at)
            }
            else -> {
                return """{"error":"trigger_kind 只能是 cron（周期）或 at（一次性）；周期任务再给 cron，一次性任务再给 at"}"""
            }
        }

        // mode 决定每次触发怎么跑（协议 §7.9）：缺省 new，旧任务 / 旧模型不带它也能工作
        val mode = when (params.optString("mode", "").trim()) {
            "new", "" -> ScheduleMode.NEW
            "same" -> ScheduleMode.SAME
            else -> return """{"error":"mode 只能是 new（每次新开 Worker）或 same（固定一个 Worker）"}"""
        }
        // keep 只影响 new 模式；范围与设备一致，提前拦下免得白等一次 op.error
        val keep = if (params.has("keep") && !params.isNull("keep")) params.optInt("keep", 3) else 3
        if (keep !in 1..50) {
            return """{"error":"keep 只能在 1 到 50 之间（默认 3，只对 mode=new 有意义）"}"""
        }

        // 发到已有 Worker 时先确认它在这台设备上还活着（协议 §7.9：已结束的 Worker 那次不跑）。
        // new 模式每次都是新开，worker 传了也不认，避免把任务误绑定到旧 Worker。
        val workerId = if (mode == ScheduleMode.SAME) params.optString("worker", "").trim() else ""
        if (workerId.isNotEmpty()) {
            val worker = api.workers.value.firstOrNull { it.id == workerId }
            if (worker == null || worker.deviceId != device.id) {
                return JSONObject().apply {
                    put("error", "没有属于 ${device.displayName()} 的 Worker「$workerId」，先 agent_workers 查一下")
                }.toString()
            }
            if (worker.state == WorkerState.ARCHIVED || worker.state == WorkerState.FAILED) {
                return JSONObject().apply {
                    put("error", "Worker「${worker.title}」已结束（${worker.state.wire()}），不能作为定时任务的目标；" +
                        "把它改成 mode=new（每次新开）或不传 worker（让设备建默认 Worker）")
                }.toString()
            }
        }

        // id 由手机生成；编辑时沿用旧 id（schedule.set 同 id 整体替换）
        val id = params.optString("id", "").trim().ifEmpty { api.newScheduleId() }
        val schedule = DeviceSchedule(
            id = id,
            title = title,
            agent = agentId,
            cwd = cwd,
            prompt = prompt,
            trigger = trigger,
            enabled = params.optBoolean("enabled", true),
            worker = workerId.ifEmpty { null },
            mode = mode,
            keep = keep,
        )
        return api.setSchedule(device.id, schedule).fold(
            { schedules -> changed(device, schedules, "已保存定时任务「$title」") },
            { error -> scheduleError(error, device) },
        )
    }

    /**
     * 删除或立刻跑一次（两者参数与回包同形）。
     *
     * @param api     中枢
     * @param devices 已配对设备
     * @param params  参数（device_id / id）
     * @param run     true 走 schedule.run，false 走 schedule.delete
     * @return 成功 {"ok":true,"device","schedules","note"}；失败 {"error","code"}
     */
    private suspend fun mutate(
        api: AgentHubApi,
        devices: List<AgentDevice>,
        params: JSONObject,
        run: Boolean,
    ): String {
        val deviceId = params.optString("device_id", "")
        val device = findDevice(devices, deviceId) ?: return deviceNotFound(devices, deviceId)
        val id = params.optString("id", "").trim()
        if (id.isEmpty()) return """{"error":"id 不能为空，先用 action=list 查到任务 id"}"""
        val result = if (run) api.runSchedule(device.id, id) else api.deleteSchedule(device.id, id)
        return result.fold(
            { schedules ->
                changed(
                    device,
                    schedules,
                    if (run) "已经在 ${device.displayName()} 上触发一次，结果会由新开的 Worker 汇报" else "已删除任务 $id",
                )
            },
            { error -> scheduleError(error, device) },
        )
    }

    /**
     * 变更成功后的回包：带设备名、最新任务列表与一句给人看的说明（模型照着转述即可）。
     *
     * @param device    目标设备
     * @param schedules 设备回的该设备全部任务
     * @param note      说明
     * @return JSON 文本
     */
    private fun changed(device: AgentDevice, schedules: List<DeviceSchedule>, note: String): String =
        JSONObject().apply {
            put("ok", true)
            put("device", device.displayName())
            put("note", note)
            put("schedules", JSONArray().apply {
                for (schedule in schedules) put(schedule.toJson(device.id, device.displayName()))
            })
        }.toString()

    /**
     * 把 `schedule.*` 的失败转成给模型的错误 JSON：`message` 就是 daemon `op.error` 的原话
     * （cron 解析不了、cwd 越界、id 不存在等），模型据此改参数或如实告诉用户。
     *
     * @param error  失败的异常（正常是 [DeviceOpException]）
     * @param device 目标设备
     * @return {"error","code"}
     */
    private fun scheduleError(error: Throwable, device: AgentDevice): String {
        val code = (error as? DeviceOpException)?.code.orEmpty()
        val message = error.message.orEmpty().ifEmpty { "${device.displayName()} 没有接受这次定时任务改动" }
        return JSONObject().apply {
            put("error", message)
            put("code", code)
        }.toString()
    }

    /**
     * 任务转成回传模型的 JSON（与协议字段同名，便于模型比对）。
     *
     * @param deviceId   所属设备 id
     * @param deviceName 所属设备名
     * @return 任务的 JSON 表示
     */
    private fun DeviceSchedule.toJson(deviceId: String, deviceName: String?): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("device_id", deviceId)
        put("device", deviceName ?: deviceId)
        put("agent", agent)
        put("cwd", cwd)
        put("prompt", prompt)
        // 与协议同形的 trigger 对象：模型改任务时把 kind / expr 原样带回（对应 trigger_kind / cron / at）
        put("trigger", JSONObject().apply {
            when (val t = trigger) {
                is ScheduleTrigger.Cron -> {
                    put("kind", "cron")
                    put("expr", t.expr)
                }
                is ScheduleTrigger.At -> {
                    put("kind", "at")
                    put("ms", t.ms)
                }
            }
        })
        put("enabled", enabled)
        put("worker", worker ?: JSONObject.NULL)
        // new / same 与协议取值一致，模型改任务时原样带回（对应 mode / keep）
        put("mode", when (mode) {
            ScheduleMode.NEW -> "new"
            ScheduleMode.SAME -> "same"
        })
        put("keep", keep)
        put("next_run", nextRun ?: JSONObject.NULL)
        put("last_run", lastRun ?: JSONObject.NULL)
        put("last_error", lastError ?: JSONObject.NULL)
    }
}

/**
 * agent_sessions —— 列出某台电脑上某个 agent 已有的会话（协议 §7.8）。
 *
 * 这些是用户在电脑终端 / IDE 里跟 agent 聊过的会话，挂到手机上就能接着聊。
 * 前提是 agent 声明了 `sessions=true`（能 `loadSession` + `session/list`）：
 * 不支持的 agent 直接回清楚的错误，而不是让设备回一个 `bad_request` 让模型猜。
 */
object AgentSessionsTool : Tool {

    override val name = "agent_sessions"

    override val affectsData = emptySet<DataType>()

    override val description =
        "列出用户电脑上某个 agent 已有的会话（用户在电脑终端/IDE 里聊过的那些）。" +
            "agent 必须 ready，且设备上报的 sessions=true（不支持时本工具会直接说清楚）。" +
            "返回 session_id / title / cwd / updated_at / worker；worker 非空表示这个会话已经挂成手机上的那个 Worker，" +
            "要看它直接用 agent_attach（会返回同一个 worker id），不要重复接。" +
            "用户说「接着电脑上那个会话聊」「把我在 Mac 上开的 Claude 会话接到手机」时先用本工具列出来让 TA 选。" +
            "列会话要电脑现拉起一次 agent，可能要十几秒，电脑离线时列不了。"

    /** device + agent 必填，cwd 可选（只列这个目录下的） */
    private val schema = """
    {
        "type": "object",
        "properties": {
            "device": {
                "type": "string",
                "description": "设备 id（来自 agent_devices）"
            },
            "agent": {
                "type": "string",
                "description": "设备上 ready 的 agent id，如 claude-acp / omp"
            },
            "cwd": {
                "type": "string",
                "description": "只看这个目录下的会话；不传则列该 agent 的全部会话（设备最多回 200 条，按更新时间倒序）"
            }
        },
        "required": ["device", "agent"]
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 校验设备与 agent 的会话能力后调用 hub.listSessions。
     *
     * @param params device / agent / cwd
     * @param core   NionCore 单例（本工具只走 hub）
     * @return 成功 {"device","agent","cwd","sessions":[{session_id,title,cwd,updated_at,worker}]}；失败 {"error","code"}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val api = AgentHubRegistry.api
        val devices = api.devices.value
        val deviceId = params.optString("device", "")
        val device = findDevice(devices, deviceId) ?: return deviceNotFound(devices, deviceId)
        val name = device.displayName()
        if (!device.online) {
            return JSONObject().apply {
                put("error", "$name 离线：列会话要电脑现拉起一次 agent，等它上线再试")
            }.toString()
        }
        val info = device.info
            ?: return JSONObject().apply { put("error", "还没收到 $name 的设备信息，稍后再试") }.toString()

        val agentId = params.optString("agent", "")
        val agent = info.agents.firstOrNull { it.id == agentId }
        val readyAgents = info.agents.filter { it.ready }
        if (agent == null || !agent.ready) {
            return JSONObject().apply {
                put("error", "$name 上没有就绪的 agent「$agentId」，可用的是 " +
                    readyAgents.joinToString(", ") { it.id }.ifEmpty { "无" })
                put("ready_agents", stringArray(readyAgents.map { it.id }))
            }.toString()
        }
        // 旧 daemon / 不支持 loadSession 的 agent：手机侧先拦住，别让设备回 bad_request
        if (!agent.sessions) {
            return JSONObject().apply {
                put("error", "$name 上的 agent「$agentId」不支持接入已有会话（它没声明 loadSession + session/list）")
                put("sessions_agents", stringArray(info.agents.filter { it.ready && it.sessions }.map { it.id }))
            }.toString()
        }

        val cwd = params.optString("cwd", "").trim().ifEmpty { null }
        // 越界的 cwd 设备会回 out_of_scope，这里先拦下并给出 roots
        if (cwd != null && !isCwdUnderRoots(cwd, info.roots, info.os)) {
            return JSONObject().apply {
                put("error", "cwd「$cwd」不在 $name 的 roots 之下，roots 是 " +
                    info.roots.joinToString(", ").ifEmpty { "空" })
                put("roots", stringArray(info.roots))
            }.toString()
        }

        val sessions = api.listSessions(device.id, agentId, cwd)
            .getOrElse { return deviceOpError(it as DeviceOpException, device, cwd ?: agentId) }
        return JSONObject().apply {
            put("device", name)
            put("agent", agentId)
            put("cwd", cwd ?: JSONObject.NULL)
            put("sessions", JSONArray().apply {
                for (session in sessions) {
                    put(JSONObject().apply {
                        put("session_id", session.sessionId)
                        put("title", session.title ?: JSONObject.NULL)
                        put("cwd", session.cwd)
                        put("updated_at", session.updatedAt ?: JSONObject.NULL)
                        put("worker", session.worker ?: JSONObject.NULL)
                    })
                }
            })
        }.toString()
    }
}

/**
 * agent_attach —— 把电脑上已有会话接到手机，变成一个普通 Worker（协议 §7.8 `worker.attach`）。
 *
 * 接入后 agent 会把整段历史重放上来，之后和普通 Worker 完全一样：发消息、看块、回答提问。
 * 同一个会话已经挂过（list 的 `worker` 非空）时直接返回那个 worker id，不重复接 ——
 * 否则 daemon 会因为"同一 session_id 已挂在另一个活着的 Worker 上"把它标成 failed。
 */
object AgentAttachTool : Tool {

    override val name = "agent_attach"

    override val affectsData = emptySet<DataType>()

    override val description =
        "把用户在电脑上已有的会话接到手机（session_id 来自 agent_sessions）。" +
            "接入后 agent 会把历史整段重放，之后就是普通 Worker：能发消息、看输出、回答提问。" +
            "同一个会话已经接过时直接返回原来的 worker_id，不会重复接。" +
            "【接入前提醒用户】先关掉电脑上正开着的同一个会话，避免两边同时写。" +
            "title 不传就用会话标题，没有标题用目录名。"

    /** device / agent / session_id 必填，title 可选（不传按会话标题或目录名） */
    private val schema = """
    {
        "type": "object",
        "properties": {
            "device": {
                "type": "string",
                "description": "设备 id（来自 agent_devices）"
            },
            "agent": {
                "type": "string",
                "description": "agent id（与 agent_sessions 用的一致）"
            },
            "session_id": {
                "type": "string",
                "description": "要接的会话 id（来自 agent_sessions 的 session_id）"
            },
            "title": {
                "type": "string",
                "description": "手机上的 Worker 标题；不传用会话标题，再没有就用目录名"
            }
        },
        "required": ["device", "agent", "session_id"]
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 先确认会话存在、没被挂过，再调 hub.attachSession。
     *
     * @param params device / agent / session_id / title?
     * @param core   NionCore 单例（本工具只走 hub）
     * @return 成功 {"worker_id","device","agent","cwd","title","attached"}；失败 {"error","code"}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val api = AgentHubRegistry.api
        val devices = api.devices.value
        val deviceId = params.optString("device", "")
        val device = findDevice(devices, deviceId) ?: return deviceNotFound(devices, deviceId)
        val name = device.displayName()
        if (!device.online) {
            return JSONObject().apply {
                put("error", "$name 离线：接入会话要电脑现拉起 agent，等它上线再试")
            }.toString()
        }
        val info = device.info
            ?: return JSONObject().apply { put("error", "还没收到 $name 的设备信息，稍后再试") }.toString()

        val agentId = params.optString("agent", "")
        val agent = info.agents.firstOrNull { it.id == agentId }
        if (agent == null || !agent.ready || !agent.sessions) {
            return JSONObject().apply {
                put("error", "$name 上的 agent「$agentId」现在不能接入已有会话（没就绪或不支持 loadSession）；" +
                    "先 agent_sessions 看看哪些 agent 可用")
            }.toString()
        }

        val sessionId = params.optString("session_id", "").trim()
        if (sessionId.isEmpty()) {
            return """{"error":"session_id 不能为空，先用 agent_sessions 列出会话"}"""
        }

        // 不按 cwd 过滤地列一次：既要确认会话还在，也要看它是不是已经挂成了某个活着的 Worker
        val sessions = api.listSessions(device.id, agentId, null)
            .getOrElse { return deviceOpError(it as DeviceOpException, device, sessionId) }
        val session = sessions.firstOrNull { it.sessionId == sessionId }
            ?: return JSONObject().apply {
                put("error", "$name 的 agent「$agentId」下没有 id 为 $sessionId 的会话，先 agent_sessions 重新列一次")
            }.toString()

        // 已经接过：直接给原来的 worker id，避免 daemon 判定"重复挂同一个 session"而 failed
        session.worker?.let { existing ->
            return JSONObject().apply {
                put("worker_id", existing)
                put("device", name)
                put("agent", agentId)
                put("attached", false)
                put("note", "这个会话已经接过（Worker $existing），直接打开它继续聊即可")
            }.toString()
        }

        val cwd = session.cwd
        if (!isCwdUnderRoots(cwd, info.roots, info.os)) {
            return JSONObject().apply {
                put("error", "会话目录「$cwd」不在 $name 的 roots 之下，接不进来；roots 是 " +
                    info.roots.joinToString(", ").ifEmpty { "空" })
            }.toString()
        }
        // 标题优先级：模型给的 > 会话标题 > 目录末段（与 UI 的兜底规则一致）
        val title = params.optString("title", "").trim()
            .ifEmpty { session.title?.trim().orEmpty() }
            .ifEmpty { cwd.trimEnd('/').substringAfterLast('/') }

        val workerId = api.attachSession(device.id, agentId, sessionId, cwd, title)
        return JSONObject().apply {
            put("worker_id", workerId)
            put("device", name)
            put("agent", agentId)
            put("cwd", cwd)
            put("title", title)
            put("attached", true)
            put("note", "已接入，历史会陆续流进来；告诉用户去 Worker 详情看，并且提醒 TA 电脑上那个会话要保持关闭")
        }.toString()
    }
}

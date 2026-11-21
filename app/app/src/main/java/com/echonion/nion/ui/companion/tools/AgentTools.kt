package com.echonion.nion.ui.companion.tools

import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubRegistry
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.WorkerOrigin
import com.echonion.nion.agent.WorkerState
import org.json.JSONArray
import org.json.JSONObject
import uniffi.nion_core.NionCore

/**
 * Super Agent 工具组 —— 让伙伴成为 Router，把电脑上的活派给 Worker。
 *
 * 这套工具只在设置里 `agent_enabled == "true"` 时才注入给 LLM（见 [ToolRegistry.toolsForRoute]），
 * 关闭时工具列表、系统提示词与引入本文件前完全一致（字节级相同，保证前缀缓存命中）。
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

    /** settings 表里 Super Agent 总开关的 key，值为 "true" 时开启 */
    const val KEY_AGENT_ENABLED = "agent_enabled"

    /**
     * 读取 Super Agent 开关。
     *
     * @param core NionCore 单例
     * @return true 表示用户已开启 Super Agent（伙伴可以当 Router）
     */
    fun isEnabled(core: NionCore): Boolean = core.getSetting(KEY_AGENT_ENABLED) == "true"

    /** 本工具组全部工具，按 Router 的决策顺序排列：看设备 → 看 Worker → 派活 → 传话 → 停掉 */
    val all: List<Tool> = listOf(
        AgentDevicesTool,
        AgentWorkersTool,
        AgentSpawnTool,
        AgentSendTool,
        AgentStopTool,
    )
}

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
 * Worker 状态转成协议里的小写取值（starting / running / waiting / idle / stopped / failed）。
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
                put("name", d.name)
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
            "可用的 agent（只列 ready 的）、允许工作的根目录 roots、标签 tags。" +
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
     * @return 设备清单 JSON：{"devices":[{id,name,os,online,last_seen,agents:[id],roots:[],tags:[]}]}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val api = AgentHubRegistry.api
        val devices = JSONArray().apply {
            for (device in api.devices.value) {
                put(JSONObject().apply {
                    put("id", device.id)
                    put("name", device.name)
                    put("os", device.os)
                    put("online", device.online)
                    put("last_seen", device.lastSeen ?: JSONObject.NULL)
                    // 只把 ready 的 agent 给模型，未就绪的（没装 / initialize 失败）不暴露
                    put("agents", stringArray(device.info?.agents.orEmpty().filter { it.ready }.map { it.id }))
                    put("roots", stringArray(device.info?.roots.orEmpty()))
                    put("tags", stringArray(device.info?.tags.orEmpty()))
                })
            }
        }
        return JSONObject().apply { put("devices", devices) }.toString()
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
        val deviceNames = api.devices.value.associate { it.id to it.name }

        val workers = api.workers.value
            .filter { deviceId.isEmpty() || it.deviceId == deviceId }
            .filter {
                includeEnded || (it.state != WorkerState.STOPPED && it.state != WorkerState.FAILED)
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
                put("error", "设备「${device.name}」还没上报过信息（没连上 relay），现在不知道上面有哪些 agent；" +
                    "等它上线，或换一台设备")
            }.toString()
        val readyAgents = info.agents.filter { it.ready }
        if (readyAgents.none { it.id == agentId }) {
            return JSONObject().apply {
                put("error", "设备「${device.name}」上没有就绪的 agent「$agentId」，可用的是 " +
                    readyAgents.joinToString(", ") { it.id }.ifEmpty { "无（这台设备暂时不能派活）" })
                put("ready_agents", stringArray(readyAgents.map { it.id }))
            }.toString()
        }

        // 校验 2：cwd 必须在 roots 之下（daemon 会再校验一次，这里提前让模型改）
        if (!isCwdUnderRoots(cwd, info.roots, device.os)) {
            return JSONObject().apply {
                put("error", "cwd「$cwd」不在设备「${device.name}」允许的根目录下，roots 是 " +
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
            put("device", device.name)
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
        if (worker.state == WorkerState.STOPPED || worker.state == WorkerState.FAILED) {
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
 * agent_stop —— 结束一个 Worker。
 *
 * 用户说"别干了/停掉"时调用；结束后 hub 会把该 Worker 标记为 stopped。
 */
object AgentStopTool : Tool {

    override val name = "agent_stop"

    override val affectsData = emptySet<DataType>()

    override val description =
        "结束一个 Worker（用户说别干了、停掉、取消时用）。worker_id 先用 agent_workers 查出来。" +
            "已结束的 Worker 不用再调用。"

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
     * @return 成功 {"worker_id","stopped":true}；失败 {"error": "..."}
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val api = AgentHubRegistry.api
        val workerId = params.optString("worker_id", "")

        val worker = api.workers.value.firstOrNull { it.id == workerId }
            ?: return """{"error":"没有 id 为 $workerId 的 Worker，先 agent_workers 查一下现有 Worker"}"""

        if (worker.state == WorkerState.STOPPED || worker.state == WorkerState.FAILED) {
            return JSONObject().apply {
                put("worker_id", workerId)
                put("stopped", true)
                put("note", "它已经结束了（${worker.state.wire()}），无需再停")
            }.toString()
        }

        api.stop(workerId)
        return JSONObject().apply {
            put("worker_id", workerId)
            put("stopped", true)
        }.toString()
    }
}

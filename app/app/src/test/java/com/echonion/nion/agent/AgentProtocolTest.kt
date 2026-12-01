package com.echonion.nion.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Super Agent v2 协议编解码与块合并规则的单元测试。
 *
 * 只覆盖"真出错就会让消息丢失/重复/串块/多算一次"的部分：
 * deliver 去重与累计 ack 的序号逻辑、worker.event 的 set/append 规则、v2 帧与业务消息的字段。
 */
class AgentProtocolTest {

    /**
     * 重复投递不应重复处理，ack 用累计的最大 seq。
     */
    @Test
    fun `重复投递只重复 ack 不再处理`() {
        val tracker = InboxTracker()
        assertTrue(tracker.isNew(5))
        tracker.markProcessed(5)
        assertEquals(5L, tracker.maxProcessed)

        // relay 重发同一条：不能再处理
        assertFalse(tracker.isNew(5))
        // 更旧的 seq 也不能处理（累计语义）
        assertFalse(tracker.isNew(3))
        assertEquals(5L, tracker.maxProcessed)

        assertTrue(tracker.isNew(6))
        tracker.markProcessed(6)
        assertEquals(6L, tracker.maxProcessed)
    }

    /**
     * 重启后从库里读回最大 seq，重放的历史投递应全部跳过。
     */
    @Test
    fun `从库恢复的 seq 让历史投递全部跳过`() {
        val tracker = InboxTracker(maxProcessed = 42L)
        assertFalse(tracker.isNew(42))
        assertFalse(tracker.isNew(1))
        assertTrue(tracker.isNew(43))
    }

    /**
     * append 事件把文本拼到已有块末尾（同一块多段流式碎片）。
     */
    @Test
    fun `append 事件把碎片拼到块末尾`() {
        val first = BlockEvent(worker = "w1", n = 1, block = "a1", kind = "agent", op = "append", text = "你好")
        val merged1 = AgentProtocol.applyBlockEvent(null, first)
        assertEquals("你好", merged1.text)

        val second = first.copy(n = 2, text = "，世界")
        val merged2 = AgentProtocol.applyBlockEvent(merged1, second)
        assertEquals("你好，世界", merged2.text)
        // 块 id 与类型保持
        assertEquals("a1", merged2.block)
        assertEquals("agent", merged2.kind)
    }

    /**
     * set 事件整块替换：后到的 set 覆盖旧文本，未提供的字段被清空。
     */
    @Test
    fun `set 事件整块替换而不是拼接`() {
        val prev = BlockData(block = "t_1", kind = "tool", title = "旧标题", status = "pending")
        val event = BlockEvent(worker = "w1", n = 3, block = "t_1", kind = "tool", op = "set", title = "执行命令", status = "completed")
        val merged = AgentProtocol.applyBlockEvent(prev, event)
        assertEquals("执行命令", merged.title)
        assertEquals("completed", merged.status)
        assertNull(merged.text)
    }

    /**
     * append 不带 text 时不会把已有文本清掉（daemon 的块状态更新可能只带 status）。
     */
    @Test
    fun `append 不会清掉已有字段`() {
        val prev = BlockData(block = "a1", kind = "agent", text = "前半段")
        val event = BlockEvent(worker = "w1", n = 2, block = "a1", kind = "agent", op = "append")
        assertEquals("前半段", AgentProtocol.applyBlockEvent(prev, event).text)
    }

    /**
     * (worker, n) 去重：n 必须递增才应用。
     */
    @Test
    fun `worker 事件按 n 去重`() {
        assertTrue(AgentProtocol.shouldApplyEvent(lastAppliedN = 0, n = 1))
        assertFalse(AgentProtocol.shouldApplyEvent(lastAppliedN = 7, n = 7))
        assertFalse(AgentProtocol.shouldApplyEvent(lastAppliedN = 7, n = 6))
        assertTrue(AgentProtocol.shouldApplyEvent(lastAppliedN = 7, n = 8))
    }

    /**
     * hello 帧：user 连接时带设备列表，设备摘要包含两组公钥与 box 背书。
     */
    @Test
    fun `解析 hello 帧的设备列表`() {
        val text = """
            {"t":"hello","you":"u_gr2q7gf5lh6pzfdnurnk","last_id":16,"devices":[
              {"id":"d_wyxim75c6m5p4ywv22yw","sign_pub":"SIGN","box_pub":"BOX","box_sig":"SIG",
               "online":true,"last_seen":1763750000000,"paired_at":1763740000000}
            ]}
        """.trimIndent()
        val frame = AgentProtocol.decodeServerFrame(text) as ServerFrame.Hello
        assertEquals("u_gr2q7gf5lh6pzfdnurnk", frame.you)
        assertEquals(16L, frame.lastId)
        val device = frame.devices!!.single()
        assertEquals("d_wyxim75c6m5p4ywv22yw", device.id)
        assertEquals("SIGN", device.signPub)
        assertEquals("BOX", device.boxPub)
        assertEquals("SIG", device.boxSig)
        assertTrue(device.online)
        assertEquals(1763750000000L, device.lastSeen)
        assertEquals(1763740000000L, device.pairedAt)
    }

    /**
     * device 连接的 hello 不带 devices。
     */
    @Test
    fun `解析不带设备列表的 hello`() {
        val frame = AgentProtocol.decodeServerFrame("""{"t":"hello","you":"d_x","last_id":0}""") as ServerFrame.Hello
        assertNull(frame.devices)
        assertEquals(0L, frame.lastId)
    }

    /**
     * deliver 帧：seq 是接收方队列序号，id 是发送方序号（拼 AAD 用），box 只有 pair.confirm 带。
     */
    @Test
    fun `解析 deliver 帧`() {
        val frame = AgentProtocol.decodeServerFrame(
            """
            {"t":"deliver","seq":41,"from":"d_wyxim75c6m5p4ywv22yw","id":17,"at":1763750000000,
             "ciphertext":"CT"}
            """.trimIndent(),
        ) as ServerFrame.Deliver
        assertEquals(41L, frame.seq)
        assertEquals("d_wyxim75c6m5p4ywv22yw", frame.from)
        assertEquals(17L, frame.id)
        assertEquals("CT", frame.ciphertext)
        assertNull(frame.box)

        val withBox = AgentProtocol.decodeServerFrame(
            """{"t":"deliver","seq":42,"from":"u_x","id":1,"at":1,"box":"UB","ciphertext":"CT2"}""",
        ) as ServerFrame.Deliver
        assertEquals("UB", withBox.box)
    }

    /**
     * gap 帧：队列溢出时 relay 插一条，占一个 seq，必须 ack。
     */
    @Test
    fun `解析 gap 帧`() {
        val frame = AgentProtocol.decodeServerFrame("""{"t":"gap","seq":43,"dropped":120}""") as ServerFrame.Gap
        assertEquals(43L, frame.seq)
        assertEquals(120L, frame.dropped)
    }

    /**
     * 未知帧类型/坏 JSON/缺 ciphertext 必须被忽略而不是崩溃（向前兼容）。
     */
    @Test
    fun `未知帧与坏 JSON 返回 null`() {
        assertNull(AgentProtocol.decodeServerFrame("""{"t":"something_new","x":1}"""))
        assertNull(AgentProtocol.decodeServerFrame("""{"t":"deliver","seq":1,"from":"d_x","id":1}"""))
        assertNull(AgentProtocol.decodeServerFrame("not json"))
        assertNull(AgentProtocol.decodeServerFrame(""))
    }

    /**
     * worker.event 的完整字段解析，包括 plan 的 entries。
     */
    @Test
    fun `解析含 plan 条目的 worker event`() {
        val msg = AgentJson.parse(
            """
            {"type":"worker.event","worker":"w_1","n":9,"block":"plan","kind":"plan","op":"set",
             "entries":[{"content":"读代码","status":"completed"},{"content":"改代码","status":"pending"}],
             "at":1763750000000}
            """.trimIndent(),
        ) as Map<String, Any?>
        val event = AgentProtocol.parseBlockEvent(msg)!!
        assertEquals(9L, event.n)
        assertEquals("plan", event.block)
        assertEquals(listOf("读代码" to "completed", "改代码" to "pending"), event.entries)
        assertEquals(1763750000000L, event.at)
    }

    /**
     * send 信封可被重新解析：id/to/ciphertext 原样还原，只有 pair.confirm 带 box。
     */
    @Test
    fun `send 信封往返解析`() {
        val frame = AgentProtocol.encodeSend(id = 17, to = "d_wyxim75c6m5p4ywv22yw", ciphertext = "CT", box = null)
        val root = AgentJson.parse(frame) as Map<String, Any?>
        assertEquals("send", root.str("t"))
        assertEquals(17L, root.long("id"))
        assertEquals("d_wyxim75c6m5p4ywv22yw", root.str("to"))
        assertEquals("CT", root.str("ciphertext"))
        assertNull(root.str("box"))

        val withBox = AgentJson.parse(
            AgentProtocol.encodeSend(id = 1, to = "d_x", ciphertext = "CT", box = "UB"),
        ) as Map<String, Any?>
        assertEquals("UB", withBox.str("box"))
    }

    /**
     * ack 信封只有一个累计 seq。
     */
    @Test
    fun `ack 信封格式`() {
        assertEquals("""{"t":"ack","seq":41}""", AgentProtocol.encodeAck(41))
    }

    /**
     * 中文、emoji、控制字符在编解码后完全一致。
     */
    @Test
    fun `字符串转义往返`() {
        val original = "类脑娘说：\"好的\"\n\t路径 C:\\tmp 🚀"
        val round = AgentJson.parse(AgentJson.stringify(mapOf("k" to original))) as Map<String, Any?>
        assertEquals(original, round["k"])
    }

    /**
     * device.info 的 agents 列表决定手机能不能 spawn：icon/version/ready/note 必须正确解析。
     */
    @Test
    fun `解析 device info 的 agent 列表`() {
        val msg = AgentJson.parse(
            """
            {"type":"device.info","name":"MacBook","os":"macos","arch":"aarch64","hostname":"mbp",
             "daemon_version":"0.1.0","home":"/Users/a","roots":["/Users/a/code"],"tags":["work"],
             "agents":[{"id":"omp","name":"omp","version":"19.0.0","icon":"https://x/omp.png","ready":true,"note":null},
                       {"id":"claude-acp","name":"Claude Code","version":null,"icon":null,"ready":false,"note":"未安装"}]}
            """.trimIndent(),
        ) as Map<String, Any?>
        val info = AgentProtocol.parseDeviceInfoMsg(msg)
        assertEquals("MacBook", info.name)
        assertEquals("macos", info.info.os)
        assertEquals(listOf("/Users/a/code"), info.info.roots)
        assertEquals(2, info.info.agents.size)
        assertEquals("https://x/omp.png", info.info.agents[0].icon)
        assertTrue(info.info.agents[0].ready)
        assertFalse(info.info.agents[1].ready)
        assertEquals("未安装", info.info.agents[1].note)
    }

    /**
     * worker.ask 的题目：选项、多选、推荐下标都要解析出来（纯文本题 options 为空）。
     */
    @Test
    fun `解析 worker ask 的题目`() {
        val msg = AgentJson.parse(
            """
            {"type":"worker.ask","worker":"w_1","request_id":"r_1","at":1763750000000,
             "questions":[{"id":"q1","question":"用哪个库？",
                           "options":[{"label":"OkHttp","description":null},{"label":"Ktor","description":"协程友好"}],
                           "multi":false,"recommended":0},
                          {"id":"q2","question":"备注","options":[],"multi":true,"recommended":null}]}
            """.trimIndent(),
        ) as Map<String, Any?>
        val questions = msg.arr("questions").orEmpty().mapNotNull { AgentProtocol.parseAskQuestion(it) }
        assertEquals(2, questions.size)
        assertEquals("用哪个库？", questions[0].question)
        assertEquals(listOf("OkHttp", "Ktor"), questions[0].options.map { it.label })
        assertEquals("协程友好", questions[0].options[1].description)
        assertEquals(0, questions[0].recommended)
        assertEquals(emptyList<AskOption>(), questions[1].options)
        assertTrue(questions[1].multi)
        assertNull(questions[1].recommended)
    }

    /**
     * 回答编码：answers 为 null 时线上就是 JSON null（拒绝回答）。
     */
    @Test
    fun `编码 worker answer`() {
        assertNull(AgentProtocol.encodeAnswers(null))
        assertEquals(
            listOf(mapOf("id" to "q1", "selected" to listOf("OkHttp"), "custom" to null)),
            AgentProtocol.encodeAnswers(listOf(AskAnswer(id = "q1", selected = listOf("OkHttp"), custom = null))),
        )
    }

    /**
     * 旧 daemon 的 device.info 不带 policy / agent_overrides：必须落回 roots + ask，
     * 否则会当成"全盘可访问 + 免确认"，用户在设置页也看不到真实的权限。
     */
    @Test
    fun `device info 缺 policy 与 overrides 时用默认值`() {
        val msg = AgentJson.parse(
            """
            {"type":"device.info","name":"MacBook","os":"macos","arch":"aarch64","hostname":"mbp",
             "daemon_version":"0.1.0","home":"/Users/a","roots":["/Users/a/code"],"tags":[],"agents":[]}
            """.trimIndent(),
        ) as Map<String, Any?>
        val info = AgentProtocol.parseDeviceInfoMsg(msg).info
        assertEquals(DevicePolicy(MeshScope.ROOTS, MeshApprove.ASK), info.policy)
        assertEquals(emptyList<AgentOverride>(), info.agentOverrides)
    }

    /**
     * 带 policy / agent_overrides 的 device.info 要按原值解析，配置页拿它当编辑底稿。
     */
    @Test
    fun `device info 解析 policy 与 agent overrides`() {
        val msg = AgentJson.parse(
            """
            {"type":"device.info","name":"MacBook","os":"macos",
             "policy":{"scope":"all","approve":"auto"},
             "agent_overrides":[{"id":"omp","name":null,"command":["omp","acp"],"env":{"K":"V"}},
                                {"id":"dsh","name":"自建","command":["dsh"],"env":{}}]}
            """.trimIndent(),
        ) as Map<String, Any?>
        val info = AgentProtocol.parseDeviceInfoMsg(msg).info
        assertEquals(DevicePolicy(MeshScope.ALL, MeshApprove.AUTO), info.policy)
        assertEquals(
            listOf(
                AgentOverride(id = "omp", name = null, command = listOf("omp", "acp"), env = mapOf("K" to "V")),
                AgentOverride(id = "dsh", name = "自建", command = listOf("dsh"), env = emptyMap()),
            ),
            info.agentOverrides,
        )
    }

    /**
     * 超时被杀的 shell.exec 结果里 exit_code 是 JSON null；不能当成 0（成功）。
     */
    @Test
    fun `超时的 shell exec 结果 exit code 为 null`() {
        val msg = AgentJson.parse(
            """
            {"type":"shell.exec_result","req":"r_1","exit_code":null,"stdout":"","stderr":"",
             "truncated":false,"timed_out":true}
            """.trimIndent(),
        ) as Map<String, Any?>
        val result = AgentProtocol.parseShellExecResult(msg)
        assertNull(result.exitCode)
        assertTrue(result.timedOut)

        val success = AgentProtocol.parseShellExecResult(
            AgentJson.parse(
                """{"type":"shell.exec_result","req":"r_2","exit_code":2,"stdout":"o","stderr":"e","truncated":true,"timed_out":false}""",
            ) as Map<String, Any?>,
        )
        assertEquals(2, success.exitCode)
        assertTrue(success.truncated)
        assertEquals("e", success.stderr)
    }

    /**
     * op.error 的 code / message 要原样带到失败里（UI 靠 code 区分越界与 IO 错误）。
     */
    @Test
    fun `解析 op error`() {
        val msg = AgentJson.parse(
            """{"type":"op.error","req":"r_1","code":"out_of_scope","message":"路径不在允许范围内"}""",
        ) as Map<String, Any?>
        val error = AgentProtocol.parseOpError(msg)
        assertEquals("out_of_scope", error.code)
        assertEquals("路径不在允许范围内", error.message)
    }

    /**
     * mesh.policy.set 线上必须是 §7.5 的四个小写取值，写成枚举名设备就认不出来。
     */
    @Test
    fun `mesh policy set 编码`() {
        assertEquals(
            mapOf("type" to "mesh.policy.set", "scope" to "roots", "approve" to "ask", "spawn" to "never"),
            AgentJson.parse(
                AgentJson.stringify(AgentProtocol.encodeMeshPolicySet(DevicePolicy(MeshScope.ROOTS, MeshApprove.ASK))),
            ),
        )
        assertEquals(
            mapOf("type" to "mesh.policy.set", "scope" to "all", "approve" to "auto", "spawn" to "cross_device"),
            AgentJson.parse(
                AgentJson.stringify(
                    AgentProtocol.encodeMeshPolicySet(DevicePolicy(MeshScope.ALL, MeshApprove.AUTO, SpawnApproval.CROSS_DEVICE)),
                ),
            ),
        )
    }

    /**
     * device.config.set 的 agents 元素即 config.toml 的 [[agents]]：没有显示名时必须发 null，
     * 且 env 是对象（不是数组/字符串）。
     */
    @Test
    fun `device config set 编码`() {
        val config = DeviceConfig(
            name = "MacBook",
            tags = listOf("work"),
            roots = listOf("/Users/a/code"),
            agents = listOf(
                AgentOverride(id = "omp", name = null, command = listOf("omp", "acp"), env = mapOf("K" to "V")),
                AgentOverride(id = "dsh", name = "自建", command = emptyList(), env = emptyMap()),
            ),
        )
        assertEquals(
            mapOf(
                "type" to "device.config.set",
                "name" to "MacBook",
                "tags" to listOf("work"),
                "roots" to listOf("/Users/a/code"),
                "agents" to listOf(
                    mapOf("id" to "omp", "name" to null, "command" to listOf("omp", "acp"), "env" to mapOf("K" to "V")),
                    mapOf("id" to "dsh", "name" to "自建", "command" to emptyList<String>(), "env" to emptyMap<String, String>()),
                ),
            ),
            AgentJson.parse(AgentJson.stringify(AgentProtocol.encodeDeviceConfigSet(config))),
        )
    }

    /**
     * fs.write 的 data 是标准 base64 且带 padding（不是 b64url）：设备按标准解码，
     * 少了 '=' 或换成 '-'/'_' 都会解错整块内容。
     */
    @Test
    fun `fs write 用带 padding 的标准 base64`() {
        val msg = AgentProtocol.encodeFsWrite("r_1", "/tmp/x", byteArrayOf(0xFF.toByte(), 0x00), append = false)
        val root = AgentJson.parse(AgentJson.stringify(msg)) as Map<String, Any?>
        assertEquals("/wA=", root.str("data"))
        assertEquals("r_1", root.str("req"))
        assertEquals(false, root.bool("append"))
    }

    /**
     * 新设备间消息（协议 §7.6）的线上形状：type 与字段名一错，daemon 就当作未知消息丢掉。
     */
    @Test
    fun `mesh roster 审批与设置结果编码`() {
        assertEquals(
            mapOf("type" to "mesh.roster", "roster" to "cGF5bG9hZA.c2ln"),
            AgentJson.parse(AgentJson.stringify(AgentProtocol.encodeMeshRoster("cGF5bG9hZA.c2ln"))),
        )
        assertEquals(
            mapOf("type" to "mesh.approval.decide", "approval" to "a_1", "allow" to false),
            AgentJson.parse(AgentJson.stringify(AgentProtocol.encodeMeshApprovalDecide("a_1", allow = false))),
        )
        assertEquals(
            mapOf("type" to "settings.result", "req" to "r_1", "result" to mapOf("ok" to true)),
            AgentJson.parse(AgentJson.stringify(AgentProtocol.encodeSettingsResult("r_1", mapOf("ok" to true)))),
        )
    }

    /**
     * mesh.approval 的 via / op 要原样解析，卡片标题与详情写清谁要在哪台设备做什么。
     */
    @Test
    fun `解析 mesh approval 并生成卡片文案`() {
        val msg = AgentJson.parse(
            """
            {"type":"mesh.approval","approval":"a_1","from":"d_a",
             "via":{"worker":"w_1","agent":"omp","title":"改配置"},
             "op":{"type":"shell.exec","cwd":"/srv","command":"tail -100 nginx.log","timeout_ms":60000},
             "at":1763750000000}
            """.trimIndent(),
        ) as Map<String, Any?>
        val approval = AgentProtocol.parseMeshApproval(msg)!!
        assertEquals("a_1", approval.approval)
        assertEquals("d_a", approval.from)
        assertEquals(MeshVia(worker = "w_1", agent = "omp", title = "改配置"), approval.via)
        assertEquals(1763750000000L, approval.at)
        assertEquals(
            "MacBook 上的 omp 想在 VPS 执行命令",
            AgentProtocol.meshApprovalTitle("MacBook", approval.via, "VPS", approval.op),
        )
        assertEquals("tail -100 nginx.log\n\n工作目录：/srv", AgentProtocol.meshApprovalDetail(approval.op))

        // fs.write 的 op 只带解码后的字节数，卡片上要写出来
        val write = AgentJson.parse(
            """{"type":"fs.write","path":"/srv/nginx.conf","size":1520}""",
        ) as Map<String, Any?>
        assertEquals("MacBook 上的 omp 想在 VPS 写文件", AgentProtocol.meshApprovalTitle("MacBook", approval.via, "VPS", write))
        assertEquals("/srv/nginx.conf（1520 字节）", AgentProtocol.meshApprovalDetail(write))
    }

    /**
     * settings.request 的 action / id / value / via，以及 worker.state.origin 的发起者。
     */
    @Test
    fun `解析 settings request 与 worker origin`() {
        val msg = AgentJson.parse(
            """
            {"type":"settings.request","req":"r_1","action":"set","id":"device.d_b.scope","value":"all",
             "reason":"要读日志","via":{"worker":"w_1","agent":"omp","title":"t"}}
            """.trimIndent(),
        ) as Map<String, Any?>
        val request = AgentProtocol.parseSettingsRequest("d_a", msg)!!
        assertEquals("r_1", request.req)
        assertEquals("set", request.action)
        assertEquals("device.d_b.scope", request.id)
        assertEquals("all", request.value)
        assertEquals("要读日志", request.reason)
        assertEquals("w_1", request.via.worker)

        val running = AgentJson.parse("""{"worker":"w_1","state":"running"}""") as Map<String, Any?>
        assertNull(AgentProtocol.parseWorkerRequester(running.obj("origin")))
        assertEquals(
            WorkerRequester(deviceId = "d_a", workerId = "w_1"),
            AgentProtocol.parseWorkerRequester(mapOf("device" to "d_a", "worker" to "w_1")),
        )
    }

    /**
     * 图片（协议 §7.7）：分片编码成标准 base64，user 块回显 blob id，append 不清图片。
     */
    @Test
    fun `图片分片与 user 块的图片引用`() {
        val blob = AgentProtocol.encodeWorkerBlob(
            worker = "w_1",
            blob = "b_1",
            seq = 1,
            total = 3,
            mime = "image/jpeg",
            data = byteArrayOf(1, 2, 3),
        )
        assertEquals("worker.blob", blob["type"])
        assertEquals(1, blob["seq"])
        assertEquals(3, blob["total"])
        assertEquals(java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)), blob["data"])

        val event = AgentProtocol.parseBlockEvent(
            AgentJson.parse(
                """{"type":"worker.event","worker":"w_1","n":7,"block":"u1","kind":"user","op":"set",
                    "text":"看图","images":[{"blob":"b_1","mime":"image/jpeg"}],"at":5}""",
            ) as Map<String, Any?>,
        )!!
        assertEquals(listOf("b_1"), event.images)
        val merged = AgentProtocol.applyBlockEvent(null, event)
        assertEquals(listOf("b_1"), merged.images)

        // 同一块的 append（agent 流式文字）不能把 user 块的图片清掉
        val appended = AgentProtocol.applyBlockEvent(
            merged,
            BlockEvent(worker = "w_1", n = 8, block = "u1", kind = "user", op = "append", text = "续"),
        )
        assertEquals("看图续", appended.text)
        assertEquals(listOf("b_1"), appended.images)
    }

    /**
     * 接入已有会话（协议 §7.8）的线上形状：
     * `session.list` 的 cwd 可选（不给就不过滤），`session.list_result` 的元素字段名一字不能差。
     */
    @Test
    fun `session list 与 worker attach 的线格式`() {
        // 不给 cwd 时消息里不能出现这个键，否则设备会拿它去做 roots 检查
        assertEquals(
            mapOf("type" to "session.list", "req" to "r_1", "agent" to "claude-acp"),
            AgentJson.parse(AgentJson.stringify(AgentProtocol.encodeSessionList("r_1", "claude-acp", null))),
        )
        assertEquals(
            mapOf("type" to "session.list", "req" to "r_2", "agent" to "claude-acp", "cwd" to "/Users/me/work"),
            AgentJson.parse(AgentJson.stringify(AgentProtocol.encodeSessionList("r_2", "claude-acp", "/Users/me/work"))),
        )

        assertEquals(
            mapOf(
                "type" to "worker.attach",
                "worker" to "w_1",
                "agent" to "claude-acp",
                "session_id" to "sess-1",
                "cwd" to "/Users/me/work",
                "title" to "改登录页",
            ),
            AgentJson.parse(
                AgentJson.stringify(
                    AgentProtocol.encodeWorkerAttach("w_1", "claude-acp", "sess-1", "/Users/me/work", "改登录页"),
                ),
            ),
        )

        val result = AgentJson.parse(
            """
            {"type":"session.list_result","req":"r_1","agent":"claude-acp","sessions":[
              {"session_id":"sess-1","cwd":"/Users/me/work","title":"改登录页","updated_at":1763750000000,"worker":null},
              {"session_id":"sess-2","cwd":"/Users/me/notes","title":null,"updated_at":null,"worker":"w_9"}]}
            """.trimIndent(),
        ) as Map<String, Any?>
        val sessions = AgentProtocol.parseSessionListResult(result)
        assertEquals(2, sessions.size)
        assertEquals("sess-1", sessions[0].sessionId)
        assertEquals("/Users/me/work", sessions[0].cwd)
        assertEquals("改登录页", sessions[0].title)
        assertEquals(1763750000000L, sessions[0].updatedAt)
        assertNull(sessions[0].worker)
        assertNull(sessions[1].title)
        // 非空 worker 表示已经挂成那个 Worker，手机直接跳过去
        assertEquals("w_9", sessions[1].worker)
    }

    /**
     * 定时任务（协议 §7.9）的线上形状：触发方式是 `trigger` 对象（kind + expr / ms），
     * 结果里的 next_run / last_* / schedule.list 不带 req。
     */
    @Test
    fun `schedule 请求与列表的线格式`() {
        val schedule = DeviceSchedule(
            id = "s_1",
            title = "晨报",
            agent = "omp",
            cwd = "/Users/me/work",
            prompt = "总结昨天的提交",
            trigger = ScheduleTrigger.Cron("0 9 * * 1-5"),
            enabled = true,
        )
        assertEquals(
            mapOf(
                "type" to "schedule.set",
                "req" to "r_1",
                "schedule" to mapOf(
                    "id" to "s_1",
                    "title" to "晨报",
                    "agent" to "omp",
                    "cwd" to "/Users/me/work",
                    "prompt" to "总结昨天的提交",
                    "trigger" to mapOf("kind" to "cron", "expr" to "0 9 * * 1-5"),
                    "enabled" to true,
                    "worker" to null,
                    // 协议 §7.9 新增：缺省 new / 3 也要显式下发，老 daemon 会忽略
                    "mode" to "new",
                    "keep" to 3L,
                ),
            ),
            AgentJson.parse(AgentJson.stringify(AgentProtocol.encodeScheduleSet("r_1", schedule))),
        )
        // 一次性任务：trigger 换成 kind=at + ms
        assertEquals(
            mapOf(
                "type" to "schedule.set",
                "req" to "r_1b",
                "schedule" to mapOf(
                    "id" to "s_2",
                    "title" to "一次性",
                    "agent" to "omp",
                    "cwd" to "/Users/me/work",
                    "prompt" to "跑一次",
                    "trigger" to mapOf("kind" to "at", "ms" to 1795161600000L),
                    "enabled" to false,
                    "worker" to "w_1",
                    "mode" to "new",
                    "keep" to 3L,
                ),
            ),
            AgentJson.parse(
                AgentJson.stringify(
                    AgentProtocol.encodeScheduleSet(
                        "r_1b",
                        schedule.copy(
                            id = "s_2",
                            title = "一次性",
                            prompt = "跑一次",
                            trigger = ScheduleTrigger.At(1795161600000L),
                            enabled = false,
                            worker = "w_1",
                        ),
                    ),
                ),
            ),
        )
        // same 模式与 keep 原样上网：设备据此建默认 Worker / 限制保留数量
        val sameWire = ((AgentJson.parse(
            AgentJson.stringify(
                AgentProtocol.encodeScheduleSet(
                    "r_same",
                    schedule.copy(mode = ScheduleMode.SAME, keep = 5, worker = "w_9"),
                ),
            ),
        ) as Map<String, Any?>)["schedule"] as Map<String, Any?>)
        assertEquals(mapOf("mode" to "same", "keep" to 5L, "worker" to "w_9"), mapOf(
            "mode" to sameWire["mode"],
            "keep" to sameWire["keep"],
            "worker" to sameWire["worker"],
        ))
        assertEquals(
            mapOf("type" to "schedule.delete", "req" to "r_2", "id" to "s_1"),
            AgentJson.parse(AgentJson.stringify(AgentProtocol.encodeScheduleDelete("r_2", "s_1"))),
        )
        assertEquals(
            mapOf("type" to "schedule.run", "req" to "r_3", "id" to "s_1"),
            AgentJson.parse(AgentJson.stringify(AgentProtocol.encodeScheduleRun("r_3", "s_1"))),
        )

        val reply = AgentJson.parse(
            """
            {"type":"schedule.list","req":"r_1","schedules":[
              {"id":"s_1","title":"晨报","agent":"omp","cwd":"/Users/me/work","prompt":"总结昨天的提交",
               "trigger":{"kind":"cron","expr":"0 9 * * 1-5"},"enabled":true,"worker":null,
               "next_run":1763773200000,"last_run":null,"last_worker":"w_1","last_error":"agent 不可用"}]}
            """.trimIndent(),
        ) as Map<String, Any?>
        val parsed = AgentProtocol.parseScheduleList(reply)
        assertEquals(1, parsed.size)
        assertEquals("s_1", parsed[0].id)
        assertEquals(ScheduleTrigger.Cron("0 9 * * 1-5"), parsed[0].trigger)
        assertEquals(1763773200000L, parsed[0].nextRun)
        assertEquals("w_1", parsed[0].lastWorker)
        assertEquals("agent 不可用", parsed[0].lastError)
        // 旧 daemon 的 schedule.list 没有 mode / keep：按 new / 3 解析
        assertEquals(ScheduleMode.NEW, parsed[0].mode)
        assertEquals(3, parsed[0].keep)

        // 不认识的 trigger.kind（以后才有的事件触发）整条跳过，不能当成"没有触发方式"塞给界面
        val future = AgentJson.parse(
            """
            {"type":"schedule.list","schedules":[
              {"id":"s_e","title":"提交时","agent":"omp","cwd":"/x","prompt":"p",
               "trigger":{"kind":"event","on":"commit"},"enabled":true,"worker":null},
              {"id":"s_a","title":"一次","agent":"omp","cwd":"/x","prompt":"p",
               "trigger":{"kind":"at","ms":1795161600000},"enabled":true,"worker":null}]}
            """.trimIndent(),
        ) as Map<String, Any?>
        val kept = AgentProtocol.parseScheduleList(future)
        assertEquals(1, kept.size)
        assertEquals("s_a", kept[0].id)
        assertEquals(ScheduleTrigger.At(1795161600000L), kept[0].trigger)

        // 缺 trigger 的老任务同样跳过
        assertNull(AgentProtocol.parseSchedule(mapOf("id" to "s_old", "title" to "旧")))

        // 设备触发后推的那份不带 req，内容同样是全量列表
        val push = AgentJson.parse(
            """{"type":"schedule.list","schedules":[]}""",
        ) as Map<String, Any?>
        assertTrue(AgentProtocol.parseScheduleList(push).isEmpty())
    }

    /**
     * device.info 的 agents[] 新增 sessions（协议 §7.2）：旧 daemon 不带时必须是 false，
     * 否则手机对不支持的 agent 也显示「接入已有会话」。
     */
    @Test
    fun `agent 的 sessions 标记缺省为 false`() {
        val info = AgentProtocol.parseDeviceInfoMsg(
            AgentJson.parse(
                """
                {"type":"device.info","name":"MacBook","os":"macos","agents":[
                  {"id":"omp","ready":true,"sessions":true},
                  {"id":"claude-acp","ready":true}]}
                """.trimIndent(),
            ) as Map<String, Any?>,
        )
        assertTrue(info.info.agents[0].sessions)
        assertFalse(info.info.agents[1].sessions)
    }

    /**
     * worker.state 的层级字段（§7.10）：缺省必须按顶层 / 保留处理，否则旧格式的上报会把 Worker 挂错或误当一次性。
     */
    @Test
    fun `worker state 层级字段解析`() {
        val full = AgentProtocol.parseWorkerHierarchy(
            mapOf("parent" to "w_p", "parent_device" to "d_1", "depth" to 2L, "keep" to false, "sort" to 30L, "archived_at" to 99L),
        )
        assertEquals(AgentProtocol.WorkerHierarchy("w_p", "d_1", 2, false, 30L, 99L), full)
        assertEquals(
            AgentProtocol.WorkerHierarchy(null, null, 0, true, 0L, null),
            AgentProtocol.parseWorkerHierarchy(mapOf("parent" to null)),
        )
        assertEquals(WorkerState.ARCHIVED, AgentProtocol.parseWorkerState("archived"))
        assertEquals(null, AgentProtocol.parseWorkerState("stopped"))
    }
}

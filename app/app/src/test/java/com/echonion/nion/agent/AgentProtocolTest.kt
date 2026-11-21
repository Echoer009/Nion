package com.echonion.nion.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Super Agent 协议编解码与块合并规则的单元测试。
 *
 * 只覆盖"真出错就会让消息丢失/重复/串块"的部分：
 * deliver 去重与累计 ack 的序号逻辑、worker.event 的 set/append 规则、信封编解码。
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
     * hello 帧：owner 连接时带设备列表，字段按 snake_case 解析。
     */
    @Test
    fun `解析 hello 帧的设备列表`() {
        val text = """
            {"t":"hello","you":"owner","devices":[
              {"id":"dev_ab12cd34ef56","name":"MacBook","os":"macos","online":true,
               "last_seen":1763750000000,"paired_at":1763740000000}
            ]}
        """.trimIndent()
        val frame = AgentProtocol.decodeServerFrame(text) as ServerFrame.Hello
        assertEquals("owner", frame.you)
        val device = frame.devices!!.single()
        assertEquals("dev_ab12cd34ef56", device.id)
        assertEquals("MacBook", device.name)
        assertEquals("macos", device.os)
        assertTrue(device.online)
        assertEquals(1763750000000L, device.lastSeen)
        assertEquals(1763740000000L, device.pairedAt)
    }

    /**
     * deliver 帧：seq 是整数、msg 是原样的业务对象。
     */
    @Test
    fun `解析 deliver 帧并取出业务字段`() {
        val text = """
            {"t":"deliver","seq":41,"from":"dev_ab12cd34ef56","at":1763750000000,
             "msg":{"type":"worker.state","worker":"w_1","state":"idle","agent":"omp",
                    "cwd":"/tmp","title":"修 bug","summary":"做完了","at":1763750000000}}
        """.trimIndent()
        val frame = AgentProtocol.decodeServerFrame(text) as ServerFrame.Deliver
        assertEquals(41L, frame.seq)
        assertEquals("dev_ab12cd34ef56", frame.from)
        assertEquals("worker.state", frame.msg.str("type"))
        assertEquals(WorkerState.IDLE, AgentProtocol.parseWorkerState(frame.msg.str("state")))
    }

    /**
     * 未知帧类型/坏 JSON 必须被忽略而不是崩溃（向前兼容）。
     */
    @Test
    fun `未知帧与坏 JSON 返回 null`() {
        assertNull(AgentProtocol.decodeServerFrame("""{"t":"something_new","x":1}"""))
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
     * send 信封可被重新解析：id/to/msg 都要原样还原（relay 靠 id 幂等）。
     */
    @Test
    fun `send 信封往返解析`() {
        val msg = mapOf("type" to "worker.send", "worker" to "w_1", "text" to "带\"引号\"和\n换行")
        val frame = AgentProtocol.encodeSend(id = 17, to = "dev_ab12cd34ef56", msgJson = AgentJson.stringify(msg))
        val root = AgentJson.parse(frame) as Map<String, Any?>
        assertEquals("send", root.str("t"))
        assertEquals(17L, root.long("id"))
        assertEquals("dev_ab12cd34ef56", root.str("to"))
        assertEquals(msg, root.obj("msg"))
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
     * device.info 的 agents 列表决定手机能不能 spawn：ready/note 必须正确解析。
     */
    @Test
    fun `解析 device info 的 agent 列表`() {
        val msg = AgentJson.parse(
            """
            {"type":"device.info","name":"MacBook","os":"macos","arch":"aarch64","hostname":"mbp",
             "daemon_version":"0.1.0","home":"/Users/a","roots":["/Users/a/code"],"tags":["work"],
             "agents":[{"id":"omp","name":"omp","version":"19.0.0","ready":true,"note":null},
                       {"id":"claude","name":"claude","version":null,"ready":false,"note":"未安装"}]}
            """.trimIndent(),
        ) as Map<String, Any?>
        val info = AgentProtocol.parseDeviceInfoMsg(msg)
        assertEquals("MacBook", info.name)
        assertEquals(listOf("/Users/a/code"), info.info.roots)
        assertEquals(2, info.info.agents.size)
        assertTrue(info.info.agents[0].ready)
        assertFalse(info.info.agents[1].ready)
        assertEquals("未安装", info.info.agents[1].note)
    }
}

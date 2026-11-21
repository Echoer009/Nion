package com.echonion.nion.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 扫码配对的纯逻辑测试（协议 §5）：二维码解析、服务器核对、用二维码里的 sign 公钥核对 relay 回报的公钥。
 *
 * 这三件事决定「会不会把一台被 relay 掉包过的电脑加进来」，是配对里唯一值得单测的部分。
 */
class AgentPairingTest {

    /**
     * 造一个设备身份。
     *
     * @return 设备身份
     */
    private fun device() = AgentCrypto.Identity(
        AgentRole.DEVICE,
        AgentCrypto.randomBytes(32),
        AgentCrypto.randomBytes(32),
    )

    /**
     * 造一条二维码链接（值按 URL 编码，与 daemon 的 `pair_link` 一致）。
     *
     * @param relay relay 基址
     * @param signPub 设备 sign 公钥
     * @param pairSecret pair_secret
     * @return `nion://pair?r&p&k&s`
     */
    private fun link(relay: String, signPub: String, pairSecret: String): String =
        "nion://pair?r=${encode(relay)}&p=p_abc123&k=${encode(signPub)}&s=${encode(pairSecret)}"

    /**
     * 按协议只保留 unreserved 字符，其余 percent 编码。
     *
     * @param value 原始文本
     * @return 编码后的文本
     */
    private fun encode(value: String): String = buildString {
        for (byte in value.toByteArray()) {
            val v = byte.toInt() and 0xFF
            val c = v.toChar()
            if (v < 128 && (c.isLetterOrDigit() || c in "-_.~")) append(c) else append("%%%02X".format(v))
        }
    }

    /**
     * 正常二维码能被解析出四个参数（包括 percent 编码的 relay 地址）。
     */
    @Test
    fun `解析二维码`() {
        val dev = device()
        val secret = AgentCrypto.b64(AgentCrypto.randomBytes(32))
        val parsed = AgentPairing.parse(link("https://echonion.org/agent", dev.signPub, secret))!!
        assertEquals("https://echonion.org/agent", parsed.relay)
        assertEquals("p_abc123", parsed.pairId)
        assertEquals(dev.signPub, parsed.signPub)
        assertEquals(secret, parsed.pairSecret)
    }

    /**
     * 不是配对链接、或缺少参数（包括 k/s 不是 32 字节）都按非法链接处理。
     */
    @Test
    fun `非法链接解析失败`() {
        val dev = device()
        val secret = AgentCrypto.b64(AgentCrypto.randomBytes(32))
        assertNull(AgentPairing.parse("https://echonion.org/t/abc"))
        assertNull(AgentPairing.parse("nion://pair"))
        assertNull(AgentPairing.parse("nion://pair?r=https%3A%2F%2Fechonion.org%2Fagent&p=p_1&k=${dev.signPub}"))
        assertNull(AgentPairing.parse("nion://pair?r=x&p=p_1&k=short&s=$secret"))
        assertNull(AgentPairing.parse("nion://pair?r=x&p=p_1&k=${dev.signPub}&s=short"))
        assertNull(AgentPairing.parse(""))
    }

    /**
     * 二维码里的服务器和当前服务器不同时必须拒绝（1.0 一台手机只连一台 relay），末尾斜杠不算不同。
     */
    @Test
    fun `核对服务器`() {
        val dev = device()
        val parsed = AgentPairing.parse(
            link("https://echonion.org/agent", dev.signPub, AgentCrypto.b64(AgentCrypto.randomBytes(32))),
        )!!
        assertFalse(AgentPairing.otherServer(parsed, "https://echonion.org/agent"))
        assertFalse(AgentPairing.otherServer(parsed, "https://echonion.org/agent/"))
        assertTrue(AgentPairing.otherServer(parsed, "https://relay.example.com"))
    }

    /**
     * relay 回报的设备摘要：id 与 box 背书都对得上才通过。
     */
    @Test
    fun `核对 relay 回报的设备`() {
        val dev = device()
        val parsed = AgentPairing.parse(
            link("https://echonion.org/agent", dev.signPub, AgentCrypto.b64(AgentCrypto.randomBytes(32))),
        )!!
        val summary = DeviceSummary(
            id = dev.id,
            signPub = dev.signPub,
            boxPub = dev.boxPub,
            boxSig = dev.boxSig,
            online = true,
            lastSeen = null,
            pairedAt = 0L,
        )
        assertNull(AgentPairing.claimMismatch(parsed, summary))
    }

    /**
     * id 不是由二维码里的 sign 公钥推出 → KEY_MISMATCH。
     */
    @Test
    fun `设备 id 不符时拒绝`() {
        val dev = device()
        val other = device()
        val parsed = AgentPairing.parse(
            link("https://echonion.org/agent", dev.signPub, AgentCrypto.b64(AgentCrypto.randomBytes(32))),
        )!!
        val summary = DeviceSummary(
            id = other.id,
            signPub = dev.signPub,
            boxPub = dev.boxPub,
            boxSig = dev.boxSig,
            online = true,
            lastSeen = null,
            pairedAt = 0L,
        )
        assertSame(PairError.KEY_MISMATCH, AgentPairing.claimMismatch(parsed, summary))
    }

    /**
     * relay 把 box 公钥换成别人的（背书对不上）→ KEY_MISMATCH。
     */
    @Test
    fun `box 公钥被掉包时拒绝`() {
        val dev = device()
        val attacker = device()
        val parsed = AgentPairing.parse(
            link("https://echonion.org/agent", dev.signPub, AgentCrypto.b64(AgentCrypto.randomBytes(32))),
        )!!
        val summary = DeviceSummary(
            id = dev.id,
            signPub = dev.signPub,
            boxPub = attacker.boxPub,
            boxSig = attacker.boxSig,
            online = true,
            lastSeen = null,
            pairedAt = 0L,
        )
        assertSame(PairError.KEY_MISMATCH, AgentPairing.claimMismatch(parsed, summary))
    }

    /**
     * pair.confirm 只带配对秘密与手机名（手机 box 公钥走帧里的 box 字段）。
     */
    @Test
    fun `生成 pair confirm`() {
        val dev = device()
        val secret = AgentCrypto.b64(AgentCrypto.randomBytes(32))
        val parsed = AgentPairing.parse(link("https://echonion.org/agent", dev.signPub, secret))!!
        assertEquals(
            mapOf("type" to "pair.confirm", "pair_secret" to secret, "name" to "Pixel 9"),
            AgentPairing.confirmMessage(parsed, "Pixel 9"),
        )
    }
}

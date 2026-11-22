package com.echonion.nion.agent

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 密码学测试向量（`docs/super-agent/test-vectors.json`，协议 §10）—— Kotlin 侧必须与 Rust 逐项一致。
 *
 * 覆盖：公钥派生、principal id、box 背书（确定性签名）、两端推出同一把会话密钥、
 * 信封逐字节一致、请求签名、登录断言；外加"改投 / 换 box 公钥"必须失败。
 */
class AgentCryptoTest {

    /**
     * 读协议测试向量。
     *
     * 从单测工作目录往上找 `docs/super-agent/test-vectors.json`，不依赖 Gradle 的资源拷贝。
     *
     * @return 向量对象
     */
    private fun vectors(): Map<String, Any?> {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "docs/super-agent/test-vectors.json")
            if (candidate.isFile) {
                return AgentJson.parse(candidate.readText()) as Map<String, Any?>
            }
            dir = dir.parentFile
        }
        error("找不到 docs/super-agent/test-vectors.json")
    }

    /**
     * 取字符串字段。
     *
     * @param v 向量对象
     * @param key 字段名
     * @return 字段值
     */
    private fun str(v: Map<String, Any?>, key: String): String = v[key] as String

    /**
     * 取 32 字节 hex 种子。
     *
     * @param v 向量对象
     * @param key 字段名
     * @return 种子字节
     */
    private fun seed(v: Map<String, Any?>, key: String): ByteArray {
        val text = str(v, key)
        return ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    /**
     * 字节转小写 hex。
     *
     * @param bytes 原始字节
     * @return hex 字符串
     */
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /**
     * 向量里的两个身份。
     *
     * @param v 向量对象
     * @return 手机身份与电脑身份
     */
    private fun pair(v: Map<String, Any?>): Pair<AgentCrypto.Identity, AgentCrypto.Identity> = Pair(
        AgentCrypto.Identity(AgentRole.USER, seed(v, "user_sign_seed"), seed(v, "user_box_seed")),
        AgentCrypto.Identity(AgentRole.DEVICE, seed(v, "device_sign_seed"), seed(v, "device_box_seed")),
    )

    /**
     * 公钥、id、box 背书都和向量逐字节一致；换一把 box 公钥必须验不过。
     */
    @Test
    fun `身份与向量一致`() {
        val v = vectors()
        val (user, device) = pair(v)
        assertEquals(str(v, "user_sign_pub"), user.signPub)
        assertEquals(str(v, "user_box_pub"), user.boxPub)
        assertEquals(str(v, "device_sign_pub"), device.signPub)
        assertEquals(str(v, "device_box_pub"), device.boxPub)
        assertEquals(str(v, "user_id"), user.id)
        assertEquals(str(v, "device_id"), device.id)
        // Ed25519 是确定性签名：同一密钥同一消息必须逐字节相同
        assertEquals(str(v, "user_box_sig"), user.boxSig)
        assertEquals(str(v, "device_box_sig"), device.boxSig)
        assertTrue(AgentCrypto.verifyBoxSig(str(v, "device_sign_pub"), str(v, "device_box_pub"), str(v, "device_box_sig")))
        // relay 把 box 公钥换成别人的：背书必须验不过
        assertFalse(AgentCrypto.verifyBoxSig(str(v, "device_sign_pub"), str(v, "user_box_pub"), str(v, "device_box_sig")))
    }

    /**
     * 由向量的 roster_payload 重建载荷。
     *
     * @param v 向量对象
     * @return 名单载荷
     */
    private fun rosterPayload(v: Map<String, Any?>): RosterPayload {
        val payload = AgentJson.parse(str(v, "roster_payload")) as Map<String, Any?>
        return RosterPayload(
            v = payload.long("v")!!,
            user = payload.str("user")!!,
            userSignPub = payload.str("user_sign_pub")!!,
            issuedAt = payload.long("issued_at")!!,
            devices = payload.arr("devices")!!.map { item ->
                val device = item as Map<String, Any?>
                RosterDevice(
                    id = device.str("id")!!,
                    name = device.str("name")!!,
                    os = device.str("os")!!,
                    signPub = device.str("sign_pub")!!,
                    boxPub = device.str("box_pub")!!,
                    boxSig = device.str("box_sig")!!,
                )
            },
        )
    }

    /**
     * 设备名单与向量逐字节一致：字段顺序或写法一变，设备就会因为验签失败丢掉整份名单。
     */
    @Test
    fun `设备名单与向量一致`() {
        val v = vectors()
        val (user, _) = pair(v)
        assertEquals(str(v, "roster"), AgentCrypto.signRoster(user, rosterPayload(v)))
    }

    /**
     * 两侧推出同一把会话密钥；信封与向量逐字节一致，方向反了或换 id 都解不开。
     */
    @Test
    fun `会话密钥与信封和向量一致`() {
        val v = vectors()
        val (user, device) = pair(v)
        val toDevice = user.session(device.id, device.boxPub)
        val toUser = device.session(user.id, user.boxPub)
        assertEquals(str(v, "session_key"), hex(toDevice.key))
        assertEquals(hex(toDevice.key), hex(toUser.key))

        val sendId = v["send_id"] as Long
        val nonce = seed(v, "nonce")
        val plaintext = str(v, "plaintext").toByteArray()
        val envelope = toDevice.sealWithNonce(sendId, plaintext, nonce)
        assertEquals(str(v, "envelope"), envelope)
        assertEquals(str(v, "plaintext"), toUser.open(sendId, envelope)?.decodeToString())
        // 改投（AAD 里的序号变了）
        assertNull(toUser.open(sendId + 1, envelope))
        // 方向反了（AAD 的 from/to 对不上）
        assertNull(toDevice.open(sendId, envelope))
    }

    /**
     * 请求签名对象与签名都和向量一致；换角色、换 body 都验不过。
     */
    @Test
    fun `请求签名与向量一致`() {
        val v = vectors()
        val (user, _) = pair(v)
        val ts = v["auth_ts"] as Long
        val body = str(v, "auth_body").toByteArray()
        assertEquals(
            str(v, "auth_message"),
            AgentCrypto.authMessage(AgentRole.USER, "POST", "/v2/pair/claim", ts, body),
        )
        val headers = user.headers("POST", "/v2/pair/claim", ts, body)
        assertEquals("user", headers[0].second)
        assertEquals(str(v, "user_sign_pub"), headers[1].second)
        assertEquals(ts.toString(), headers[2].second)
        assertEquals(str(v, "auth_sig"), headers[3].second)
        val signPub = str(v, "user_sign_pub")
        val sig = str(v, "auth_sig")
        assertTrue(AgentCrypto.verifyRequest(signPub, sig, AgentRole.USER, "POST", "/v2/pair/claim", ts, body))
        assertFalse(AgentCrypto.verifyRequest(signPub, sig, AgentRole.DEVICE, "POST", "/v2/pair/claim", ts, body))
        assertFalse(AgentCrypto.verifyRequest(signPub, sig, AgentRole.USER, "POST", "/v2/pair/claim", ts, "{}".toByteArray()))
    }

    /**
     * 向量里的登录断言能验过并解出载荷；换公钥验不过、过期单独报。
     */
    @Test
    fun `登录断言与向量一致`() {
        val v = vectors()
        val issuerSeed = seed(v, "auth_issuer_seed")
        // 断言签发者的公钥就是由这枚种子推出来的
        assertEquals(
            str(v, "auth_issuer_pub"),
            AgentCrypto.Identity(AgentRole.USER, issuerSeed, ByteArray(32)).signPub,
        )

        val result = AgentCrypto.verifyAssertion(str(v, "auth_issuer_pub"), str(v, "assertion"), 1_763_750_000_000)
        val payload = (result as AssertionResult.Ok).payload
        assertEquals(str(v, "user_id"), payload.principal)
        assertEquals("email", payload.provider)
        // 重新签发同一载荷必须逐字节相同
        assertEquals(str(v, "assertion"), AgentCrypto.signAssertion(issuerSeed, payload))
        assertEquals(
            AssertionResult.Expired,
            AgentCrypto.verifyAssertion(str(v, "auth_issuer_pub"), str(v, "assertion"), payload.exp),
        )
        assertEquals(
            AssertionResult.Bad,
            AgentCrypto.verifyAssertion(str(v, "user_sign_pub"), str(v, "assertion"), 0),
        )
    }
}

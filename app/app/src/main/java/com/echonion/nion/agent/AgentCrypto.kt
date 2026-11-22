package com.echonion.nion.agent

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/**
 * 端点的角色 —— 决定 principal id 前缀和 `X-Nion-Role` 的写法（协议 §1、§2）。
 *
 * @property wire 认证头与签名对象里的角色字符串
 * @property prefix id 前缀
 */
enum class AgentRole(val wire: String, internal val prefix: String) {
    USER("user", "u_"),
    DEVICE("device", "d_"),
}

/**
 * 登录断言载荷（协议 §10）。
 *
 * @property v 版本，固定 1
 * @property jti relay 用来防重复兑换的断言 id
 * @property provider email / discord
 * @property subject 邮箱（小写）或 Discord user id
 * @property display 邮箱或 Discord 用户名
 * @property principal 断言签给哪个 user principal
 * @property exp 过期时间（Unix 毫秒）
 */
data class AssertionPayload(
    val v: Long,
    val jti: String,
    val provider: String,
    val subject: String,
    val display: String,
    val principal: String,
    val exp: Long,
)

/**
 * 名单里的一台设备（协议 §7.6）—— 字段顺序即签名字节顺序。
 *
 * @property id `d_…` 设备 id
 * @property name 设备名（手机从 `device.info` 得知，未上报时用 id）
 * @property os `macos` / `windows` / `linux`，未上报时为空串
 * @property signPub 设备 sign 公钥（b64）
 * @property boxPub 设备 box 公钥（b64）
 * @property boxSig sign 公钥对 box 公钥的背书（b64）
 */
data class RosterDevice(
    val id: String,
    val name: String,
    val os: String,
    val signPub: String,
    val boxPub: String,
    val boxSig: String,
)

/**
 * 手机签发的设备名单载荷（协议 §7.6）。
 *
 * @property v 版本，固定 1
 * @property user 签发者 user id
 * @property userSignPub 签发者 sign 公钥（b64）
 * @property issuedAt 签发时间（Unix 毫秒），设备只接受比已存更新的
 * @property devices 名单里的全部设备
 */
data class RosterPayload(
    val v: Long,
    val user: String,
    val userSignPub: String,
    val issuedAt: Long,
    val devices: List<RosterDevice>,
)

/** 登录断言校验结果，与 `/v2/login/redeem` 的错误码一一对应。 */
sealed interface AssertionResult {
    /** 签名有效且未过期 */
    data class Ok(val payload: AssertionPayload) : AssertionResult

    /** 格式或签名不对 → `bad_assertion` */
    object Bad : AssertionResult

    /** 已过期 → `assertion_expired` */
    object Expired : AssertionResult
}

/**
 * v2 密码学 —— Ed25519 身份与请求签名、X25519 + HKDF 会话密钥、ChaCha20-Poly1305 信封。
 *
 * 逐行对照 `agent/protocol/src/crypto.rs`，用 BouncyCastle 轻量 API 实现（minSdk 26 没有系统
 * X25519/ChaCha20）。纯计算、不碰网络与磁盘，因此能在 JVM 单测里直接跑 [AgentCryptoTest]。
 * 二进制对外一律 base64url 无填充。
 */
object AgentCrypto {

    /** 请求签名对象的第一行 */
    private const val AUTH_DOMAIN = "nion-relay-auth-v2"

    /** box 公钥背书的前缀 */
    private val BOX_DOMAIN = "nion-box-v2\n".toByteArray()

    /** 会话密钥 HKDF 的 info */
    private val E2E_INFO = "nion-e2e-v2".toByteArray()

    /** 登录断言签名对象的前缀 */
    private val ASSERTION_DOMAIN = "nion-auth-assertion-v1\n".toByteArray()

    /** 设备名单签名对象的前缀 */
    private val ROSTER_DOMAIN = "nion-roster-v1\n".toByteArray()

    /** RFC 4648 base32 字母表（principal id 用，编码后转小写） */
    private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    /** base64url 编码器（无填充） */
    private val URL_ENCODER = Base64.getUrlEncoder().withoutPadding()

    /** base64url 解码器 */
    private val URL_DECODER = Base64.getUrlDecoder()

    /** 随机源（nonce / 种子） */
    private val random = SecureRandom()

    /**
     * base64url 无填充编码。
     *
     * @param bytes 原始字节
     * @return 编码字符串
     */
    fun b64(bytes: ByteArray): String = URL_ENCODER.encodeToString(bytes)

    /**
     * base64url 无填充解码。
     *
     * @param text 编码字符串
     * @return 原始字节；不是合法 base64url 时返回 null
     */
    fun decode(text: String): ByteArray? = try {
        URL_DECODER.decode(text)
    } catch (_: IllegalArgumentException) {
        null
    }

    /**
     * 解码成定长 32 字节（公钥、种子）。
     *
     * @param text 编码字符串
     * @return 32 字节；长度不对或不是合法 base64url 时返回 null
     */
    fun decodeKey(text: String): ByteArray? = decode(text)?.takeIf { it.size == 32 }

    /**
     * 由 sign 公钥推出 principal id：前缀 + base32(sha256(pub)) 前 20 个字符，小写（协议 §1）。
     *
     * @param role user / device
     * @param signPub sign 公钥（32 字节原始值）
     * @return `u_…` / `d_…` 形式的 id
     */
    fun principalId(role: AgentRole, signPub: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(signPub)
        return role.prefix + base32(digest).take(20).lowercase()
    }

    /**
     * 拼出请求签名对象（协议 §2）。
     *
     * @param role 调用者角色
     * @param method HTTP 方法（内部转大写）
     * @param path 从 `/v2` 起的路径，不含基址前缀与查询串
     * @param tsMillis 毫秒时间戳
     * @param body 请求体原始字节；空 body 传空数组
     * @return 待签名的 UTF-8 文本
     */
    fun authMessage(role: AgentRole, method: String, path: String, tsMillis: Long, body: ByteArray): String =
        "$AUTH_DOMAIN\n${role.wire}\n${method.uppercase()}\n$path\n$tsMillis\n${hex(sha256(body))}"

    /**
     * 验证一个请求签名。
     *
     * @param signPub 头里的 sign 公钥（b64）
     * @param sig 头里的签名（b64）
     * @param role 调用者角色
     * @param method HTTP 方法
     * @param path 从 `/v2` 起的路径
     * @param tsMillis 毫秒时间戳
     * @param body 请求体原始字节
     * @return true 表示签名有效
     */
    fun verifyRequest(
        signPub: String,
        sig: String,
        role: AgentRole,
        method: String,
        path: String,
        tsMillis: Long,
        body: ByteArray,
    ): Boolean = verify(signPub, authMessage(role, method, path, tsMillis, body).toByteArray(), sig)

    /**
     * 用对方 sign 公钥验它给 box 公钥的背书（协议 §1）。
     *
     * @param signPub 已信任的对方 sign 公钥（b64）
     * @param boxPub 待验证的 box 公钥（b64）
     * @param boxSig 背书签名（b64）
     * @return true 表示这把 box 公钥确实是对方签发的
     */
    fun verifyBoxSig(signPub: String, boxPub: String, boxSig: String): Boolean {
        val raw = decodeKey(boxPub) ?: return false
        return verify(signPub, BOX_DOMAIN + raw, boxSig)
    }

    /**
     * 生成随机字节（nonce、种子、pair_secret）。
     *
     * @param size 字节数
     * @return 随机字节
     */
    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    /**
     * 用 nion-auth 公钥验断言并解出载荷（不检查 principal 与 jti，那是 relay 的状态）。
     *
     * @param issuerPub nion-auth 的公钥（b64）
     * @param assertion `b64(payload).b64(sig)` 形式的断言
     * @param nowMillis 当前时间（Unix 毫秒）
     * @return 校验结果
     */
    fun verifyAssertion(issuerPub: String, assertion: String, nowMillis: Long): AssertionResult {
        val separator = assertion.indexOf('.')
        if (separator <= 0) return AssertionResult.Bad
        val payload = decode(assertion.substring(0, separator)) ?: return AssertionResult.Bad
        val sig = assertion.substring(separator + 1)
        if (!verify(issuerPub, ASSERTION_DOMAIN + payload, sig)) return AssertionResult.Bad
        val json = try {
            AgentJson.parse(payload.decodeToString()) as? Map<String, Any?>
        } catch (_: IllegalArgumentException) {
            null
        } ?: return AssertionResult.Bad
        val parsed = AssertionPayload(
            v = json.long("v") ?: return AssertionResult.Bad,
            jti = json.str("jti") ?: return AssertionResult.Bad,
            provider = json.str("provider") ?: return AssertionResult.Bad,
            subject = json.str("subject") ?: return AssertionResult.Bad,
            display = json.str("display") ?: return AssertionResult.Bad,
            principal = json.str("principal") ?: return AssertionResult.Bad,
            exp = json.long("exp") ?: return AssertionResult.Bad,
        )
        return if (parsed.exp <= nowMillis) AssertionResult.Expired else AssertionResult.Ok(parsed)
    }

    /**
     * 用 nion-auth 私钥签发断言（测试向量比对用；App 只验不签）。
     *
     * @param issuerSeed nion-auth 的 Ed25519 种子（32 字节）
     * @param payload 断言载荷
     * @return `b64(payload).b64(sig)`
     */
    fun signAssertion(issuerSeed: ByteArray, payload: AssertionPayload): String {
        val json = AgentJson.stringify(
            mapOf(
                "v" to payload.v,
                "jti" to payload.jti,
                "provider" to payload.provider,
                "subject" to payload.subject,
                "display" to payload.display,
                "principal" to payload.principal,
                "exp" to payload.exp,
            ),
        ).toByteArray()
        val sig = sign(issuerSeed, ASSERTION_DOMAIN + json)
        return "${b64(json)}.${b64(sig)}"
    }

    /**
     * 用手机的公钥签发设备名单（协议 §7.6）：`b64(payload_json).b64(sig)`。
     *
     * 载荷 JSON 紧排、字段顺序固定（v, user, user_sign_pub, issued_at, devices），
     * 与 Rust `serde_json::to_vec` 的输出逐字节一致 —— 签名对象就是这串字节。
     *
     * @param identity 手机身份（只有 user 角色会签发名单）
     * @param payload 名单载荷
     * @return `b64(payload_json).b64(sig)`
     */
    fun signRoster(identity: Identity, payload: RosterPayload): String {
        val json = AgentJson.stringify(
            mapOf(
                "v" to payload.v,
                "user" to payload.user,
                "user_sign_pub" to payload.userSignPub,
                "issued_at" to payload.issuedAt,
                "devices" to payload.devices.map {
                    mapOf(
                        "id" to it.id,
                        "name" to it.name,
                        "os" to it.os,
                        "sign_pub" to it.signPub,
                        "box_pub" to it.boxPub,
                        "box_sig" to it.boxSig,
                    )
                },
            ),
        ).toByteArray()
        val sig = sign(identity.signSeedBytes, ROSTER_DOMAIN + json)
        return "${b64(json)}.${b64(sig)}"
    }

    /**
     * Ed25519 签名（确定性，同一密钥同一消息必然同一结果）。
     *
     * @param seed 32 字节种子
     * @param msg 待签名消息
     * @return 64 字节签名
     */
    private fun sign(seed: ByteArray, msg: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(seed, 0))
        signer.update(msg, 0, msg.size)
        return signer.generateSignature()
    }

    /**
     * Ed25519 验签：公钥、签名都是 base64url。
     *
     * @param signPub 公钥（b64）
     * @param msg 被签名的消息
     * @param sig 签名（b64）
     * @return true 表示签名有效
     */
    private fun verify(signPub: String, msg: ByteArray, sig: String): Boolean {
        val pub = decodeKey(signPub) ?: return false
        val raw = decode(sig) ?: return false
        if (raw.size != 64) return false
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(pub, 0))
        verifier.update(msg, 0, msg.size)
        return verifier.verifySignature(raw)
    }

    /**
     * SHA-256。
     *
     * @param bytes 输入
     * @return 32 字节摘要
     */
    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /**
     * 小写十六进制编码（签名对象里的 body 摘要用）。
     *
     * @param bytes 原始字节
     * @return 十六进制字符串
     */
    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0x0F])
        }
        return out.toString()
    }

    /**
     * RFC 4648 base32 编码（不填充，大写字母表）。
     *
     * @param bytes 原始字节
     * @return base32 字符串
     */
    private fun base32(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(BASE32[(buffer ushr bits) and 0x1F])
            }
        }
        if (bits > 0) out.append(BASE32[(buffer shl (5 - bits)) and 0x1F])
        return out.toString()
    }

    /**
     * 一个端点的长期身份：Ed25519 签名钥 + X25519 加密钥（协议 §1）。
     *
     * @param role user / device
     * @param signSeed Ed25519 种子（32 字节）
     * @param boxSeed X25519 种子（32 字节）
     */
    class Identity(role: AgentRole, signSeed: ByteArray, boxSeed: ByteArray) {

        /** Ed25519 私钥 */
        private val signKey = Ed25519PrivateKeyParameters(signSeed, 0)

        /** X25519 私钥 */
        private val boxKey = X25519PrivateKeyParameters(boxSeed, 0)

        /** sign 公钥原始值 */
        private val signPubRaw: ByteArray = signKey.generatePublicKey().encoded

        /** box 公钥原始值 */
        private val boxPubRaw: ByteArray = boxKey.generatePublicKey().encoded

        /** sign 公钥（b64），即 `X-Nion-Key` 和二维码里的 `k` */
        val signPub: String = b64(signPubRaw)

        /** box 公钥（b64），`PUT /v2/me` 登记的就是它 */
        val boxPub: String = b64(boxPubRaw)

        /** 本身份的 principal id */
        val id: String = principalId(role, signPubRaw)

        /** 本身份的角色 */
        val role: AgentRole = role

        /** 给自己的 box 公钥背书（`PUT /v2/me` 的 `box_sig`） */
        val boxSig: String = b64(sign(signSeed, BOX_DOMAIN + boxPubRaw))

        /** 持久化用的 sign 种子 */
        val signSeedBytes: ByteArray = signSeed.copyOf()

        /** 持久化用的 box 种子 */
        val boxSeedBytes: ByteArray = boxSeed.copyOf()

        /**
         * 生成一次请求的四个认证头（协议 §2）。
         *
         * @param method HTTP 方法
         * @param path 从 `/v2` 起的路径
         * @param tsMillis 毫秒时间戳
         * @param body 请求体原始字节
         * @return 依次为 `X-Nion-Role`、`X-Nion-Key`、`X-Nion-Ts`、`X-Nion-Sig`
         */
        fun headers(method: String, path: String, tsMillis: Long, body: ByteArray): List<Pair<String, String>> = listOf(
            "X-Nion-Role" to role.wire,
            "X-Nion-Key" to signPub,
            "X-Nion-Ts" to tsMillis.toString(),
            "X-Nion-Sig" to b64(sign(signSeedBytes, authMessage(role, method, path, tsMillis, body).toByteArray())),
        )

        /**
         * 和对端的会话（协议 §4）。`peerBoxPub` 必须已经验过背书。
         *
         * @param peerId 对端 principal id
         * @param peerBoxPub 对端 box 公钥（b64）
         * @return 会话
         */
        fun session(peerId: String, peerBoxPub: String): Session {
            val peerPub = decodeKey(peerBoxPub) ?: error("box 公钥不是 32 字节：$peerBoxPub")
            val agreement = X25519Agreement()
            agreement.init(boxKey)
            val shared = ByteArray(agreement.agreementSize)
            agreement.calculateAgreement(X25519PublicKeyParameters(peerPub, 0), shared, 0)
            return Session(id, peerId, sessionKey(shared, id, peerId))
        }
    }

    /**
     * HKDF-SHA256 派生会话密钥：salt 是两个 id 按字节序排好后用 `\n` 连接。
     *
     * @param shared X25519 共享秘密
     * @param a 一方 id
     * @param b 另一方 id
     * @return 32 字节会话密钥
     */
    private fun sessionKey(shared: ByteArray, a: String, b: String): ByteArray {
        val (lo, hi) = if (a <= b) a to b else b to a
        val generator = HKDFBytesGenerator(SHA256Digest())
        generator.init(HKDFParameters(shared, "$lo\n$hi".toByteArray(), E2E_INFO))
        val key = ByteArray(32)
        generator.generateBytes(key, 0, key.size)
        return key
    }

    /**
     * 一对端点之间的会话：加密自己发出的、解密对方发来的。
     *
     * @param me 自己 id
     * @param peer 对端 id
     * @param key 32 字节会话密钥
     */
    class Session(val me: String, val peer: String, internal val key: ByteArray) {

        /**
         * 加密一条发给对端的消息（随机 nonce）。
         *
         * @param sendId send 帧的 id（AAD 的一部分）
         * @param plaintext UTF-8 业务消息
         * @return `b64(nonce || ciphertext+tag)`
         */
        fun seal(sendId: Long, plaintext: ByteArray): String = sealWithNonce(sendId, plaintext, randomBytes(12))

        /**
         * 用指定 nonce 加密（测试向量比对用）。
         *
         * @param sendId send 帧的 id
         * @param plaintext UTF-8 业务消息
         * @param nonce 12 字节 nonce
         * @return `b64(nonce || ciphertext+tag)`
         */
        fun sealWithNonce(sendId: Long, plaintext: ByteArray, nonce: ByteArray): String {
            val cipher = ChaCha20Poly1305()
            cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce, aad(me, peer, sendId)))
            val out = ByteArray(cipher.getOutputSize(plaintext.size))
            var len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
            len += cipher.doFinal(out, len)
            return b64(nonce + out.copyOf(len))
        }

        /**
         * 解密对端发来的消息；被篡改、改投或密钥不对时返回 null。
         *
         * @param sendId deliver 帧的 `id`
         * @param ciphertext `b64(nonce || ciphertext+tag)`
         * @return 明文；解不开时返回 null
         */
        fun open(sendId: Long, ciphertext: String): ByteArray? {
            val raw = decode(ciphertext) ?: return null
            if (raw.size < 12 + 16) return null
            val nonce = raw.copyOfRange(0, 12)
            val body = raw.copyOfRange(12, raw.size)
            val cipher = ChaCha20Poly1305()
            cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce, aad(peer, me, sendId)))
            val out = ByteArray(cipher.getOutputSize(body.size))
            return try {
                var len = cipher.processBytes(body, 0, body.size, out, 0)
                len += cipher.doFinal(out, len)
                out.copyOf(len)
            } catch (_: InvalidCipherTextException) {
                null
            }
        }

        /**
         * AAD = from_id \n to_id \n send_id（协议 §4，绑收发双方与发送序号）。
         *
         * @param from 发送方 id
         * @param to 接收方 id
         * @param sendId 发送序号
         * @return AAD 字节
         */
        private fun aad(from: String, to: String, sendId: Long): ByteArray =
            "$from\n$to\n$sendId".toByteArray()
    }
}

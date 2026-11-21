package com.echonion.nion.agent

import java.net.URLDecoder

/**
 * 二维码 / 深链解析出的配对参数（协议 §5）：
 * `nion://pair?r=<relay 基址>&p=<pair_id>&k=<设备 sign_pub>&s=<pair_secret>`。
 *
 * @property relay 设备所在的 relay 基址（手机必须和它一致）
 * @property pairId relay 发的配对凭证
 * @property signPub 设备 sign 公钥（b64），手机信任设备的唯一锚点
 * @property pairSecret 只出现在二维码里的 32 字节秘密（b64），设备用它确认这次配对
 */
data class PairLink(val relay: String, val pairId: String, val signPub: String, val pairSecret: String)

/**
 * 扫码配对的纯逻辑部分：解析二维码、核对服务器、用二维码里的 sign 公钥核对 relay 回报的设备公钥。
 *
 * 与网络、Android 无关，[AgentHub.pair] 只负责发请求，判断全在这里，便于单测。
 */
object AgentPairing {

    /** 二维码 / 深链的固定前缀 */
    private const val PREFIX = "nion://pair"

    /**
     * 解析二维码内容或 `nion://pair` 深链。
     *
     * 所有值都按 URL 编码解开；`k`、`s` 必须是 32 字节 b64，否则这次配对不可能成立，按非法链接处理。
     *
     * @param uri 二维码文本或深链
     * @return 解析结果；不是配对链接或缺参数时返回 null（对应 [PairError.INVALID_LINK]）
     */
    fun parse(uri: String): PairLink? {
        val text = uri.trim()
        if (!text.startsWith(PREFIX, ignoreCase = true)) return null
        val rest = text.substring(PREFIX.length)
        // 允许 "nion://pair?…" 与 "nion://pair/?…" 两种写法
        if (!rest.startsWith("?") && !rest.startsWith("/?")) return null
        val query = rest.substringAfter('?')
        // 二维码是外部输入：percent 编码坏了就按非法链接处理，不能抛出
        val params = try {
            query.split('&')
                .filter { it.isNotEmpty() }
                .associate { part ->
                    val key = part.substringBefore('=', "")
                    key to URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
                }
        } catch (_: IllegalArgumentException) {
            return null
        }
        val relay = params["r"]?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
        val pairId = params["p"]?.takeIf { it.isNotBlank() } ?: return null
        val signPub = params["k"]?.takeIf { AgentCrypto.decodeKey(it) != null } ?: return null
        val pairSecret = params["s"]?.takeIf { AgentCrypto.decodeKey(it) != null } ?: return null
        return PairLink(relay, pairId, signPub, pairSecret)
    }

    /**
     * 二维码里的服务器和当前服务器是否是同一台（1.0 一台手机只连一台 relay）。
     *
     * @param link 解析后的配对参数
     * @param serverUrl 当前服务器基址
     * @return true 表示不是同一台，应拒绝配对（[PairError.OTHER_SERVER]）
     */
    fun otherServer(link: PairLink, serverUrl: String): Boolean =
        link.relay.trimEnd('/') != serverUrl.trim().trimEnd('/')

    /**
     * 核对 relay 回报的设备摘要与二维码里的公钥 —— 防 relay 掉包。
     *
     * 两条都必须成立：设备 id 由二维码里的 `k` 推出（`d_` + base32(sha256(k)) 前 20 位），
     * 且 `box_pub` 有 `k` 的背书。
     *
     * @param link 解析后的配对参数
     * @param device relay `POST /v2/pair/claim` 返回的设备摘要
     * @return null 表示核对通过；否则是对应的 [PairError.KEY_MISMATCH]
     */
    fun claimMismatch(link: PairLink, device: DeviceSummary): PairError? {
        val signPub = AgentCrypto.decodeKey(link.signPub) ?: return PairError.KEY_MISMATCH
        if (device.id != AgentCrypto.principalId(AgentRole.DEVICE, signPub)) return PairError.KEY_MISMATCH
        if (!AgentCrypto.verifyBoxSig(link.signPub, device.boxPub, device.boxSig)) return PairError.KEY_MISMATCH
        return null
    }

    /**
     * `pair.confirm` 业务消息（协议 §5）：设备收到后用二维码里的 pair_secret 核对，并记住这把手机 box 公钥。
     *
     * @param link 解析后的配对参数
     * @param name 手机名（显示在电脑上）
     * @return 待加密的业务消息
     */
    fun confirmMessage(link: PairLink, name: String): Map<String, Any?> = mapOf(
        "type" to "pair.confirm",
        "pair_secret" to link.pairSecret,
        "name" to name,
    )
}

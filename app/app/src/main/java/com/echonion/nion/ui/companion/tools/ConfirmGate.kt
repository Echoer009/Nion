package com.echonion.nion.ui.companion.tools

import com.echonion.nion.agent.AgentHubRegistry
import com.echonion.nion.agent.AskOption
import com.echonion.nion.agent.AskQuestion
import com.echonion.nion.agent.MeshDecision
import com.echonion.nion.agent.MeshVia
import uniffi.nion_core.NionCore

/** 需要用户点头的操作类别；「本次会话都允许」按类别分别记。 */
enum class ConfirmKind {
    /** 改设置（settings 工具的确认项） */
    SETTING,

    /** 在设备上写文件、执行命令（设备策略 approve=ask 时） */
    DEVICE_OP,
}

/**
 * 一次设置修改的发起方 —— 决定确认卡片走哪条路、日志里算谁提的。
 *
 * 伙伴改设置复用对话里的提问区；设备上的 agent 改设置走手机上的设备间审批卡（协议 §7.6）。
 * 两边共用同一套「校验 → 确认 → 落地 → 记日志」逻辑（[SettingsTool]）。
 */
sealed interface SettingsOrigin {

    /** 设置修改日志里的发起方 */
    val actor: String

    /**
     * 请用户确认这次修改，挂起直到回答。
     *
     * @param core 读放行开关
     * @param title 一句话说明要改什么
     * @param detail 理由等补充说明
     * @return 是否放行
     */
    suspend fun confirm(core: NionCore, title: String, detail: String?): ConfirmGate.Decision

    /** 伙伴通过 settings 工具改：走对话里的确认提问。 */
    object Partner : SettingsOrigin {

        override val actor = "伙伴"

        /**
         * 弹对话里的确认卡片。
         *
         * @param core 读放行开关与当前对话
         * @param title 一句话说明要改什么
         * @param detail 理由
         * @return 是否放行
         */
        override suspend fun confirm(core: NionCore, title: String, detail: String?): ConfirmGate.Decision =
            ConfirmGate.confirm(core, ConfirmKind.SETTING, title, detail)
    }

    /**
     * 某台设备上的 agent 要改设置：走设备间审批卡（协议 §7.6）。
     *
     * @property deviceId 发起请求的设备
     * @property targetDeviceId 设置项所属设备
     * @property via 发起方 Worker
     * @property actor 日志里的发起方，形如「MacBook 上的 omp」
     */
    class Device(
        private val deviceId: String,
        private val targetDeviceId: String,
        private val via: MeshVia,
        override val actor: String,
    ) : SettingsOrigin {

        /**
         * 先看全局「模型改设置无需确认」，否则生成一张 SETTING 审批卡等用户拍板。
         *
         * @param core 读全局放行开关
         * @param title 一句话说明要改什么
         * @param detail 理由
         * @return 是否放行
         */
        override suspend fun confirm(core: NionCore, title: String, detail: String?): ConfirmGate.Decision {
            if (core.getSetting(ConfirmGate.KEY_AUTO_APPROVE) == "true") return ConfirmGate.Decision(true)
            val decision = AgentHubRegistry.api.confirmForDevice(deviceId, via, targetDeviceId, title, detail)
            return ConfirmGate.Decision(decision != MeshDecision.DENY)
        }
    }
}

/**
 * 确认闸门 —— 伙伴的工具在做需要用户点头的事之前调用 [confirm]。
 *
 * 界面复用 ask_user 的提问区（[AskUserBroker]）：一道单选题「允许 / 本次会话都允许 / 拒绝」，
 * 用户也可以直接打字，打字一律按拒绝处理并把原话带回给模型。
 *
 * 放行规则：
 * - [ConfirmKind.SETTING] 且设置里打开了「模型改设置无需确认」（[KEY_AUTO_APPROVE]）→ 直接放行；
 * - 当前对话里对这一类点过「本次会话都允许」→ 直接放行；换对话即失效，不落库。
 */
object ConfirmGate {

    /** 设置键：模型改设置无需确认（"true" / 其他） */
    const val KEY_AUTO_APPROVE = "settings_auto_approve"

    private const val ALLOW = "允许"
    private const val ALLOW_SESSION = "本次会话都允许"
    private const val DENY = "拒绝"

    /** 点过「本次会话都允许」的 (对话 id, 类别) */
    private val sessionAllowed = mutableSetOf<Pair<String, ConfirmKind>>()

    /**
     * 确认结果。
     *
     * @property allowed 是否放行
     * @property note 用户打的字（拒绝时带给模型），没有为 null
     */
    data class Decision(val allowed: Boolean, val note: String? = null)

    /**
     * 请用户确认一次操作，挂起直到用户回答。
     *
     * @param core 读放行开关与当前对话 id
     * @param kind 操作类别
     * @param title 一句话说明要做什么，例如「把伙伴名字从 Nion 改成 小N」
     * @param detail 补充说明（理由、命令原文等），显示在「允许」选项下面；没有传 null
     */
    suspend fun confirm(core: NionCore, kind: ConfirmKind, title: String, detail: String?): Decision {
        if (kind == ConfirmKind.SETTING && core.getSetting(KEY_AUTO_APPROVE) == "true") return Decision(true)
        val session = core.getSetting("current_conversation_id").orEmpty()
        if (session to kind in sessionAllowed) return Decision(true)

        val answers = AskUserBroker.ask(
            listOf(
                AskQuestion(
                    id = "confirm",
                    question = title,
                    options = listOf(
                        AskOption(ALLOW, detail),
                        AskOption(ALLOW_SESSION, "这次对话里同类操作不再询问"),
                        AskOption(DENY, null),
                    ),
                    multi = false,
                    recommended = null,
                ),
            ),
        )
        val answer = answers.firstOrNull() ?: return Decision(false)
        return when (answer.selected.firstOrNull()) {
            ALLOW -> Decision(true)
            ALLOW_SESSION -> {
                sessionAllowed += session to kind
                Decision(true)
            }
            else -> Decision(false, answer.custom?.takeIf { it.isNotBlank() })
        }
    }
}

package com.echonion.nion.ui.companion

import android.app.Application
import android.util.Log
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.echonion.nion.NionApp
import com.echonion.nion.agent.AgentHubRegistry
import com.echonion.nion.agent.AskAnswer
import com.echonion.nion.agent.WorkerReport
import com.echonion.nion.agent.WorkerState
import com.echonion.nion.core
import com.echonion.nion.ui.companion.sticker.StickerService
import com.echonion.nion.ui.companion.tools.AskUserBroker
import com.echonion.nion.ui.companion.tools.PendingCompanionAsk
import com.echonion.nion.ui.companion.tools.ToolExecutor
import com.echonion.nion.ui.companion.tools.ToolResult
import com.echonion.nion.ui.companion.tools.ToolRegistry
import com.echonion.nion.ui.companion.tools.MemoryTool
import com.echonion.nion.ui.companion.tools.DataType
import com.echonion.nion.ui.companion.tools.ToolPhrasePool
import com.echonion.nion.preset.CharacterPreset
import com.echonion.nion.preset.CharacterPresetInitializer
import com.echonion.nion.util.HolidayUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.nion_core.NionCore
import uniffi.nion_core.ConversationData
import uniffi.nion_core.StickerData
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * 已保存的 Provider 配置 —— 用户可保存多组 API 配置，在它们之间自由切换。
 *
 * @property id 唯一标识
 * @property provider 内置 Provider 名称或自定义名称
 * @property apiKey API 密钥
 * @property model 模型名称
 * @property baseUrl 自定义 baseUrl（仅"自定义"provider 需要）
 * @property apiType API 类型名
 */
data class SavedConfig(
    val id: String,
    val provider: String,
    val apiKey: String,
    val model: String,
    val baseUrl: String,
    val apiType: String,
)

/**
 * 伙伴界面的 ViewModel —— 管理聊天消息、API 配置、Agent Loop。
 *
 * 职责分离：
 * - API 通信 → [ChatService]
 * - 工具执行 → [ToolExecutor]
 * - 配置持久化 → 通过 Rust 层 [NionCore] 的 settings 表读写
 * - UI 状态 → 本类管理的 Compose mutableState
 *
 * Agent Loop 工作流程：
 * 1. 用户发送消息 → 追加到对话历史
 * 2. 调用 LLM API（附带工具 Schema）
 * 3. 如果 LLM 返回 tool_calls → 执行工具 → 结果回传 LLM → 回到步骤 2
 * 4. 如果 LLM 返回纯文本 → 显示给用户 → 结束
 *
 * @param core NionCore 单例，用于存取设置 + 工具执行
 * @param app  Application 实例，用于发出数据变更通知
 */
class CompanionViewModel(
    private val core: NionCore,
    private val app: android.app.Application,
) : ViewModel() {

    private val TAG = "NionAgent"

    /** 暴露 core 给 UI 层读取 Phone Agent 等独立配置 */
    fun getCore(): NionCore = core

    /**
     * 当前导航路由（如 "tasks"、"settings"），决定注入哪些工具。
     * 由 CompanionSidebar 从 NionApp 传入，每次路由切换时更新。
     * null 时使用基础工具集（无页面专属工具）。
     */
    var currentRoute by mutableStateOf<String?>(null)

    /** 聊天消息列表，UI 通过 LazyColumn 渲染（仅包含用户可见的文本消息） */
    var messages by mutableStateOf<List<ChatMessage>>(emptyList())
        private set

    /**
     * 当前对话已隐藏的最早轮数（每对话独立持久化到 settings 表）。
     *
     * 一轮 = 一个 user 消息 + 其引发的助手回复（含工具过程）。被隐藏的轮次不进入
     * AI 上下文（不发往 API），但 UI 仍显示（以变灰样式呈现），数据不丢失，可用
     * `/显示` 命令恢复。0 = 不隐藏任何轮次（默认）。
     *
     * 由 `/隐藏` `/显示` 斜杠命令修改，setter 仅限类内部。
     */
    var hiddenTurns by mutableStateOf(0)
        private set

    /**
     * UI 变灰边界（派生状态）：messages 列表中 index 小于此值的气泡将变灰呈现。
     *
     * 基于 [hiddenTurns] 与当前 messages 的 user 消息分布派生，与 [applyContextWindow]
     * 的 API 上下文切片逻辑保持一致（都以 user 锚点切），确保"变灰的"恰好等于"不发给 AI 的"。
     * 0 表示无变灰。
     */
    val grayedOutBeforeIndex: Int by derivedStateOf {
        if (hiddenTurns <= 0) return@derivedStateOf 0
        // 以 user 消息（排除工具状态行 isToolMessage）为锚点统计轮数
        val userIdx = messages.indices.filter { messages[it].isFromUser && !messages[it].isToolMessage }
        if (userIdx.size <= hiddenTurns) {
            // 极端：隐藏数 >= 总轮数（正常被 coerceAtMost 限制不会到此），全部变灰
            messages.size
        } else {
            // 倒数第 (total - hidden) 个 user 消息即为可见区起点，之前的变灰
            userIdx[hiddenTurns]
        }
    }

    /** 是否正在等待 AI 回复或执行工具，用于显示加载指示器 */
    var isLoading by mutableStateOf(false)
        private set

    /** 流式输出当前累积的 AI 回复文本（实时更新），流式结束时固化为消息并置 null */
    var streamingAssistantText by mutableStateOf<String?>(null)
        private set

    /** 流式输出的节流显示文本（~80ms 更新一次），避免每 token 触发 Markdown 全量重解析 */
    var displayedStreamingText by mutableStateOf<String?>(null)
        private set

    /** 流式节流信号通道 —— CONFLATED 确保高频 token 到来时只保留最新信号 */
    private val streamingThrottleChannel = Channel<Unit>(Channel.CONFLATED)

    /**
     * 流式文本的 StringBuilder —— 替代 O(n²) 的字符串拼接。
     * 每次 onTextDelta 追加到 StringBuilder，节流协程定期 toString() 刷新 UI。
     * 因为 onTextDelta 可能从不同 IO 线程回调，用 @Volatile + synchronized 保护。
     */
    private val streamingBuilder = StringBuilder()

    /** 对 streamingBuilder 的访问锁，防止并发 append 和 toString 冲突 */
    private val streamingBuilderLock = Any()

    /** 流式输出是否处于活跃状态，用于防止节流协程在流式结束后仍把旧文本写回 displayedStreamingText */
    @Volatile
    private var streamingActive = false

    /**
     * 保存消息防抖通道 —— CONFLATED 保证短时间内多次 saveChatMessages() 调用只执行最后一次。
     * 解决问题：agent loop 中工具执行完成后连续调用 saveChatMessages，避免重复序列化 + SQLite 写入。
     */
    private val saveChannel = Channel<Unit>(Channel.CONFLATED)

    /** 流式消息的时间戳 */
    var streamingMessageTimestamp by mutableStateOf("")
        private set

    /** 输入框当前文本 */
    var inputText by mutableStateOf("")

    /** 面板关闭时保存的滚动位置（firstVisibleItemIndex），用于面板重新打开时恢复 */
    var savedScrollIndex by mutableStateOf(0)
        private set

    /** 面板关闭时保存的滚动偏移（firstVisibleItemScrollOffset），配合 savedScrollIndex 精确恢复 */
    var savedScrollOffset by mutableStateOf(0)
        private set

    /** 工具执行状态描述文本（如"正在创建任务..."），null 表示非工具执行阶段 */
    var toolExecutionStatus by mutableStateOf<String?>(null)
        private set

    /**
     * 待发送的图片 URI 列表 —— 用户已选但尚未发送的多张图片。
     * 非空时 ChatInputBar 上方显示缩略预览条，sendMessage 时一并处理。
     * 发送完成后自动清空。
     */
    var pendingImageUris by mutableStateOf<List<android.net.Uri>>(emptyList())
        private set

    /**
     * 预编码缓存 —— 选图时立即在后台编码为 base64，发送时直接取用无延迟。
     * key = 图片 URI，value = 编码后的 ChatImage。
     */
    private val preEncodedImages = mutableMapOf<android.net.Uri, ChatImage>()

    /** 面板关闭时记录的消息数量，用于判断面板打开时是否有新消息需要滚到底部 */
    var lastSeenMessageCount by mutableStateOf(0)
        private set

    /**
     * 配置保存完成事件 —— saveApiConfig 执行完毕后 emit，通知 UI 层重置面板状态。
     * 使用 SharedFlow 而非依赖 currentProvider 的结构相等比较，确保每次保存都能触发过渡。
     */
    private val _configSavedEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val configSavedEvent: SharedFlow<Unit> = _configSavedEvent.asSharedFlow()

    /** 当前已配置的 Provider，null 表示尚未配置 API key */
    var currentProvider by mutableStateOf<ProviderConfig?>(null)
        private set

    /** 当前已保存的 API key */
    var apiKey by mutableStateOf<String?>(null)
        private set

    /** 当前使用的模型名称 */
    var modelName by mutableStateOf<String?>(null)
        private set

    /** 是否已完成初始化设置检查（防止启动时闪烁） */
    var isInitialized by mutableStateOf(false)
        private set

    /** 伙伴显示名称，可从编辑页修改，默认从 CharacterPreset 获取 */
    var companionName by mutableStateOf(PromptDefaults.DEFAULT_COMPANION_NAME)
        private set

    // ── 提示词状态（7 个独立卡片，分别存储在 settings 表） ──

    /** 人设提示词 —— 定义 AI 的角色、性格、语言 */
    var promptPersona by mutableStateOf("")
        private set
    /** 回复格式提示词 —— 定义 AI 可用的 Markdown 格式和展示规则 */
    var promptFormat by mutableStateOf("")
        private set
    /** 早安问候提示词 */
    var promptGreetingMorning by mutableStateOf("")
        private set
    /** 午间检查提示词 */
    var promptGreetingNoon by mutableStateOf("")
        private set
    /** 晚间总结提示词 */
    var promptGreetingEvening by mutableStateOf("")
        private set
    /** 任务提醒提示词 */
    var promptReminder by mutableStateOf("")
        private set
    /** 天气预警提示词 */
    var promptWeatherAlert by mutableStateOf("")
        private set
    /** 专注完成鼓励提示词（自然完成） */
    var promptFocusComplete by mutableStateOf("")
        private set
    /** 专注中断鼓励提示词（提前结束 ≥5 分钟） */
    var promptFocusInterrupted by mutableStateOf("")
        private set

    // ── 问候调度设置（从 SettingsScreen 迁移） ──

    /** 早安问候是否启用 */
    var morningEnabled by mutableStateOf(true)
        private set
    /** 早安问候时间 "HH:MM" */
    var morningTime by mutableStateOf("08:00")
        private set
    /** 午间检查是否启用 */
    var noonEnabled by mutableStateOf(true)
        private set
    /** 午间检查时间 "HH:MM" */
    var noonTime by mutableStateOf("12:00")
        private set
    /** 晚间总结是否启用 */
    var eveningEnabled by mutableStateOf(true)
        private set
    /** 晚间总结时间 "HH:MM" */
    var eveningTime by mutableStateOf("21:00")
        private set

    // ── 天气预警设置 ──

    /** 天气预警是否启用 */
    var weatherAlertEnabled by mutableStateOf(true)
        private set

    /** 专注完成鼓励是否启用 */
    var focusCompletionEnabled by mutableStateOf(true)
        private set

    // ── Super Agent（伙伴当 Router） ──

    /** 还没转述给用户的 Worker 汇报（API 没配好 / 正在回复时先攒在这里） */
    private val pendingWorkerReports = ArrayDeque<WorkerReport>()

    /** Worker 汇报订阅任务：hub 会在有订阅者时补发未处理的汇报 */
    private var reportCollectorJob: Job? = null

    /** 当前这一轮 Agent Loop 的协程；输入框的「停止」取消它（见 [runStoppableAgentLoop]） */
    private var turnJob: Job? = null

    /** 是否正在把 Worker 汇报转述进对话，防止并发发起两轮 Agent Loop */
    private var flushingReports = false

    // ── 向用户提问（ask_user） ──

    /**
     * 挂起中的提问，非空时输入框顶部展开提问区。
     * 直接暴露 [AskUserBroker] 的流，UI 观察它来渲染提问（含 [PendingCompanionAsk.state]）、收起后输入框缩回。
     */
    val pendingAsk: StateFlow<PendingCompanionAsk?> = AskUserBroker.pending

    /**
     * 输入行是否应该锁住：只有加载中且没有挂起提问时才锁。
     * 提问挂起期间用户必须能打字回答，所以 isLoading 不能禁用输入。
     */
    val inputLocked: Boolean
        get() = isLoading && AskUserBroker.pending.value == null

    /**
     * 提交当前提问的回答，挂起的 ask_user 工具随即返回。
     *
     * @param answers 完整回答列表
     */
    fun answerAsk(answers: List<AskAnswer>) {
        AskUserBroker.answer(answers)
    }

    /** 放弃当前提问（用户关闭侧栏/取消这一轮），工具返回 cancelled */
    fun cancelAsk() {
        if (AskUserBroker.pending.value == null) return
        AskUserBroker.cancel()
        inputText = ""
    }

    /**
     * 用户偏好列表 —— AI 记住的用户要求，每次对话都注入系统提示词。
     * 数据结构：JSONArray of {id, content, category, created_at}
     */
    var userPreferences by mutableStateOf<JSONArray>(JSONArray())
        private set

    /**
     * 用户记忆列表 —— AI 主动记录的关于用户的事实性信息，每次对话都注入系统提示词。
     * 数据结构：JSONArray of {id, content, category, created_at, updated_at, expires_hint?}
     */
    var userMemories by mutableStateOf<JSONArray>(JSONArray())
        private set

    /** 伙伴头像 URI，从系统图片选择器选取后保存，null 表示使用默认首字母头像 */
    var companionAvatarUri by mutableStateOf<String?>(null)
        private set

    /** 伙伴风格，决定工具执行完成后的拟人话术风格，默认元气少女 */
    var companionStyle by mutableStateOf(PromptDefaults.DEFAULT_COMPANION_STYLE)
        private set

    /**
     * 表情包列表 —— 用户上传的表情图片，AI 在回复中用 <标签名> 引用。
     * 每次对话注入系统提示词，渲染时 <tag> 替换为对应图片。
     */
    var stickers by mutableStateOf<List<StickerData>>(emptyList())
        private set

    /** 已保存的多组 Provider 配置，支持在它们之间切换 */
    var savedConfigs by mutableStateOf<List<SavedConfig>>(emptyList())
        private set

    /** 当前活跃的对话 ID，null 表示新对话尚未保存到数据库 */
    var currentConversationId by mutableStateOf<String?>(null)
        private set

    /** 对话历史列表（不含完整消息），供给历史面板展示 */
    var conversationList by mutableStateOf<List<ConversationData>>(emptyList())
        private set

    /**
     * 完整的 API 对话历史。
     *
     * 与 [messages] 不同，此列表包含所有角色消息，包括：
     * - system / user / assistant 的文本消息
     * - assistant 的 tool_calls 消息（LLM 请求执行工具）
     * - tool 角色的工具执行结果消息
     *
     * 每个元素是一个完整的 JSONObject，直接传递给 API。
     */
    private var conversationHistory: MutableList<JSONObject> = mutableListOf()

    /** 工具执行器，注入 NionCore 单例 + 数据变更通知回调 + 提醒调度回调 */
    private val toolExecutor = ToolExecutor(
        core,
        onDataChanged = { affectedTypes ->
            // 通知所有订阅者（TaskViewModel / ScheduleViewModel / FocusSetupViewModel 等）
            // 订阅者通过 debounce 合并连续事件，AI 连续调用 N 个工具时只刷新一次
            (app as NionApp).notifyDataChanged(affectedTypes)
            // CompanionViewModel 自身关心的数据类型
            if (DataType.PREFERENCES in affectedTypes) refreshPreferences()
            if (DataType.MEMORIES in affectedTypes) refreshMemories()
            if (DataType.COMPANION_SETTINGS in affectedTypes) reloadCompanionSettings()
        },
        onScheduleReminder = { taskId ->
            // 当工具修改了 reminder/recurrence 字段时，重新调度闹钟
            try {
                val task = core.getTask(taskId)
                val reminder = task.reminder
                val recurrenceRule = task.recurrenceRule
                val recurrenceTime = task.recurrenceReminderTime

                // 先取消旧闹钟
                com.echonion.nion.reminder.ReminderScheduler.cancelReminder(app, taskId)

                // 调度每日循环提醒
                if (recurrenceRule == "daily" && recurrenceTime != null) {
                    val parts = recurrenceTime.split(":")
                    if (parts.size == 2) {
                        val hour = parts[0].toIntOrNull()
                        val minute = parts[1].toIntOrNull()
                        if (hour != null && minute != null) {
                            com.echonion.nion.reminder.ReminderScheduler.scheduleDailyReminder(app, taskId, hour, minute)
                        }
                    }
                }

                // 调度一次性提醒
                if (reminder != null) {
                    val dt = com.echonion.nion.reminder.ReminderScheduler.parseReminderToMillisPublic(reminder)
                    if (dt != null && dt > System.currentTimeMillis()) {
                        com.echonion.nion.reminder.ReminderScheduler.scheduleExactReminder(app, taskId, dt)
                    }
                }
            } catch (_: Exception) {}
        },
    )

    /**
     * Agent Loop 的最大迭代次数，防止 LLM 无限循环调用工具。
     * 正常场景下 2-3 次即可完成，10 次是非常安全的上限。
     */
     private val maxAgentIterations = 25

    /**
     * 数据加载状态，true 表示正在从数据库加载（settings、消息、对话列表）。
     * UI 据此显示加载指示器，避免加载完成前闪烁空白页。
     */
    var isDataLoading by mutableStateOf(true)
        private set

    init {
        /**
         * 关键：协程在 Main dispatcher 上启动，确保所有 mutableStateOf 写入发生在主线程。
         * 仅数据库 I/O 通过 withContext(Dispatchers.IO) 切到后台线程。
         * 之前直接用 Dispatchers.IO 启动协程会导致 Compose 快照不触发重组（跨线程写入延迟）。
         */
        viewModelScope.launch {
            Log.d("NionCompanion", "[init] loadSettings 开始（isInitialized=$isInitialized）")
            // 首次启动时导入角色预设（头像、表情包、人设提示词等）
            // 必须在 loadSettings 之前执行，确保预设数据已写入 DB
            withContext(Dispatchers.IO) {
                CharacterPresetInitializer.initializeIfNeeded(app, core, CharacterPreset.current())
            }
            loadSettings()
            Log.d(
                "NionCompanion",
                "[init] loadSettings 完成 → isInitialized=$isInitialized, " +
                    "provider=${currentProvider?.name}, " +
                    "apiKey=${if (apiKey != null) "已配置" else "未配置"}"
            )
            loadChatMessages()
            loadConversationList()
            loadStickers()
            isDataLoading = false
            Log.d("NionCompanion", "[init] 全部加载完成 → messages.size=${messages.size}, conversations.size=${conversationList.size}")
            // 订阅时 hub 可能已补发过 Worker 汇报，此时聊天历史刚恢复完，把它们交给伙伴转述
            flushWorkerReports()
        }

        // 安全超时：5 秒后如果 isInitialized 仍未变 true，强制初始化
        // 防止因协程取消/线程阻塞等极端情况导致永久空白
        viewModelScope.launch {
            delay(5000L)
            if (!isInitialized) {
                Log.w(TAG, "[init] loadSettings 超时未完成（isInitialized=$isInitialized, isDataLoading=$isDataLoading），强制初始化")
                isInitialized = true
            }
        }
        // 流式文本显示节流：每 ~80ms 才更新一次 UI，避免每次 token 触发 Markdown O(n²) 重解析
        // 从 streamingBuilder 读取（加锁），而非从 streamingAssistantText（已废弃拼接逻辑）
        // streamingActive 标志防止节流协程在流式结束后把旧文本重新写回
        viewModelScope.launch {
            var lastDisplay = 0L
            for (signal in streamingThrottleChannel) {
                if (!streamingActive) continue
                val elapsed = System.currentTimeMillis() - lastDisplay
                if (elapsed < 80L) delay(80L - elapsed)
                displayedStreamingText = synchronized(streamingBuilderLock) { streamingBuilder.toString() }
                lastDisplay = System.currentTimeMillis()
            }
        }
        // 消息保存防抖消费者：从 channel 收到信号后在 IO 线程执行实际保存
        // CONFLATED channel 保证短时间内多次 requestSave() 只触发一次实际 I/O
        viewModelScope.launch(Dispatchers.IO) {
            for (signal in saveChannel) {
                // 短暂延迟，合并连续的保存请求
                delay(50)
                performSave()
            }
        }
    }

    /** 保存当前滚动位置和消息数量，面板关闭时调用 */
    fun saveScrollPosition(index: Int, offset: Int, messageCount: Int) {
        savedScrollIndex = index
        savedScrollOffset = offset
        lastSeenMessageCount = messageCount
    }

    /**
     * 从 Rust 层 settings 表中加载已保存的 provider / API key / 模型配置。
     * 同时加载多配置列表，向后兼容旧版单配置存储。
     * 加载完成后设 isInitialized = true，UI 据此决定显示设置页还是聊天页。
     *
     * suspend 设计：调用方必须在协程中调用。数据库 I/O 通过 withContext(Dispatchers.IO)
     * 在后台线程执行，mutableStateOf 写入留在主线程以确保 Compose 快照正确观察。
     */
    private suspend fun loadSettings() {
        /**
         * 阶段 1：在 IO 线程读取所有 DB 数据，存入局部变量。
         * 关键：core.getSetting 内部有互斥锁，必须异步执行避免阻塞主线程。
         */
        val loaded: RawSettings = withContext(Dispatchers.IO) {
            try {
                RawSettings(
                    configsJson = core.getSetting("llm_saved_configs"),
                    providerName = core.getSetting("llm_provider"),
                    apiKey = core.getSetting("llm_api_key"),
                    model = core.getSetting("llm_model"),
                    baseUrl = core.getSetting("llm_base_url"),
                    apiTypeName = core.getSetting("llm_api_type"),
                    companionName = core.getSetting("companion_name"),
                    prefsJson = core.getSetting("companion_user_preferences"),
                    memoriesJson = core.getSetting(MemoryTool.FACTS_SETTING_KEY),
                    avatarUri = core.getSetting("companion_avatar_uri"),
                    promptPersona = core.getSetting(PromptDefaults.KEY_PERSONA),
                    promptFormat = core.getSetting(PromptDefaults.KEY_FORMAT),
                    promptGreetingMorning = core.getSetting(PromptDefaults.KEY_GREETING_MORNING),
                    promptGreetingNoon = core.getSetting(PromptDefaults.KEY_GREETING_NOON),
                    promptGreetingEvening = core.getSetting(PromptDefaults.KEY_GREETING_EVENING),
                    promptReminder = core.getSetting(PromptDefaults.KEY_REMINDER),
                    promptWeatherAlert = core.getSetting(PromptDefaults.KEY_WEATHER_ALERT),
                    promptFocusComplete = core.getSetting(PromptDefaults.KEY_FOCUS_COMPLETE),
                    promptFocusInterrupted = core.getSetting(PromptDefaults.KEY_FOCUS_INTERRUPTED),
                    morningEnabled = core.getSetting("greeting_morning_enabled"),
                    morningTime = core.getSetting("greeting_morning_time"),
                    noonEnabled = core.getSetting("greeting_noon_enabled"),
                    noonTime = core.getSetting("greeting_noon_time"),
                    eveningEnabled = core.getSetting("greeting_evening_enabled"),
                    eveningTime = core.getSetting("greeting_evening_time"),
                    weatherAlertEnabled = core.getSetting("weather_alert_enabled"),
                    focusCompletionEnabled = core.getSetting("focus_completion_enabled"),
                    companionStyle = core.getSetting(PromptDefaults.KEY_COMPANION_STYLE),
                )
            } catch (e: Exception) {
                Log.e(TAG, "loadSettings DB 读取异常", e)
                RawSettings(null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null)
            }
        }

        // 阶段 2：在主线程解析原始数据并写入 mutableStateOf
        try {
            applyLoadedSettings(loaded)
        } catch (e: Exception) {
            Log.e(TAG, "loadSettings 状态写入异常", e)
        } finally {
            isInitialized = true
        }

        // Worker 汇报始终订阅（Agent 工具对所有用户可用）
        startWorkerReportCollector()
    }

    /**
     * 订阅 hub 的 Worker 汇报流。
     *
     * 只订阅一次（ViewModel 生命周期内保持）；汇报先入队，再交给独立的协程转述，
     * 避免在 collect 里跑整轮 Agent Loop 而卡住 hub 的 emit 缓冲。
     */
    private fun startWorkerReportCollector() {
        if (reportCollectorJob?.isActive == true) return
        reportCollectorJob = viewModelScope.launch {
            AgentHubRegistry.api.reports.collect { report ->
                pendingWorkerReports.addLast(report)
                launch { flushWorkerReports() }
            }
        }
    }

    /**
     * 把排队的 Worker 汇报作为"系统事件"一条条交给伙伴，由伙伴用自己的语气转述。
     *
     * 事件以 role=user 的形式进 [conversationHistory]（不进 UI 消息列表，用户只看到伙伴的转述），
     * 然后复用 [runAgentLoop]，伙伴可以顺手查 agent_workers / 设备信息再说话。
     * 条件不满足时（正在回复、初始化未完成、API 未配置）直接返回，队列保留到下次触发。
     */
    private suspend fun flushWorkerReports() {
        if (flushingReports || isLoading || isDataLoading) return
        if (pendingWorkerReports.isEmpty()) return
        // API 没配好就先攒着（用户配置好 API 后，下一次打开伙伴或发消息会再触发）
        val provider = currentProvider ?: return
        val key = apiKey ?: return
        val model = modelName ?: return

        flushingReports = true
        isLoading = true
        try {
            while (pendingWorkerReports.isNotEmpty()) {
                val report = pendingWorkerReports.removeFirst()
                conversationHistory.add(JSONObject().apply {
                    put("role", "user")
                    put("content", buildWorkerReportEvent(report))
                    // 事件不对应任何 UI 气泡，但仍打上内部标记，和普通消息同构
                    put("_msg_id", "event_${UUID.randomUUID()}")
                })
                // 用户点了停止：剩下的汇报留到下次再转述
                if (!runStoppableAgentLoop(provider, key, model)) break
            }
        } finally {
            isLoading = false
            flushingReports = false
            requestSave()
        }
    }

    /**
     * 把一条 Worker 汇报拼成交给伙伴的事件文本。
     *
     * @param report hub 发来的汇报（Worker 一轮结束时的状态 + summary / detail）
     * @return 事件文本，结尾明确要求伙伴用自己语气简短转述
     */
    private fun buildWorkerReportEvent(report: WorkerReport): String = buildString {
        append("【系统事件·Worker 汇报】你派出去的 Worker 有结果了，这不是用户在跟你说话。\n")
        append("worker_id：").append(report.workerId).append('\n')
        append("标题：").append(report.title).append('\n')
        append("设备：").append(report.deviceName).append('\n')
        append("agent：").append(report.agent).append('\n')
        append("状态：").append(workerStateLabel(report.state)).append('\n')
        if (!report.summary.isNullOrBlank()) {
            append("最后一条消息：").append(report.summary.trim()).append('\n')
        }
        if (!report.detail.isNullOrBlank()) {
            append("详情：").append(report.detail.trim()).append('\n')
        }
        append("请用你自己的语气，简短告诉用户：完成了什么 / 为什么失败 / 需不需要TA做什么。")
        append("不要复述这段格式，也不要假装知道更多细节。")
    }

    /**
     * Worker 状态转成给模型看的中文说明（协议里的 waiting 表示卡在权限请求上）。
     *
     * @param state Worker 状态枚举
     * @return 中文说明
     */
    private fun workerStateLabel(state: WorkerState): String = when (state) {
        WorkerState.STARTING -> "正在启动"
        WorkerState.RUNNING -> "正在跑"
        WorkerState.WAITING -> "卡在权限请求上（等用户去 Agent 页拍板）"
        WorkerState.IDLE -> "这一轮结束了，等下一句话"
        WorkerState.FAILED -> "失败"
        WorkerState.ARCHIVED -> "已归档（进程已关，用户可在手机上取消归档接着聊）"
    }

    /**
     * 从数据库读取的原始设置数据，用于在 IO 线程收集、在主线程解析。
     * 每个字段对应 settings 表中的一个 key，null 表示该 key 不存在。
     */
    private data class RawSettings(
        val configsJson: String? = null,
        val providerName: String? = null,
        val apiKey: String? = null,
        val model: String? = null,
        val baseUrl: String? = null,
        val apiTypeName: String? = null,
        val companionName: String? = null,
        val prefsJson: String? = null,
        val memoriesJson: String? = null,
        val avatarUri: String? = null,
        val promptPersona: String? = null,
        val promptFormat: String? = null,
        val promptGreetingMorning: String? = null,
        val promptGreetingNoon: String? = null,
        val promptGreetingEvening: String? = null,
        val promptReminder: String? = null,
        val promptWeatherAlert: String? = null,
        val promptFocusComplete: String? = null,
        val promptFocusInterrupted: String? = null,
        val morningEnabled: String? = null,
        val morningTime: String? = null,
        val noonEnabled: String? = null,
        val noonTime: String? = null,
        val eveningEnabled: String? = null,
        val eveningTime: String? = null,
        val weatherAlertEnabled: String? = null,
        val focusCompletionEnabled: String? = null,
        val companionStyle: String? = null,
    )

    /**
     * 将从数据库读取的原始数据解析并应用到 mutableStateOf 状态变量。
     * 由 loadSettings 在主线程调用，所有状态写入可被 Compose 正确观察。
     *
     * @param loaded 从 IO 线程返回的原始设置数据
     */
    private fun applyLoadedSettings(loaded: RawSettings) {
        // ── 解析多配置列表 ──
        parseAndApplyConfigs(loaded.configsJson)

        // ── 加载当前激活的配置 ──
        applyProviderConfig(loaded)

        // ── 加载伙伴名称 ──
        if (!loaded.companionName.isNullOrEmpty()) companionName = loaded.companionName

        // ── 加载提示词（缺失时写入默认值） ──
        applyPromptDefaults(loaded)

        // ── 加载问候调度设置 ──
        applyGreetingSettings(loaded)

        // ── 加载天气预警设置 ──
        weatherAlertEnabled = loaded.weatherAlertEnabled != "false"

        // ── 加载专注完成鼓励设置 ──
        focusCompletionEnabled = loaded.focusCompletionEnabled != "false"

        // ── 加载用户偏好 ──
        if (!loaded.prefsJson.isNullOrEmpty()) {
            try { userPreferences = JSONArray(loaded.prefsJson) } catch (_: Exception) {}
        }

        // ── 加载用户记忆 ──
        if (!loaded.memoriesJson.isNullOrEmpty()) {
            try { userMemories = JSONArray(loaded.memoriesJson) } catch (_: Exception) {}
        }

        // ── 加载头像 ──
        if (!loaded.avatarUri.isNullOrEmpty()) companionAvatarUri = loaded.avatarUri

        // ── 加载伙伴风格 ──
        if (!loaded.companionStyle.isNullOrEmpty()) companionStyle = loaded.companionStyle

        // ── 首次启动迁移：缺失的提示词 key 写入默认值 ──
        migratePromptDefaults(mapOf(
            PromptDefaults.KEY_PERSONA to loaded.promptPersona,
            PromptDefaults.KEY_FORMAT to loaded.promptFormat,
            PromptDefaults.KEY_GREETING_MORNING to loaded.promptGreetingMorning,
            PromptDefaults.KEY_GREETING_NOON to loaded.promptGreetingNoon,
            PromptDefaults.KEY_GREETING_EVENING to loaded.promptGreetingEvening,
            PromptDefaults.KEY_REMINDER to loaded.promptReminder,
            PromptDefaults.KEY_WEATHER_ALERT to loaded.promptWeatherAlert,
            PromptDefaults.KEY_FOCUS_COMPLETE to loaded.promptFocusComplete,
            PromptDefaults.KEY_FOCUS_INTERRUPTED to loaded.promptFocusInterrupted,
        ))
    }

    /**
     * 解析多配置列表 JSON 并写入 savedConfigs 状态。
     */
    private fun parseAndApplyConfigs(configsJson: String?) {
        if (configsJson.isNullOrEmpty()) return
        try {
            val arr = JSONArray(configsJson)
            val configs = mutableListOf<SavedConfig>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                configs.add(SavedConfig(
                    id = obj.getString("id"),
                    provider = obj.getString("provider"),
                    apiKey = obj.getString("apiKey"),
                    model = obj.getString("model"),
                    baseUrl = obj.optString("baseUrl", ""),
                    apiType = obj.optString("apiType", "OPENAI_COMPATIBLE"),
                ))
            }
            savedConfigs = configs
        } catch (_: Exception) {}
    }

    /**
     * 加载当前激活的 Provider 配置并写入 apiKey / modelName / currentProvider 状态。
     * 如果是旧版单配置且多配置列表为空，自动迁移到多配置列表。
     */
    private fun applyProviderConfig(loaded: RawSettings) {
        val pName = loaded.providerName
        val pKey = loaded.apiKey
        val pModel = loaded.model
        if (!pName.isNullOrEmpty() && !pKey.isNullOrEmpty() && !pModel.isNullOrEmpty()) {
            apiKey = pKey
            modelName = pModel
            val apiType = try {
                ApiType.valueOf(loaded.apiTypeName ?: "OPENAI_COMPATIBLE")
            } catch (_: Exception) {
                ApiType.OPENAI_COMPATIBLE
            }
            currentProvider = resolveProvider(pName, loaded.baseUrl ?: "", apiType)
            if (savedConfigs.isEmpty()) {
                migrateToMultiConfig(pName, pKey, pModel, loaded.baseUrl ?: "", loaded.apiTypeName ?: "OPENAI_COMPATIBLE")
            }
        }
    }

    /**
     * 加载提示词设置，缺失时使用 ALL_DEFAULTS 中的默认值。
     */
    private fun applyPromptDefaults(loaded: RawSettings) {
        val defs = PromptDefaults.ALL_DEFAULTS
        promptPersona = loaded.promptPersona ?: defs[PromptDefaults.KEY_PERSONA]!!
        promptFormat = loaded.promptFormat ?: defs[PromptDefaults.KEY_FORMAT]!!
        promptGreetingMorning = loaded.promptGreetingMorning ?: defs[PromptDefaults.KEY_GREETING_MORNING]!!
        promptGreetingNoon = loaded.promptGreetingNoon ?: defs[PromptDefaults.KEY_GREETING_NOON]!!
        promptGreetingEvening = loaded.promptGreetingEvening ?: defs[PromptDefaults.KEY_GREETING_EVENING]!!
        promptReminder = loaded.promptReminder ?: defs[PromptDefaults.KEY_REMINDER]!!
        promptWeatherAlert = loaded.promptWeatherAlert ?: defs[PromptDefaults.KEY_WEATHER_ALERT]!!
        promptFocusComplete = loaded.promptFocusComplete ?: defs[PromptDefaults.KEY_FOCUS_COMPLETE]!!
        promptFocusInterrupted = loaded.promptFocusInterrupted ?: defs[PromptDefaults.KEY_FOCUS_INTERRUPTED]!!
    }

    /**
     * 加载问候调度设置（早/午/晚的启用状态和时间）。
     */
    private fun applyGreetingSettings(loaded: RawSettings) {
        morningEnabled = loaded.morningEnabled != "false"
        morningTime = loaded.morningTime ?: "08:00"
        noonEnabled = loaded.noonEnabled != "false"
        noonTime = loaded.noonTime ?: "12:00"
        eveningEnabled = loaded.eveningEnabled != "false"
        eveningTime = loaded.eveningTime ?: "21:00"
    }

    /**
     * 首次启动迁移：检查缺失的提示词 key，写入默认值到 settings 表。
     * 这样 Worker 等不经过 ViewModel 的地方也能直接从 settings 读取到默认值。
     *
     * @param loadedPrompts 提示词 key → 从 DB 读取的值（可能为 null）
     */
    private fun migratePromptDefaults(loadedPrompts: Map<String, String?>) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                for ((key, value) in loadedPrompts) {
                    if (value == null) {
                        try {
                            core.setSetting(key, PromptDefaults.ALL_DEFAULTS[key]!!)
                        } catch (_: Exception) {}
                    } else if (key == PromptDefaults.KEY_PERSONA) {
                        // 没改过的通用人设升级到带「禁止 emoji」的新默认
                        PromptDefaults.upgradeStoredPersona(value)?.let { upgraded ->
                            core.setSetting(key, upgraded)
                            withContext(Dispatchers.Main) { promptPersona = upgraded }
                        }
                    }
                }
            }
        }
    }

    /** 将旧版单配置数据迁移到多配置列表 */
    private fun migrateToMultiConfig(
        providerName: String, apiKey: String, model: String, baseUrl: String, apiType: String,
    ) {
        val config = SavedConfig(
            id = UUID.randomUUID().toString(),
            provider = providerName,
            apiKey = apiKey,
            model = model,
            baseUrl = baseUrl,
            apiType = apiType,
        )
        savedConfigs = listOf(config)
        saveConfigsToStorage()
    }

    /**
     * 从 Rust 层加载所有表情包数据到 stickers 状态。
     * 在 init 中调用，也在用户添加/删除表情包后调用以刷新列表。
     */
    fun loadStickers() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                try { core.getStickers() } catch (_: Exception) { emptyList() }
            }
            stickers = loaded
        }
    }

    /**
     * 删除表情包 —— 调用 Rust 层删除数据库记录 + 磁盘文件，
     * 清除位图缓存，然后刷新列表。
     *
     * @param id 表情包 ID
     */
    fun deleteSticker(id: String) {
        viewModelScope.launch {
            // 在删除前从本地状态获取文件路径，用于清除缓存
            val filePath = stickers.find { it.id == id }?.filePath
            withContext(Dispatchers.IO) {
                try { core.deleteSticker(id) } catch (_: Exception) {}
                if (filePath != null) StickerService.evictSticker(filePath)
            }
            loadStickers()
        }
    }

    /**
     * 添加表情包 —— 委托 StickerService 复制文件到内部存储，
     * 然后写入 Rust 数据库，最后刷新列表。
     *
     * @param tag 表情标签，如 "开心"
     * @param sourcePath 图片源文件路径（来自图片选择器）
     * @param fileName 原始文件名
     * @param mimeType MIME 类型
     * @param fileSize 文件大小
     */
    fun addSticker(tag: String, sourcePath: String, fileName: String, mimeType: String, fileSize: Long) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    // 委托 StickerService 完成文件复制（UUID 重命名，统一存储目录）
                    val destFile = StickerService.copyToStorage(app, sourcePath, fileName)
                        ?: return@withContext
                    core.createSticker(tag, fileName, destFile.absolutePath, mimeType, fileSize)
                } catch (_: Exception) {}
            }
            loadStickers()
        }
    }

    /**
     * 构建表情包系统提示词片段 —— 告知 AI 可用的表情标签列表。
     * 仅在 stickers 非空时返回非空字符串，否则返回空串，调用方可直接 append。
     *
     * 按 id 排序后输出，确保每次调用的提示词文本完全一致，
     * 避免因列表顺序变化导致系统前缀不同，命中不了 API 缓存。
     *
     * @return 表情包提示词文本，无表情时返回 ""
     */
    private fun buildStickerPrompt(): String {
        if (stickers.isEmpty()) return ""
        // 按 id 排序，保证前缀稳定性（API Prefix Caching 要求系统提示词跨请求完全一致）
        val sorted = stickers.sortedBy { it.id }
        return buildString {
            append("\n\n---\n可以使用以下表情包：")
            for (sticker in sorted) {
                append("\n- <${sticker.tag}>")
            }
        }
    }

    /** 将多配置列表序列化为 JSON 存入 Rust settings */
    private fun saveConfigsToStorage() {
        try {
            val arr = JSONArray()
            for (config in savedConfigs) {
                arr.put(JSONObject().apply {
                    put("id", config.id)
                    put("provider", config.provider)
                    put("apiKey", config.apiKey)
                    put("model", config.model)
                    put("baseUrl", config.baseUrl)
                    put("apiType", config.apiType)
                })
            }
            core.setSetting("llm_saved_configs", arr.toString())
        } catch (_: Exception) {}
    }

    /**
     * 请求异步保存消息 —— 通过防抖 channel 合并短时间内的多次保存请求。
     * 所有需要保存消息的地方都应调用此方法，而非直接调用 [performSave]。
     */
    private fun requestSave() {
        saveChannel.trySend(Unit)
    }

    /**
     * 实际执行保存操作：序列化消息列表 + API 对话历史，写入 SQLite。
     * 此方法应在 IO 线程执行（由 saveChannel 消费者协程调用）。
     *
     * 如果 currentConversationId 存在则保存到 chat_conversations 表，
     * 否则保存到 settings 的 chat_history 键（向后兼容）。
     */
    private fun performSave() {
        try {
            val jsonArr = JSONArray()
            for (msg in messages) {
                jsonArr.put(JSONObject().apply {
                    put("id", msg.id)
                    put("text", msg.text)
                    put("isFromUser", msg.isFromUser)
                    put("timestamp", msg.timestamp)
                    put("isToolMessage", msg.isToolMessage)
                    put("toolDone", msg.toolDone)
                    // 持久化多图数据
                    if (msg.images.isNotEmpty()) {
                        val imagesArr = JSONArray()
                        for (img in msg.images) {
                            imagesArr.put(JSONObject().apply {
                                put("base64", img.base64)
                                put("mimeType", img.mimeType)
                            })
                        }
                        put("images", imagesArr)
                    }
                })
            }
            val jsonStr = jsonArr.toString()
            // 将 conversationHistory 序列化为稳定的 JSON 数组字符串
            // 使用规范化序列化保证 key 顺序一致，冷启动后从 DB 加载的数据经 canonicalize 能产出相同字符串
            val apiHistoryStr = JsonCanonicalizer.stableArrayToString(conversationHistory)
            val convId = currentConversationId
            if (convId != null) {
                val title = generateConversationTitle()
                core.saveConversation(convId, title, jsonStr, apiHistoryStr)
            } else {
                core.setSetting("chat_history", jsonStr)
            }
        } catch (_: Exception) {}
    }

    /**
     * 加载聊天消息。
     * 优先从 settings 中的 current_conversation_id 恢复上次活跃对话，
     * 否则从旧版 chat_history settings 键加载。
     *
     * DB 读取在 IO 线程，mutableStateOf 写入在主线程。
     */
    private suspend fun loadChatMessages() {
        /** 阶段 1 从 DB 读取的原始聊天数据 */
        data class RawChat(
            val convId: String?,
            val convMessages: String?,
            val convApiHistory: String?,
            val chatHistory: String?,
        )

        // 阶段 1：IO 线程读取 DB
        val chatData: RawChat = withContext(Dispatchers.IO) {
            try {
                val convId = core.getSetting("current_conversation_id")
                if (!convId.isNullOrEmpty()) {
                    val conv = core.getConversation(convId)
                    RawChat(convId = conv.id, convMessages = conv.messages, convApiHistory = conv.apiHistory, chatHistory = null)
                } else {
                    val json = core.getSetting("chat_history")
                    RawChat(convId = null, convMessages = null, convApiHistory = null, chatHistory = json)
                }
            } catch (e: Exception) {
                Log.e(TAG, "loadChatMessages DB 读取异常", e)
                RawChat(null, null, null, null)
            }
        }

        // 阶段 2：主线程解析 JSON 并写入 mutableStateOf
        try {
            if (chatData.convId != null) {
                currentConversationId = chatData.convId
                // 恢复该对话的上下文隐藏配置（每对话独立）
                hiddenTurns = loadHiddenTurns(chatData.convId)
                messages = parseMessagesJson(chatData.convMessages ?: "[]")
                // 恢复 API 层对话上下文（conversationHistory 是普通列表，非 Compose 状态）
                conversationHistory.clear()
                val apiHistoryStr = chatData.convApiHistory
                if (!apiHistoryStr.isNullOrEmpty() && apiHistoryStr != "[]") {
                    val arr = JSONArray(apiHistoryStr)
                    for (i in 0 until arr.length()) {
                        conversationHistory.add(JSONObject(arr.getString(i)))
                    }
                }
            } else if (!chatData.chatHistory.isNullOrEmpty()) {
                // 旧版 chat_history 兼容路径：无对话级配置，重置隐藏数
                hiddenTurns = 0
                messages = parseMessagesJson(chatData.chatHistory)
            }
        } catch (e: Exception) {
            Log.e(TAG, "loadChatMessages 解析异常", e)
            currentConversationId = null
        }
    }

    /**
     * 从 JSON 字符串解析消息列表。
     */
    private fun parseMessagesJson(json: String): List<ChatMessage> {
        val jsonArr = JSONArray(json)
        val loaded = mutableListOf<ChatMessage>()
        for (i in 0 until jsonArr.length()) {
            val obj = jsonArr.getJSONObject(i)
            // 解析多图数据
            val images = mutableListOf<ChatImage>()
            val imagesArr = obj.optJSONArray("images")
            if (imagesArr != null) {
                for (j in 0 until imagesArr.length()) {
                    val imgObj = imagesArr.getJSONObject(j)
                    images.add(ChatImage(
                        base64 = imgObj.getString("base64"),
                        mimeType = imgObj.getString("mimeType"),
                    ))
                }
            }
            loaded.add(ChatMessage(
                id = obj.getString("id"),
                text = obj.getString("text"),
                isFromUser = obj.getBoolean("isFromUser"),
                timestamp = obj.getString("timestamp"),
                isToolMessage = obj.optBoolean("isToolMessage", false),
                toolDone = obj.optBoolean("toolDone", false),
                images = images,
            ))
        }
        return loaded
    }

    /**
     * 根据消息内容生成对话标题：取第一条用户消息的前 30 字符。
     */
    private fun generateConversationTitle(): String {
        val firstUserMsg = messages.firstOrNull { it.isFromUser }
        return if (firstUserMsg != null) {
            val text = firstUserMsg.text.trim()
            when {
                text.isEmpty() && firstUserMsg.images.isNotEmpty() -> "图片消息"
                text.length > 30 -> text.take(30) + "..."
                text.isNotEmpty() -> text
                else -> "新对话"
            }
        } else {
            "新对话"
        }
    }

    /**
     * 加载对话历史列表（不含完整消息），供给历史面板展示。
     *
     * DB 读取在 IO 线程，mutableStateOf 写入在主线程。
     */
    suspend fun loadConversationList() {
        val list = withContext(Dispatchers.IO) {
            try { core.getConversations() } catch (_: Exception) { emptyList() }
        }
        conversationList = list
    }

    /**
     * 开始新对话 —— 将当前对话保存到历史，然后清空消息开始全新对话。
     * 如果当前对话为空则不做任何操作。
     */
    fun startNewConversation() {
        // 结束任何残留的流式输出，防止旧文本气泡残留
        endStreaming()
        // 保存当前对话到数据库（同步执行，因为后续要清空状态）
        if (messages.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) { performSave() }
        }
        // 清空状态，开始新对话
        currentConversationId = null
        // 新对话无隐藏配置
        hiddenTurns = 0
        messages = emptyList()
        conversationHistory.clear()
        viewModelScope.launch(Dispatchers.IO) { performSave() }
        // 刷新历史列表 —— loadConversationList 内部已处理 IO/State 切线程，此处无需指定 Dispatchers.IO
        viewModelScope.launch { loadConversationList() }
    }

    /**
     * 恢复历史对话 —— 从数据库加载指定对话的消息，设为当前活跃对话。
     * 协程在 Main 启动确保 mutableStateOf 写入能被 Compose 正确观察。
     *
     * @param id 要恢复的对话 ID
     */
    fun loadConversation(id: String) {
        endStreaming()
        viewModelScope.launch {
            try {
                // performSave 内部只做 DB 写，放 IO 线程避免阻塞主线程
                if (messages.isNotEmpty()) {
                    withContext(Dispatchers.IO) { performSave() }
                }
                // DB 读 + JSON 解析在 IO 线程
                val conv = withContext(Dispatchers.IO) { core.getConversation(id) }
                // mutableStateOf 写入在主线程
                currentConversationId = conv.id
                // 恢复该对话的上下文隐藏配置（每对话独立）
                hiddenTurns = loadHiddenTurns(conv.id)
                messages = parseMessagesJson(conv.messages)
                // 恢复 API 层对话上下文（conversationHistory 是普通列表，非 Compose 状态）
                conversationHistory.clear()
                val apiHistoryStr = conv.apiHistory
                if (apiHistoryStr.isNotEmpty() && apiHistoryStr != "[]") {
                    val arr = JSONArray(apiHistoryStr)
                    for (i in 0 until arr.length()) {
                        conversationHistory.add(JSONObject(arr.getString(i)))
                    }
                }
                withContext(Dispatchers.IO) { core.setSetting("current_conversation_id", id) }
            } catch (_: Exception) {}
        }
    }

    /**
     * 删除历史对话。
     * 协程在 Main 启动确保 mutableStateOf 写入能被 Compose 正确观察，
     * 数据库 I/O 通过 withContext(Dispatchers.IO) 隔离。
     *
     * @param id 要删除的对话 ID
     */
    fun deleteConversation(id: String) {
        viewModelScope.launch {
            try {
                // DB 删除在 IO 线程
                withContext(Dispatchers.IO) { core.deleteConversation(id) }
                // 状态写入在主线程
                if (currentConversationId == id) {
                    currentConversationId = null
                    messages = emptyList()
                    conversationHistory.clear()
                    withContext(Dispatchers.IO) { core.setSetting("current_conversation_id", "") }
                }
                loadConversationList()
            } catch (_: Exception) {}
        }
    }

    /**
     * 保存 API 配置到 Rust 层 settings 表并更新本地状态。
     * 同时更新多配置列表，支持后续切换。
     *
     * @param provider 用户选中的 Provider
     * @param key      API 密钥
     * @param model    用户指定的模型名
     * @param baseUrl  自定义 baseUrl（仅"自定义"provider 需要）
     */
    fun saveApiConfig(
        provider: ProviderConfig,
        key: String,
        model: String = "",
        baseUrl: String = "",
    ) {
        val actualModel = model
        val actualBaseUrl = if (provider.name == "自定义") baseUrl else provider.baseUrl

        try {
            core.setSetting("llm_provider", provider.name)
            core.setSetting("llm_api_key", key)
            core.setSetting("llm_model", actualModel)
            core.setSetting("llm_base_url", actualBaseUrl)
            core.setSetting("llm_api_type", provider.apiType.name)
        } catch (_: Exception) {
            // 持久化失败不影响内存状态，用户下次打开时需重新输入
        }

        apiKey = key
        modelName = actualModel
        currentProvider = provider.copy(baseUrl = actualBaseUrl)

        // 更新或新增到多配置列表
        val existing = savedConfigs.find { it.provider == provider.name && it.model == actualModel }
        val newConfigs = if (existing != null) {
            // 更新已存在的配置
            savedConfigs.map { c ->
                if (c.id == existing.id) c.copy(apiKey = key, baseUrl = actualBaseUrl, apiType = provider.apiType.name)
                else c
            }
        } else {
            // 新增配置
            savedConfigs + SavedConfig(
                id = UUID.randomUUID().toString(),
                provider = provider.name,
                apiKey = key,
                model = actualModel,
                baseUrl = actualBaseUrl,
                apiType = provider.apiType.name,
            )
        }
        savedConfigs = newConfigs
        saveConfigsToStorage()

        // 通知 UI 层配置已保存，触发 setup → chat 面板过渡
        _configSavedEvent.tryEmit(Unit)
    }

    /**
     * 切换到指定的已保存配置 —— 只更新当前 provider/API key/模型，不清理消息。
     *
     * @param configId 目标配置的 ID
     */
    fun switchToConfig(configId: String) {
        val config = savedConfigs.find { it.id == configId } ?: return
        apiKey = config.apiKey
        modelName = config.model
        val apiType = try {
            ApiType.valueOf(config.apiType)
        } catch (_: Exception) {
            ApiType.OPENAI_COMPATIBLE
        }
        currentProvider = resolveProvider(config.provider, config.baseUrl, apiType)

        // 持久化当前激活配置到单键（向后兼容）
        try {
            core.setSetting("llm_provider", config.provider)
            core.setSetting("llm_api_key", config.apiKey)
            core.setSetting("llm_model", config.model)
            core.setSetting("llm_base_url", config.baseUrl)
            core.setSetting("llm_api_type", config.apiType)
        } catch (_: Exception) {}
    }

    /**
     * 删除指定的已保存配置，如果当前正使用该配置则一并清空。
     *
     * @param configId 要删除的配置 ID
     */
    fun deleteConfig(configId: String) {
        val config = savedConfigs.find { it.id == configId } ?: return
        savedConfigs = savedConfigs.filter { it.id != configId }
        saveConfigsToStorage()

        // 如果删除的是当前激活的配置，清空当前状态
        if (currentProvider?.name == config.provider && apiKey == config.apiKey) {
            apiKey = null
            modelName = null
            currentProvider = null
        }
    }

    /**
     * 更新已保存的配置 —— 修改 provider / apiKey / model / baseUrl 等字段。
     * 如果修改的是当前激活的配置，同步更新内存中的活跃状态并持久化到 settings 表。
     *
     * @param configId 要更新的配置 ID
     * @param provider 用户新选中的 Provider
     * @param key      新的 API 密钥
     * @param model    新的模型名
     * @param baseUrl  新的自定义 baseUrl（仅"自定义"provider 需要）
     */
    fun updateConfig(
        configId: String,
        provider: ProviderConfig,
        key: String,
        model: String,
        baseUrl: String,
    ) {
        val old = savedConfigs.find { it.id == configId } ?: return
        val actualBaseUrl = if (provider.name == "自定义") baseUrl else provider.baseUrl
        val actualModel = model

        val updated = old.copy(
            provider = provider.name,
            apiKey = key,
            model = actualModel,
            baseUrl = actualBaseUrl,
            apiType = provider.apiType.name,
        )
        savedConfigs = savedConfigs.map { if (it.id == configId) updated else it }
        saveConfigsToStorage()

        // 如果编辑的是当前激活的配置，同步更新内存中的活跃状态
        if (currentProvider?.name == old.provider && apiKey == old.apiKey && modelName == old.model) {
            try {
                core.setSetting("llm_provider", provider.name)
                core.setSetting("llm_api_key", key)
                core.setSetting("llm_model", actualModel)
                core.setSetting("llm_base_url", actualBaseUrl)
                core.setSetting("llm_api_type", provider.apiType.name)
            } catch (_: Exception) {}
            apiKey = key
            modelName = actualModel
            currentProvider = provider.copy(baseUrl = actualBaseUrl)
        }
    }

    /**
     * 更新伙伴名称，持久化到 Rust 层 settings 表。
     *
     * @param name 新的伙伴名称，非空时更新
     */
    fun updateCompanionInfo(name: String) {
        if (name.isNotEmpty()) {
            companionName = name
            try { core.setSetting("companion_name", name) } catch (_: Exception) {}
        }
    }

    /**
     * 更新指定提示词并持久化到 settings 表。
     *
     * @param key 提示词 settings key，必须来自 PromptDefaults.KEY_XXX 常量
     * @param value 新的提示词内容
     */
    fun updatePrompt(key: String, value: String) {
        when (key) {
            PromptDefaults.KEY_PERSONA -> promptPersona = value
            PromptDefaults.KEY_FORMAT -> promptFormat = value
            PromptDefaults.KEY_GREETING_MORNING -> promptGreetingMorning = value
            PromptDefaults.KEY_GREETING_NOON -> promptGreetingNoon = value
            PromptDefaults.KEY_GREETING_EVENING -> promptGreetingEvening = value
            PromptDefaults.KEY_REMINDER -> promptReminder = value
            PromptDefaults.KEY_WEATHER_ALERT -> promptWeatherAlert = value
            PromptDefaults.KEY_FOCUS_COMPLETE -> promptFocusComplete = value
            PromptDefaults.KEY_FOCUS_INTERRUPTED -> promptFocusInterrupted = value
        }
        try { core.setSetting(key, value) } catch (_: Exception) {}
    }

    /**
     * 恢复指定提示词为默认值。
     *
     * @param key 提示词 settings key
     * @return 恢复后的默认文本，调用方用于更新本地编辑状态
     */
    fun resetPrompt(key: String): String {
        val default = PromptDefaults.ALL_DEFAULTS[key] ?: return ""
        updatePrompt(key, default)
        return default
    }

    /**
     * 更新问候开关状态并重新调度闹钟。
     *
     * @param type 问候类型："morning" / "noon" / "evening"
     * @param enabled 是否启用
     * @param context 用于 AlarmManager 调度
     */
    fun updateGreetingEnabled(type: String, enabled: Boolean, context: android.content.Context) {
        when (type) {
            "morning" -> {
                morningEnabled = enabled
                try { core.setSetting("greeting_morning_enabled", if (enabled) "true" else "false") } catch (_: Exception) {}
            }
            "noon" -> {
                noonEnabled = enabled
                try { core.setSetting("greeting_noon_enabled", if (enabled) "true" else "false") } catch (_: Exception) {}
            }
            "evening" -> {
                eveningEnabled = enabled
                try { core.setSetting("greeting_evening_enabled", if (enabled) "true" else "false") } catch (_: Exception) {}
            }
        }
        com.echonion.nion.reminder.GreetingScheduler.rescheduleAll(context, core)
    }

    /**
     * 更新问候时间并重新调度闹钟。
     *
     * @param type 问候类型
     * @param time 新时间 "HH:MM"
     * @param context 用于 AlarmManager 调度
     */
    fun updateGreetingTime(type: String, time: String, context: android.content.Context) {
        when (type) {
            "morning" -> {
                morningTime = time
                try { core.setSetting("greeting_morning_time", time) } catch (_: Exception) {}
            }
            "noon" -> {
                noonTime = time
                try { core.setSetting("greeting_noon_time", time) } catch (_: Exception) {}
            }
            "evening" -> {
                eveningTime = time
                try { core.setSetting("greeting_evening_time", time) } catch (_: Exception) {}
            }
        }
        com.echonion.nion.reminder.GreetingScheduler.rescheduleAll(context, core)
    }

    /**
     * 更新天气预警开关并启停调度。
     *
     * @param enabled 是否启用
     * @param context 用于 WorkManager 启停
     */
    fun updateWeatherAlertEnabled(enabled: Boolean, context: android.content.Context) {
        weatherAlertEnabled = enabled
        try { core.setSetting("weather_alert_enabled", if (enabled) "true" else "false") } catch (_: Exception) {}
        if (enabled) {
            com.echonion.nion.reminder.WeatherAlertScheduler.start(context)
        } else {
            com.echonion.nion.reminder.WeatherAlertScheduler.stop(context)
        }
    }

    /**
     * 更新专注完成鼓励开关。
     *
     * @param enabled 是否启用
     */
    fun updateFocusCompletionEnabled(enabled: Boolean) {
        focusCompletionEnabled = enabled
        try { core.setSetting("focus_completion_enabled", if (enabled) "true" else "false") } catch (_: Exception) {}
    }

    /**
     * 添加一条用户偏好，同时持久化到 Rust 层 settings 表。
     * UI 管理界面和 remember 工具都可调用此方法。
     *
     * @param content  偏好内容
     * @param category 分类：style / behavior / format / other
     */
    fun addPreference(content: String, category: String) {
        val prefs = userPreferences
        val id = java.util.UUID.randomUUID().toString()
        val now = java.time.LocalDateTime.now().toString()
        val newPref = org.json.JSONObject().apply {
            put("id", id)
            put("content", content)
            put("category", category)
            put("created_at", now)
        }
        prefs.put(newPref)
        userPreferences = prefs
        try { com.echonion.nion.ui.companion.tools.MemoryTool.savePreferences(core, prefs) } catch (_: Exception) {}
    }

    /**
     * 删除一条用户偏好，同时持久化到 Rust 层 settings 表。
     *
     * @param id 要删除的偏好条目 ID
     */
    fun removePreference(id: String) {
        val prefs = userPreferences
        val newArr = org.json.JSONArray()
        for (i in 0 until prefs.length()) {
            val pref = prefs.getJSONObject(i)
            if (pref.getString("id") != id) {
                newArr.put(pref)
            }
        }
        userPreferences = newArr
        try { com.echonion.nion.ui.companion.tools.MemoryTool.savePreferences(core, newArr) } catch (_: Exception) {}
    }

    /**
     * 刷新用户偏好列表 —— 从 Rust 层重新加载最新数据。
     * 在 remember 工具执行成功后调用，确保 UI 显示最新偏好。
     */
    fun refreshPreferences() {
        try {
            val prefsJson = core.getSetting(MemoryTool.PREFS_SETTING_KEY)
            userPreferences = if (!prefsJson.isNullOrEmpty()) {
                org.json.JSONArray(prefsJson)
            } else {
                org.json.JSONArray()
            }
        } catch (_: Exception) {}
    }

    /**
     * 刷新用户记忆列表 —— 从 Rust 层重新加载最新数据。
     * 在 memory 工具执行成功后调用，确保 UI 显示最新记忆，以及后续系统提示词注入最新记忆。
     */
    fun refreshMemories() {
        try {
            val memoriesJson = core.getSetting(MemoryTool.FACTS_SETTING_KEY)
            userMemories = if (!memoriesJson.isNullOrEmpty()) {
                JSONArray(memoriesJson)
            } else {
                JSONArray()
            }
        } catch (_: Exception) {}
    }

    /**
     * 重新加载伙伴设定 —— 伙伴通过 settings 工具改了名字、风格、提示词、问候开关/时间、
     * 天气预警或专注完成鼓励后调用，避免界面和提示词还停在旧值。
     *
     * 读取字段与解析规则和 [loadSettings] 完全一致（复用 [applyPromptDefaults] / [applyGreetingSettings]），
     * 只在主线程写 mutableStateOf。
     */
    private fun reloadCompanionSettings() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                RawSettings(
                    companionName = core.getSetting("companion_name"),
                    companionStyle = core.getSetting(PromptDefaults.KEY_COMPANION_STYLE),
                    promptPersona = core.getSetting(PromptDefaults.KEY_PERSONA),
                    promptFormat = core.getSetting(PromptDefaults.KEY_FORMAT),
                    promptGreetingMorning = core.getSetting(PromptDefaults.KEY_GREETING_MORNING),
                    promptGreetingNoon = core.getSetting(PromptDefaults.KEY_GREETING_NOON),
                    promptGreetingEvening = core.getSetting(PromptDefaults.KEY_GREETING_EVENING),
                    promptReminder = core.getSetting(PromptDefaults.KEY_REMINDER),
                    promptWeatherAlert = core.getSetting(PromptDefaults.KEY_WEATHER_ALERT),
                    promptFocusComplete = core.getSetting(PromptDefaults.KEY_FOCUS_COMPLETE),
                    promptFocusInterrupted = core.getSetting(PromptDefaults.KEY_FOCUS_INTERRUPTED),
                    morningEnabled = core.getSetting("greeting_morning_enabled"),
                    morningTime = core.getSetting("greeting_morning_time"),
                    noonEnabled = core.getSetting("greeting_noon_enabled"),
                    noonTime = core.getSetting("greeting_noon_time"),
                    eveningEnabled = core.getSetting("greeting_evening_enabled"),
                    eveningTime = core.getSetting("greeting_evening_time"),
                    weatherAlertEnabled = core.getSetting("weather_alert_enabled"),
                    focusCompletionEnabled = core.getSetting("focus_completion_enabled"),
                )
            }
            if (!loaded.companionName.isNullOrEmpty()) companionName = loaded.companionName
            if (!loaded.companionStyle.isNullOrEmpty()) companionStyle = loaded.companionStyle
            applyPromptDefaults(loaded)
            applyGreetingSettings(loaded)
            weatherAlertEnabled = loaded.weatherAlertEnabled != "false"
            focusCompletionEnabled = loaded.focusCompletionEnabled != "false"
        }
    }

    /**
     * 删除一条用户记忆，同时持久化到 Rust 层 settings 表。
     * 供 UI 管理界面调用。
     *
     * @param id 要删除的记忆条目 ID
     */
    fun removeMemory(id: String) {
        val memories = userMemories
        val newArr = JSONArray()
        for (i in 0 until memories.length()) {
            val mem = memories.getJSONObject(i)
            if (mem.getString("id") != id) {
                newArr.put(mem)
            }
        }
        userMemories = newArr
        try { MemoryTool.saveMemories(core, newArr) } catch (_: Exception) {}
    }

    /**
     * 更新伙伴头像 URI，同时持久化到 Rust 层 settings 表。
     * 传入 null 表示清除头像，恢复默认首字母头像。
     *
     * @param uri 图片 URI 字符串，null 表示清除
     */
    fun updateAvatarUri(uri: String?) {
        companionAvatarUri = uri
        try {
            if (uri != null) {
                core.setSetting("companion_avatar_uri", uri)
            } else {
                core.setSetting("companion_avatar_uri", "")
            }
        } catch (_: Exception) {}
    }

    /**
     * 更新伙伴风格并持久化到 settings 表。
     * 风格影响工具执行完成后的拟人话术。
     *
     * @param style 风格代号（如 "female_energetic"），见 [ToolPhrasePool.STYLES]
     */
    fun updateCompanionStyle(style: String) {
        companionStyle = style
        try { core.setSetting(PromptDefaults.KEY_COMPANION_STYLE, style) } catch (_: Exception) {}
    }

    /**
     * 用于"切换 provider"或"重置设置"场景。
     *
     * mutableStateOf 写入必须在主线程，DB 操作通过 withContext(IO) 隔离。
     */
    fun clearApiConfig() {
        endStreaming()
        viewModelScope.launch {
            // DB 保存在 IO 线程
            withContext(Dispatchers.IO) {
                if (messages.isNotEmpty()) {
                    performSave()
                }
            }
            // 状态写入在主线程 —— 关键：确保 Compose 快照正确观察
            apiKey = null
            modelName = null
            currentProvider = null
            currentConversationId = null
            messages = emptyList()
            conversationHistory.clear()
            // 后续 DB 写也在 IO
            withContext(Dispatchers.IO) {
                performSave()
                try {
                    core.setSetting("llm_api_key", "")
                    core.setSetting("current_conversation_id", "")
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * 添加待发送的图片 —— 立即启动后台编码，发送时无延迟。
     *
     * @param uri 用户选中的图片 URI
     */
    fun addPendingImage(uri: android.net.Uri) {
        pendingImageUris = pendingImageUris + uri
        // 立即在后台编码，结果存入缓存
        viewModelScope.launch(Dispatchers.IO) {
            val imageData = ImageHelper.loadAndEncode(app, uri)
            if (imageData != null) {
                preEncodedImages[uri] = ChatImage(imageData.base64, imageData.mimeType)
            }
        }
    }

    /**
     * 移除指定待发送的图片 —— 同时清理预编码缓存。
     *
     * @param uri 要移除的图片 URI
     */
    fun removePendingImage(uri: android.net.Uri) {
        pendingImageUris = pendingImageUris.filter { it != uri }
        preEncodedImages.remove(uri)
    }

    /**
     * 清除所有待发送的图片。
     */
    fun clearPendingImages() {
        pendingImageUris = emptyList()
        preEncodedImages.clear()
    }

    /**
     * 发送用户消息并启动 Agent Loop。
     *
     * 支持纯文本和图文混合消息：
     * - 纯文本：content 为字符串（兼容旧格式）
     * - 含图片：content 为 content parts 数组（多模态格式）
     *
     * 图片处理流程：
     * 1. 从 pendingImageUri 读取图片 → 压缩 → base64 编码
     * 2. 创建带图片的 ChatMessage（imageBase64 + imageMimeType）
     * 3. 构建多模态 content 数组追加到 API 对话历史
     * 4. 清除 pendingImageUri
     *
     * Agent Loop 流程：
     * 1. 将用户消息追加到 UI 消息列表和 API 对话历史
     * 2. 调用 LLM API（附带工具 Schema）
     * 3. 循环处理响应：
     *    - tool_calls → 执行工具 → 结果追加到对话历史 → 再次调用 LLM
     *    - 纯文本 → 显示给用户 → 退出循环
     * 4. 达到最大迭代次数 → 提示用户 → 退出循环
     *
     * 如果有挂起中的提问（ask_user 正在等待），文字不进入 Agent Loop，
     * 而是作为当前题的自定义回答：最后一题直接提交，否则翻到下一题。
     */
    fun sendMessage() {
        val text = inputText.trim()
        val hasImages = pendingImageUris.isNotEmpty()

        // ── 提问挂起：文字按当前题的自定义回答处理，不开新一轮对话 ──
        val ask = AskUserBroker.pending.value
        if (ask != null) {
            if (text.isEmpty()) return
            inputText = ""
            ask.state.setCustom(text)
            if (ask.state.isLast) {
                answerAsk(ask.state.answers())
            } else {
                ask.state.next()
            }
            return
        }

        if ((text.isEmpty() && !hasImages) || isLoading) return

        // ── 斜杠命令拦截 ──
        // 以 "/" 开头且命中已知命令时，本地执行（隐藏/显示上下文窗口），不进入 Agent Loop。
        // 命令处理不需要 API 配置，故放在 provider/key/model 检查之前。
        // 仅纯文本（无图片）才判定为命令；带图片的 "/" 输入按普通消息发送。
        if (!hasImages && text.startsWith("/")) {
            val cmd = SlashCommandHandler.parse(text)
            if (cmd !is SlashCommand.NotACommand) {
                inputText = ""          // 清空输入框
                executeSlashCommand(cmd)
                return                  // 不进入 Agent Loop，零 token 消耗
            }
            // 未命中已知命令 → 继续走下方普通消息流程，把原文发给 AI
        }

        val provider = currentProvider ?: return
        val key = apiKey ?: return
        val model = modelName ?: return

        // 快照当前待发送图片 URI 列表，然后清空，防止重复发送
        val imageUris = pendingImageUris.toList()
        pendingImageUris = emptyList()

        val now = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
        val msgId = UUID.randomUUID().toString()

        Log.d(TAG, "[sendMessage] 发送 → text=$text, imageCount=${imageUris.size}, msgCount=${messages.size}")

        inputText = ""
        isLoading = true

        if (currentConversationId == null) {
            currentConversationId = try { core.nextConversationId() } catch (_: Exception) { System.currentTimeMillis().toString() }
            try {
                core.setSetting("current_conversation_id", currentConversationId!!)
            } catch (_: Exception) {}
        }

        Log.d(TAG, "[sendMessage] 启动 AgentLoop → msgCount=${messages.size}")
        viewModelScope.launch {
            // 优先使用预编码缓存，未完成的在 IO 线程补编
            val encodedImages = if (imageUris.isNotEmpty()) {
                imageUris.mapNotNull { uri ->
                    // 缓存命中：直接使用，零延迟
                    preEncodedImages.remove(uri)
                        // 缓存未命中（编码还没完成）：立即编码
                        ?: withContext(Dispatchers.IO) {
                            ImageHelper.loadAndEncode(app, uri)
                        }?.let { ChatImage(it.base64, it.mimeType) }
                }
            } else emptyList()
            // 清理剩余缓存
            preEncodedImages.clear()

            // 图片编码完成后，创建完整的 ChatMessage（含多图）并加入 UI 列表
            val userMessage = ChatMessage(
                id = msgId,
                text = text,
                isFromUser = true,
                timestamp = now,
                images = encodedImages,
            )
            messages = messages + userMessage
            requestSave()

            // 时间后缀：含年月日、星期、节日、节气，拼到 user 消息末尾（不进 system prompt 以保前缀缓存）
            val timeSuffix = HolidayUtils.buildTimeSuffix()

            conversationHistory.add(JSONObject().apply {
                put("role", "user")
                if (encodedImages.isNotEmpty()) {
                    put("content", buildMultimodalContent(
                        text = if (text.isEmpty()) timeSuffix else "$text$timeSuffix",
                        images = encodedImages,
                    ))
                } else {
                    put("content", "$text$timeSuffix")
                }
                put("_msg_id", msgId)
            })

            requestSave()
            runStoppableAgentLoop(provider, key, model)
            isLoading = false
            requestSave()
            Log.d(TAG, "[sendMessage] AgentLoop 结束 → msgCount=${messages.size}")
            // 用户这一轮说完了，把攒着的 Worker 汇报交给伙伴接着转述
            flushWorkerReports()
        }
    }

    /**
     * 构建多模态 content 数组 —— 支持多张图片。
     *
     * 格式：[text, image_url_1, image_url_2, ...]
     * 每张图片一个 image_url 块，OpenAI 和 Anthropic 都兼容。
     *
     * @param text   消息文本内容（含时间后缀）
     * @param images 图片列表，每项含 base64 和 mimeType
     * @return JSON 数组格式的 content parts
     */
    private fun buildMultimodalContent(text: String, images: List<ChatImage>): JSONArray {
        return JSONArray().apply {
            // 文本块
            put(JSONObject().apply {
                put("type", "text")
                put("text", text)
            })
            // 每张图片一个 image_url 块
            for (img in images) {
                put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().apply {
                        put("url", "data:${img.mimeType};base64,${img.base64}")
                    })
                })
            }
        }
    }

    /**
     * Agent Loop 核心循环 —— 持续调用 LLM（流式）直到获得纯文本回复。
     *
     * 每次迭代使用 [ChatService.chatStream] 进行 SSE 流式请求：
     * 1. 构建完整的 API 消息列表（system + conversationHistory）
     * 2. 调用 [ChatService.chatStream] 发送流式请求
     *    - 文本增量通过 onTextDelta 回调实时更新 [streamingAssistantText]
     *    - 工具调用增量在流结束后统一组装
     * 3. 处理响应：
     *    - 有 tool_calls → 将已流式显示的文本固化为消息 → 执行工具 → 继续循环
     *    - 有文本（无 tool_calls）→ 将流式文本固化为最终消息 → 结束循环
     *    - 失败 → 显示错误消息，结束循环
     *
     * @param provider Provider 配置
     * @param apiKey   API 密钥
     * @param model    模型名称
     */
    /**
     * 将工具名 + 参数转换为中文状态描述，供 UI 在工具执行期间显示。
     * 例如："create" + entity_type="task" → "正在创建任务..."
     */
    private fun toolDisplayName(toolName: String, argumentsJson: String): String {
        val entityLabel = try {
            val args = JSONObject(argumentsJson)
            when (args.optString("entity_type", "")) {
                "task" -> "任务"
                "checklist" -> "清单"
                "group" -> "分组"
                "note" -> "笔记"
                "weather" -> "天气"
                else -> null
            }
        } catch (_: Exception) { null }

        val suffix = if (entityLabel != null) "${entityLabel}..." else "..."
        return when (toolName) {
            "query" -> "正在查询$suffix"
            "create" -> "正在创建$suffix"
            "update" -> "正在更新$suffix"
            "delete" -> "正在删除$suffix"
            "manage" -> {
                val action = try { JSONObject(argumentsJson).optString("action", "") } catch (_: Exception) { "" }
                when (action) {
                    "move" -> "正在移动$suffix"
                    "link" -> "正在关联笔记..."
                    "unlink" -> "正在取消关联..."
                    else -> "正在排序$suffix"
                }
            }
            "memory" -> {
                val scope = try { JSONObject(argumentsJson).optString("scope", "fact") } catch (_: Exception) { "fact" }
                if (scope == "preference") "正在记录偏好..." else "$companionName 记住了一些事情..."
            }
            "settings" -> {
                val action = try { JSONObject(argumentsJson).optString("action", "") } catch (_: Exception) { "" }
                when (action) {
                    "get_theme" -> "正在查看配色..."
                    "switch_theme" -> "正在切换主题..."
                    "update_colors" -> "正在调整配色..."
                    "reset_theme" -> "正在恢复默认..."
                    "list", "get" -> "正在查看设置..."
                    else -> "正在调整设置..."
                }
            }
            "websearch" -> "正在搜索互联网..."
            "webfetch" -> "正在读网页..."
            "device_fs" -> "正在看电脑上的文件..."
            "device_exec" -> "正在电脑上执行命令..."
            "agent_devices" -> "正在看有哪些设备..."
            "agent_workers" -> "正在看 Worker 的进展..."
            "agent_spawn" -> "正在派活给电脑..."
            "agent_send" -> "正在给 Worker 传话..."
            "agent_stop" -> "正在结束 Worker..."
            "ask_user" -> "正在问你几个问题..."
            else -> "正在执行操作..."
        }
    }

    /**
     * 在聊天消息列表中插入一条工具执行状态消息（永久保留）。
     * @param toolCallId 工具调用 ID，用于后续更新
     * @param text 显示文本，如"正在创建任务..."
     */
    private fun appendToolStatusMessage(toolCallId: String, text: String) {
        messages = messages + ChatMessage(
            id = "tool_$toolCallId",
            text = text,
            isFromUser = false,
            timestamp = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")),
            isToolMessage = true,
        )
    }

    /**
     * 更新已有的工具状态消息文本（执行完成后改为结果描述）。
     * @param toolCallId 工具调用 ID
     * @param text 新的状态文本
     */
    private fun updateToolStatusMessage(toolCallId: String, text: String) {
        val msgId = "tool_$toolCallId"
        messages = messages.map { if (it.id == msgId) it.copy(text = text, toolDone = true) else it }
    }

    /**
     * 根据工具执行结果从话术池中随机选取一条拟人化文案。
     *
     * 流程：
     * 1. 操作失败 → 从 "fail" 话术池选取
     * 2. 解析 result JSON 提取 name/count 等上下文变量
     * 3. 根据工具名和是否有名字，确定子键（如 create_named / create_generic）
     * 4. 从对应风格 × 子键的话术池中随机选取一条，替换模板变量
     *
     * JSON 解析失败时回退到兜底文案（仍然从话术池选取）。
     */
    private fun toolResultText(toolName: String, argumentsJson: String, result: ToolResult): String {
        // 操作失败：从失败话术池选取
        if (!result.success) {
            return ToolPhrasePool.pick(companionStyle, "fail")
        }

        return try {
            val resultJson = JSONObject(result.data)
            val args = try { JSONObject(argumentsJson) } catch (_: Exception) { JSONObject() }

            // 提取实体类型中文标签
            val entityType = args.optString("entity_type", "")
            val entityLabel = when (entityType) {
                "task" -> "任务"
                "checklist" -> "清单"
                "group" -> "分组"
                "note" -> "笔记"
                else -> ""
            }

            // 从结果 JSON 中提取实体名称（create/update 返回完整实体对象）
            // note 类型用 "note" 键而非 entityType 原值
            val entityObj = resultJson.optJSONObject(if (entityType == "note") "note" else entityType)
            val entityName = entityObj?.optString("name", "")?.takeIf { it.isNotEmpty() }
                ?: entityObj?.optString("title", "")?.takeIf { it.isNotEmpty() }
                ?: ""

            when (toolName) {
                // Super Agent 工具：hub 侧校验失败（设备/agent/cwd/worker 不对）时返回 {"error"}，
                // 用失败话术展示，避免"操作完成"式的误导
                "agent_devices", "agent_workers", "agent_spawn", "agent_send", "agent_stop" -> {
                    if (resultJson.has("error")) {
                        ToolPhrasePool.pick(companionStyle, "fail")
                    } else {
                        when (toolName) {
                            "agent_devices" -> ToolPhrasePool.pick(companionStyle, "agent_devices")
                            "agent_workers" -> ToolPhrasePool.pick(companionStyle, "agent_workers")
                            "agent_spawn" -> ToolPhrasePool.pick(
                                companionStyle,
                                "agent_spawn",
                                mapOf("name" to args.optString("title", "")),
                            )
                            "agent_send" -> ToolPhrasePool.pick(companionStyle, "agent_send")
                            else -> ToolPhrasePool.pick(companionStyle, "agent_stop")
                        }
                    }
                }
                "query" -> {
                    // 统计查询结果数量
                    val count = if (resultJson.has("checklists")) resultJson.getJSONArray("checklists").length()
                        else if (resultJson.has("groups")) resultJson.getJSONArray("groups").length()
                        else if (resultJson.has("tasks")) resultJson.getJSONArray("tasks").length()
                        else 0
                    val subKey = if (count > 0) "query_results" else "query_empty"
                    ToolPhrasePool.pick(companionStyle, subKey, mapOf("count" to count.toString(), "label" to entityLabel))
                }
                "create" -> {
                    val subKey = if (entityName.isNotEmpty()) "create_named" else "create_generic"
                    ToolPhrasePool.pick(companionStyle, subKey, mapOf("name" to entityName))
                }
                "update" -> {
                    val subKey = if (entityName.isNotEmpty()) "update_named" else "update_generic"
                    ToolPhrasePool.pick(companionStyle, subKey, mapOf("name" to entityName))
                }
                "delete" -> ToolPhrasePool.pick(companionStyle, "delete")
                "manage" -> {
                    // manage 工具包含 move、reorder、link、unlink 操作
                    val action = args.optString("action", "")
                    when (action) {
                        "move" -> ToolPhrasePool.pick(companionStyle, "move")
                        "link" -> ToolPhrasePool.pick(companionStyle, "notebook_linked")
                        "unlink" -> ToolPhrasePool.pick(companionStyle, "notebook_linked")
                        else -> ToolPhrasePool.pick(companionStyle, "manage")
                    }
                }
                "memory" -> {
                    // memory 工具通过 scope 区分偏好和事实
                    val scope = args.optString("scope", "fact")
                    if (scope == "preference") ToolPhrasePool.pick(companionStyle, "remember")
                    else ToolPhrasePool.pick(companionStyle, "memory")
                }
                "settings" -> when {
                    resultJson.optBoolean("denied") -> "你没同意，先不改"
                    resultJson.has("error") -> ToolPhrasePool.pick(companionStyle, "fail")
                    args.optString("action") in setOf("list", "get") -> "看好了"
                    args.optString("action") == "set" -> "设置改好了"
                    else -> ToolPhrasePool.pick(companionStyle, "settings")
                }
                "device_fs", "device_exec" -> when {
                    resultJson.optBoolean("denied") -> "你没同意，先不动"
                    resultJson.has("error") -> ToolPhrasePool.pick(companionStyle, "fail")
                    toolName == "device_exec" -> if (resultJson.optBoolean("timed_out")) "命令超时了" else "命令跑完了"
                    args.optString("action") == "write" -> "写好了"
                    else -> "看好了"
                }
                "websearch" -> {
                    // websearch 工具根据搜索结果数量选取话术；没配置搜索服务时直接说明
                    val count = resultJson.optJSONArray("results")?.length() ?: 0
                    val subKey = if (count > 0) "search_results" else "search_empty"
                    if (resultJson.optBoolean("needs_setup")) "联网搜索还没配置"
                    else if (resultJson.has("error")) "搜索出错了"
                    else ToolPhrasePool.pick(companionStyle, subKey, mapOf("count" to count.toString()))
                }
                "webfetch" -> if (resultJson.has("error")) "没读到这个网页" else "读完了"
                "ask_user" -> if (resultJson.optBoolean("cancelled", false)) "先不问了" else "收到你的回答"
                else -> ToolPhrasePool.pick(companionStyle, "create_generic")
            }
        } catch (_: Exception) {
            // JSON 解析失败，用兜底文案（仍从话术池选取通用短语）
            ToolPhrasePool.pick(companionStyle, "create_generic")
        }
    }

    private suspend fun runAgentLoop(provider: ProviderConfig, apiKey: String, model: String) {
        var iteration = 0
        // 收集每次迭代的缓存统计，用于最终汇总
        val iterStats = mutableListOf<Triple<Int, Int, Int>>() // (iteration, hit, miss)
        Log.d(TAG, "[AgentLoop] 开始 iteration=0 msgCount=${messages.size}")
        while (iteration < maxAgentIterations) {
            iteration++
            Log.d(TAG, "[AgentLoop] iteration=$iteration 开始")
            Log.d(TAG, "Agent loop iteration=$iteration provider=${provider.name} model=$model")

            // 构建完整的 API 消息列表：system prompt + 对话历史
            val apiMessages = buildApiMessages()

            // 初始化流式输出状态：记录开始时间、清空累积文本
            val timestamp = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
            streamingMessageTimestamp = timestamp
            streamingAssistantText = "" // 标记"正在流式输出"，UI 据此显示流式气泡
            displayedStreamingText = ""
            streamingActive = true
            // 清空 StringBuilder，准备接收新一轮流式文本
            synchronized(streamingBuilderLock) { streamingBuilder.clear() }

            // 发送流式 SSE 请求，onTextDelta 在 IO 线程被调用
            val result = ChatService.chatStream(
                provider = provider,
                apiKey = apiKey,
                model = model,
                messages = apiMessages,
                currentRoute = currentRoute,
                onTextDelta = { delta ->
                    // 追加到 StringBuilder（O(1) 均摊），替代 O(n) 的字符串拼接
                    synchronized(streamingBuilderLock) { streamingBuilder.append(delta) }
                    // 同步更新 streamingAssistantText，供 runAgentLoop 后续判断是否有文本
                    streamingAssistantText = synchronized(streamingBuilderLock) { streamingBuilder.toString() }
                    // 通知节流协程有新文本到达（CONFLATED 自动丢弃积压信号）
                    streamingThrottleChannel.trySend(Unit)
                },
            )

            if (result.isFailure) {
                // 用户点了「停止」：连接被掐断导致的失败不当成出错，直接抛出取消，由 launchTurn 收尾
                currentCoroutineContext().ensureActive()
                val err = result.exceptionOrNull()?.message ?: "unknown"
                Log.e(TAG, "API 失败: $err")
                endStreaming()
                toolExecutionStatus = null
                appendAssistantMessage("抱歉，出了点问题：$err")
                break
            }

            val response = result.getOrThrow()
            Log.d(TAG, "Response: streamedText=${streamingAssistantText?.take(100)}, toolCalls=${response.toolCalls?.size}")

            // 记录本次迭代的缓存命中统计
            iterStats.add(Triple(iteration, response.cacheHitTokens, response.cacheMissTokens))
            Log.d(TAG, "[CacheStats] iter=$iteration hit=${response.cacheHitTokens} miss=${response.cacheMissTokens}")

            // 情况 1：LLM 请求执行工具
            if (response.toolCalls != null && response.toolCalls.isNotEmpty()) {
                // 将已流式显示的文本固化为一条完整消息（如果有文本的话）
                val streamedText = streamingAssistantText?.trim()
                Log.d(TAG, "[AgentLoop] 有工具调用 → streamedText=${streamedText?.take(60)}, toolCount=${response.toolCalls.size}")
                if (!streamedText.isNullOrEmpty()) {
                    appendAssistantMessage(streamedText, reasoningContent = response.reasoningContent)
                }
                endStreaming()

                // 工具调用后、工具执行前，显示本次迭代的独立缓存统计
                appendIterCacheDebug(iteration, response.cacheHitTokens, response.cacheMissTokens)

                // 追加 assistant tool_calls 到对话历史（含 reasoning_content）
                appendAssistantToolCallsMessage(response.toolCalls, response.reasoningContent)

                // 逐个执行工具，结果回传对话历史
                // 每次工具执行之间插入 delay，让 Compose 有机会重组渲染，
                // 避免所有工具状态消息在同一帧内批量更新、一次性全部弹出
                for (call in response.toolCalls) {
                    Log.d(TAG, "Executing tool: ${call.name} args=${call.arguments.take(200)}")
                    // 在对话中插入一条持久的工具状态消息，让用户看到伙伴在做什么
                    val statusText = toolDisplayName(call.name, call.arguments)
                    toolExecutionStatus = statusText
                    appendToolStatusMessage(call.id, statusText)

                    // 等待一个渲染帧，让用户看到"正在执行..."的状态
                    delay(80)

                    val toolResult = toolExecutor.execute(call.name, call.arguments)
                    Log.d(TAG, "Tool result: success=${toolResult.success} data=${toolResult.data.take(200)}")

                    // 工具执行完成，更新状态消息为结果描述
                    val resultText = toolResultText(call.name, call.arguments, toolResult)
                    updateToolStatusMessage(call.id, resultText)
                    appendToolResultMessage(call.id, toolResult.data)

                    // 等待一个渲染帧，让用户看到"已完成"的状态再继续下一个工具
                    delay(50)
                }
                // 工具执行完毕，清除状态描述
                toolExecutionStatus = null

                // 继续循环，让 LLM 根据工具结果生成下一步响应
                continue
            }

            // 情况 2：LLM 返回纯文本回复（无工具调用）
            val finalText = streamingAssistantText?.trim()
            Log.d(TAG, "[AgentLoop] 纯文本 → finalText=${finalText?.take(60)}, response.text=${response.text?.take(60)}")
            if (!finalText.isNullOrEmpty()) {
                // 使用流式累积的文本（与 UI 显示的完全一致），固化为最终消息
                // 附带 reasoning_content 以满足 DeepSeek 推理模型的要求
                appendAssistantMessage(finalText, reasoningContent = response.reasoningContent)
            } else if (!response.text.isNullOrBlank()) {
                appendAssistantMessage(response.text.trim(), reasoningContent = response.reasoningContent)
            } else {
                appendAssistantMessage("（${companionName} 没有回复内容）")
            }
            endStreaming()
            break
        }

        // 确保迭代结束时流式状态被清除（防止残留的 loading 状态）
        endStreaming()

        // 达到最大迭代次数，安全退出
        if (iteration >= maxAgentIterations) {
            appendAssistantMessage("抱歉，工具调用次数过多，请简化你的请求后重试。")
        }

        // 汇总所有迭代的缓存命中统计
        appendSummaryCacheDebug(iterStats)
    }

    /**
     * 显示单次 agent loop 迭代的缓存命中统计。
     *
     * 在工具调用后、工具执行前插入 UI 消息，让用户看到每次独立 API 请求的缓存效率。
     * 仅当 [CACHE_DEBUG_ENABLED] 为 true 时才显示。
     *
     * @param iter 当前迭代序号（1-based）
     * @param hit 本次请求的缓存命中 token 数
     * @param miss 本次请求的缓存未命中 token 数
     */
    private fun appendIterCacheDebug(iter: Int, hit: Int, miss: Int) {
        if (!CACHE_DEBUG_ENABLED) return
        val total = hit + miss
        if (total <= 0) return
        val rate = hit * 100 / total
        appendCacheDebugMessage("请求$iter: 命中 $hit | 未命中 $miss (${rate}%)")
    }

    /**
     * 显示 agent loop 全部迭代的缓存命中汇总。
     *
     * 如果只有 1 次迭代，只显示该次结果（不重复）。
     * 如果有多次迭代，显示每次的独立命中率 + 累计汇总。
     * 仅当 [CACHE_DEBUG_ENABLED] 为 true 时才显示。
     *
     * @param stats 每次迭代的统计列表，元素为 (iteration, hit, miss)
     */
    private fun appendSummaryCacheDebug(stats: List<Triple<Int, Int, Int>>) {
        if (!CACHE_DEBUG_ENABLED) return
        if (stats.isEmpty()) return
        // 只有一次迭代且已经通过 appendIterCacheDebug 显示过，这里不重复
        if (stats.size == 1) {
            val (_, hit, miss) = stats[0]
            val total = hit + miss
            if (total <= 0) return
            val rate = hit * 100 / total
            appendCacheDebugMessage("缓存命中: $hit | 未命中: $miss (${rate}%)")
            return
        }
        // 多次迭代：逐行显示每次独立命中率，最后显示累加汇总
        val sb = StringBuilder("缓存统计（${stats.size} 次请求）:")
        var sumHit = 0
        var sumMiss = 0
        for ((iter, hit, miss) in stats) {
            val total = hit + miss
            val rate = if (total > 0) hit * 100 / total else 0
            sb.append("\n  请求$iter: $hit/$total (${rate}%)")
            sumHit += hit
            sumMiss += miss
        }
        val sumTotal = sumHit + sumMiss
        val sumRate = if (sumTotal > 0) sumHit * 100 / sumTotal else 0
        sb.append("\n  汇总: $sumHit/$sumTotal (${sumRate}%)")
        appendCacheDebugMessage(sb.toString())
    }

    /**
     * 追加缓存调试信息到 UI 消息列表。
     *
     * 与 [appendAssistantMessage] 不同，此方法只写入 UI 层的 [messages]，
     * 不写入 [conversationHistory]，因此不会影响后续 API 请求的上下文。
     * 用于展示缓存命中率等调试信息，方便验证 DeepSeek Prefix Caching 是否生效。
     *
     * @param text 调试信息文本
     */
    private fun appendCacheDebugMessage(text: String) {
        val now = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
        messages = messages + ChatMessage(
            id = "cache_debug_${System.currentTimeMillis()}",
            text = text,
            isFromUser = false,
            timestamp = now,
            isToolMessage = true,
            toolDone = true,
        )
    }

    /**
     * 安全结束流式输出 —— 先关闭 streamingActive 标志防止节流协程的残留信号
     * 把旧文本重新写回，再清空 builder 和状态变量。
     *
     * 调用顺序是关键：streamingActive=false 必须在前，
     * 确保后续的节流信号一律跳过，不会覆盖紧接着的 null 赋值。
     */
    private fun endStreaming() {
        streamingActive = false
        synchronized(streamingBuilderLock) { streamingBuilder.clear() }
        streamingAssistantText = null
        displayedStreamingText = null
    }

    /**
     * 删除指定消息 —— 从 UI 消息列表和 API 对话历史中移除。
     * 每条消息独立删除，不联动删除关联消息。
     *
     * @param id 要删除的消息 ID
     */
    fun deleteMessage(id: String) {
        val msg = messages.find { it.id == id } ?: return
        // 从 UI 消息列表移除
        messages = messages.filter { it.id != id }
        // 从 API 对话历史中移除对应条目
        // 优先通过 _msg_id 精确匹配（新数据），回退到 role+content 匹配（旧数据兼容）
        val removedByMsgId = conversationHistory.removeAll { entry ->
            entry.optString("_msg_id", "") == id
        }
        if (!removedByMsgId) {
            // 兼容旧数据：没有 _msg_id 时退化为 role+content 匹配
            val role = if (msg.isFromUser) "user" else "assistant"
            val indexToRemove = conversationHistory.indexOfFirst { entry ->
                try {
                    val entryRole = entry.optString("role", "")
                    val entryContent = entry.optString("content", "")
                    if (msg.isFromUser) {
                        // 用户消息在 conversationHistory 中带有时间后缀，用 startsWith 匹配
                        entryRole == role && entryContent.startsWith(msg.text)
                    } else {
                        entryRole == role && entryContent == msg.text
                    }
                } catch (_: Exception) {
                    false
                }
            }
            if (indexToRemove >= 0) {
                conversationHistory.removeAt(indexToRemove)
            }
        }
        requestSave()
    }

    /**
     * 重新生成 AI 回复 —— 删除指定 AI 消息及其之后的所有消息，
     * 截断 API 对话历史，然后重新启动 Agent Loop 生成新回复。
     *
     * @param id 要重新生成的 AI 消息 ID
     */
    fun rerollMessage(id: String) {
        val msg = messages.find { it.id == id } ?: return
        if (msg.isFromUser || msg.isToolMessage) return
        if (isLoading) return

        val provider = currentProvider ?: return
        val key = apiKey ?: return
        val model = modelName ?: return

        // 找到该消息在列表中的位置，删除它及之后的所有消息
        val msgIndex = messages.indexOf(msg)
        if (msgIndex < 0) return

        val removedMessages = messages.subList(msgIndex, messages.size)
        messages = messages.subList(0, msgIndex)

        // 收集被删除消息的 ID 集合
        val removedIds = removedMessages.map { it.id }.toSet()

        // 从 API 对话历史中移除被删除消息对应的条目
        // 优先通过 _msg_id 匹配（新数据），回退到 role+content 匹配（旧数据兼容）
        val newHistory = conversationHistory.toMutableList()
        newHistory.removeAll { entry ->
            val msgId = entry.optString("_msg_id", "")
            msgId in removedIds
        }

        // 对于没有 _msg_id 的旧数据条目，使用 role+content 回退匹配
        for (removed in removedMessages) {
            val role = when {
                removed.isToolMessage -> "tool"
                removed.isFromUser -> "user"
                else -> "assistant"
            }
            val content = removed.text
            val idx = newHistory.indexOfLast { entry ->
                // 只匹配没有 _msg_id 的旧数据条目
                if (entry.optString("_msg_id", "").isNotEmpty()) return@indexOfLast false
                try {
                    val entryRole = entry.optString("role", "")
                    val entryContent = entry.optString("content", "")
                    if (removed.isFromUser) {
                        entryRole == role && entryContent.startsWith(content)
                    } else {
                        entryRole == role && entryContent == content
                    }
                } catch (_: Exception) {
                    false
                }
            }
            if (idx >= 0) {
                newHistory.removeAt(idx)
            }
        }
        conversationHistory.clear()
        conversationHistory.addAll(newHistory)
        requestSave()

        // 重新启动 Agent Loop，让 LLM 重新生成回复
        isLoading = true
        viewModelScope.launch {
            runStoppableAgentLoop(provider, key, model)
            isLoading = false
            // 同 sendMessage，保留 tool 历史不删除
            requestSave()
            // 这一轮结束，把攒着的 Worker 汇报交给伙伴转述
            flushWorkerReports()
        }
    }

    /**
     * 获取指定消息的文本内容，用于复制到剪贴板。
     *
     * @param id 消息 ID
     * @return 消息文本，找不到时返回 null
     */
    fun getMessageText(id: String): String? {
        return messages.find { it.id == id }?.text
    }

    /**
     * 将 AI 文本回复追加到 UI 消息列表和 API 对话历史。
     *
     * @param text AI 回复文本
     * @param reasoningContent 思考模式的思考内容，原样回传到后续请求
     */
    private fun appendAssistantMessage(
        text: String,
        reasoningContent: String? = null,
    ) {
        val now = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
        val newId = UUID.randomUUID().toString()
        Log.d(TAG, "[appendMsg] id=$newId text=${text.take(80)}")
        messages = messages + ChatMessage(
            id = newId,
            text = text,
            isFromUser = false,
            timestamp = now,
        )
        requestSave()
        // 追加到 API 对话历史：思考内容一律回传。不回传会让请求前缀和上次不一致，
        // 缓存命中掉光；思考模式下带工具调用的那一轮还会直接 400
        conversationHistory.add(JSONObject().apply {
            put("role", "assistant")
            put("content", text)
            if (!reasoningContent.isNullOrEmpty()) put("reasoning_content", reasoningContent)
            put("_msg_id", newId)
        })
    }

    /**
     * 将 assistant 的 tool_calls 消息追加到 API 对话历史。
     *
     * OpenAI 格式要求 assistant 消息包含 tool_calls 数组，
     * 格式为：{"role":"assistant", "tool_calls": [{id, type, function:{name, arguments}}]}
     *
     * Anthropic 不认识 tool_calls，发送前由 ChatService.convertToAnthropicFormat 转为 tool_use 块。
     *
     * @param toolCalls        LLM 请求的工具调用列表
     * @param reasoningContent DeepSeek 推理模型的思考内容，必须回传到后续请求
     */
    private fun appendAssistantToolCallsMessage(
        toolCalls: List<ToolCall>,
        reasoningContent: String? = null,
    ) {
        val toolCallsJson = JSONArray()
        for (call in toolCalls) {
            toolCallsJson.put(JSONObject().apply {
                put("id", call.id)
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", call.name)
                    put("arguments", call.arguments)
                })
            })
        }
        conversationHistory.add(JSONObject().apply {
            put("role", "assistant")
            put("content", null)
            put("tool_calls", toolCallsJson)
            // 思考内容一律回传（同 appendAssistantMessage）
            if (!reasoningContent.isNullOrEmpty()) put("reasoning_content", reasoningContent)
            // 用第一个 tool call 的 ID 标记此条目所属的"工具调用组"，便于 rerollMessage 删除
            put("_msg_id", "toolgroup_${toolCalls.firstOrNull()?.id ?: ""}")
        })
    }

    /**
     * 将工具执行结果追加到 API 对话历史。
     *
     * OpenAI 格式：{"role":"tool", "tool_call_id":"...", "content":"..."}
     * Anthropic 只接受 user/assistant 角色，发送前由 ChatService.convertToAnthropicFormat
     * 转为 role=user + tool_result 块。
     *
     * @param toolCallId 对应的 tool call ID，用于关联请求和结果
     * @param result     工具执行的 JSON 结果字符串
     */
    private fun appendToolResultMessage(toolCallId: String, result: String) {
        conversationHistory.add(JSONObject().apply {
            put("role", "tool")
            put("tool_call_id", toolCallId)
            put("content", result)
            // 用 tool_$callId 标记，与 ChatMessage(id="tool_$callId") 对应
            put("_msg_id", "tool_$toolCallId")
        })
    }

    /** 用户点「停止」：结束当前这一轮（发送 / 重新生成 / 转述汇报都算）。 */
    fun stopTurn() {
        turnJob?.cancel()
    }

    /**
     * 跑一轮 Agent Loop，并让输入框的「停止」能打断它。
     *
     * 这一轮放进单独的协程，停止只取消它本身，调用方照常往下收尾。
     *
     * @return true 表示正常跑完；false 表示被用户停止了
     */
    private suspend fun runStoppableAgentLoop(provider: ProviderConfig, apiKey: String, model: String): Boolean {
        val job = viewModelScope.launch { runAgentLoop(provider, apiKey, model) }
        turnJob = job
        job.join()
        turnJob = null
        if (!job.isCancelled) return true
        settleStoppedTurn()
        return false
    }

    /**
     * 一轮被停止后的收尾：已经流出来的文字留成正式消息；带 tool_calls 的那条 assistant
     * 后面没拿到结果的工具补一条「已停止」结果（缺结果下一次请求会 400），状态行也改成「已停止」；
     * 正挂着的提问一并撤掉。发到电脑上的命令手机不再等，电脑上的进程不追杀。
     */
    private fun settleStoppedTurn() {
        val partial = streamingAssistantText?.trim()
        endStreaming()
        toolExecutionStatus = null
        if (AskUserBroker.pending.value != null) AskUserBroker.cancel()
        val callIdx = conversationHistory.indexOfLast { it.optString("role") == "assistant" && it.has("tool_calls") }
        if (callIdx >= 0) {
            val answered = conversationHistory.drop(callIdx + 1).map { it.optString("tool_call_id") }.toSet()
            val calls = conversationHistory[callIdx].getJSONArray("tool_calls")
            for (i in 0 until calls.length()) {
                val id = calls.getJSONObject(i).getString("id")
                if (id in answered) continue
                appendToolResultMessage(id, JSONObject().put("success", false).put("error", "用户点了停止，这个操作没有完成").toString())
                updateToolStatusMessage(id, "已停止")
            }
        }
        if (!partial.isNullOrEmpty()) appendAssistantMessage(partial)
        requestSave()
    }


    /**
     * 构建发送给 LLM API 的完整消息列表。
     *
     * 结构（适配 DeepSeek Prefix Caching）：
     * 1. system 消息（系统提示词 + 用户偏好）—— 稳定前缀，可被缓存
     * 2. conversationHistory 中经 [applyContextWindow] 切片后的消息（user / assistant / tool）
     *    —— 若用户通过 `/隐藏` 命令排除了最早若干轮，那些轮次不会出现在此处，
     *       以控制上下文 token 量；切片以 user 消息为锚点，保证 tool_calls ↔ tool_result
     *       配对完整，不会被切断。
     *
     * @return 完整的 API 消息列表，每个元素是 JSONObject
     */
    private fun buildApiMessages(): List<JSONObject> {
        val apiMessages = mutableListOf<JSONObject>()

        // 系统提示词（稳定前缀）：人设 + 回复格式 + 用户偏好记录 + 用户记忆
        // 不包含当前时间等可变内容，确保前缀在连续请求间完全一致，命中 DeepSeek 缓存
        val stableContent = buildString {
            // 人设提示词
            append(promptPersona)
            // 回复格式提示词（独立段落，紧跟人设之后）
            if (promptFormat.isNotBlank()) {
                append("\n\n")
                append(promptFormat)
            }
            // 注入用户偏好记录（AI 通过 remember 工具和 UI 手动添加的偏好）
            // 按 id 排序后再遍历，保证每次请求生成的提示词文本完全一致，命中 API Prefix Caching
            if (userPreferences.length() > 0) {
                append("\n\n---\n用户偏好记录（必须始终遵守）：")
                val prefCategoryLabels = mapOf(
                    "style" to "风格", "behavior" to "行为",
                    "format" to "格式", "other" to "其他",
                )
                // 按 id 排序确保前缀稳定（JSONArray 的插入顺序不一定稳定）
                val sortedPrefs = (0 until userPreferences.length())
                    .map { userPreferences.getJSONObject(it) }
                    .sortedBy { it.optString("id", "") }
                for (pref in sortedPrefs) {
                    val label = prefCategoryLabels[pref.optString("category", "other")] ?: "其他"
                    append("\n- [$label] ${pref.getString("content")}")
                }
            }
            // 注入用户记忆（AI 通过 memory 工具主动记录的关于用户的事实性信息）
            // 同样按 id 排序，保证前缀稳定
            if (userMemories.length() > 0) {
                val memoryCategoryLabels = MemoryTool.categoryLabels
                append("\n\n---\n关于用户的记忆（${companionName}的笔记本）：")
                val sortedMemories = (0 until userMemories.length())
                    .map { userMemories.getJSONObject(it) }
                    .sortedBy { it.optString("id", "") }
                for (mem in sortedMemories) {
                    val label = memoryCategoryLabels[mem.optString("category", "other")] ?: "其他"
                    append("\n- [$label] ${mem.getString("content")}")
                }
            }
            // 注入表情包标签列表，让 AI 知道可以在回复中使用哪些表情
            append(buildStickerPrompt())
            // 追加固定的 Router 说明（放在稳定前缀末尾、纯静态文本）
            append("\n\n")
            append(PromptDefaults.AGENT_ROUTER)
        }
        apiMessages.add(JSONObject().apply {
            put("role", "system")
            put("content", stableContent)
        })

        // 追加对话历史（经上下文窗口切片），移除内部标记字段 _msg_id
        // _msg_id 不影响 API 请求内容，移除后保证缓存前缀稳定，且仅用于 deleteMessage/rerollMessage 定位
        for (entry in applyContextWindow(conversationHistory)) {
            val cleaned = JSONObject(entry.toString())
            cleaned.remove("_msg_id")
            apiMessages.add(cleaned)
        }

        return apiMessages
    }

    /**
     * 按当前对话的 [hiddenTurns] 对 API 对话历史切片，返回实际应发给 LLM 的子区间。
     *
     * 一轮 = 一个 role=="user" 条目 + 其后所有 assistant/tool 条目（直到下个 user）。
     * 隐藏最早 [hiddenTurns] 轮 = 从倒数第 (totalTurns - hiddenTurns) 个 user 条目开始保留。
     * 以 user 为锚点切片，保证 tool_calls ↔ tool_result 配对永不被切断（切断会导致 API 400）。
     *
     * 注意：本函数处理的是发给 API 的 conversationHistory；
     * 与 UI 侧 [grayedOutBeforeIndex]（处理 messages 变灰）逻辑保持一致。
     *
     * @param history 完整的 conversationHistory
     * @return 经窗口过滤后的子列表（不复制，subList 视图）
     */
    private fun applyContextWindow(history: List<JSONObject>): List<JSONObject> {
        if (hiddenTurns <= 0) return history
        // 找出所有 user 条目的索引（轮的起点）
        val userIdx = history.indices.filter { history[it].optString("role") == "user" }
        if (userIdx.size <= hiddenTurns) {
            // 极端：隐藏数 >= 总轮数。至少保留最后一轮，避免发空 history 导致 API 报错
            if (userIdx.isEmpty()) return history
            return history.subList(userIdx.last(), history.size)
        }
        // 从第 hiddenTurns 个 user（0-based）开始保留，即跳过最早 hiddenTurns 轮
        val start = userIdx[hiddenTurns]
        return history.subList(start, history.size)
    }

    /**
     * 执行斜杠命令（`/隐藏` `/显示`）。纯本地操作，不进入 Agent Loop、不调用 API。
     *
     * 结果以工具状态消息（[ChatMessage.isToolMessage] = true）形式回显在聊天列表里，
     * 复用 [ToolMessageRow] 的简洁样式；这类回显消息只进 UI（不进 conversationHistory，
     * 不计 token）。
     *
     * @param cmd 已解析的命令（调用方已排除 [SlashCommand.NotACommand]）
     */
    private fun executeSlashCommand(cmd: SlashCommand) {
        when (cmd) {
            is SlashCommand.Hide -> when {
                // all：一键隐藏到仅剩最近 1 轮（避免发空 history 让 API 报错）
                cmd.all -> {
                    val total = totalConversationTurns()
                    val maxHide = (total - 1).coerceAtLeast(0)
                    hiddenTurns = maxHide
                    persistHiddenTurns()
                    appendCommandStatus(
                        if (total == 0) "当前还没有对话内容"
                        else "已隐藏全部较早对话，仅保留最近 1 轮（共 $total 轮）"
                    )
                }
                // 无参数：仅回显当前状态
                cmd.n == null -> appendCommandStatus(currentContextStatus())
                // 数字：累加隐藏，但至少保留 1 轮
                else -> {
                    val total = totalConversationTurns()
                    val maxHide = (total - 1).coerceAtLeast(0)
                    hiddenTurns = (hiddenTurns + cmd.n).coerceAtMost(maxHide)
                    persistHiddenTurns()
                    val remain = (total - hiddenTurns).coerceAtLeast(0)
                    appendCommandStatus(
                        if (total == 0) "当前还没有对话内容"
                        else "已隐藏最早 $hiddenTurns 轮，还剩 $remain 轮会发给 $companionName（共 $total 轮）"
                    )
                }
            }
            is SlashCommand.Show -> when {
                // all：一键恢复全部已隐藏对话
                cmd.all -> {
                    hiddenTurns = 0
                    persistHiddenTurns()
                    val total = totalConversationTurns()
                    appendCommandStatus("已恢复全部对话（共 $total 轮）")
                }
                // 无参数：仅回显当前状态
                cmd.n == null -> appendCommandStatus(currentContextStatus())
                // 数字：累减放出，下限 0（0 即完全解开）
                else -> {
                    hiddenTurns = (hiddenTurns - cmd.n).coerceAtLeast(0)
                    persistHiddenTurns()
                    val total = totalConversationTurns()
                    appendCommandStatus(
                        if (hiddenTurns == 0) "已恢复全部对话（共 $total 轮）"
                        else "已恢复，当前仍隐藏 $hiddenTurns 轮（共 $total 轮）"
                    )
                }
            }
            SlashCommand.NotACommand -> {
                // 不会到达此处（调用方已过滤），兜底忽略
            }
        }
    }

    /** 统计 conversationHistory 中的总轮数（以 role=="user" 条目计） */
    private fun totalConversationTurns(): Int =
        conversationHistory.count { it.optString("role") == "user" }

    /** 生成当前上下文隐藏状态的描述文本，用于无参数命令（/隐藏 /显示）回显 */
    private fun currentContextStatus(): String {
        val total = totalConversationTurns()
        return if (hiddenTurns == 0) "当前未隐藏任何对话（共 $total 轮）"
        else "当前隐藏最早 $hiddenTurns 轮对话（共 $total 轮），输入 /显示 N 可恢复"
    }

    /**
     * 把命令回显作为一条工具状态消息加入 UI 列表（不进 conversationHistory、不计 token）。
     * 复用工具状态行样式（箭头 + 小字描述），与工具执行反馈视觉一致。
     */
    private fun appendCommandStatus(text: String) {
        messages = messages + ChatMessage(
            id = "cmd_${UUID.randomUUID()}",
            text = text,
            isFromUser = false,
            timestamp = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")),
            isToolMessage = true,
            toolDone = true,
        )
    }

    /**
     * 从 settings 表读取指定对话的隐藏轮数（suspend，内部切 IO 线程）。
     * @param convId 对话 ID；null 或空则返回 0
     */
    private suspend fun loadHiddenTurns(convId: String?): Int {
        if (convId.isNullOrEmpty()) return 0
        return withContext(Dispatchers.IO) {
            try {
                core.getSetting("ctx_hidden:$convId")?.toIntOrNull() ?: 0
            } catch (_: Exception) { 0 }
        }
    }

    /**
     * 持久化当前对话的隐藏轮数到 settings 表（每对话独立 key）。
     * 在 IO 协程异步写入；值为 0 时写入 "0" 以覆盖旧值（等效于"解开"）。
     * 无 [currentConversationId] 时跳过（新对话尚未建立，等首次发送建立后再持久化）。
     */
    private fun persistHiddenTurns() {
        val id = currentConversationId ?: return
        val value = hiddenTurns.toString()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                core.setSetting("ctx_hidden:$id", value)
            } catch (e: Exception) {
                Log.e(TAG, "persistHiddenTurns 失败", e)
            }
        }
    }


    companion object {
        /**
         * 缓存调试信息开关。
         * true: 在对话中显示每次 API 请求的缓存命中/未命中统计（开发/调试用）
         * false: 不显示任何缓存调试信息（Release 构建必须设为 false）
         */
        private const val CACHE_DEBUG_ENABLED = false

        /**
         * ViewModel 工厂 —— 从 Application 获取 NionCore 单例注入 ViewModel。
         */
        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
                val app = checkNotNull(extras[APPLICATION_KEY]) {
                    "CompanionViewModel requires Application in CreationExtras"
                }
                return CompanionViewModel(app.core(), app) as T
            }
        }
    }
}

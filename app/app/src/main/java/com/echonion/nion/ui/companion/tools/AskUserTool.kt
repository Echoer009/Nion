package com.echonion.nion.ui.companion.tools

import com.echonion.nion.agent.AskAnswer
import com.echonion.nion.agent.AskOption
import com.echonion.nion.agent.AskQuestion
import com.echonion.nion.ui.companion.AskState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import uniffi.nion_core.NionCore

/**
 * 一次挂起中的伙伴提问。
 *
 * [deferred] 是工具协程等待回答的挂起点；UI 直接渲染 [state]（选题、翻页、提交），
 * 用户提交或关闭侧栏时由 [AskUserBroker] 完成它。
 *
 * @param questions 这次要问的题目列表
 * @param state 交互状态（当前题、已选项、自定义文字），工具返回与输入框共用同一份
 * @param deferred 回答的挂起点
 */
class PendingCompanionAsk(
    val questions: List<AskQuestion>,
    val state: AskState,
    internal val deferred: CompletableDeferred<List<AskAnswer>>,
)

/**
 * 伙伴 ask_user 的中转站 —— 工具协程与 UI 之间唯一的交接点。
 *
 * 工具执行时调用 [ask] 挂起，等 UI 侧调用 [answer]；用户关闭侧栏时调用 [cancel]，
 * 工具收到空列表并按取消处理。同一时刻只会有一个待回答的提问。
 */
object AskUserBroker {

    /** 待回答的提问，null 表示当前没有提问；UI 观察它以展开/收起输入框内的提问区 */
    private val _pending = MutableStateFlow<PendingCompanionAsk?>(null)
    val pending: StateFlow<PendingCompanionAsk?> = _pending.asStateFlow()

    /**
     * 发起一次提问并挂起，直到用户提交或取消。
     *
     * @param questions 要问的题目
     * @return 用户提交的回答；取消/协程被取消时返回空列表
     */
    suspend fun ask(questions: List<AskQuestion>): List<AskAnswer> {
        // 上一问还没人回答就被新一问顶掉：按取消处理，避免工具永远挂着
        _pending.value?.deferred?.complete(emptyList())
        val deferred = CompletableDeferred<List<AskAnswer>>()
        _pending.value = PendingCompanionAsk(questions, AskState(questions), deferred)
        return try {
            deferred.await()
        } finally {
            // 协程被取消（如 ViewModel 销毁）时也要收起提问区
            if (_pending.value?.deferred === deferred) _pending.value = null
        }
    }

    /**
     * 提交回答。没有待回答的提问时什么都不做。
     *
     * @param answers 完整回答列表
     */
    fun answer(answers: List<AskAnswer>) {
        val current = _pending.value ?: return
        _pending.value = null
        current.deferred.complete(answers)
    }

    /** 取消当前提问，工具会收到空答案列表（对外表现为 cancelled） */
    fun cancel() {
        answer(emptyList())
    }
}

/**
 * 向用户提问的工具 —— 需要用户在几个选项里做决定、或缺少关键信息时调用。
 *
 * 执行时挂起等待用户回答：问题显示在输入框上方，用户可以直接点选项或打字回答。
 * 参数与返回结构对齐 omp 的 ask_user。
 */
object AskUserTool : Tool {

    /** 工具名 */
    override val name: String = "ask_user"

    /** 工具描述：说明何时该用、可以一次问多题、以及不许拿它闲聊 */
    override val description: String = """
        向用户提问，等用户回答后再继续。
        什么时候用：需要用户在几个方案/选项中做决定，或缺少继续做事的关键信息（比如时间、目标、偏好）时。
        一次可以问多个问题：把相关的问题放进 questions 数组，用户会逐题作答；每题的选项建议控制在 2~4 个，并把最可能的选择标成推荐。
        纯文字问题（不需要选项）可以不传 options，用户会直接在输入框里打字回答。
        不要用这个工具闲聊、确认寒暄或询问已经知道的信息；能用普通回复说清楚的就直接回复。
    """.trimIndent()

    /** 只读交互，不修改任何数据 */
    override val affectsData: Set<DataType> = emptySet()

    /**
     * 参数 Schema：questions 数组，每题含 id / question / options / multi / recommended。
     */
    override fun parametersSchema(): JSONObject = JSONObject().apply {
        put("type", "object")
        put("properties", JSONObject().apply {
            put("questions", JSONObject().apply {
                put("type", "array")
                put("description", "要问用户的题目列表，可以一次问多题")
                put("items", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("id", JSONObject().apply {
                            put("type", "string")
                            put("description", "题目标识，回传答案时原样带回")
                        })
                        put("question", JSONObject().apply {
                            put("type", "string")
                            put("description", "问题文字")
                        })
                        put("options", JSONObject().apply {
                            put("type", "array")
                            put("description", "可选项；不传表示纯文字题，用户直接打字回答")
                            put("items", JSONObject().apply {
                                put("type", "object")
                                put("properties", JSONObject().apply {
                                    put("label", JSONObject().apply {
                                        put("type", "string")
                                        put("description", "选项文字")
                                    })
                                    put("description", JSONObject().apply {
                                        put("type", "string")
                                        put("description", "选项补充说明，可不传")
                                    })
                                })
                                put("required", JSONArray().put("label"))
                            })
                        })
                        put("multi", JSONObject().apply {
                            put("type", "boolean")
                            put("description", "是否多选，默认单选")
                        })
                        put("recommended", JSONObject().apply {
                            put("type", "integer")
                            put("description", "推荐选项的下标（从 0 开始）")
                        })
                    })
                    put("required", JSONArray().put("id").put("question"))
                })
            })
        })
        put("required", JSONArray().put("questions"))
    }

    /**
     * 执行：解析题目 → 挂起等回答 → 把回答序列化回模型。
     *
     * @param params 已校验的参数
     * @param core NionCore 单例（本工具不读写数据库）
     * @return `{"answers":[...]}`；用户取消时是 `{"answers":[],"cancelled":true}`
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String {
        val answers = AskUserBroker.ask(parseQuestions(params))
        return JSONObject().apply {
            if (answers.isEmpty()) {
                put("answers", JSONArray())
                put("cancelled", true)
            } else {
                put("answers", JSONArray().apply {
                    for (answer in answers) {
                        put(JSONObject().apply {
                            put("id", answer.id)
                            put("selected", JSONArray().apply { answer.selected.forEach { put(it) } })
                            put("custom", answer.custom ?: JSONObject.NULL)
                        })
                    }
                })
            }
        }.toString()
    }

    /**
     * 把参数里的 questions 数组转成 [AskQuestion] 列表。
     *
     * @param params 工具参数
     * @return 题目列表
     */
    private fun parseQuestions(params: JSONObject): List<AskQuestion> {
        val array = params.getJSONArray("questions")
        return (0 until array.length()).map { index ->
            val question = array.getJSONObject(index)
            val optionsArray = question.optJSONArray("options")
            val options = if (optionsArray == null) {
                emptyList()
            } else {
                (0 until optionsArray.length()).map { optionIndex ->
                    val option = optionsArray.getJSONObject(optionIndex)
                    AskOption(
                        label = option.getString("label"),
                        description = if (option.isNull("description")) null
                        else option.optString("description").ifEmpty { null },
                    )
                }
            }
            AskQuestion(
                id = question.getString("id"),
                question = question.getString("question"),
                options = options,
                multi = question.optBoolean("multi", false),
                recommended = if (question.has("recommended")) question.getInt("recommended") else null,
            )
        }
    }
}

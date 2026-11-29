package Shirakawa.LocalCueWord.llm

import java.io.File
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

// ───────────────────────── 问候语（随时间、语言变化） ─────────────────────────

class GreetingText(val headline: String, val subline: String)

object Greeting {
    private class Pack(
        val weekend: String,
        val night: String,
        val morning: String,
        val noon: String,
        val afternoon: String,
        val evening: String,
        val asks: List<String>
    )

    private val ZH = Pack(
        "周末好！", "夜深了", "早上好", "中午好", "下午好", "晚上好",
        listOf("需要我为你寻找什么 tag？", "想找哪类模型或 tag？", "今天想搜点什么 tag？")
    )
    private val EN = Pack(
        "Happy weekend!", "Still up?", "Good morning", "Good afternoon", "Good afternoon", "Good evening",
        listOf("What tag can I look for?", "Which model or tag are you after?", "What shall we search for today?")
    )
    private val JA = Pack(
        "良い週末を！", "夜更かしですね", "おはようございます", "こんにちは", "こんにちは", "こんばんは",
        listOf("どのタグをお探しですか？", "どんなモデルやタグを探しますか？")
    )
    private val KO = Pack(
        "즐거운 주말이에요!", "늦은 시간이네요", "좋은 아침이에요", "점심 시간이네요", "좋은 오후예요", "좋은 저녁이에요",
        listOf("어떤 태그를 찾아 드릴까요?", "어떤 모델이나 태그를 찾으세요?")
    )

    private val ZH_HANT = Pack(
        "週末愉快！", "夜深了", "早安", "午安", "午安", "晚上好",
        listOf("需要我為你尋找什麼 tag？", "想找哪類模型或 tag？", "今天想搜點什麼 tag？")
    )
    private val RU = Pack(
        "Хороших выходных!", "Ещё не спите?", "Доброе утро", "Добрый день", "Добрый день", "Добрый вечер",
        listOf("Какой тег поискать?", "Какую модель или тег ищем?", "Что поищем сегодня?")
    )

    /** lang 可以是 "zh"、"zh-TW"、"zh-Hant-TW"、"ru" 等语言标签。 */
    private fun pack(lang: String): Pack = when (lang.lowercase().take(2)) {
        "zh" -> {
            val l = lang.lowercase()
            if (l.contains("hant") || l.endsWith("-tw") || l.endsWith("-hk") || l.endsWith("-mo")) ZH_HANT else ZH
        }
        "ru" -> RU
        "ja" -> JA
        "ko" -> KO
        else -> EN
    }

    /**
     * 周末优先显示“周末好”；工作日按时段。副标题按日期轮换，同一天内保持不变，不会每次重组都跳。
     */
    fun compute(now: LocalDateTime, lang: String): GreetingText {
        val p = pack(lang)
        val weekend = now.dayOfWeek == DayOfWeek.SATURDAY || now.dayOfWeek == DayOfWeek.SUNDAY
        val h = now.hour
        val head = when {
            weekend -> p.weekend
            h < 5 -> p.night
            h < 11 -> p.morning
            h < 13 -> p.noon
            h < 18 -> p.afternoon
            else -> p.evening
        }
        val ask = p.asks[now.dayOfYear % p.asks.size]
        return GreetingText(head, ask)
    }
}

// ───────────────────────── 时间工具 ─────────────────────────

class CurrentTimeTool(
    private val clock: () -> ZonedDateTime = { ZonedDateTime.now(ZoneId.systemDefault()) },
    private val locale: () -> Locale = { Locale.getDefault() }
) : AgentTool {
    override val name = "current_time"
    override val description = "查询当前日期、星期和时间。无参数，Action Input 写 {}"

    override fun run(args: Map<String, Any?>): String {
        val now = clock()
        val loc = locale()
        val date = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd EEEE HH:mm", loc))
        return "$date（${now.zone.id} ${now.offset.id}）"
    }
}

// ───────────────────────── 本地轻量助手 ─────────────────────────

/**
 * 不需要大模型的“轻量本地助手”：用关键词判断意图，然后以 ReAct 的格式调用工具，
 * 所以对话页的卡片、工具、最大轮数等机制和 API 模式完全一样。
 * 它能做：查时间、按标签搜 GGUF 模型、看仓库文件、看本地模型、反推图片。
 * 听不懂的会直接说明自己会什么，不会瞎编。
 */
class LocalLiteEngine : LlmEngine {
    override val name = "本地轻量助手"
    override val isAvailable = true
    override fun load(modelFile: File): Result<Unit> = Result.success(Unit)
    override fun unload() = Unit

    override fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean
    ): Result<Unit> = runCatching {
        val reply = respond(messages)
        reply.chunked(24).forEach { if (!isCancelled()) onToken(it) }
    }

    fun respond(messages: List<ChatMessage>): String {
        val last = messages.lastOrNull() ?: return finalText(HELP)
        if (last.role == ChatRole.USER && last.content.startsWith("Observation:")) {
            val obs = last.content.removePrefix("Observation:").trim()
            val prevAction = messages.dropLast(1).lastOrNull { it.role == ChatRole.ASSISTANT }?.content.orEmpty()
            val tool = Regex("Action:\\s*([A-Za-z_]+)").find(prevAction)?.groupValues?.get(1)
            return finalText(summarize(tool, obs))
        }
        return routeIntent(last.content.trim())
    }

    private fun summarize(tool: String?, obs: String): String = when (tool) {
        "current_time" -> "现在是 $obs"
        "search_models" -> "按你的条件找到这些 GGUF 模型：\n$obs\n\n想下载的话去【模型】页；也可以说“看看 作者/仓库 的文件”，我帮你看有哪些量化版本。"
        "list_model_files" -> "这个仓库的文件：\n$obs"
        "list_local_models" -> "本地已有的模型：\n$obs"
        "tag_image" -> "反推结果：\n$obs"
        else -> obs
    }

    private fun routeIntent(text: String): String {
        val t = text.lowercase()
        if (t.isEmpty()) return finalText(HELP)

        val repo = REPO_REGEX.find(text)?.value
        if (repo != null && FILE_WORDS.any { t.contains(it) }) {
            return call("用户想看 $repo 的文件", "list_model_files", """{"repo":${jsonStr(repo)}}""")
        }
        if (IMAGE_WORDS.any { t.contains(it) }) {
            return call("用户想反推图片的 tag", "tag_image", "{}")
        }
        if (LOCAL_WORDS.any { t.contains(it) } && MODEL_WORDS.any { t.contains(it) }) {
            return call("用户想看本地已有的模型", "list_local_models", "{}")
        }
        val wantsSearch = SEARCH_WORDS.any { t.contains(it) }
        if (!wantsSearch && TIME_WORDS.any { t.contains(it) }) {
            return call("用户想知道现在的时间", "current_time", "{}")
        }
        if (wantsSearch) {
            val tokens = Regex("[a-z0-9][a-z0-9._-]*").findAll(t).map { it.value }.filter { it !in STOP_WORDS && it.length >= 2 }.toList()
            val tags = tokens.filter { it in HfApi.SUGGESTED_TAGS }.distinct()
            val query = tokens.filter { it !in tags }.joinToString(" ")
            val sort = when {
                listOf("最新", "recent", "newest", "latest").any { t.contains(it) } -> "recent"
                listOf("点赞", "likes", "最受欢迎").any { t.contains(it) } -> "likes"
                else -> "downloads"
            }
            val args = buildString {
                append("{\"tags\":[").append(tags.joinToString(",") { jsonStr(it) }).append("]")
                if (query.isNotEmpty()) append(",\"query\":").append(jsonStr(query))
                append(",\"sort\":").append(jsonStr(sort)).append('}')
            }
            return call("用户想按标签/关键词找 GGUF 模型", "search_models", args)
        }
        if (TIME_WORDS.any { t.contains(it) }) {
            return call("用户想知道现在的时间", "current_time", "{}")
        }
        return finalText(HELP)
    }

    private fun call(thought: String, tool: String, args: String) =
        "Thought: $thought\nAction: $tool\nAction Input: $args"

    private fun finalText(text: String) = "Final Answer: $text"

    private fun jsonStr(s: String) = OpenAiCompatEngine.jsonString(s)

    companion object {
        const val HELP = "我是本地轻量助手，不用联网大模型也能帮你：\n" +
            "• 搜模型：“搜索 qwen3 标签的 GGUF 模型”\n" +
            "• 看文件：“看看 作者/仓库 的文件”\n" +
            "• 本地模型：“我本地有哪些模型”\n" +
            "• 反推图片：点输入框左边的图片按钮选一张图，再说“反推”\n" +
            "• 查时间：“现在几点”\n" +
            "想聊更复杂的话，切到上面的 API 模式。"

        private val REPO_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9._-]*/[A-Za-z0-9][A-Za-z0-9._-]*")
        private val FILE_WORDS = listOf("文件", "file", "量化", "quant", "版本")
        private val IMAGE_WORDS = listOf("反推", "识别图", "这张图", "图片", "图像", "image", "interrogate")
        private val LOCAL_WORDS = listOf("本地", "已有", "已下载", "我的", "downloaded", "local", "installed")
        private val MODEL_WORDS = listOf("模型", "model", "gguf")
        private val SEARCH_WORDS = listOf("搜", "找", "search", "find", "推荐", "tag", "标签", "gguf", "模型")
        private val TIME_WORDS = listOf("几点", "时间", "日期", "几号", "星期", "今天", "现在", "time", "date", "today")
        private val STOP_WORDS = setOf("search", "find", "gguf", "model", "models", "tag", "tags", "the", "for", "of", "with", "and", "me", "a", "an", "to", "recent", "newest", "latest", "likes")
    }
}

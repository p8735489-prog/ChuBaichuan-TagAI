package Shirakawa.LocalCueWord

import Shirakawa.LocalCueWord.llm.I18n
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 一条用户自定义的系统提示词。可以有很多条，随时切换。 */
data class PromptPreset(val id: String, val name: String, val text: String)

/** 提示词预设的存取：保存在 llm_prefs，首次使用时放入两条默认预设（用户可改、可删）。 */
object PromptStore {
    private fun sp(c: Context) = c.getSharedPreferences("llm_prefs", Context.MODE_PRIVATE)

    private fun defaults(): List<PromptPreset> = listOf(
        PromptPreset(
            "default-chat",
            I18n.pick("标签助手（聊天）", "Tag helper (chat)"),
            I18n.pick(
                "你是 AI 绘画的标签助手，说话自然、友好，像和朋友聊天一样。用户可以问标签的含义、怎么写提示词、怎么调整画面效果，你正常交流、给出有用的建议，回答简短清楚。用户要你整理或扩写标签时，直接给出英文标签（英文逗号分隔），需要时用一句话说明改了什么。用户发图片时，会附带识别出的标签，你可以直接基于它们交流。",
                "You are a friendly tag helper for AI art, chatting naturally like a friend. Users may ask what a tag means, how to write prompts, or how to tweak an image; answer helpfully and briefly. When asked to tidy or expand tags, give English tags (comma-separated) and add a one-line note if useful. When an image is sent, its recognised tags are attached; use them naturally."
            )
        ),
        PromptPreset(
            "default-clean",
            I18n.pick("整理标签", "Clean up tags"),
            I18n.pick(
                "你是 AI 绘画的标签整理助手。用户会给出图片识别出的标签或一段描述。请整理成英文标签：用英文逗号分隔，去重，按重要程度排序，只输出标签本身：不要开场白、不要解释、不要总结、不要加标题或编号。",
                "You are a tag-cleaning assistant for AI art. The user gives tags recognised from an image or a short description. Reply with English tags only, comma-separated, deduplicated and ordered by importance. Output the tags only: no preamble, no explanation, no summary, no headings."
            )
        ),
        PromptPreset(
            "default-expand",
            I18n.pick("扩写标签", "Expand tags"),
            I18n.pick(
                "你是 AI 绘画的提示词扩写助手。根据用户给的标签，补充服饰、姿势、表情、光影、背景和画质等细节，输出英文标签，用英文逗号分隔，只输出标签本身：不要开场白、不要解释、不要总结。",
                "You are a prompt-expansion assistant for AI art. Based on the user's tags, add details about clothing, pose, expression, lighting, background and quality. Reply with English tags only, comma-separated. Output the tags only: no preamble, no explanation, no summary, no headings."
            )
        )
    )

    /** 提示词升级：旧版默认预设过于“工具化”。把没被用户自定义的默认项换成新版，并加入“聊天”预设。 */
    private fun migrate(c: Context) {
        if (sp(c).getInt("prompt_ver", 0) >= 2) return
        sp(c).edit().putInt("prompt_ver", 2).apply()
        val raw = sp(c).getString("prompt_presets", null) ?: return
        val old = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { val o = arr.getJSONObject(it); PromptPreset(o.getString("id"), o.getString("name"), o.getString("text")) }
        }.getOrNull() ?: return
        val fresh = defaults().associateBy { it.id }
        val merged = old.map { fresh[it.id] ?: it }.toMutableList()
        fresh["default-chat"]?.let { chat -> if (merged.none { it.id == chat.id }) merged.add(0, chat) }
        save(c, merged)
        setActive(c, "default-chat")
    }

    fun list(c: Context): List<PromptPreset> {
        migrate(c)
        val raw = sp(c).getString("prompt_presets", null)
        if (raw != null) {
            val parsed = runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).map {
                    val o = arr.getJSONObject(it)
                    PromptPreset(o.getString("id"), o.getString("name"), o.getString("text"))
                }
            }.getOrNull()
            if (!parsed.isNullOrEmpty()) return parsed
        }
        return defaults().also { save(c, it) }
    }

    fun save(c: Context, items: List<PromptPreset>) {
        val arr = JSONArray()
        items.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("text", it.text)) }
        sp(c).edit().putString("prompt_presets", arr.toString()).apply()
    }

    fun activeId(c: Context): String = sp(c).getString("prompt_active", null) ?: list(c).first().id

    fun setActive(c: Context, id: String) = sp(c).edit().putString("prompt_active", id).apply()

    fun activeText(c: Context): String {
        val items = list(c)
        return (items.firstOrNull { it.id == activeId(c) } ?: items.first()).text
    }

    fun upsert(c: Context, item: PromptPreset) {
        val items = list(c)
        save(c, if (items.any { it.id == item.id }) items.map { if (it.id == item.id) item else it } else items + item)
    }

    fun newId(): String = UUID.randomUUID().toString()

    /** 至少保留一条。 */
    fun delete(c: Context, id: String) {
        val items = list(c)
        if (items.size <= 1) return
        save(c, items.filterNot { it.id == id })
        if (activeId(c) == id) setActive(c, list(c).first().id)
    }
}

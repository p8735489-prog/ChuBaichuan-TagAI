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

    fun list(c: Context): List<PromptPreset> {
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

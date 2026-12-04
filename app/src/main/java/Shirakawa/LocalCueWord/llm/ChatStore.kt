package Shirakawa.LocalCueWord.llm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 一条已保存对话的摘要（列表用）。 */
data class SavedChat(val id: String, val title: String, val updatedAt: Long, val count: Int, val pinned: Boolean = false, val renamed: Boolean = false)

/** 把每段对话存成 filesDir/chats/<id>.json，重启后仍可在“历史对话”里找到并继续。 */
object ChatStore {
    private fun dir(c: Context) = File(c.filesDir, "chats").apply { mkdirs() }

    fun newId(): String = System.currentTimeMillis().toString()

    fun save(c: Context, id: String, messages: List<ChatMessage>) {
        val real = messages.filter { it.kind != ChatKind.THOUGHT && it.content.isNotEmpty() || it.kind == ChatKind.TOOL }
        if (real.none { it.role == ChatRole.USER }) return
        val arr = JSONArray()
        real.forEach { m ->
            arr.put(JSONObject().apply {
                put("id", m.id); put("role", m.role.name); put("content", m.content)
                put("err", m.isError); put("kind", m.kind.name); put("title", m.title)
                m.displayText?.let { put("disp", it) }
                m.imageUri?.let { put("img", it) }
                put("stats", m.stats); put("targs", m.toolArgs); put("tstate", m.toolState.name); put("attach", m.attachImage)
                put("hits", JSONArray().apply { m.hits.forEach { h -> put(JSONObject().put("t", h.title).put("u", h.url).put("s", h.snippet)) } })
            })
        }
        val auto = real.first { it.role == ChatRole.USER }.let { it.displayText ?: it.content }.trim().replace('\n', ' ').take(40)
        val f = File(dir(c), "$id.json")
        // 保留用户改过的标题与置顶状态
        val old = runCatching { JSONObject(f.readText()) }.getOrNull()
        val renamed = old?.optBoolean("renamed") == true
        val title = if (renamed) old!!.optString("title") else auto
        val root = JSONObject().put("title", title).put("updated", System.currentTimeMillis()).put("messages", arr)
            .put("pinned", old?.optBoolean("pinned") == true).put("renamed", renamed)
        runCatching {
            val tmp = File(dir(c), "$id.tmp")
            tmp.writeText(root.toString()); tmp.renameTo(f)
        }
    }

    fun list(c: Context): List<SavedChat> = (dir(c).listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()).mapNotNull { f ->
        runCatching {
            val o = JSONObject(f.readText())
            SavedChat(f.nameWithoutExtension, o.optString("title"), o.optLong("updated"), o.getJSONArray("messages").length(), o.optBoolean("pinned"), o.optBoolean("renamed"))
        }.getOrNull()
    }.sortedByDescending { it.updatedAt }

    fun load(c: Context, id: String): List<ChatMessage> = runCatching {
        val arr = JSONObject(File(dir(c), "$id.json").readText()).getJSONArray("messages")
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val hits = o.optJSONArray("hits")?.let { h -> (0 until h.length()).map { j -> h.getJSONObject(j).let { SearchHit(it.optString("t"), it.optString("u"), it.optString("s")) } } } ?: emptyList()
            ChatMessage(
                id = o.getLong("id"),
                role = runCatching { ChatRole.valueOf(o.getString("role")) }.getOrDefault(ChatRole.ASSISTANT),
                content = o.optString("content"),
                isError = o.optBoolean("err"),
                kind = runCatching { ChatKind.valueOf(o.getString("kind")) }.getOrDefault(ChatKind.TEXT),
                title = o.optString("title"),
                displayText = if (o.has("disp")) o.getString("disp") else null,
                imageUri = if (o.has("img")) o.getString("img") else null,
                toolArgs = o.optString("targs"),
                toolState = runCatching { ToolState.valueOf(o.getString("tstate")) }.getOrDefault(ToolState.DONE).let { if (it == ToolState.RUNNING) ToolState.ERROR else it },
                hits = hits,
                attachImage = o.optBoolean("attach"),
                stats = o.optString("stats")
            )
        }
    }.getOrDefault(emptyList())

    fun delete(c: Context, id: String) { File(dir(c), "$id.json").delete() }

    private fun edit(c: Context, id: String, block: (JSONObject) -> Unit) {
        runCatching {
            val f = File(dir(c), "$id.json")
            val o = JSONObject(f.readText()); block(o)
            val tmp = File(dir(c), "$id.tmp"); tmp.writeText(o.toString()); tmp.renameTo(f)
        }
    }

    fun setPinned(c: Context, id: String, pinned: Boolean) = edit(c, id) { it.put("pinned", pinned) }

    fun rename(c: Context, id: String, title: String) = edit(c, id) {
        val t = title.trim()
        // 留空 = 恢复自动标题
        if (t.isEmpty()) it.put("renamed", false) else it.put("title", t.take(60)).put("renamed", true)
    }

    /** 复制一段对话，返回新 id。 */
    fun duplicate(c: Context, id: String): String? = runCatching {
        val nid = (System.currentTimeMillis() + 1).toString()
        val o = JSONObject(File(dir(c), "$id.json").readText())
        o.put("updated", System.currentTimeMillis()).put("pinned", false)
        File(dir(c), "$nid.json").writeText(o.toString())
        nid
    }.getOrNull()
}

package Shirakawa.LocalCueWord

import android.content.Context
import android.content.SharedPreferences
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import Shirakawa.LocalCueWord.llm.I18n
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private fun tr(zh: String, en: String) = I18n.pick(zh, en)

/**
 * 数据备份 / 还原（zip）。
 * 内容：所有设置（SharedPreferences）、对话记录、自定义背景图。模型文件很大，不打包。
 * API Key 等密钥默认不导出，需要在导出时明确勾选（思路参考 Agora 的“密钥单独选择”）。
 * 还原时只覆盖压缩包里有的项，不会删掉本机其它数据；解压对路径做了校验，防止 zip 路径穿越。
 */
object Backup {
    private const val FORMAT = "chubaichuan-backup"
    private const val VERSION = 1
    private val PREFS = listOf("settings", "llm_prefs", "workflows", "hf_auth")
    private const val MAX_ENTRY = 64L * 1024 * 1024

    data class Result(val prefs: Int, val chats: Int, val files: Int, val skipped: Int)

    private fun isSecretKey(prefs: String, key: String) =
        prefs == "hf_auth" || (prefs == "llm_prefs" && (key == "api_key" || key.startsWith("search_key_")))

    fun export(c: Context, out: OutputStream, includeSecrets: Boolean) {
        ZipOutputStream(out.buffered()).use { zip ->
            fun put(name: String, bytes: ByteArray) { zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
            put("manifest.json", JSONObject().put("format", FORMAT).put("version", VERSION)
                .put("app_version", runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: "")
                .put("exported_at", System.currentTimeMillis()).put("secrets", includeSecrets).toString().toByteArray())
            for (name in PREFS) {
                val sp = c.getSharedPreferences(name, Context.MODE_PRIVATE)
                val o = JSONObject()
                for ((k, v) in sp.all) {
                    if (!includeSecrets && isSecretKey(name, k)) continue
                    if (name == "settings" && k == "lan_api_token") continue // 局域网口令不导出，新设备会重新生成
                    var value: Any? = v
                    // 本机里是 Keystore 密文，备份里要还原成明文（密文换设备就解不开）
                    if (value is String && isSecretKey(name, k)) value = Shirakawa.LocalCueWord.auth.SecureStore.open(value)
                    // 接口方案里夹着 Key：不带密钥时把 Key 抹掉
                    if (!includeSecrets && name == "llm_prefs" && k == "api_profiles" && v is String) value = runCatching {
                        val a = JSONArray(v); for (i in 0 until a.length()) a.getJSONObject(i).put("key", ""); a.toString()
                    }.getOrDefault("[]")
                    else if (includeSecrets && name == "llm_prefs" && k == "api_profiles" && v is String) value = runCatching {
                        val a = JSONArray(v); for (i in 0 until a.length()) a.getJSONObject(i).let { o -> o.put("key", Shirakawa.LocalCueWord.auth.SecureStore.open(o.optString("key"))) }; a.toString()
                    }.getOrDefault(v)
                    val e = JSONObject()
                    when (value) {
                        is String -> e.put("t", "s").put("v", value)
                        is Int -> e.put("t", "i").put("v", value)
                        is Long -> e.put("t", "l").put("v", value)
                        is Float -> e.put("t", "f").put("v", value.toDouble())
                        is Boolean -> e.put("t", "b").put("v", value)
                        is Set<*> -> e.put("t", "set").put("v", JSONArray(value.map { it.toString() }))
                        else -> continue
                    }
                    o.put(k, e)
                }
                put("prefs/$name.json", o.toString().toByteArray())
            }
            File(c.filesDir, "chats").listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
                zip.putNextEntry(ZipEntry("chats/${f.name}")); f.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
            }
            File(c.filesDir, "custom_background").listFiles { f -> f.isFile }?.forEach { f ->
                zip.putNextEntry(ZipEntry("custom_background/${f.name}")); f.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
            }
        }
    }

    private fun safeName(n: String) = Regex("[A-Za-z0-9._\\- ]{1,128}").matches(n) && !n.contains("..")

    fun restore(c: Context, input: InputStream): Result {
        var prefs = 0; var chats = 0; var files = 0; var skipped = 0
        var sawManifest = false
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.isDirectory) continue
                val name = e.name
                // 先读到内存（带大小上限），再按类型处理
                val buf = java.io.ByteArrayOutputStream()
                val tmp = ByteArray(16 * 1024); var total = 0L
                while (true) { val n = zip.read(tmp); if (n < 0) break; total += n; if (total > MAX_ENTRY) break; buf.write(tmp, 0, n) }
                if (total > MAX_ENTRY) { skipped++; continue }
                val bytes = buf.toByteArray()
                when {
                    name == "manifest.json" -> {
                        val o = JSONObject(bytes.toString(Charsets.UTF_8))
                        require(o.optString("format") == FORMAT) { "不是本应用的备份文件" }
                        require(o.optInt("version") <= VERSION) { "备份来自更新的版本，请先升级应用" }
                        sawManifest = true
                    }
                    !sawManifest -> throw IllegalArgumentException("不是本应用的备份文件")
                    name.startsWith("prefs/") && name.endsWith(".json") -> {
                        val pn = name.removePrefix("prefs/").removeSuffix(".json")
                        if (pn !in PREFS) { skipped++; continue }
                        applyPrefs(c.getSharedPreferences(pn, Context.MODE_PRIVATE), JSONObject(bytes.toString(Charsets.UTF_8)), pn)
                        prefs++
                    }
                    name.startsWith("chats/") -> {
                        val f = name.removePrefix("chats/")
                        if (!safeName(f) || !f.endsWith(".json")) { skipped++; continue }
                        val dir = File(c.filesDir, "chats").apply { mkdirs() }
                        File(dir, f).writeBytes(bytes); chats++
                    }
                    name.startsWith("custom_background/") -> {
                        val f = name.removePrefix("custom_background/")
                        if (!safeName(f)) { skipped++; continue }
                        val dir = File(c.filesDir, "custom_background").apply { mkdirs() }
                        File(dir, f).writeBytes(bytes); files++
                    }
                    else -> skipped++
                }
            }
        }
        require(sawManifest) { "不是本应用的备份文件" }
        Shirakawa.LocalCueWord.auth.SecureStore.migrateAll(c) // 恢复进来的明文密钥马上改写成 Keystore 密文
        return Result(prefs, chats, files, skipped)
    }

    private fun applyPrefs(sp: SharedPreferences, o: JSONObject, pn: String) {
        val ed = sp.edit()
        for (k in o.keys()) {
            val e = o.optJSONObject(k) ?: continue
            when (e.optString("t")) {
                "s" -> {
                    var v = e.optString("v")
                    // 备份里的接口方案如果没带 Key，不要把本机已有的 Key 抹掉
                    if (pn == "llm_prefs" && k == "api_profiles") v = mergeProfiles(sp.getString(k, "[]") ?: "[]", v)
                    ed.putString(k, v)
                }
                "i" -> ed.putInt(k, e.optInt("v"))
                "l" -> ed.putLong(k, e.optLong("v"))
                "f" -> ed.putFloat(k, e.optDouble("v").toFloat())
                "b" -> ed.putBoolean(k, e.optBoolean("v"))
                "set" -> ed.putStringSet(k, e.optJSONArray("v")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet())
            }
        }
        ed.apply()
    }

    private fun mergeProfiles(local: String, incoming: String): String = runCatching {
        val old = JSONArray(local).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        val inc = JSONArray(incoming)
        for (i in 0 until inc.length()) {
            val p = inc.getJSONObject(i)
            if (p.optString("key").isBlank()) old.firstOrNull { it.optString("url") == p.optString("url") && it.optString("name") == p.optString("name") }?.let { p.put("key", it.optString("key")) }
        }
        inc.toString()
    }.getOrDefault(incoming)
}

@Composable
fun BackupSettingsCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var withSecrets by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { context.contentResolver.openOutputStream(uri)!!.use { Backup.export(context, it, withSecrets) } } }
            busy = false
            msg = if (r.isSuccess) tr("✅ 已导出备份", "✅ Backup exported") else tr("导出失败：", "Export failed: ") + (r.exceptionOrNull()?.message ?: "")
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { context.contentResolver.openInputStream(uri)!!.use { Backup.restore(context, it) } } }
            busy = false
            msg = r.fold(
                { tr("✅ 已还原：设置 ", "✅ Restored: settings ") + it.prefs + tr(" 项，对话 ", ", chats ") + it.chats + tr(" 段，图片 ", ", images ") + it.files + tr("。请完全关闭应用再打开，设置才会全部生效", ". Fully close and reopen the app to apply everything") },
                { tr("还原失败：", "Restore failed: ") + (it.message ?: "") }
            )
        }
    }

    Card(shape = androidx.compose.foundation.shape.RoundedCornerShape(26.dp), colors = themedCardColors(), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(tr("数据备份与还原", "Backup & restore"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
                tr("把设置、历史对话、自定义背景打包成一个 zip；换手机或重装后导入即可还原。模型文件体积大，不在备份里。",
                    "Pack settings, chat history and custom backgrounds into one zip; import it after reinstalling or on a new phone. Model files are not included."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr("同时导出 API Key 等密钥", "Include API keys and secrets"), style = MaterialTheme.typography.bodyMedium)
                    Text(tr("默认不含。打开后请妥善保管备份文件", "Off by default. Keep the file safe if enabled"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = withSecrets, onCheckedChange = { withSecrets = it })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy, onClick = {
                    val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
                    exporter.launch("chubaichuan-backup-$stamp.zip")
                }) { Text(tr("导出备份", "Export")) }
                OutlinedButton(enabled = !busy, onClick = { importer.launch(arrayOf("application/zip", "application/octet-stream")) }) { Text(tr("导入还原", "Import")) }
            }
            msg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

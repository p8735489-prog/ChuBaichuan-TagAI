package Shirakawa.LocalCueWord.llm

import Shirakawa.LocalCueWord.llm.MiniJson.asBoolean
import Shirakawa.LocalCueWord.llm.MiniJson.asList
import Shirakawa.LocalCueWord.llm.MiniJson.asLong
import Shirakawa.LocalCueWord.llm.MiniJson.asObject
import Shirakawa.LocalCueWord.llm.MiniJson.asString
import java.net.URI
import java.net.URLEncoder

/**
 * 下载源。id 与 MainActivity 里已有的下载源设置保持一致（"huggingface" / "hf_mirror"），
 * 这样用户在模型页选的源可以直接沿用。
 */
enum class HfSource(val id: String, val baseUrl: String, val label: String) {
    HUGGING_FACE("huggingface", "https://huggingface.co", "Hugging Face"),
    HF_MIRROR("hf_mirror", "https://hf-mirror.com", "hf-mirror.com");

    /** 当前源失败时回退到的另一个源。 */
    val other: HfSource get() = if (this == HUGGING_FACE) HF_MIRROR else HUGGING_FACE

    companion object {
        fun fromId(id: String?): HfSource = values().firstOrNull { it.id == id } ?: HUGGING_FACE
    }
}

enum class HfSort(val apiValue: String?) {
    RELEVANCE(null),
    DOWNLOADS("downloads"),
    LIKES("likes"),
    RECENT("lastModified")
}

/** 搜索结果里的一个模型仓库。所有字段都容错：接口没返回就用默认值。 */
data class HfModelSummary(
    val id: String,
    val author: String,
    val downloads: Long,
    val likes: Long,
    val tags: List<String>,
    val pipelineTag: String?,
    val createdAt: String?,
    val gated: Boolean
) {
    /** 去掉对用户没有意义的技术性标签，最多保留 6 个，用于卡片上的标签展示。 */
    val shownTags: List<String>
        get() = tags.filter { t ->
            t.isNotBlank() &&
                t !in HIDDEN_TAGS &&
                HIDDEN_TAG_PREFIXES.none { t.startsWith(it) }
        }.take(6)

    companion object {
        private val HIDDEN_TAGS = setOf(
            "gguf", "transformers", "safetensors", "endpoints_compatible",
            "autotrain_compatible", "text-generation-inference", "imatrix"
        )
        private val HIDDEN_TAG_PREFIXES = listOf(
            "region:", "arxiv:", "dataset:", "base_model:", "license:", "doi:"
        )
    }
}

/** 仓库里的一个 .gguf 文件。 */
data class HfGgufFile(val path: String, val sizeBytes: Long) {
    val fileName: String get() = path.substringAfterLast('/')

    /** 量化标签，如 Q4_K_M、IQ3_XS、Q8_0、F16；识别不出来返回 null。 */
    val quant: String? get() = QUANT_REGEX.find(fileName)?.groupValues?.get(1)?.uppercase()

    /** 视觉模型的投影文件，不是可以直接对话的主模型。 */
    val isMmproj: Boolean get() = fileName.contains("mmproj", ignoreCase = true)

    private val shardMatch: MatchResult? get() = SHARD_REGEX.find(fileName)
    val isShard: Boolean get() = shardMatch != null
    val shardIndex: Int get() = shardMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
    val shardTotal: Int get() = shardMatch?.groupValues?.get(2)?.toIntOrNull() ?: 1

    /** 去掉分片后缀后的名字，用于把同一组分片归到一起。 */
    val shardGroupKey: String
        get() = path.replace(SHARD_REGEX, ".gguf")

    companion object {
        private val QUANT_REGEX = Regex(
            "(?i)(?<![A-Za-z0-9])((?:I?Q[1-8](?:_[A-Z0-9]+)*)|BF16|F16|F32|MXFP4)(?![A-Za-z0-9])"
        )
        private val SHARD_REGEX = Regex("-(\\d{5})-of-(\\d{5})\\.gguf$", RegexOption.IGNORE_CASE)
    }
}

/**
 * 一个可下载的版本：单个文件，或者一整组分片。
 * 分片没有凑齐的版本不会出现（下载下来也跑不了）。
 */
data class HfGgufVariant(val label: String, val files: List<HfGgufFile>) {
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
    val isSharded: Boolean get() = files.size > 1
}

object HfApi {
    /** 基础过滤：只要 GGUF。 */
    const val BASE_TAG = "gguf"

    /** 搜索框下面的快捷标签；只是建议，用户可以自己输入任何标签。 */
    val SUGGESTED_TAGS = listOf(
        "text-generation", "conversational", "qwen3", "qwen2", "llama",
        "gemma3", "phi3", "mistral", "code", "chat"
    )

    /**
     * 把用户输入拆成标签：逗号、中文逗号、空格都能分隔；去掉开头的 #；转小写；去重并保持顺序。
     */
    fun parseTagInput(input: String): List<String> =
        input.split(Regex("[,，\\s]+"))
            .map { it.trim().trimStart('#').lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()

    /** 基础标签 + 用户标签，去重后用逗号连接（HF 的 filter 是“同时满足”语义）。 */
    fun buildFilter(userTags: List<String>): String =
        (listOf(BASE_TAG) + userTags).map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().joinToString(",")

    fun searchUrl(
        source: HfSource,
        query: String,
        userTags: List<String>,
        sort: HfSort,
        limit: Int = 20,
        baseUrl: String = source.baseUrl
    ): String {
        val params = ArrayList<Pair<String, String>>()
        if (query.isNotBlank()) params += "search" to query.trim()
        params += "filter" to buildFilter(userTags)
        sort.apiValue?.let {
            params += "sort" to it
            params += "direction" to "-1"
        }
        params += "limit" to limit.coerceIn(1, 100).toString()
        return "$baseUrl/api/models?" + params.joinToString("&") { (k, v) -> "$k=${enc(v)}" }
    }

    /** 仓库文件列表（递归，包含子目录里的分片）。 */
    fun treeUrl(source: HfSource, repoId: String, baseUrl: String = source.baseUrl): String {
        requireValidRepoId(repoId)
        return "$baseUrl/api/models/${encPath(repoId)}/tree/main?recursive=true"
    }

    /** 文件下载地址。hf-mirror 需要 ?download=true 才会返回附件响应头（与项目里已有的做法一致）。 */
    fun resolveUrl(source: HfSource, repoId: String, path: String, baseUrl: String = source.baseUrl): String {
        requireValidRepoId(repoId)
        require(isSafeRelativePath(path)) { "文件路径不安全: $path" }
        val suffix = if (source == HfSource.HF_MIRROR) "?download=true" else ""
        return "$baseUrl/${encPath(repoId)}/resolve/main/${encPath(path)}$suffix"
    }

    private val REPO_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*/[A-Za-z0-9][A-Za-z0-9._-]*$")

    fun isValidRepoId(repoId: String) = REPO_ID_REGEX.matches(repoId)

    fun requireValidRepoId(repoId: String) {
        require(isValidRepoId(repoId)) { "仓库名格式不正确: $repoId" }
    }

    /** 相对路径安全检查：不能是绝对路径，不能含 ..，不能含反斜杠或空字节。 */
    fun isSafeRelativePath(path: String): Boolean =
        path.isNotEmpty() &&
            !path.startsWith("/") &&
            !path.contains('\\') &&
            !path.contains('\u0000') &&
            path.split('/').none { it.isEmpty() || it == "." || it == ".." }

    /** 不是“文字对话”用途的类别（语音、视频、图像生成、嵌入、分类……），这些 GGUF 在对话里加载不了。 */
    private val NON_CHAT_PIPELINES = setOf(
        "automatic-speech-recognition", "text-to-speech", "text-to-audio", "audio-to-audio", "audio-classification",
        "voice-activity-detection", "text-to-image", "image-to-image", "text-to-video", "image-to-video", "video-classification",
        "video-text-to-text", "feature-extraction", "sentence-similarity", "fill-mask", "token-classification",
        "text-classification", "zero-shot-classification", "image-classification", "object-detection", "image-segmentation",
        "depth-estimation", "unconditional-image-generation", "text-ranking", "reinforcement-learning", "robotics"
    )
    private val NON_CHAT_NAME = Regex(
        "(^|[-_/. ])(asr|whisper|tts|stt|wav2vec|speech|audio|voice|vocoder|embed(ding)?s?|rerank(er)?|bge|e5|clip|siglip|vae|" +
            "flux|sdxl|stable-diffusion|diffusion|video|wan2|hunyuan-video|ltx|cogvideo|mmproj)($|[-_/. 0-9])",
        RegexOption.IGNORE_CASE
    )

    /** 对话里能用的模型：过滤掉语音、视频、图像生成、嵌入等。 */
    fun isChatCapable(id: String, pipelineTag: String?, tags: List<String>): Boolean {
        if (pipelineTag != null && pipelineTag in NON_CHAT_PIPELINES) return false
        if (tags.any { it in NON_CHAT_PIPELINES }) return false
        if (NON_CHAT_NAME.containsMatchIn(id.substringAfter('/'))) return false
        return true
    }

    fun parseModels(json: String): List<HfModelSummary> {
        val arr = MiniJson.parse(json).asList() ?: throw IllegalArgumentException("搜索结果不是数组")
        return arr.mapNotNull { item ->
            val o = item.asObject() ?: return@mapNotNull null
            val id = (o["id"] ?: o["modelId"]).asString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (o["private"].asBoolean() == true) return@mapNotNull null
            val tagList = o["tags"].asList()?.mapNotNull { it.asString() } ?: emptyList()
            if (!isChatCapable(id, o["pipeline_tag"].asString(), tagList)) return@mapNotNull null
            HfModelSummary(
                id = id,
                author = o["author"].asString() ?: id.substringBefore('/', ""),
                downloads = o["downloads"].asLong() ?: 0L,
                likes = o["likes"].asLong() ?: 0L,
                tags = o["tags"].asList()?.mapNotNull { it.asString() } ?: emptyList(),
                pipelineTag = o["pipeline_tag"].asString(),
                createdAt = o["createdAt"].asString(),
                // gated 可能是 false，也可能是 "auto" / "manual"
                gated = when (val g = o["gated"]) {
                    is Boolean -> g
                    is String -> g.isNotBlank() && g != "false"
                    else -> false
                }
            )
        }
    }

    /** 从仓库文件列表里挑出 .gguf 文件（只要文件，不要目录）。 */
    fun parseGgufFiles(json: String): List<HfGgufFile> {
        val arr = MiniJson.parse(json).asList() ?: throw IllegalArgumentException("文件列表不是数组")
        return arr.mapNotNull { item ->
            val o = item.asObject() ?: return@mapNotNull null
            if (o["type"].asString() != "file") return@mapNotNull null
            val path = o["path"].asString() ?: return@mapNotNull null
            if (!path.endsWith(".gguf", ignoreCase = true) || !isSafeRelativePath(path)) return@mapNotNull null
            // LFS 文件的真实大小在 lfs.size 里，顶层 size 只是指针文件的大小
            val size = o["lfs"].asObject()?.get("size").asLong() ?: o["size"].asLong() ?: 0L
            HfGgufFile(path, size)
        }
    }

    /**
     * 把文件整理成可下载的版本：
     * - 排除 mmproj（视觉投影文件，不能单独对话）
     * - 分片按组合并，只保留分片完整的组
     * - 按总大小从小到大排序，小模型排前面
     */
    fun groupVariants(files: List<HfGgufFile>): List<HfGgufVariant> {
        val usable = files.filter { !it.isMmproj }
        val singles = usable.filter { !it.isShard }.map { HfGgufVariant(it.quant ?: it.fileName, listOf(it)) }
        val shardedGroups = usable.filter { it.isShard }.groupBy { it.shardGroupKey }.mapNotNull { (_, group) ->
            val sorted = group.sortedBy { it.shardIndex }
            val total = sorted.first().shardTotal
            val complete = sorted.size == total && sorted.map { it.shardIndex } == (1..total).toList()
            if (!complete) null else HfGgufVariant(sorted.first().quant ?: sorted.first().fileName, sorted)
        }
        return (singles + shardedGroups).sortedBy { it.totalBytes }
    }

    /** 解析响应头 Link: <url>; rel="next"，取下一页地址。 */
    fun parseNextLink(linkHeader: String?): String? {
        if (linkHeader.isNullOrBlank()) return null
        return linkHeader.split(',').firstNotNullOfOrNull { part ->
            if (!part.contains("rel=\"next\"")) null
            else Regex("<([^>]+)>").find(part)?.groupValues?.get(1)
        }
    }

    /** 提取 URL 的主机名，解析失败返回空串。 */
    fun hostOf(url: String): String = runCatching { URI(url).host.orEmpty() }.getOrDefault("")

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun encPath(path: String): String = path.split('/').joinToString("/") { enc(it) }
}

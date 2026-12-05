// 本地推理引擎 JNI 层：只依赖 llama.h 的公开 API。
// 思路参考 PocketPal 使用的 llama.rn（llama.cpp 的移动端封装，MIT）：
// 加载 GGUF -> 按模型内置聊天模板拼提示词 -> 分块解码 -> 采样 -> 逐段回调。
// llama.cpp: Copyright (c) 2023-2026 The ggml authors, MIT License.
#include <jni.h>
#include <string>
#include <vector>
#include <algorithm>
#include <mutex>
#include <cstdio>
#include <cctype>
#include <cstring>
#include "llama.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "CueLlama", __VA_ARGS__)
#else
#include <cstdio>
#define LOGE(...) (fprintf(stderr, __VA_ARGS__), fprintf(stderr, "\n"))
#endif

namespace {

struct Handle {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    int n_ctx = 0;
    // KV 缓存里当前有效的 token（序列 0）。下一轮提示词与它有相同前缀时，只需要解码新增部分。
    std::vector<llama_token> cache;
    // 加载时的实际取值与说明，给界面显示（ctx、batch、KV 类型、模板来源等）
    int n_batch = 0;
    int n_ubatch = 0;
    int kv_quant = 0;          // 实际生效的 KV 量化：0=F16 1=Q8_0 2=Q4_0
    bool flash_attn = false;
    double kv_bytes_per_token = 0;  // 估算值：2 * 层数 * (n_embd/n_head*n_head_kv) * 每元素字节
    uint64_t model_bytes = 0;
    std::string load_info;
    std::string template_info;
    // 最近一次生成的统计
    int last_prompt_total = 0;   // 这一轮完整提示词的 token 数
    int last_reused = 0;         // 复用了 KV 缓存里多少 token
};

std::mutex g_gen_mutex;  // 同一个模型同一时刻只允许一个线程在推理（统计读取不加锁）

std::string g_last_error;
std::once_flag g_backend_once;
std::string g_lib_dir;  // 应用的 nativeLibraryDir：动态后端（NPU/OpenCL 等）和 DSP 内核库都在这里



void set_error(const std::string &msg) {
    g_last_error = msg;
    LOGE("%s", msg.c_str());
}

// llama.cpp 自己的日志只保留警告以上，避免刷屏；错误行另存一份，加载失败时带给用户（比如“未知模型架构”）
std::string g_log_tail;
void quiet_log(ggml_log_level level, const char *text, void *) {
    if (level >= GGML_LOG_LEVEL_WARN) LOGE("%s", text);
    if (level == GGML_LOG_LEVEL_ERROR && text) {
        std::string t(text);
        while (!t.empty() && (t.back() == '\n' || t.back() == '\r')) t.pop_back();
        if (t.empty()) return;
        g_log_tail += (g_log_tail.empty() ? "" : "\n") + t;
        if (g_log_tail.size() > 600) g_log_tail.erase(0, g_log_tail.size() - 600);
    }
}

// 只做一次：先把后端库（libggml-hexagon.so、libggml-opencl.so 等）按路径加载进来，再初始化 llama。
// 静态链接的构建里没有这些文件，load_all_from_path 什么也不会加载，所以两种构建都安全。
void ensure_backend() {
    std::call_once(g_backend_once, [] {
        llama_log_set(quiet_log, nullptr);
        if (!g_lib_dir.empty()) {
            // Hexagon NPU：DSP 要从这些目录找到 libggml-htp-vXX.so（unsigned PD 方式）
            std::string adsp = g_lib_dir + ";/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp";
            setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
            ggml_backend_load_all_from_path(g_lib_dir.c_str());
        }
        llama_backend_init();
    });
}

// UTF-8 流式整理：token 的字节可能把一个汉字切成两半，
// 只把“完整的字符”交给上层，剩下的留到下一轮，否则中文会出现乱码。
size_t complete_utf8_prefix(const std::string &s) {
    size_t n = s.size();
    if (n == 0) return 0;
    size_t i = n;
    int back = 0;
    while (i > 0 && back < 4) {
        unsigned char c = (unsigned char) s[i - 1];
        if ((c & 0xC0) == 0x80) { i--; back++; continue; }  // 续字节，继续往前找首字节
        size_t need = 1;
        if ((c & 0x80) == 0) need = 1;
        else if ((c & 0xE0) == 0xC0) need = 2;
        else if ((c & 0xF0) == 0xE0) need = 3;
        else if ((c & 0xF8) == 0xF0) need = 4;
        size_t have = n - (i - 1);
        return have >= need ? n : i - 1;
    }
    return n;
}

// Java 字符串 -> 标准 UTF-8。不能用 GetStringUTFChars：它是 modified UTF-8，emoji 会变成代理对编码，模型会读成乱码
std::string jstr(JNIEnv *env, jstring s) {
    if (!s) return "";
    const jchar *u = env->GetStringChars(s, nullptr);
    jsize n = env->GetStringLength(s);
    std::string out;
    out.reserve((size_t) n * 3);
    for (jsize i = 0; i < n; i++) {
        uint32_t cp = u[i];
        if (cp >= 0xD800 && cp < 0xDC00 && i + 1 < n && u[i + 1] >= 0xDC00 && u[i + 1] < 0xE000) {
            cp = 0x10000 + ((cp - 0xD800) << 10) + (u[i + 1] - 0xDC00);
            i++;
        }
        if (cp < 0x80) out += (char) cp;
        else if (cp < 0x800) { out += (char) (0xC0 | (cp >> 6)); out += (char) (0x80 | (cp & 0x3F)); }
        else if (cp < 0x10000) { out += (char) (0xE0 | (cp >> 12)); out += (char) (0x80 | ((cp >> 6) & 0x3F)); out += (char) (0x80 | (cp & 0x3F)); }
        else { out += (char) (0xF0 | (cp >> 18)); out += (char) (0x80 | ((cp >> 12) & 0x3F)); out += (char) (0x80 | ((cp >> 6) & 0x3F)); out += (char) (0x80 | (cp & 0x3F)); }
    }
    env->ReleaseStringChars(s, u);
    return out;
}

// Java 的 modified UTF-8 会把部分字符（如 emoji）编码成代理对，这里统一走 UTF-16 -> UTF-8 的安全转换
jstring to_jstring(JNIEnv *env, const std::string &utf8) {
    // 只会收到已经校验过的完整 UTF-8；NewStringUTF 对 4 字节序列不友好，所以手动转 UTF-16
    std::vector<jchar> out;
    out.reserve(utf8.size());
    size_t i = 0;
    while (i < utf8.size()) {
        unsigned char c = (unsigned char) utf8[i];
        uint32_t cp = 0xFFFD;
        size_t len = 1;
        if (c < 0x80) { cp = c; }
        else if ((c & 0xE0) == 0xC0 && i + 1 < utf8.size()) { cp = ((c & 0x1F) << 6) | (utf8[i + 1] & 0x3F); len = 2; }
        else if ((c & 0xF0) == 0xE0 && i + 2 < utf8.size()) { cp = ((c & 0x0F) << 12) | ((utf8[i + 1] & 0x3F) << 6) | (utf8[i + 2] & 0x3F); len = 3; }
        else if ((c & 0xF8) == 0xF0 && i + 3 < utf8.size()) { cp = ((c & 0x07) << 18) | ((utf8[i + 1] & 0x3F) << 12) | ((utf8[i + 2] & 0x3F) << 6) | (utf8[i + 3] & 0x3F); len = 4; }
        i += len;
        if (cp >= 0x10000) {
            cp -= 0x10000;
            out.push_back((jchar) (0xD800 + (cp >> 10)));
            out.push_back((jchar) (0xDC00 + (cp & 0x3FF)));
        } else {
            out.push_back((jchar) cp);
        }
    }
    return env->NewString(out.data(), (jsize) out.size());
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeLastError(JNIEnv *env, jobject) {
    return to_jstring(env, g_last_error);
}

// 必须在第一次使用前调用：告诉原生层 nativeLibraryDir
JNIEXPORT void JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeInit(JNIEnv *env, jobject, jstring lib_dir) {
    g_lib_dir = jstr(env, lib_dir);
    ensure_backend();
}

// 列出可用设备：每行 "名称\t描述\t类型"（类型：0=CPU 1=GPU 2=集成GPU 3=加速器/NPU）
JNIEXPORT jstring JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeDevices(JNIEnv *env, jobject) {
    ensure_backend();
    std::string out;
    for (size_t i = 0; i < ggml_backend_dev_count(); i++) {
        ggml_backend_dev_t d = ggml_backend_dev_get(i);
        out += std::string(ggml_backend_dev_name(d)) + "\t" + ggml_backend_dev_description(d) + "\t" +
               std::to_string((int) ggml_backend_dev_type(d)) + "\n";
    }
    return to_jstring(env, out);
}

JNIEXPORT jstring JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeSystemInfo(JNIEnv *env, jobject) {
    ensure_backend();
    return to_jstring(env, llama_print_system_info());
}

// 本次构建是否带 GPU（Vulkan）后端
JNIEXPORT jboolean JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeSupportsGpu(JNIEnv *, jobject) {
    ensure_backend();
    return llama_supports_gpu_offload();
}

static double kv_elem_bytes(int q) { return q == 1 ? 34.0 / 32.0 : q == 2 ? 18.0 / 32.0 : 2.0; }
static ggml_type kv_type(int q) { return q == 1 ? GGML_TYPE_Q8_0 : q == 2 ? GGML_TYPE_Q4_0 : GGML_TYPE_F16; }
static const char *kv_name(int q) { return q == 1 ? "Q8_0" : q == 2 ? "Q4_0" : "F16"; }

// 加载模型。
// gpu_layers<0 = 自动；load_mode：0 不映射 / 1 mmap / 2 mlock / 3 mmap+mlock / 其它=默认；repack<0 = 默认。
// kv_quant：0=F16 1=Q8_0 2=Q4_0（是否允许由 Kotlin 按后端判断；创建失败会自动退回 F16）。
// n_batch_req：0 = 自动。ram_budget_mb：给 KV 缓存和计算缓冲区的内存预算（0 = 不限制，按请求的上下文长度）。
JNIEXPORT jlong JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeLoad(
        JNIEnv *env, jobject, jstring path, jint n_ctx, jint n_threads, jstring device, jboolean vocab_only,
        jint gpu_layers, jint load_mode, jint repack, jint kv_quant, jint n_batch_req, jint ram_budget_mb) {
    ensure_backend();
    g_last_error.clear();
    g_log_tail.clear();
    llama_model_params mp = llama_model_default_params();
    // device 为空 = 纯 CPU；否则按名字前缀（HTP / GPUOpenCL / Vulkan）选一个设备，整个模型放上去
    std::string want = jstr(env, device);
    ggml_backend_dev_t devs[2] = {nullptr, nullptr};
    if (want.empty()) {
        mp.n_gpu_layers = 0;
    } else {
        for (size_t i = 0; i < ggml_backend_dev_count() && !devs[0]; i++) {
            ggml_backend_dev_t d = ggml_backend_dev_get(i);
            if (std::string(ggml_backend_dev_name(d)).rfind(want, 0) == 0) devs[0] = d;
        }
        if (!devs[0]) { set_error("找不到设备：" + want); return 0; }
        mp.devices = devs;
        mp.n_gpu_layers = gpu_layers >= 0 ? gpu_layers : 999;  // <0 = 自动（全部放到加速设备）
    }
    mp.vocab_only = vocab_only;
    // 内存加载方式：0 不映射 / 1 mmap / 2 mlock / 3 mmap+mlock；其它（-1）沿用 llama.cpp 默认
    switch (load_mode) {
        case 0: mp.load_mode = LLAMA_LOAD_MODE_NONE; break;
        case 1: mp.load_mode = LLAMA_LOAD_MODE_MMAP; break;
        case 2: mp.load_mode = LLAMA_LOAD_MODE_MLOCK; break;
        case 3: mp.load_mode = LLAMA_LOAD_MODE_MMAP_MLOCK; break;
        default: break;
    }
    if (repack >= 0) mp.use_extra_bufts = repack != 0;  // 权重重新打包（CPU 上让量化权重按更快的布局重排）
    llama_model *model = llama_model_load_from_file(jstr(env, path).c_str(), mp);
    if (!model) {
        set_error(std::string("无法加载模型文件（格式不支持、架构太新或文件已损坏）\n") + g_log_tail);
        return 0;
    }
    auto *h = new Handle();
    h->model = model;
    h->model_bytes = llama_model_size(model);
    if (!vocab_only) {
        // —— 上下文长度：按内存预算自动缩小 ——
        const int n_layer = std::max(1, (int) llama_model_n_layer(model));
        const int n_embd = std::max(1, (int) llama_model_n_embd(model));
        const int n_head = std::max(1, (int) llama_model_n_head(model));
        const int n_head_kv = std::max(1, (int) llama_model_n_head_kv(model));
        const double embd_kv = (double) n_embd / n_head * n_head_kv;
        const int train_ctx = std::max(512, (int) llama_model_n_ctx_train(model));
        std::string notes;
        int want_ctx = std::max(512, std::min((int) n_ctx, train_ctx));
        if (want_ctx < (int) n_ctx) notes += "上下文超过模型训练长度，已限制为 " + std::to_string(want_ctx) + "；";
        int q = kv_quant;
        for (int attempt = 0; attempt < 3; attempt++) {
            h->kv_bytes_per_token = 2.0 * n_layer * embd_kv * kv_elem_bytes(q);
            int ctx_use = want_ctx;
            if (ram_budget_mb > 0) {
                // 预算 = 总预算 - 模型权重 - 约 256MB 计算缓冲；剩下的给 KV 缓存
                double kv_mb = (double) ram_budget_mb - (double) h->model_bytes / 1048576.0 - 256.0;
                int max_ctx = kv_mb > 0 ? (int) (kv_mb * 1048576.0 / h->kv_bytes_per_token) : 0;
                max_ctx = (max_ctx / 256) * 256;
                if (max_ctx < ctx_use) {
                    ctx_use = std::max(512, max_ctx);
                    notes += "内存有限，上下文自动缩小到 " + std::to_string(ctx_use) + "；";
                }
            }
            llama_context_params cp = llama_context_default_params();
            cp.n_ctx = (uint32_t) ctx_use;
            int nb = n_batch_req > 0 ? n_batch_req : 512;
            nb = std::max(32, std::min(nb, ctx_use));
            cp.n_batch = (uint32_t) nb;
            cp.n_ubatch = (uint32_t) std::min(nb, 512);
            cp.n_threads = std::max(1, (int) n_threads);
            cp.n_threads_batch = cp.n_threads;
            cp.type_k = kv_type(q);
            cp.type_v = kv_type(q);
            // 量化的 V 缓存必须开 Flash Attention；不量化时交给 llama.cpp 自动决定
            cp.flash_attn_type = q != 0 ? LLAMA_FLASH_ATTN_TYPE_ENABLED : LLAMA_FLASH_ATTN_TYPE_AUTO;
            g_log_tail.clear();
            h->ctx = llama_init_from_model(model, cp);
            if (h->ctx) { h->kv_quant = q; h->flash_attn = q != 0; h->n_batch = nb; h->n_ubatch = (int) cp.n_ubatch; break; }
            if (q != 0) { notes += std::string("当前后端不支持 ") + kv_name(q) + " KV 缓存，已退回 F16；"; q = 0; continue; }
            // F16 也失败：把上下文砍半再试
            if (want_ctx > 1024) { want_ctx /= 2; notes += "创建上下文失败，已缩小上下文重试；"; continue; }
            break;
        }
        if (!h->ctx) {
            llama_model_free(model);
            delete h;
            set_error("创建推理上下文失败（内存可能不足，请换更小的模型或调小上下文）");
            return 0;
        }
        h->n_ctx = (int) llama_n_ctx(h->ctx);
        h->load_info = "ctx=" + std::to_string(h->n_ctx) + " batch=" + std::to_string(h->n_batch) + "/" + std::to_string(h->n_ubatch) +
                       " kv=" + kv_name(h->kv_quant) + " fa=" + (h->flash_attn ? "on" : "auto") +
                       " kvMB=" + std::to_string((long) (h->kv_bytes_per_token * h->n_ctx / 1048576.0)) +
                       " modelMB=" + std::to_string((long) (h->model_bytes / 1048576)) + "|" + notes;
    }
    return (jlong) (intptr_t) h;
}

JNIEXPORT jstring JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeLoadInfo(JNIEnv *env, jobject, jlong handle) {
    auto *h = (Handle *) (intptr_t) handle;
    return to_jstring(env, h ? h->load_info : "");
}

JNIEXPORT void JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto *h = (Handle *) (intptr_t) handle;
    if (!h) return;
    std::lock_guard<std::mutex> lk(g_gen_mutex);  // 等正在进行的推理结束再释放，避免释放后还在使用
    if (h->ctx) llama_free(h->ctx);
    if (h->model) llama_model_free(h->model);
    delete h;
}

// 清空 KV 缓存（换了对话、手动重置时用）
JNIEXPORT void JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeResetCache(JNIEnv *, jobject, jlong handle) {
    auto *h = (Handle *) (intptr_t) handle;
    if (!h || !h->ctx) return;
    std::lock_guard<std::mutex> lk(g_gen_mutex);
    llama_memory_clear(llama_get_memory(h->ctx), true);
    h->cache.clear();
}

// ——— 聊天模板 ———
// 1) 用 GGUF 内置模板；2) 内置模板 llama.cpp 解析不了（新式 jinja 等）时，按架构/名称猜一个同类内置模板；
// 3) 都不行才退回 ChatML，并把“回退”写进 template_info，让界面能告诉用户。
static std::string meta_str(llama_model *m, const char *key) {
    char buf[256];
    int32_t n = llama_model_meta_val_str(m, key, buf, sizeof(buf));
    return n > 0 ? std::string(buf, (size_t) std::min<int32_t>(n, (int32_t) sizeof(buf) - 1)) : std::string();
}

static std::string lower(std::string s) { for (auto &c : s) c = (char) tolower((unsigned char) c); return s; }

static const char *guess_template_name(llama_model *m) {
    std::string arch = lower(meta_str(m, "general.architecture"));
    std::string name = lower(meta_str(m, "general.name"));
    auto has = [&](const char *k) { return arch.find(k) != std::string::npos || name.find(k) != std::string::npos; };
    if (has("gemma")) return "gemma";
    if (has("phi4")) return "phi4";
    if (has("phi3") || has("phi-3")) return "phi3";
    if (has("llama") && (has("llama-3") || has("llama3") || has("3.1") || has("3.2") || has("3.3"))) return "llama3";
    if (has("llama4")) return "llama4";
    if (has("mistral") || has("mixtral")) return "mistral-v7";
    if (has("deepseek")) return "deepseek3";
    if (has("glm4")) return "chatglm4";
    if (has("command-r") || has("cohere")) return "command-r";
    if (has("granite")) return "granite";
    if (has("exaone")) return "exaone3";
    if (has("qwen") || has("yi") || has("smollm") || has("internlm") || has("olmo")) return "chatml";
    return nullptr;
}

// 返回 apply 后的长度，<0 失败；used 返回实际采用的来源
static int32_t apply_template(Handle *h, const std::vector<llama_chat_message> &msgs, std::vector<char> &buf, std::string &used) {
    auto run = [&](const char *t) {
        int32_t len = llama_chat_apply_template(t, msgs.data(), msgs.size(), true, buf.data(), (int32_t) buf.size());
        if (len > (int32_t) buf.size()) {
            buf.resize((size_t) len + 64);
            len = llama_chat_apply_template(t, msgs.data(), msgs.size(), true, buf.data(), (int32_t) buf.size());
        }
        return len;
    };
    const char *tmpl = llama_model_chat_template(h->model, nullptr);
    int32_t len = -1;
    if (tmpl) { len = run(tmpl); if (len >= 0) { used = "GGUF 内置模板"; return len; } }
    if (const char *g = guess_template_name(h->model)) {
        len = run(g);
        if (len >= 0) { used = std::string(tmpl ? "内置模板无法解析，按架构选用 " : "模型没带模板，按架构选用 ") + g; return len; }
    }
    len = run("chatml");
    used = tmpl ? "内置模板无法解析，已回退 ChatML" : "模型没带模板，已回退 ChatML";
    return len;
}

JNIEXPORT jstring JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeApplyTemplate(
        JNIEnv *env, jobject, jlong handle, jobjectArray roles, jobjectArray contents) {
    auto *h = (Handle *) (intptr_t) handle;
    if (!h) return to_jstring(env, "");
    jsize n = env->GetArrayLength(roles);
    std::vector<std::string> r(n), c(n);
    std::vector<llama_chat_message> msgs(n);
    for (jsize i = 0; i < n; i++) {
        jstring jr = (jstring) env->GetObjectArrayElement(roles, i);
        jstring jc = (jstring) env->GetObjectArrayElement(contents, i);
        r[i] = jstr(env, jr);
        c[i] = jstr(env, jc);
        env->DeleteLocalRef(jr);
        env->DeleteLocalRef(jc);
        msgs[i] = {r[i].c_str(), c[i].c_str()};
    }
    std::vector<char> buf(1 << 14);
    std::string used;
    int32_t len = apply_template(h, msgs, buf, used);
    if (len < 0) { set_error("聊天模板应用失败"); return to_jstring(env, ""); }
    h->template_info = used;
    return to_jstring(env, std::string(buf.data(), (size_t) len));
}

JNIEXPORT jstring JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeTemplateInfo(JNIEnv *env, jobject, jlong handle) {
    auto *h = (Handle *) (intptr_t) handle;
    return to_jstring(env, h ? h->template_info : "");
}

// 数一下一段文字有多少 token（用来按 token 数裁剪上下文，不碰 KV 缓存）
JNIEXPORT jint JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeCountTokens(JNIEnv *env, jobject, jlong handle, jstring text) {
    auto *h = (Handle *) (intptr_t) handle;
    if (!h || !h->model) return -1;
    std::string t = jstr(env, text);
    const llama_vocab *vocab = llama_model_get_vocab(h->model);
    int32_t need = -llama_tokenize(vocab, t.c_str(), (int32_t) t.size(), nullptr, 0, true, true);
    return need < 0 ? -1 : need;
}

// 实时统计（可在推理线程之外调用，只读）：
// "提示词token数,提示词毫秒,生成token数,生成毫秒,本轮复用token数,本轮提示词总token,KV已用token,ctx,KV估算字节"
JNIEXPORT jstring JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeStats(JNIEnv *env, jobject, jlong handle) {
    auto *h = (Handle *) (intptr_t) handle;
    if (!h || !h->ctx) return to_jstring(env, "");
    llama_perf_context_data d = llama_perf_context(h->ctx);
    char out[256];
    snprintf(out, sizeof(out), "%d,%.1f,%d,%.1f,%d,%d,%d,%d,%.0f", d.n_p_eval, d.t_p_eval_ms, d.n_eval, d.t_eval_ms,
             h->last_reused, h->last_prompt_total, (int) h->cache.size(), h->n_ctx, h->kv_bytes_per_token * (double) h->cache.size());
    return to_jstring(env, out);
}

static jint generate_impl(JNIEnv *env, jlong handle, jstring prompt, jint max_tokens,
                          jfloat temperature, jfloat top_p, jint top_k, jfloat min_p, jfloat repeat_penalty, jobject callback);

// 返回：>=0 生成的 token 数；-1 出错（见 nativeLastError）；-2 提示词超过上下文
// callback: Kotlin 的 (String) -> Boolean 对象，返回 false 表示停止。
JNIEXPORT jint JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeGenerate(
        JNIEnv *env, jobject self, jlong handle, jstring prompt, jint max_tokens,
        jfloat temperature, jfloat top_p, jint top_k, jfloat min_p, jfloat repeat_penalty, jobject callback) {
    try {
        return generate_impl(env, handle, prompt, max_tokens, temperature, top_p, top_k, min_p, repeat_penalty, callback);
    } catch (const std::exception &e) {
        set_error(std::string("推理出现异常：") + e.what());
        return -1;
    } catch (...) {
        set_error("推理出现未知异常");
        return -1;
    }
}

static jint generate_impl(
        JNIEnv *env, jlong handle, jstring prompt, jint max_tokens,
        jfloat temperature, jfloat top_p, jint top_k, jfloat min_p, jfloat repeat_penalty, jobject callback) {
    auto *h = (Handle *) (intptr_t) handle;
    g_last_error.clear();
    if (!h || !h->ctx) { set_error("模型尚未加载"); return -1; }
    std::lock_guard<std::mutex> lk(g_gen_mutex);

    jclass cb_cls = env->GetObjectClass(callback);
    jmethodID on_piece = env->GetMethodID(cb_cls, "onPiece", "(Ljava/lang/String;)Z");
    if (!on_piece) { set_error("回调接口不匹配"); return -1; }

    const llama_vocab *vocab = llama_model_get_vocab(h->model);
    std::string text = jstr(env, prompt);

    // 先问长度（返回负数的绝对值），再真正分词；对话模板已带特殊符号，所以 parse_special=true
    int32_t need = -llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), nullptr, 0, true, true);
    if (need <= 0) { set_error("分词失败"); return -1; }
    std::vector<llama_token> toks(need);
    if (llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), toks.data(), need, true, true) < 0) {
        set_error("分词失败"); return -1;
    }
    if ((int) toks.size() >= h->n_ctx - 8) return -2;

    // —— KV 缓存复用 ——
    // 找出新提示词与缓存里已有 token 的最长公共前缀，把后面的部分从 KV 里删掉，只解码新增的 token。
    // 至少要重新解码最后一个 token（需要它的 logits）。个别模型（循环/滑窗注意力）不支持只删一段，
    // llama_memory_seq_rm 返回 false 时退回整段重算，保证结果正确。
    llama_memory_t mem = llama_get_memory(h->ctx);
    size_t common = 0;
    const size_t lim = std::min(h->cache.size(), toks.size());
    while (common < lim && h->cache[common] == toks[common]) common++;
    if (common >= toks.size()) common = toks.size() - 1;
    if (common > 0) {
        if (!llama_memory_seq_rm(mem, 0, (llama_pos) common, -1)) { llama_memory_clear(mem, true); common = 0; }
    } else {
        llama_memory_clear(mem, true);
    }
    h->cache.resize(common);
    h->last_reused = (int) common;
    h->last_prompt_total = (int) toks.size();
    llama_perf_context_reset(h->ctx);

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (temperature <= 0.01f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k > 0 ? top_k : 40));  // 先截断候选，小模型更不容易胡言乱语
        if (min_p > 0.001f) llama_sampler_chain_add(smpl, llama_sampler_init_min_p(min_p, 1));
        if (repeat_penalty > 1.001f)  // 重复惩罚放在 top-k 之后，只扫候选词，不拖慢
            llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, repeat_penalty, 0.0f, 0.0f));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    const int batch_sz = std::max(1, (int) llama_n_batch(h->ctx));
    int generated = 0;
    int rc = 0;

    // 1) 只分块处理“新增”的提示词
    for (size_t off = common; off < toks.size(); off += batch_sz) {
        int cnt = (int) std::min<size_t>(batch_sz, toks.size() - off);
        if (llama_decode(h->ctx, llama_batch_get_one(toks.data() + off, cnt)) != 0) {
            set_error("处理提示词失败");
            llama_memory_clear(mem, true); h->cache.clear();  // KV 状态不可信，丢弃
            rc = -1; break;
        }
        h->cache.insert(h->cache.end(), toks.begin() + off, toks.begin() + off + cnt);
    }

    // 2) 逐 token 生成
    std::string pending;  // 还没凑成完整 UTF-8 字符的字节
    char piece[256];
    while (rc == 0 && generated < max_tokens) {
        if ((int) h->cache.size() >= h->n_ctx - 1) break;  // 上下文满了，正常结束
        llama_token tok = llama_sampler_sample(smpl, h->ctx, -1);
        if (llama_vocab_is_eog(vocab, tok)) break;
        int32_t pl = llama_token_to_piece(vocab, tok, piece, sizeof(piece), 0, true);
        if (pl > 0) pending.append(piece, (size_t) pl);
        size_t ok = complete_utf8_prefix(pending);
        bool stop = false;
        if (ok > 0) {
            jstring js = to_jstring(env, pending.substr(0, ok));
            pending.erase(0, ok);
            jboolean go = env->CallBooleanMethod(callback, on_piece, js);
            env->DeleteLocalRef(js);
            if (env->ExceptionCheck()) { env->ExceptionClear(); stop = true; }
            else if (!go) stop = true;
        }
        generated++;
        if (stop) break;  // 这个 token 没有解码，也就没有进入 KV，缓存保持一致
        if (llama_decode(h->ctx, llama_batch_get_one(&tok, 1)) != 0) {
            set_error("生成过程中解码失败");
            llama_memory_clear(mem, true); h->cache.clear();
            rc = -1; break;
        }
        h->cache.push_back(tok);
    }
    llama_sampler_free(smpl);
    return rc == 0 ? generated : rc;
}

}  // extern "C"

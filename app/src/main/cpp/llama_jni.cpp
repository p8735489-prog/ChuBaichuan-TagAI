// 本地推理引擎 JNI 层：只依赖 llama.h 的公开 API。
// 思路参考 PocketPal 使用的 llama.rn（llama.cpp 的移动端封装，MIT）：
// 加载 GGUF -> 按模型内置聊天模板拼提示词 -> 分块解码 -> 采样 -> 逐段回调。
// llama.cpp: Copyright (c) 2023-2026 The ggml authors, MIT License.
#include <jni.h>
#include <string>
#include <vector>
#include <algorithm>
#include <mutex>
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
};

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

JNIEXPORT jlong JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeLoad(
        JNIEnv *env, jobject, jstring path, jint n_ctx, jint n_threads, jstring device, jboolean vocab_only,
        jint gpu_layers, jint load_mode, jint repack) {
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
    if (!vocab_only) {
        llama_context_params cp = llama_context_default_params();
        cp.n_ctx = (uint32_t) std::max(512, (int) n_ctx);
        cp.n_batch = 512;
        cp.n_threads = std::max(1, (int) n_threads);
        cp.n_threads_batch = cp.n_threads;
        h->ctx = llama_init_from_model(model, cp);
        if (!h->ctx) {
            llama_model_free(model);
            delete h;
            set_error("创建推理上下文失败（内存可能不足，请换更小的模型或调小上下文）");
            return 0;
        }
        h->n_ctx = (int) llama_n_ctx(h->ctx);
    }
    return (jlong) (intptr_t) h;
}

JNIEXPORT void JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto *h = (Handle *) (intptr_t) handle;
    if (!h) return;
    if (h->ctx) llama_free(h->ctx);
    if (h->model) llama_model_free(h->model);
    delete h;
}

// 把对话套上模型自带的聊天模板；模板缺失/不支持时退回 chatml。返回提示词。
JNIEXPORT jstring JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeApplyTemplate(
        JNIEnv *env, jobject, jlong handle, jobjectArray roles, jobjectArray contents) {
    auto *h = (Handle *) (intptr_t) handle;
    if (!h) return to_jstring(env, "");
    jsize n = env->GetArrayLength(roles);
    std::vector<std::string> r(n), c(n);
    std::vector<llama_chat_message> msgs(n);
    for (jsize i = 0; i < n; i++) {
        r[i] = jstr(env, (jstring) env->GetObjectArrayElement(roles, i));
        c[i] = jstr(env, (jstring) env->GetObjectArrayElement(contents, i));
        msgs[i] = {r[i].c_str(), c[i].c_str()};
    }
    const char *tmpl = llama_model_chat_template(h->model, nullptr);
    std::vector<char> buf(1 << 14);
    int32_t len = llama_chat_apply_template(tmpl ? tmpl : "chatml", msgs.data(), msgs.size(), true, buf.data(), (int32_t) buf.size());
    if (len < 0) len = llama_chat_apply_template("chatml", msgs.data(), msgs.size(), true, buf.data(), (int32_t) buf.size());
    if (len > (int32_t) buf.size()) {
        buf.resize(len);
        len = llama_chat_apply_template(tmpl ? tmpl : "chatml", msgs.data(), msgs.size(), true, buf.data(), (int32_t) buf.size());
        if (len < 0) len = llama_chat_apply_template("chatml", msgs.data(), msgs.size(), true, buf.data(), (int32_t) buf.size());
    }
    if (len < 0) { set_error("聊天模板应用失败"); return to_jstring(env, ""); }
    return to_jstring(env, std::string(buf.data(), (size_t) len));
}

static jint generate_impl(JNIEnv *env, jlong handle, jstring prompt, jint max_tokens,
                          jfloat temperature, jfloat top_p, jint top_k, jfloat repeat_penalty, jobject callback);

// 返回：>=0 生成的 token 数；-1 出错（见 nativeLastError）；-2 提示词超过上下文
// callback: Kotlin 的 (String) -> Boolean 对象，返回 false 表示停止。
JNIEXPORT jint JNICALL
Java_Shirakawa_LocalCueWord_llm_LlamaNative_nativeGenerate(
        JNIEnv *env, jobject self, jlong handle, jstring prompt, jint max_tokens,
        jfloat temperature, jfloat top_p, jint top_k, jfloat repeat_penalty, jobject callback) {
    try {
        return generate_impl(env, handle, prompt, max_tokens, temperature, top_p, top_k, repeat_penalty, callback);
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
        jfloat temperature, jfloat top_p, jint top_k, jfloat repeat_penalty, jobject callback) {
    auto *h = (Handle *) (intptr_t) handle;
    g_last_error.clear();
    if (!h || !h->ctx) { set_error("模型尚未加载"); return -1; }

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

    // 每一轮都清空缓存、整段重新计算：实现简单，且历史由上层按条数裁剪
    llama_memory_clear(llama_get_memory(h->ctx), true);

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (temperature <= 0.01f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k > 0 ? top_k : 40));  // 先截断候选，小模型更不容易胡言乱语
        if (repeat_penalty > 1.001f)  // 重复惩罚放在 top-k 之后，只扫候选词，不拖慢
            llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, repeat_penalty, 0.0f, 0.0f));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    const int batch_sz = (int) llama_n_batch(h->ctx);
    int generated = 0;
    int rc = 0;

    // 1) 分块处理提示词
    for (size_t off = 0; off < toks.size(); off += batch_sz) {
        int cnt = (int) std::min<size_t>(batch_sz, toks.size() - off);
        if (llama_decode(h->ctx, llama_batch_get_one(toks.data() + off, cnt)) != 0) {
            set_error("处理提示词失败"); rc = -1; break;
        }
    }

    // 2) 逐 token 生成
    std::string pending;  // 还没凑成完整 UTF-8 字符的字节
    char piece[256];
    while (rc == 0 && generated < max_tokens) {
        if ((int) toks.size() + generated >= h->n_ctx - 1) break;  // 上下文满了，正常结束
        llama_token tok = llama_sampler_sample(smpl, h->ctx, -1);
        if (llama_vocab_is_eog(vocab, tok)) break;
        int32_t pl = llama_token_to_piece(vocab, tok, piece, sizeof(piece), 0, true);
        if (pl > 0) pending.append(piece, (size_t) pl);
        size_t ok = complete_utf8_prefix(pending);
        if (ok > 0) {
            jstring js = to_jstring(env, pending.substr(0, ok));
            pending.erase(0, ok);
            jboolean go = env->CallBooleanMethod(callback, on_piece, js);
            env->DeleteLocalRef(js);
            if (env->ExceptionCheck()) { env->ExceptionClear(); break; }
            if (!go) { generated++; break; }
        }
        generated++;
        if (llama_decode(h->ctx, llama_batch_get_one(&tok, 1)) != 0) {
            set_error("生成过程中解码失败"); rc = -1; break;
        }
    }
    llama_sampler_free(smpl);
    return rc == 0 ? generated : rc;
}

}  // extern "C"

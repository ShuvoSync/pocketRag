#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "llama.h"

#define LOG_TAG "PocketRAG-JNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static llama_model *g_model = nullptr;
static llama_context *g_ctx = nullptr;
static std::atomic<bool> g_stop_requested{false};
static bool g_backend_initialized = false;

// Decodes complete UTF-8 codepoints from the front of s into UTF-16 (jchar)
// code units. Incomplete sequences at the end are left untouched so a token
// split in the middle of a multi-byte character is emitted only when complete.
static size_t decodeUtf8Prefix(const std::string & s, std::vector<jchar> & out) {
    auto isCont = [](unsigned char c) { return (c & 0xC0) == 0x80; };
    size_t i = 0;
    while (i < s.size()) {
        const unsigned char c = static_cast<unsigned char>(s[i]);
        int need = 0;
        uint32_t cp = 0;
        if (c < 0x80) {
            need = 1;
            cp = c;
        } else if ((c & 0xE0) == 0xC0) {
            need = 2;
            cp = c & 0x1F;
        } else if ((c & 0xF0) == 0xE0) {
            need = 3;
            cp = c & 0x0F;
        } else if ((c & 0xF8) == 0xF0) {
            need = 4;
            cp = c & 0x07;
        } else {
            i += 1;
            out.push_back(static_cast<jchar>(0xFFFD));
            continue;
        }

        if (i + static_cast<size_t>(need) > s.size()) {
            break; // Incomplete sequence at the end; wait for the next piece.
        }

        bool valid = true;
        for (int k = 1; k < need; ++k) {
            const unsigned char cc = static_cast<unsigned char>(s[i + k]);
            if (!isCont(cc)) {
                valid = false;
                break;
            }
            cp = (cp << 6) | (cc & 0x3F);
        }
        // Reject malformed, overlong, surrogate and out-of-range sequences.
        if (!valid ||
            (need == 2 && cp < 0x80) ||
            (need == 3 && cp < 0x800) ||
            (need == 4 && cp < 0x10000) ||
            cp > 0x10FFFF ||
            (cp >= 0xD800 && cp <= 0xDFFF)) {
            i += 1;
            out.push_back(static_cast<jchar>(0xFFFD));
            continue;
        }

        i += static_cast<size_t>(need);
        if (cp <= 0xFFFF) {
            out.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    return i;
}

// Emits complete characters through java.lang.String(jchar[]), avoiding
// NewStringUTF's Modified-UTF-8 requirements and partial-sequence aborts.
static void flushUtf8(
        JNIEnv * env, jobject callback, jmethodID on_token,
        std::string & pending, bool final_flush) {
    if (pending.empty()) return;

    std::vector<jchar> utf16;
    size_t consumed = decodeUtf8Prefix(pending, utf16);
    if (final_flush && consumed < pending.size()) {
        // Remaining bytes at the end are an incomplete or malformed sequence.
        utf16.push_back(static_cast<jchar>(0xFFFD));
        consumed = pending.size();
    }
    pending.erase(0, consumed);
    if (utf16.empty()) return;

    jstring jtoken = env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
    if (jtoken != nullptr) {
        env->CallVoidMethod(callback, on_token, jtoken);
        env->DeleteLocalRef(jtoken);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            g_stop_requested.store(true);
        }
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_pocketrag_llm_LlamaEngine_nativeLoad(
        JNIEnv * env, jobject, jstring model_path, jint n_ctx, jint n_threads) {
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
    g_stop_requested.store(false);

    const char *path = env->GetStringUTFChars(model_path, nullptr);
    if (!path) return JNI_FALSE;
    llama_backend_init();
    g_backend_initialized = true;

    llama_model_params mparams = llama_model_default_params();
    g_model = llama_model_load_from_file(path, mparams);
    env->ReleaseStringUTFChars(model_path, path);

    if (!g_model) {
        LOGE("Failed to load GGUF model");
        return JNI_FALSE;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = n_ctx > 0 ? n_ctx : 2048;
    cparams.n_threads = n_threads > 0 ? n_threads : 4;
    cparams.n_threads_batch = cparams.n_threads;

    g_ctx = llama_init_from_model(g_model, cparams);
    if (!g_ctx) {
        LOGE("Failed to create llama_context");
        llama_model_free(g_model);
        g_model = nullptr;
        return JNI_FALSE;
    }

    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_pocketrag_llm_LlamaEngine_nativeGenerate(
        JNIEnv * env, jobject, jstring prompt, jint max_tokens, jobject callback) {
    if (!g_model || !g_ctx || !callback) return;

    g_stop_requested.store(false);

    const llama_vocab *vocab = llama_model_get_vocab(g_model);

    const char *prompt_cstr = env->GetStringUTFChars(prompt, nullptr);
    if (!prompt_cstr) return;
    std::string prompt_str(prompt_cstr);
    env->ReleaseStringUTFChars(prompt, prompt_cstr);

    // 1. Tokenize prompt
    int n_prompt_tokens = -llama_tokenize(
        vocab, prompt_str.c_str(), static_cast<int32_t>(prompt_str.size()),
        nullptr, 0, /*add_special=*/true, /*parse_special=*/true
    );
    if (n_prompt_tokens <= 0) return;

    std::vector<llama_token> prompt_tokens(n_prompt_tokens);
    n_prompt_tokens = llama_tokenize(
        vocab, prompt_str.c_str(), static_cast<int32_t>(prompt_str.size()),
        prompt_tokens.data(), n_prompt_tokens, /*add_special=*/true, /*parse_special=*/true
    );
    if (n_prompt_tokens <= 0) return;

    // Keep prompt + generated output inside the context window.
    const int n_ctx = static_cast<int>(llama_n_ctx(g_ctx));
    int budget = max_tokens > 0 ? max_tokens : 256;
    if (n_ctx <= 0 || n_prompt_tokens >= n_ctx) {
        LOGE("Prompt (%d tokens) too large for n_ctx (%d)", n_prompt_tokens, n_ctx);
        return;
    }
    if (budget > n_ctx - n_prompt_tokens) budget = n_ctx - n_prompt_tokens;

    // Clear KV cache for a fresh single-turn RAG prompt.
    // llama_kv_cache_clear() was removed; current llama.cpp uses the memory API.
    llama_memory_clear(llama_get_memory(g_ctx), true);

    // 2. Evaluate prompt batch
    llama_batch batch = llama_batch_get_one(prompt_tokens.data(), n_prompt_tokens);
    if (llama_decode(g_ctx, batch) != 0) {
        LOGE("llama_decode failed on prompt");
        return;
    }

    // 3. Build sampler chain (temp + dist; swap in llama_sampler_init_greedy() for deterministic)
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler *sampler = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(0.3f));
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    jclass cb_class = env->GetObjectClass(callback);
    jmethodID on_token = cb_class
        ? env->GetMethodID(cb_class, "onToken", "(Ljava/lang/String;)V")
        : nullptr;
    if (cb_class) env->DeleteLocalRef(cb_class);
    if (!on_token) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        llama_sampler_free(sampler);
        return;
    }

    std::string utf8_pending;
    int generated = 0;

    // 4. Autoregressive decode loop
    while (generated < budget && !g_stop_requested.load()) {
        // llama_sampler_sample() samples and accepts the token in the chain.
        llama_token token = llama_sampler_sample(sampler, g_ctx, -1);

        if (llama_vocab_is_eog(vocab, token)) {
            break;
        }

        char piece[256];
        int n_chars = llama_token_to_piece(vocab, token, piece, sizeof(piece), /*lstrip=*/0, /*special=*/false);
        if (n_chars > 0) {
            utf8_pending.append(piece, n_chars);
            flushUtf8(env, callback, on_token, utf8_pending, /*final_flush=*/false);
        }

        llama_token next_token = token;
        llama_batch next_batch = llama_batch_get_one(&next_token, 1);
        if (llama_decode(g_ctx, next_batch) != 0) {
            LOGE("llama_decode failed during generation");
            break;
        }

        ++generated;
    }

    flushUtf8(env, callback, on_token, utf8_pending, /*final_flush=*/true);
    llama_sampler_free(sampler);
}

extern "C" JNIEXPORT void JNICALL
Java_com_pocketrag_llm_LlamaEngine_nativeStop(JNIEnv *, jobject) {
    g_stop_requested.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_pocketrag_llm_LlamaEngine_nativeUnload(JNIEnv *, jobject) {
    if (g_ctx) {
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_model) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
    if (g_backend_initialized) {
        llama_backend_free();
        g_backend_initialized = false;
    }
}

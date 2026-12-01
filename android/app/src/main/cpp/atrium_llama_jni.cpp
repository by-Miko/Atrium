#include <jni.h>
#include <string>
#include <vector>
#include <atomic>
#include <mutex>
#include <algorithm>
#include <android/log.h>
#include "llama.h"
#include "common.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "AtriumLlama", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AtriumLlama", __VA_ARGS__)

static llama_model * g_model = nullptr;
static llama_context * g_ctx = nullptr;
static std::atomic<bool> g_abort{false};
static std::mutex g_llama_mutex;

static bool atrium_abort_callback(void * data) {
    auto * flag = static_cast<std::atomic<bool> *>(data);
    return flag != nullptr && flag->load();
}

static size_t valid_utf8_prefix_len(const std::string & s) {
    size_t i = 0;
    size_t n = s.size();
    while (i < n) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        size_t seq_len = 0;
        if (c <= 0x7F) {
            seq_len = 1;
        } else if ((c & 0xE0) == 0xC0) {
            seq_len = 2;
        } else if ((c & 0xF0) == 0xE0) {
            seq_len = 3;
        } else if ((c & 0xF8) == 0xF0) {
            seq_len = 4;
        } else {
            i += 1;
            continue;
        }
        if (i + seq_len > n) {
            break;
        }
        bool valid_cont = true;
        for (size_t j = 1; j < seq_len; ++j) {
            if ((static_cast<unsigned char>(s[i + j]) & 0xC0) != 0x80) {
                valid_cont = false;
                break;
            }
        }
        if (!valid_cont) {
            i += 1;
            continue;
        }
        i += seq_len;
    }
    return i;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_bymiko_atrium_AtriumLocalAiPlugin_nativeInit(JNIEnv *, jobject) {
    llama_backend_init();
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_bymiko_atrium_AtriumLocalAiPlugin_nativeAbort(JNIEnv *, jobject) {
    g_abort.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_bymiko_atrium_AtriumLocalAiPlugin_nativeFree(JNIEnv *, jobject) {
    g_abort.store(true);
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    if (g_ctx != nullptr) {
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
    LOGI("GGUF model and context freed from RAM");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_bymiko_atrium_AtriumLocalAiPlugin_nativeLoadModel(JNIEnv * env, jobject, jstring jpath, jint nCtx) {
    g_abort.store(true);
    std::lock_guard<std::mutex> lock(g_llama_mutex);

    if (g_ctx != nullptr) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model != nullptr) { llama_model_free(g_model); g_model = nullptr; }

    const char * path = env->GetStringUTFChars(jpath, nullptr);
    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    g_model = llama_model_load_from_file(path, mparams);
    env->ReleaseStringUTFChars(jpath, path);

    if (g_model == nullptr) {
        LOGE("Failed to load GGUF model");
        return JNI_FALSE;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = nCtx >= 3072 ? nCtx : 3072;
    cparams.n_batch = 512;
    cparams.n_ubatch = 512;
    cparams.n_threads = 6;
    cparams.n_threads_batch = 6;

    g_ctx = llama_init_from_model(g_model, cparams);
    if (g_ctx == nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
        LOGE("Failed to create llama context");
        return JNI_FALSE;
    }

    llama_set_abort_callback(g_ctx, atrium_abort_callback, &g_abort);
    g_abort.store(false);
    LOGI("GGUF model loaded successfully (n_ctx=%d)", cparams.n_ctx);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_bymiko_atrium_AtriumLocalAiPlugin_nativeGenerate(
    JNIEnv * env,
    jobject thiz,
    jstring jprompt,
    jfloat temp,
    jint maxTokens
) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    if (g_model == nullptr || g_ctx == nullptr) {
        return env->NewStringUTF("");
    }
    g_abort.store(false);
    llama_kv_cache_clear(g_ctx);

    const char * promptCStr = env->GetStringUTFChars(jprompt, nullptr);
    std::string prompt(promptCStr);
    env->ReleaseStringUTFChars(jprompt, promptCStr);

    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    std::vector<llama_token> tokens(prompt.size() + 32);
    int n_tokens = llama_tokenize(vocab, prompt.c_str(), (int)prompt.size(), tokens.data(), (int)tokens.size(), true, true);
    if (n_tokens < 0) {
        tokens.resize(-n_tokens);
        n_tokens = llama_tokenize(vocab, prompt.c_str(), (int)prompt.size(), tokens.data(), (int)tokens.size(), true, true);
    }
    if (n_tokens <= 0) {
        return env->NewStringUTF("");
    }
    tokens.resize(n_tokens);

    int n_ctx = (int)llama_n_ctx(g_ctx);
    int max_prompt_tokens = std::max(256, n_ctx - 256);
    if ((int)tokens.size() > max_prompt_tokens) {
        // Keep system prompt prefix (first 512 tokens) + most recent dialogue tail
        int keep_head = std::min(512, max_prompt_tokens / 2);
        int keep_tail = max_prompt_tokens - keep_head;
        std::vector<llama_token> trimmed;
        trimmed.reserve(max_prompt_tokens);
        trimmed.insert(trimmed.end(), tokens.begin(), tokens.begin() + keep_head);
        trimmed.insert(trimmed.end(), tokens.end() - keep_tail, tokens.end());
        tokens = std::move(trimmed);
    }

    jclass cls = env->GetObjectClass(thiz);
    jmethodID onTokenMid = env->GetMethodID(cls, "onNativeToken", "(Ljava/lang/String;)V");

    const int n_batch = 512;
    for (int offset = 0; offset < (int)tokens.size(); offset += n_batch) {
        if (g_abort.load()) {
            return env->NewStringUTF("");
        }
        int chunk_len = std::min(n_batch, (int)tokens.size() - offset);
        llama_batch batch = llama_batch_get_one(tokens.data() + offset, chunk_len);
        if (llama_decode(g_ctx, batch) != 0) {
            LOGE("llama_decode failed during prompt chunk at offset %d", offset);
            return env->NewStringUTF("");
        }
    }

    auto sparams = llama_sampler_chain_default_params();
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.92f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp > 0.0f ? temp : 0.75f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    std::string fullResponse;
    std::string pendingUtf8;
    int limit = maxTokens > 0 ? maxTokens : 512;

    for (int i = 0; i < limit; ++i) {
        if (g_abort.load()) break;
        if ((int)tokens.size() + i >= n_ctx - 8) break;

        llama_token new_token = llama_sampler_sample(smpl, g_ctx, -1);
        if (llama_vocab_is_eog(vocab, new_token)) break;

        char piece[256];
        int n_piece = llama_token_to_piece(vocab, new_token, piece, sizeof(piece), 0, true);
        if (n_piece > 0) {
            pendingUtf8.append(piece, n_piece);
            size_t validLen = valid_utf8_prefix_len(pendingUtf8);
            if (validLen > 0) {
                std::string emitStr = pendingUtf8.substr(0, validLen);
                pendingUtf8.erase(0, validLen);
                fullResponse += emitStr;
                if (onTokenMid != nullptr) {
                    jstring jtok = env->NewStringUTF(emitStr.c_str());
                    if (jtok != nullptr) {
                        env->CallVoidMethod(thiz, onTokenMid, jtok);
                        env->DeleteLocalRef(jtok);
                    }
                }
            }
        }

        llama_batch next_batch = llama_batch_get_one(&new_token, 1);
        if (llama_decode(g_ctx, next_batch) != 0) break;
    }

    llama_sampler_free(smpl);
    size_t finalValid = valid_utf8_prefix_len(fullResponse);
    std::string safeFinal = fullResponse.substr(0, finalValid);
    return env->NewStringUTF(safeFinal.c_str());
}
// SPDX-License-Identifier: GPL-3.0-only
// Adapted from kyoro1123/Baybook, app/src/main/cpp (08f3acbe16ff38150d1826379477c64141d25bfe).
// WildString changes: Android CPU-only, isolated builds and per-paragraph JNI.

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>

#include "llama.h"
#include "utf8.h"

namespace {

struct CancelState {
    std::mutex mu;
    int64_t active_token = 0;
    std::atomic<bool> cancelled{false};
    std::vector<int64_t> pre_cancelled;

    bool begin(int64_t token) {
        std::lock_guard<std::mutex> lock(mu);
        if (token != 0) {
            auto it = std::find(pre_cancelled.begin(), pre_cancelled.end(), token);
            if (it != pre_cancelled.end()) {
                pre_cancelled.erase(it);
                return false;
            }
        }
        active_token = token;
        cancelled.store(false, std::memory_order_release);
        return true;
    }

    void cancel(int64_t token) {
        std::lock_guard<std::mutex> lock(mu);
        if (token == 0) return;
        if (active_token == token) {
            cancelled.store(true, std::memory_order_release);
            return;
        }
        if (std::find(pre_cancelled.begin(), pre_cancelled.end(), token) == pre_cancelled.end()) {
            if (pre_cancelled.size() >= 64) pre_cancelled.erase(pre_cancelled.begin());
            pre_cancelled.push_back(token);
        }
    }

    void end(int64_t token) {
        std::lock_guard<std::mutex> lock(mu);
        if (active_token == token) {
            active_token = 0;
            cancelled.store(false, std::memory_order_release);
        }
    }

    bool is_cancelled() const {
        return cancelled.load(std::memory_order_acquire);
    }
};

struct CancelGuard {
    CancelState & state;
    int64_t token;
    bool active;

    CancelGuard(CancelState & s, int64_t t) : state(s), token(t), active(s.begin(t)) {}
    ~CancelGuard() {
        if (active) state.end(token);
    }
};

struct TranslationEngine {
    std::string model_path;
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;

    ~TranslationEngine() {
        // Free context before releasing its backing model.
        if (ctx) llama_free(ctx);
        if (model) llama_model_free(model);
    }
};

CancelState g_mt_cancel;
std::mutex g_mt_mu;
std::unique_ptr<TranslationEngine> g_mt_engine;
std::once_flag g_llama_init;

bool mt_abort_cb(void *) {
    return g_mt_cancel.is_cancelled();
}

TranslationEngine * ensure_mt_engine(const std::string & model_path, int threads) {
    std::call_once(g_llama_init, [] { llama_backend_init(); });
    if (g_mt_engine && g_mt_engine->model_path == model_path) {
        return g_mt_engine.get();
    }
    // Release any previous ~1.35 GB model before loading another one.
    g_mt_engine.reset();
    auto candidate = std::make_unique<TranslationEngine>();
    candidate->model_path = model_path;
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    candidate->model = llama_model_load_from_file(model_path.c_str(), mp);
    if (!candidate->model) throw std::runtime_error("Translation model load failed");
    if (g_mt_cancel.is_cancelled()) return nullptr;
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = cp.n_batch = 4096;
    cp.n_ubatch = 128;
    cp.n_threads = cp.n_threads_batch = fit_threads(threads);
    cp.op_offload = false;
    candidate->ctx = llama_init_from_model(candidate->model, cp);
    if (!candidate->ctx) throw std::runtime_error("Translation context failed");
    g_mt_engine = std::move(candidate);
    return g_mt_engine.get();
}

// Hy-MT3 default translation instructions are in the source language.
std::string translate(llama_model * model, llama_context * ctx, const std::string & text, bool to_en, int threads) {
    std::string message =
        to_en ? "将以下文本翻译为英语，注意只需要输出翻译后的结果，不要额外解释：\n\n"
              : "Translate the following text into Chinese. Note that you should only output the translated result "
                "without any additional explanation:\n\n";
    message += text;
    llama_chat_message chat{"user", message.c_str()};
    // This GGUF's BOS marker makes llama.cpp detect Hunyuan VL, which puts
    // the user marker after the text. Hy-MT3 needs BOS, User, text, Assistant.
    constexpr const char * tmpl = "hunyuan-dense";
    const int length = llama_chat_apply_template(tmpl, &chat, 1, true, nullptr, 0);
    if (length <= 0) throw std::runtime_error("Unsupported translation template");
    std::string prompt(length, '\0');
    llama_chat_apply_template(tmpl, &chat, 1, true, prompt.data(), length);

    const auto * vocab = llama_model_get_vocab(model);
    std::vector<llama_token> tokens(llama_n_batch(ctx));
    // The built-in template omits the opening marker required by Hy-MT3.
    tokens[0] = llama_vocab_bos(vocab);
    const int n = llama_tokenize(vocab, prompt.data(), length, tokens.data() + 1, tokens.size() - 1, false, true);
    if (n <= 0) throw std::runtime_error("Translation prompt exceeds context");
    tokens.resize(n + 1);
    llama_set_abort_callback(ctx, mt_abort_cb, nullptr);
    llama_memory_clear(llama_get_memory(ctx), true);

    std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler(
        llama_sampler_chain_init(llama_sampler_chain_default_params()), llama_sampler_free);
    llama_sampler_chain_add(sampler.get(), llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, 1.05f, 0, 0));
    llama_sampler_chain_add(sampler.get(), llama_sampler_init_top_k(20));
    llama_sampler_chain_add(sampler.get(), llama_sampler_init_top_p(0.6f, 1));
    llama_sampler_chain_add(sampler.get(), llama_sampler_init_temp(0.7f));
    llama_sampler_chain_add(sampler.get(), llama_sampler_init_dist(0));

    std::unique_ptr<llama_batch_ext, decltype(&llama_batch_ext_free)> batch(llama_batch_ext_init(ctx),
                                                                            llama_batch_ext_free);
    std::string output;
    llama_pos pos = 0;
    while (pos < static_cast<llama_pos>(llama_n_ctx(ctx))) {
        if (g_mt_cancel.is_cancelled()) return "";
        llama_batch_ext_clear(batch.get());
        for (auto token : tokens) {
            int idx = llama_batch_ext_add_token(batch.get(), 0, token);
            if (idx < 0 || !llama_batch_ext_set_pos(batch.get(), idx, &pos))
                throw std::runtime_error("Invalid translation token");
            ++pos;
        }
        const int count = fit_threads(threads);
        llama_set_n_threads(ctx, count, count);
        if (!llama_batch_ext_set_output_logits(batch.get(), tokens.size() - 1, true) ||
            llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) {
            if (g_mt_cancel.is_cancelled()) return "";
            throw std::runtime_error("Translation decode failed");
        }
        const auto token = llama_sampler_sample(sampler.get(), ctx, -1);
        if (llama_vocab_is_eog(vocab, token)) {
            if (output.find_first_not_of(" \n\r\t") == output.npos) throw std::runtime_error("Empty translation");
            return output;
        }
        char piece[512];
        const int bytes = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, false);
        if (bytes < 0) throw std::runtime_error("Translation token too long");
        output.append(piece, bytes);
        tokens.assign(1, token);
    }
    throw std::runtime_error("Translation incomplete");
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL Java_com_wildstring_app_data_OnDeviceReaderJni_translate(
    JNIEnv * env, jobject, jstring path, jstring text, jstring target, jint threads, jlong token) {
    try {
        const auto lang = utf8(env, target);
        if (lang != "zh-CN" && lang != "en") throw std::runtime_error("Unsupported target");
        const auto model_path = utf8(env, path);
        const auto paragraph = java_text(env, text);
        const auto parts = passages(paragraph, 768);

        std::lock_guard<std::mutex> lock(g_mt_mu);
        CancelGuard guard(g_mt_cancel, static_cast<int64_t>(token));
        if (!guard.active) return env->NewStringUTF("");
        TranslationEngine * engine = ensure_mt_engine(model_path, threads);
        if (!engine || g_mt_cancel.is_cancelled()) return env->NewStringUTF("");

        std::string output;
        for (auto part : parts) {
            if (g_mt_cancel.is_cancelled()) return env->NewStringUTF("");
            if (!output.empty() && lang == "en") output += ' ';
            auto chunk = translate(engine->model, engine->ctx, utf8_from_u32(part), lang == "en", threads);
            if (g_mt_cancel.is_cancelled()) return env->NewStringUTF("");
            output += chunk;
        }
        // Convert only after joining model tokens, which may split a UTF-8 character.
        std::vector<jchar> units;
        for (size_t i = 0; i < output.size();) {
            auto cp = utf8_next(output, i);
            if (cp >= 0x10000) {
                cp -= 0x10000;
                units.push_back(0xd800 + (cp >> 10));
                cp = 0xdc00 + (cp & 0x3ff);
            }
            units.push_back(cp);
        }
        return env->NewString(units.data(), units.size());
    } catch (const std::exception &) {
        if (g_mt_cancel.is_cancelled()) return env->NewStringUTF("");
        env->ThrowNew(env->FindClass("java/io/IOException"), "Offline translation failed");
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL Java_com_wildstring_app_data_OnDeviceReaderJni_cancelTranslation(
    JNIEnv *, jobject, jlong token) {
    g_mt_cancel.cancel(static_cast<int64_t>(token));
}

extern "C" JNIEXPORT void JNICALL Java_com_wildstring_app_data_OnDeviceReaderJni_releaseTranslation(
    JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mt_mu);
    g_mt_engine.reset();
}

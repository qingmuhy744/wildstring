// SPDX-License-Identifier: GPL-3.0-only
// Adapted from kyoro1123/Baybook, app/src/main/cpp (08f3acbe16ff38150d1826379477c64141d25bfe).
// WildString changes: Android CPU-only, isolated builds and per-paragraph JNI.

#include <memory>

#include "llama.h"
#include "utf8.h"

namespace {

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
            llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0)
            throw std::runtime_error("Translation decode failed");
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
    JNIEnv * env, jobject, jstring path, jstring text, jstring target, jint threads) {
    try {
        const auto lang = utf8(env, target);
        if (lang != "zh-CN" && lang != "en") throw std::runtime_error("Unsupported target");
        const auto paragraph = java_text(env, text);
        const auto parts = passages(paragraph, 768);

        llama_backend_init();
        llama_model_params mp = llama_model_default_params();
        mp.n_gpu_layers = 0;
        std::unique_ptr<llama_model, decltype(&llama_model_free)> model(
            llama_model_load_from_file(utf8(env, path).c_str(), mp), llama_model_free);
        if (!model) throw std::runtime_error("Translation model load failed");
        llama_context_params cp = llama_context_default_params();
        cp.n_ctx = cp.n_batch = 4096;
        cp.n_ubatch = 128;
        cp.n_threads = cp.n_threads_batch = fit_threads(threads);
        cp.op_offload = false;
        std::unique_ptr<llama_context, decltype(&llama_free)> ctx(llama_init_from_model(model.get(), cp), llama_free);
        if (!ctx) throw std::runtime_error("Translation context failed");

        std::string output;
        for (auto part : parts) {
            if (!output.empty() && lang == "en") output += ' ';
            output += translate(model.get(), ctx.get(), utf8_from_u32(part), lang == "en", threads);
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
        env->ThrowNew(env->FindClass("java/io/IOException"), "Offline translation failed");
        return nullptr;
    }
}

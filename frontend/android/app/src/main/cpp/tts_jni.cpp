// SPDX-License-Identifier: GPL-3.0-only
// Adapted from kyoro1123/Baybook, app/src/main/cpp (08f3acbe16ff38150d1826379477c64141d25bfe).
// WildString changes: Android CPU-only, isolated builds and per-paragraph JNI.

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <fstream>
#include <memory>
#include <mutex>
#include <optional>
#include <stdexcept>
#include <string>
#include <vector>

#include "ggml-cpu.h"
#include "laci-heads-en.h"
#include "laci-heads-zh.h"
#include "npy.h"
#include "utf8.h"
#include "wav.h"
#include "zac.h"
#include "zonos3-laci.h"
#include "zonos3-sampler.h"
#include "zonos3.h"
#include "zyphra_textnorm.h"

namespace {

constexpr double LOUDNESS_LUFS = -19.0;
constexpr double FMAX_HZ = 18000.0;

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

struct Engine {
    std::string backbone_path;
    std::string codec_path;
    zonos3_model model;
    zac_model codec;
    zonos3_batch_ctx batch;
    zyphra_textnorm * normalizer = nullptr;
    zonos3_laci::LaciHeads heads_zh;
    zonos3_laci::LaciHeads heads_en;

    ~Engine() {
        // Free batch KV/graphs before releasing the backend-owning model.
        zonos3_batch_free(batch);
        if (normalizer) zyphra_textnorm_delete(normalizer);
        zac_free(codec);
        zonos3_model_free(model);
    }
};

struct Codes {
    std::vector<int32_t> rows;
    int end;
};

CancelState g_cancel;
std::mutex g_engine_mu;
std::unique_ptr<Engine> g_engine;

Engine * ensure_engine(const std::string & backbone_path, const std::string & codec_path) {
    if (g_engine && g_engine->backbone_path == backbone_path && g_engine->codec_path == codec_path) {
        return g_engine.get();
    }
    // Release any previous resident engine before loading another ~1.1 GB pair.
    g_engine.reset();
    auto candidate = std::make_unique<Engine>();
    candidate->backbone_path = backbone_path;
    candidate->codec_path = codec_path;
    if (!zonos3_model_load(candidate->model, backbone_path.c_str(), false)) {
        throw std::runtime_error("Speech model load failed");
    }
    if (g_cancel.is_cancelled()) return nullptr;
    if (!zac_load(candidate->codec, codec_path.c_str(), false)) {
        throw std::runtime_error("Speech codec load failed");
    }
    candidate->normalizer = zyphra_textnorm_new(nullptr, 0);
    if (!candidate->normalizer) throw std::runtime_error("Speech normalizer init failed");
    candidate->heads_zh = zonos3_laci::LaciHeads::parse(
        std::string(reinterpret_cast<const char *>(laci_heads_zh_json), laci_heads_zh_json_len), "zh");
    candidate->heads_en = zonos3_laci::LaciHeads::parse(
        std::string(reinterpret_cast<const char *>(laci_heads_en_json), laci_heads_en_json_len), "en");
    g_engine = std::move(candidate);
    return g_engine.get();
}

// Run a single scheduler slot. LACI retains all rows until it has verified the
// passage. A retry replaces only the failed suffix, including its sampler history.
std::optional<Codes> generate(Engine & engine, const zonos3_prompt & prompt,
                              const zonos3_laci::LaciHeads & heads, int threads) {
    const auto & model = engine.model;
    int start, length;
    if (!zonos3_locate_text_span(model, prompt.ids.data(), prompt.n_rows, start, length)) return std::nullopt;
    const int frames = std::min(zonos3_generation().max_frames, static_cast<int>(model.hp.n_ctx_train) - prompt.n_rows);
    if (frames <= 0) return std::nullopt;
    const int ncb = model.hp.n_codebooks;
    const int width = ncb + 1;
    const int base = prompt.n_rows - prompt.prefill_frames;
    zonos3_laci::SessionParams params;
    params.heads = heads;
    params.n_codebooks = ncb;
    params.max_tokens = frames;
    params.seed = 0;
    params.hold = true;
    for (int i = base; i < prompt.n_rows; ++i) {
        const auto row = prompt.ids.begin() + i * width;
        params.prefill_rows.emplace_back(row, row + width);
    }
    zonos3_laci::LaciSession laci(std::move(params));
    const int required_cap = prompt.n_rows + frames;
    if (engine.batch.model != &model || engine.batch.slot_cap < required_cap ||
        engine.batch.features.probe_max_text < length) {
        const int cap = std::min(static_cast<int>(model.hp.n_ctx_train), std::max(required_cap, 2304));
        const int probe_max = std::min(cap, std::max(length, 512));
        if (!zonos3_batch_init(engine.batch, model, 1, cap, {}, {probe_max}))
            throw std::runtime_error("Speech context failed");
    }

    const auto & stream = laci.stream();
    std::vector<float> logits(model.hp.audio_vocab * ncb);
    std::optional<zonos3_laci::Continuation> retry;
    do {
        if (g_cancel.is_cancelled()) return std::nullopt;
        zonos3_slot slot;
        slot.index = 0;
        slot.active = true;
        slot.prefill = stream.size();
        slot.n_past = base + slot.prefill;
        slot.probe.text_start = start;
        slot.probe.text_len = length;
        for (const auto & h : heads.heads) slot.probe.heads.push_back({h.layer, h.head});
        zonos3_laci::ProbeControl probe;
        probe.text_len = length;
        probe.mask = laci.probe_mask();

        zonos3_sampling sampling;
        if (retry) sampling.seed = retry->seed.value_or(0);
        zonos3_sampler sampler(sampling, model.hp);
        std::vector<float> ids(prompt.ids.begin(), prompt.ids.begin() + base * width);
        for (int i = 0; i < slot.prefill; ++i) {
            const auto & row = stream[i];
            ids.insert(ids.end(), row.begin(), row.end());
            if (i >= prompt.prefill_frames) sampler.accept(std::vector<int>(row.begin(), row.begin() + ncb));
        }
        sampler.generated = 0;
        ggml_backend_cpu_set_n_threads(model.backend, fit_threads(threads));
        if (!zonos3_batch_slot_prefill(engine.batch, 0, ids.data(), slot.n_past, prompt.cond, logits.data()))
            throw std::runtime_error("Speech prefill failed");

        const int budget = retry ? retry->max_tokens : frames;
        const float * next = logits.data();
        std::vector<int32_t> sampled;
        while (true) {
            if (g_cancel.is_cancelled()) return std::nullopt;
            sampler.stop_bias = static_cast<float>(laci.stop_boost());
            sampled.clear();
            zonos3_slot_sample(model, slot, sampler, next, sampled, budget, {});
            std::optional<int> eos;
            if (slot.eos_frame >= 0) eos = std::max(0, slot.eos_frame - laci.attempt_start());
            laci.append(slot.next_ids, eos);
            if (slot.done || probe.stop) break;

            slot.probe.windows.clear();
            if (probe.mask) {
                for (const auto & w : *probe.mask)
                    slot.probe.windows.push_back({w.head.layer, w.head.head, w.lo, w.hi});
            }
            ggml_backend_cpu_set_n_threads(model.backend, fit_threads(threads));
            if (!zonos3_batch_step(engine.batch, {&slot})) throw std::runtime_error("Speech decode failed");
            laci.on_step(probe, slot.step, slot.readout.argmax, slot.readout.centroid);
            next = zonos3_batch_slot_logits(engine.batch, 0);
        }
        retry = laci.finish_attempt();
    } while (retry);

    // EOS alone may leave the final text bin unread. A capped retry that
    // ignored a skip/stall or a frame budget exhausted mid-word is incomplete.
    const auto end = laci.eos_frame();
    if (!end || *end <= 0 || !laci.detector() || !laci.detector()->done_row() ||
        std::any_of(laci.failures().begin(), laci.failures().end(), [](const auto & f) { return f.ignored; }))
        return std::nullopt;

    Codes result{{}, *end + prompt.prefill_frames};
    if (result.end + ncb - 1 > static_cast<int>(stream.size())) return std::nullopt;
    result.rows.reserve(stream.size() * ncb);
    for (const auto & row : stream) result.rows.insert(result.rows.end(), row.begin(), row.begin() + ncb);
    return result;
}

bool synthesize(Engine & engine, const std::vector<float> & speaker, std::u32string_view paragraph, int threads,
                const std::string & path) {
    const auto & model = engine.model;
    const auto & codec = engine.codec;
    zonos3_prompt_options options;
    options.speaker_embedding = speaker.data();
    // Leave the speaking rate unspecified so playback speed remains a player setting.
    options.condition_buckets.assign(model.hp.cond_bucket_counts.begin(), model.hp.cond_bucket_counts.end());
    for (auto [name, value] : {std::pair{"loudness", LOUDNESS_LUFS}, std::pair{"fmax", FMAX_HZ}}) {
        const int i = zonos3_condition_index(model, name);
        if (i >= 0) options.condition_buckets[i] = zonos3_condition_bucket(model, i, value);
    }
    const bool zh = std::any_of(paragraph.begin(), paragraph.end(), [](char32_t c) {
        return (c >= 0x3400 && c <= 0x9fff) || (c >= 0x20000 && c <= 0x323af);
    });
    const char * language = zh ? "zh" : "en";
    const auto & heads = zh ? engine.heads_zh : engine.heads_en;
    const auto input = utf8_from_u32(paragraph);
    std::unique_ptr<char, decltype(&zyphra_textnorm_free)> normalized(
        zyphra_textnorm_normalize(engine.normalizer, input.data(), input.size(), language, 2), zyphra_textnorm_free);
    const auto spoken = utf8_to_u32(normalized.get());

    // Finalize one PCM WAV across all passages without retaining a whole
    // 4,000-character paragraph's floating point audio in memory.
    std::ofstream wav;
    wav.exceptions(std::ios::badbit | std::ios::failbit);
    wav.open(path, std::ios::binary);
    const auto header = wav_pcm16_bytes({}, codec.sample_rate);
    wav.write(reinterpret_cast<const char *>(header.data()), header.size());
    uint32_t data_size = 0;
    for (auto part : passages(spoken, zh ? 220 : 600)) {
        if (g_cancel.is_cancelled()) return false;
        zonos3_prompt prompt;
        std::string error;
        if (!zonos3_build_prompt(model, utf8_from_u32(part), options, prompt, &error))
            throw std::runtime_error("Speech prompt failed");
        const auto codes = generate(engine, prompt, heads, threads);
        if (!codes) return false;

        const int height = codes->rows.size() / codec.n_codebooks;
        zac_stream stream;
        std::vector<float> pcm;
        while (stream.n_done < codes->end) {
            if (g_cancel.is_cancelled()) return false;
            ggml_backend_cpu_set_n_threads(codec.backend, fit_threads(threads));
            const int stop = std::min(stream.n_done + 16, codes->end);
            if (!zac_stream_decode(codec, stream, codes->rows.data(), height, stop, pcm))
                throw std::runtime_error("Speech codec failed");
        }
        if (g_cancel.is_cancelled()) return false;
        if (!zac_stream_flush(codec, stream, pcm)) throw std::runtime_error("Speech codec flush failed");
        const float gain = zac_output_gain(codec, -1.0);
        for (auto & sample : pcm) sample *= gain;
        zonos3_soft_limit(pcm.data(), pcm.size());
        const auto chunk = wav_pcm16_bytes(pcm, codec.sample_rate);
        // The codec needs the prefill for context. Skip its silence in the PCM payload.
        const size_t offset = header.size() + prompt.prefill_frames * zac_samples_per_frame(codec) * sizeof(int16_t);
        if (chunk.size() <= offset) throw std::runtime_error("Empty speech audio");
        wav.write(reinterpret_cast<const char *>(chunk.data() + offset), chunk.size() - offset);
        data_size += chunk.size() - offset;
    }
    const uint32_t riff_size = data_size + header.size() - 8;
    wav.seekp(4).write(reinterpret_cast<const char *>(&riff_size), 4);
    wav.seekp(header.size() - 4).write(reinterpret_cast<const char *>(&data_size), 4);
    wav.close();
    return true;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL Java_com_wildstring_app_data_OnDeviceReaderJni_synthesize(
    JNIEnv * env, jobject, jstring backbone, jstring codec, jbyteArray voice, jstring text, jint threads,
    jstring output, jlong token) {
    try {
        std::vector<uint8_t> data(env->GetArrayLength(voice));
        env->GetByteArrayRegion(voice, 0, data.size(), reinterpret_cast<jbyte *>(data.data()));
        npy::Array embedding;
        std::string error;
        if (!npy::parse(data.data(), data.size(), embedding, error) || embedding.descr != "<f4")
            throw std::runtime_error("Invalid voice");
        const auto backbone_path = utf8(env, backbone);
        const auto codec_path = utf8(env, codec);
        const auto paragraph = java_text(env, text);
        const auto output_path = utf8(env, output);

        std::lock_guard<std::mutex> lock(g_engine_mu);
        CancelGuard guard(g_cancel, static_cast<int64_t>(token));
        if (!guard.active) return JNI_FALSE;
        Engine * engine = ensure_engine(backbone_path, codec_path);
        if (!engine || g_cancel.is_cancelled()) return JNI_FALSE;
        if (embedding.data.size() != engine->model.hp.speaker_dim)
            throw std::runtime_error("Invalid voice");
        std::vector<float> speaker(embedding.data.begin(), embedding.data.end());
        return synthesize(*engine, speaker, paragraph, threads, output_path) ? JNI_TRUE : JNI_FALSE;
    } catch (const std::exception &) {
        if (g_cancel.is_cancelled()) return JNI_FALSE;
        env->ThrowNew(env->FindClass("java/io/IOException"), "Offline speech synthesis failed");
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT void JNICALL Java_com_wildstring_app_data_OnDeviceReaderJni_cancelSpeech(
    JNIEnv *, jobject, jlong token) {
    g_cancel.cancel(static_cast<int64_t>(token));
}

extern "C" JNIEXPORT void JNICALL Java_com_wildstring_app_data_OnDeviceReaderJni_releaseSpeech(
    JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_engine_mu);
    g_engine.reset();
}

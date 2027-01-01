// SPDX-License-Identifier: GPL-3.0-only
// Adapted from kyoro1123/Baybook, app/src/main/cpp (08f3acbe16ff38150d1826379477c64141d25bfe).
// WildString changes: Android CPU-only, isolated builds and per-paragraph JNI.

#include <fstream>
#include <memory>
#include <optional>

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

struct Engine {
    zonos3_model model;
    zac_model codec;
    zyphra_textnorm * normalizer = zyphra_textnorm_new(nullptr, 0);

    ~Engine() {
        zyphra_textnorm_delete(normalizer);
        zac_free(codec);
        zonos3_model_free(model);
    }
};

struct Batch {
    zonos3_batch_ctx ctx;
    ~Batch() { zonos3_batch_free(ctx); }
};

struct Codes {
    std::vector<int32_t> rows;
    int end;
};

// Run a single scheduler slot. LACI retains all rows until it has verified the
// passage. A retry replaces only the failed suffix, including its sampler history.
std::optional<Codes> generate(const zonos3_model & model, const zonos3_prompt & prompt,
                              const zonos3_laci::LaciHeads & heads, int threads) {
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
    Batch batch;
    if (!zonos3_batch_init(batch.ctx, model, 1, prompt.n_rows + frames, {}, {length}))
        throw std::runtime_error("Speech context failed");

    const auto & stream = laci.stream();
    std::vector<float> logits(model.hp.audio_vocab * ncb);
    std::optional<zonos3_laci::Continuation> retry;
    do {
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
        if (!zonos3_batch_slot_prefill(batch.ctx, 0, ids.data(), slot.n_past, prompt.cond, logits.data()))
            throw std::runtime_error("Speech prefill failed");

        const int budget = retry ? retry->max_tokens : frames;
        const float * next = logits.data();
        std::vector<int32_t> sampled;
        while (true) {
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
            if (!zonos3_batch_step(batch.ctx, {&slot})) throw std::runtime_error("Speech decode failed");
            laci.on_step(probe, slot.step, slot.readout.argmax, slot.readout.centroid);
            next = zonos3_batch_slot_logits(batch.ctx, 0);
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
    const auto heads = zonos3_laci::LaciHeads::parse(
        std::string(reinterpret_cast<const char *>(zh ? laci_heads_zh_json : laci_heads_en_json),
                    zh ? laci_heads_zh_json_len : laci_heads_en_json_len),
        language);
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
        zonos3_prompt prompt;
        std::string error;
        if (!zonos3_build_prompt(model, utf8_from_u32(part), options, prompt, &error))
            throw std::runtime_error("Speech prompt failed");
        const auto codes = generate(model, prompt, heads, threads);
        if (!codes) return false;

        const int height = codes->rows.size() / codec.n_codebooks;
        zac_stream stream;
        std::vector<float> pcm;
        while (stream.n_done < codes->end) {
            ggml_backend_cpu_set_n_threads(codec.backend, fit_threads(threads));
            const int stop = std::min(stream.n_done + 16, codes->end);
            if (!zac_stream_decode(codec, stream, codes->rows.data(), height, stop, pcm))
                throw std::runtime_error("Speech codec failed");
        }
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
    jstring output) {
    try {
        std::vector<uint8_t> data(env->GetArrayLength(voice));
        env->GetByteArrayRegion(voice, 0, data.size(), reinterpret_cast<jbyte *>(data.data()));
        npy::Array embedding;
        std::string error;
        if (!npy::parse(data.data(), data.size(), embedding, error) || embedding.descr != "<f4")
            throw std::runtime_error("Invalid voice");
        Engine engine;
        if (!zonos3_model_load(engine.model, utf8(env, backbone).c_str(), false) ||
            embedding.data.size() != engine.model.hp.speaker_dim ||
            !zac_load(engine.codec, utf8(env, codec).c_str(), false))
            throw std::runtime_error("Speech model load failed");
        std::vector<float> speaker(embedding.data.begin(), embedding.data.end());
        return synthesize(engine, speaker, java_text(env, text), threads, utf8(env, output));
    } catch (const std::exception &) {
        env->ThrowNew(env->FindClass("java/io/IOException"), "Offline speech synthesis failed");
        return JNI_FALSE;
    }
}

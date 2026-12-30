// Native JNI bridge for ZONOS3-Mini on-device TTS & voice cloning in Layer.
// Wraps Zyphra's C++ GGML engine (OpenMP + Arm KleidiAI SME2) with:
//   - On-device one-time zac-keep2 F16/F32 -> Q8_0 quantization
//   - On-device 192-d speaker embedding extraction (spk-encoder.gguf)
//   - In-process concurrent LM + causal streaming ZAC synthesis with instant barge-in cancellation
#include <jni.h>
#include <android/log.h>

#include "ggml.h"
#include "ggml-cpu.h"
#include "gguf.h"
#include "zonos3.h"
#include "zonos3-generation.h"
#include "zonos3-sampler.h"
#include "zac.h"
#include "spk-encoder.h"
#include "wav.h"
#include "server/textnorm.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <random>
#include <string>
#include <thread>
#include <vector>

#define LOG_TAG "LayerZonos3Jni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

static std::string jstr_to_utf8(JNIEnv * env, jstring s) {
    if (!s) return {};
    const char * p = env->GetStringUTFChars(s, nullptr);
    if (!p) return {};
    std::string out(p);
    env->ReleaseStringUTFChars(s, p);
    return out;
}

// Match quantize.cpp's exact arch::zac tensor selection for Q8_0 quantization.
static bool is_zac_mat(const std::string & n) {
    if (n.size() <= 7 || n.compare(n.size() - 7, 7, ".weight") != 0) return false;
    if (n == "head.mixer.weight") return false;
    if (n.find(".dw.") != std::string::npos || n.find("norm") != std::string::npos) return false;
    return n.rfind("stage.", 0) == 0 || n.rfind("sem_head.", 0) == 0 || n.rfind("head.", 0) == 0;
}

static bool is_zac_table(const std::string & n) {
    return n.size() >= 6 && n.compare(n.size() - 6, 6, ".table") == 0;
}

static ggml_type pick_zac_q8_type(const ggml_tensor * t) {
    if (ggml_n_dims(t) == 1) return GGML_TYPE_F32;
    const std::string n = ggml_get_name(t);
    if (is_zac_mat(n)) {
        return (t->ne[0] % ggml_blck_size(GGML_TYPE_Q8_0) == 0) ? GGML_TYPE_Q8_0 : GGML_TYPE_F16;
    }
    if (is_zac_table(n)) {
        return GGML_TYPE_F16;
    }
    return GGML_TYPE_F32;
}

struct GgufGuard {
    gguf_context * ctx = nullptr;
    ~GgufGuard() { if (ctx) gguf_free(ctx); }
};

struct GgmlGuard {
    ggml_context * ctx = nullptr;
    ~GgmlGuard() { if (ctx) ggml_free(ctx); }
};

struct SpkGuard {
    spk_model spk{};
    ~SpkGuard() { spk_free(spk); }
};

static bool quantize_zac_q8_impl(const std::string & in_path, const std::string & out_path) {
    GgmlGuard ctx_in_guard;
    gguf_init_params gp = { /*no_alloc=*/ false, /*ctx=*/ &ctx_in_guard.ctx };
    GgufGuard gin_guard{ gguf_init_from_file(in_path.c_str(), gp) };
    if (!gin_guard.ctx || !ctx_in_guard.ctx) {
        LOGE("quantizeZacQ8: failed to open '%s'", in_path.c_str());
        return false;
    }
    gguf_context * gin = gin_guard.ctx;
    ggml_context * ctx_in = ctx_in_guard.ctx;

    const int64_t arch_id = gguf_find_key(gin, "general.architecture");
    const char * arch_s = (arch_id >= 0 && gguf_get_kv_type(gin, arch_id) == GGUF_TYPE_STRING)
        ? gguf_get_val_str(gin, arch_id) : "";
    if (std::strcmp(arch_s, "mossdual_istft") != 0) {
        LOGE("quantizeZacQ8: unexpected architecture '%s'", arch_s);
        return false;
    }

    const int64_t n_tensors = gguf_get_n_tensors(gin);
    size_t need = 0;
    for (int64_t i = 0; i < n_tensors; ++i) {
        ggml_tensor * t = ggml_get_tensor(ctx_in, gguf_get_tensor_name(gin, i));
        const ggml_type tt = pick_zac_q8_type(t);
        need += ggml_row_size(tt, t->ne[0]) * (ggml_nelements(t) / t->ne[0]);
    }
    need += (size_t)(n_tensors + 1) * ggml_tensor_overhead() + (1u << 20);

    GgmlGuard ctx_out_guard{ ggml_init({ need, nullptr, /*no_alloc=*/ false }) };
    if (!ctx_out_guard.ctx) {
        LOGE("quantizeZacQ8: ggml_init(%zu) failed", need);
        return false;
    }
    ggml_context * ctx_out = ctx_out_guard.ctx;

    GgufGuard gout_guard{ gguf_init_empty() };
    if (!gout_guard.ctx) {
        LOGE("quantizeZacQ8: gguf_init_empty failed");
        return false;
    }
    gguf_context * gout = gout_guard.ctx;
    gguf_set_kv(gout, gin);
    gguf_set_val_u32(gout, "general.file_type", 7u); // Q8_0 ftype

    std::vector<float> f32;
    bool ok = true;
    for (int64_t i = 0; i < n_tensors; ++i) {
        ggml_tensor * t = ggml_get_tensor(ctx_in, gguf_get_tensor_name(gin, i));
        const ggml_type tt = pick_zac_q8_type(t);
        const int64_t ne0 = t->ne[0];
        const int64_t n = ggml_nelements(t);

        ggml_tensor * d = ggml_new_tensor(ctx_out, tt, ggml_n_dims(t), t->ne);
        ggml_set_name(d, ggml_get_name(t));

        if (tt == t->type) {
            std::memcpy(d->data, t->data, ggml_nbytes(t));
        } else {
            f32.resize((size_t)n);
            if (t->type == GGML_TYPE_F16) {
                ggml_fp16_to_fp32_row((const ggml_fp16_t *)t->data, f32.data(), n);
            } else if (t->type == GGML_TYPE_F32) {
                std::memcpy(f32.data(), t->data, (size_t)n * sizeof(float));
            } else {
                LOGE("quantizeZacQ8: unexpected source type %d for %s", (int)t->type, ggml_get_name(t));
                ok = false;
                break;
            }
            if (tt == GGML_TYPE_F32) {
                std::memcpy(d->data, f32.data(), (size_t)n * sizeof(float));
            } else if (tt == GGML_TYPE_F16) {
                ggml_fp32_to_fp16_row(f32.data(), (ggml_fp16_t *)d->data, n);
            } else {
                const int64_t nrows = n / ne0;
                ggml_quantize_chunk(tt, f32.data(), d->data, 0, nrows, ne0, nullptr);
            }
        }
        gguf_add_tensor(gout, d);
    }

    if (ok) {
        ok = gguf_write_to_file(gout, out_path.c_str(), false);
        if (!ok) LOGE("quantizeZacQ8: write failed to '%s'", out_path.c_str());
    }
    return ok;
}

struct Zonos3EngineHandle {
    zonos3_model model{};
    zac_model zac{};
    zonos3_batch_ctx batch{};
    zs::TextNormalizer textnorm;
    std::mutex synth_mutex;
    int slot_cap = 1536;
    float gain = 1.0f;

    ~Zonos3EngineHandle() {
        zonos3_batch_free(batch);
        zac_free(zac);
        zonos3_model_free(model);
    }
};

// Map short Layer language codes ("en") to ZONOS3 textnorm/BCP-47 codes ("en-us").
static std::string map_language(const std::string & lang) {
    if (lang.empty() || lang == "en") return "en-us";
    return lang;
}

// Match zonos3-server's prefix_ready: on the first chunk (emitted == prefill), allow
// partial-frame decoding once the semantic codebook (codebooks = 1) has arrived instead
// of waiting for all ncb delay-pattern steps (~9 extra LM frames).
static int prefix_ready(
        const int32_t * rows, int H, int ncb, int32_t audio_pad_id,
        int complete, int eos_frame, int emitted, int prefill, bool partial_ok) {
    if (!partial_ok || emitted > prefill) return complete;
    int ready = H; // stream_codebooks = 1 on first chunk
    if (eos_frame >= 0) ready = std::min(ready, eos_frame);
    while (ready > std::max(complete, emitted) && rows[(size_t)(ready - 1) * ncb] >= audio_pad_id - 1) {
        --ready;
    }
    return ready;
}

// Count whitespace-delimited words for short-text frame-budget protection.
static int count_words(const std::string & s) {
    int words = 0;
    bool in_word = false;
    for (unsigned char c : s) {
        if (c <= ' ') {
            in_word = false;
        } else if (!in_word) {
            in_word = true;
            words++;
        }
    }
    return words;
}

// Compute next chunk end frame with a gentle ramp (2, 4, 4, 8, 15).
// Keeping chunk 3 at 4 frames (instead of jumping straight to 8 right across ZONOS3-Mini's
// ~360ms leading-silence boundary) shaves ~60-100ms off audible TTFA while still emitting
// ~267ms of audio to comfortably cover chunk 4 (~130ms ZAC) with zero underruns.
static int next_chunk_end(int ready, int emitted, int prefill) {
    const int done = std::max(0, emitted - prefill);
    int need = 15;
    if (done < 2) need = 2;
    else if (done < 10) need = 4;
    else if (done < 18) need = 8;
    if (ready - emitted < need) return -1;
    return emitted + need;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_dev_mandel_layer_inference_tts_Zonos3Native_nativeQuantizeZacQ8(
        JNIEnv * env, jclass /*clazz*/, jstring jInPath, jstring jOutPath) {
    try {
        const std::string in_path = jstr_to_utf8(env, jInPath);
        const std::string out_path = jstr_to_utf8(env, jOutPath);
        if (in_path.empty() || out_path.empty()) return JNI_FALSE;
        const auto t0 = std::chrono::steady_clock::now();
        const bool ok = quantize_zac_q8_impl(in_path, out_path);
        const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        LOGI("quantizeZacQ8(%s -> %s): ok=%d in %.0fms", in_path.c_str(), out_path.c_str(), ok ? 1 : 0, ms);
        return ok ? JNI_TRUE : JNI_FALSE;
    } catch (const std::exception & e) {
        LOGE("quantizeZacQ8: native exception: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        LOGE("quantizeZacQ8: unknown native exception");
        return JNI_FALSE;
    }
}

JNIEXPORT jfloatArray JNICALL
Java_dev_mandel_layer_inference_tts_Zonos3Native_nativeExtractSpeakerEmbedding(
        JNIEnv * env, jclass /*clazz*/, jstring jSpkModelPath, jfloatArray jPcm, jint sampleRate) {
    try {
        const std::string spk_path = jstr_to_utf8(env, jSpkModelPath);
        if (spk_path.empty() || !jPcm || (sampleRate != 16000 && sampleRate != 44100)) {
            LOGE("extractSpeakerEmbedding: invalid arguments (sr=%d)", (int)sampleRate);
            return nullptr;
        }
        const jsize n = env->GetArrayLength(jPcm);
        if (n <= 0) return nullptr;

        std::vector<float> pcm((size_t)n);
        env->GetFloatArrayRegion(jPcm, 0, n, pcm.data());

        SpkGuard spk_guard;
        if (!spk_load(spk_guard.spk, spk_path.c_str(), /*use_gpu=*/false)) {
            LOGE("extractSpeakerEmbedding: spk_load failed for '%s'", spk_path.c_str());
            return nullptr;
        }
        std::vector<float> emb;
        const bool ok = spk_embed(spk_guard.spk, pcm.data(), (int64_t)pcm.size(), (int)sampleRate, emb);
        if (!ok || emb.empty()) {
            LOGE("extractSpeakerEmbedding: spk_embed failed");
            return nullptr;
        }

        jfloatArray out = env->NewFloatArray((jsize)emb.size());
        if (!out) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return nullptr;
        }
        env->SetFloatArrayRegion(out, 0, (jsize)emb.size(), emb.data());
        LOGI("extractSpeakerEmbedding: extracted %zu-d vector from %lld samples @ %d Hz",
             emb.size(), (long long)n, (int)sampleRate);
        return out;
    } catch (const std::exception & e) {
        LOGE("extractSpeakerEmbedding: native exception: %s", e.what());
        return nullptr;
    } catch (...) {
        LOGE("extractSpeakerEmbedding: unknown native exception");
        return nullptr;
    }
}

JNIEXPORT jlong JNICALL
Java_dev_mandel_layer_inference_tts_Zonos3Native_nativeCreateEngine(
        JNIEnv * env, jclass /*clazz*/, jstring jBackbonePath, jstring jZacPath, jint lmThreads, jint zacThreads) {
    try {
        const std::string backbone_path = jstr_to_utf8(env, jBackbonePath);
        const std::string zac_path = jstr_to_utf8(env, jZacPath);
        if (backbone_path.empty() || zac_path.empty()) return 0;

        // Configure thread counts via env before model_load / zac_load.
        char buf[16];
        if (lmThreads > 0) {
            std::snprintf(buf, sizeof(buf), "%d", (int)lmThreads);
            setenv("ZONOS3_THREADS", buf, 1);
        }
        if (zacThreads > 0) {
            std::snprintf(buf, sizeof(buf), "%d", (int)zacThreads);
            setenv("ZAC_THREADS", buf, 1);
        }

        auto h = std::make_unique<Zonos3EngineHandle>();
        const auto t0 = std::chrono::steady_clock::now();
        if (!zonos3_model_load(h->model, backbone_path.c_str(), /*use_gpu=*/false)) {
            LOGE("createEngine: zonos3_model_load failed for '%s'", backbone_path.c_str());
            return 0;
        }
        if (!zac_load(h->zac, zac_path.c_str(), /*use_gpu=*/false)) {
            LOGE("createEngine: zac_load failed for '%s'", zac_path.c_str());
            return 0;
        }
        h->slot_cap = std::min((int)h->model.hp.n_ctx_train, 1536);
        if (!zonos3_batch_init(h->batch, h->model, /*n_slots=*/1, h->slot_cap)) {
            LOGE("createEngine: zonos3_batch_init failed");
            return 0;
        }
        // zac-keep2 carries headroom_db=3.0 (0.708x), leaving active speech at -20..-25 dBFS.
        // Apply +5.5 dB makeup gain (1.8836x -> ~1.33x) ahead of zonos3_soft_limit (-1 dBFS tanh knee)
        // so output lands in the -15..-18 dBFS conversational/telephony sweet spot while peaks bend smoothly.
        h->gain = zac_output_gain(h->zac, -1.0) * 1.8836f;

        const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        LOGI("createEngine: loaded backbone + zac in %.0fms (sr=%d, slot_cap=%d, gain=%.4f)",
             ms, h->zac.sample_rate, h->slot_cap, h->gain);
        return reinterpret_cast<jlong>(h.release());
    } catch (const std::exception & e) {
        LOGE("createEngine: native exception: %s", e.what());
        return 0;
    } catch (...) {
        LOGE("createEngine: unknown native exception");
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_dev_mandel_layer_inference_tts_Zonos3Native_nativeDestroyEngine(
        JNIEnv * /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle == 0) return;
    auto * h = reinterpret_cast<Zonos3EngineHandle *>(handle);
    delete h;
}

JNIEXPORT jint JNICALL
Java_dev_mandel_layer_inference_tts_Zonos3Native_nativeSampleRate(
        JNIEnv * /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle == 0) return 44100;
    auto * h = reinterpret_cast<Zonos3EngineHandle *>(handle);
    return (jint)h->zac.sample_rate;
}

JNIEXPORT jint JNICALL
Java_dev_mandel_layer_inference_tts_Zonos3Native_nativeSynthesizeStream(
        JNIEnv * env, jclass /*clazz*/, jlong handle, jstring jText, jstring jLanguage,
        jfloatArray jSpeakerEmb, jint silencePrefill, jint maxFrames, jint seed, jfloat speedScale, jobject callback) {
  try {
    if (handle == 0 || !jText || !callback) return -1;
    auto * h = reinterpret_cast<Zonos3EngineHandle *>(handle);

    const std::string raw_text = jstr_to_utf8(env, jText);
    const std::string lang = map_language(jstr_to_utf8(env, jLanguage));
    if (raw_text.empty()) return 0;

    std::vector<float> spk_emb;
    if (jSpeakerEmb) {
        const jsize n = env->GetArrayLength(jSpeakerEmb);
        if (n == (jsize)h->model.hp.speaker_dim) {
            spk_emb.resize((size_t)n);
            env->GetFloatArrayRegion(jSpeakerEmb, 0, n, spk_emb.data());
        } else {
            LOGE("synthesizeStream: ignoring speaker embedding of length %d (expected %u)",
                 (int)n, h->model.hp.speaker_dim);
        }
    }

    jclass cb_cls = env->GetObjectClass(callback);
    jmethodID cb_mid = env->GetMethodID(cb_cls, "onAudioChunk", "([F)I");
    env->DeleteLocalRef(cb_cls);
    if (!cb_mid) {
        LOGE("synthesizeStream: callback missing onAudioChunk([F)I");
        return -1;
    }

    std::lock_guard<std::mutex> engine_lock(h->synth_mutex);

    const std::string norm_text = h->textnorm.normalize(raw_text, lang);

    zonos3_prompt_options opt;
    opt.silence_prefill_frames = std::clamp((int)silencePrefill, 0, zonos3_generation().silence_prefill_max_frames);
    if (!spk_emb.empty()) {
        opt.speaker_embedding = spk_emb.data();
    }
    // Map non-default speaking-rate multipliers onto ZONOS3-Mini's native speaking_rate condition bucket.
    const float rate_scale = (float)speedScale;
    if (std::isfinite(rate_scale) && (rate_scale <= 0.95f || rate_scale >= 1.05f) && h->model.hp.n_cond > 0) {
        const auto & hp = h->model.hp;
        opt.condition_buckets.assign(hp.cond_bucket_counts.begin(), hp.cond_bucket_counts.end());
        for (size_t i = 0; i < hp.cond_names.size() && i < opt.condition_buckets.size(); ++i) {
            if (hp.cond_names[i] == "speaking_rate" && hp.cond_bucket_counts[i] > 0) {
                const int n_b = (int)hp.cond_bucket_counts[i];
                int bucket = -1;
                if (i < hp.cond_edges.size() && !hp.cond_edges[i].empty()) {
                    const double base = (double)hp.cond_edges[i][hp.cond_edges[i].size() / 2];
                    bucket = zonos3_condition_bucket(h->model, (int)i, base * (double)rate_scale);
                } else {
                    const double norm = std::clamp(((double)rate_scale - 0.6) / 1.0, 0.0, 1.0);
                    bucket = (int)std::lround(norm * (double)(n_b - 1));
                }
                opt.condition_buckets[i] = std::clamp(bucket, 0, n_b - 1);
                break;
            }
        }
    }

    zonos3_prompt prompt;
    std::string prompt_err;
    if (!zonos3_build_prompt(h->model, norm_text, opt, prompt, &prompt_err)) {
        LOGE("synthesizeStream: build_prompt failed: %s", prompt_err.c_str());
        return -2;
    }

    const int n0 = prompt.n_rows;
    const int ncb = (int)h->model.hp.n_codebooks;
    const int av = (int)h->model.hp.audio_vocab;
    const int prefill = prompt.prefill_frames;
    const bool is_warmup = ((int)maxFrames > 0 && (int)maxFrames <= 40);
    int requested_max = (int)maxFrames > 0 ? (int)maxFrames : 600;
    // Short 1-2 word replies ("Yes.", "Hi.", "No.") lack full LACI short-text filler rollback here;
    // cap their frame budget to ~6 s (90 frames) so they can never babble for 40 s.
    if (!is_warmup && count_words(norm_text) <= 2 && norm_text.size() <= 24) {
        requested_max = std::min(requested_max, 90);
    }
    // Reserve ncb flush rows so an EOS appearing near the cap still flushes all delayed codebooks.
    const int max_with_flush = std::max(1, h->slot_cap - n0 - 1);
    const int eff_max = std::min(requested_max, std::max(1, max_with_flush - ncb));

    zonos3_sampling sp;
    if (seed != 0) {
        sp.seed = (uint32_t)seed;
    } else {
        std::random_device rd;
        sp.seed = (uint32_t)(rd() & 0x7FFFFFFFu);
    }

    // Shared producer (LM worker thread) -> consumer (calling JNI thread running ZAC + callback) state.
    std::mutex q_mu;
    std::condition_variable q_cv;
    std::vector<int32_t> codes = zonos3_prefill_codes(h->model, prompt); // [H, ncb]
    int eos_frame = -1;
    int generated_rows = 0;
    bool lm_done = false;
    bool lm_failed = false;
    std::atomic<bool> cancelled{false};

    const auto t_synth_start = std::chrono::steady_clock::now();
    const bool partial_first = zac_partial_frames(h->zac);
    const int32_t audio_pad_id = (int32_t)h->model.hp.audio_pad_id;
    int chunk_idx = 0;

    std::thread lm_thread([&]() {
        try {
            std::vector<float> prompt_ids(prompt.ids.begin(), prompt.ids.end());
            std::vector<float> logits((size_t)av * ncb);
            if (!zonos3_batch_slot_prefill(h->batch, 0, prompt_ids.data(), n0, prompt.cond, logits.data())) {
                std::lock_guard<std::mutex> lk(q_mu);
                lm_failed = true;
                lm_done = true;
                q_cv.notify_one();
                return;
            }
            const double prefill_ms = std::chrono::duration<double, std::milli>(
                    std::chrono::steady_clock::now() - t_synth_start).count();
            LOGI("synthesizeStream: prefill n0=%d done in %.0fms (partial_first=%d)",
                 n0, prefill_ms, partial_first ? 1 : 0);
            if (cancelled.load(std::memory_order_relaxed)) {
                std::lock_guard<std::mutex> lk(q_mu);
                lm_done = true;
                q_cv.notify_one();
                return;
            }

            zonos3_sampler sampler(sp, h->model.hp);
            zonos3_slot slot;
            slot.index = 0;
            slot.active = true;
            slot.n_past = n0;
            slot.prefill = prefill;
            slot.accent = prompt.cond.accent;
            slot.accent_strength = prompt.cond.accent_strength;
            std::vector<zonos3_slot *> active{&slot};
            std::vector<int32_t> generated;
            const int flush_cap = std::min(max_with_flush, eff_max + ncb);
            generated.reserve((size_t)flush_cap * ncb);

            zonos3_frame_cb on_frame = [&](int /*frame_idx*/, const int32_t * /*row*/, int /*row_ncb*/) -> bool {
                return !cancelled.load(std::memory_order_relaxed);
            };

            while (!slot.done && !cancelled.load(std::memory_order_relaxed)) {
                const size_t prev_gen = generated.size();
                // Pass flush_cap from step 0 so EOS landing on the final allowed frame (eff_max)
                // still gets its ncb delayed-codebook flush rows instead of setting slot.done early.
                zonos3_slot_sample(h->model, slot, sampler, logits.data(), generated, flush_cap, on_frame);
                // Publish newly sampled row and eos_frame atomically under q_mu so the consumer
                // never decodes past eos_frame on a chunk boundary.
                {
                    std::lock_guard<std::mutex> lk(q_mu);
                    if (generated.size() > prev_gen) {
                        codes.insert(codes.end(), generated.begin() + prev_gen, generated.end());
                    }
                    if (slot.eos_frame >= 0 && eos_frame < 0) {
                        eos_frame = slot.eos_frame;
                    }
                }
                q_cv.notify_one();
                if (slot.eos_frame < 0 && slot.step >= eff_max) break;
                if (slot.done || cancelled.load(std::memory_order_relaxed)) break;
                if (!zonos3_batch_step(h->batch, active)) {
                    std::lock_guard<std::mutex> lk(q_mu);
                    lm_failed = true;
                    break;
                }
                std::memcpy(logits.data(), zonos3_batch_slot_logits(h->batch, 0), logits.size() * sizeof(float));
            }
            {
                std::lock_guard<std::mutex> lk(q_mu);
                if (slot.eos_frame >= 0) eos_frame = slot.eos_frame;
                generated_rows = (int)(generated.size() / ncb);
                lm_done = true;
            }
            q_cv.notify_one();
        } catch (...) {
            std::lock_guard<std::mutex> lk(q_mu);
            lm_failed = true;
            lm_done = true;
            q_cv.notify_one();
        }
    });

    // RAII guard ensures lm_thread is always cancelled and joined even if consumer allocates/throws.
    struct LmThreadGuard {
        std::atomic<bool> & cancelled;
        std::thread & thread;
        ~LmThreadGuard() {
            cancelled.store(true, std::memory_order_relaxed);
            if (thread.joinable()) thread.join();
        }
    } lm_guard{cancelled, lm_thread};

    // Consumer loop on the calling JNI thread: runs incremental causal ZAC + invokes Kotlin callback.
    zac_stream zst;
    int emitted = prefill;
    int64_t skip_samples = (int64_t)prefill * zac_samples_per_frame(h->zac);
    bool ok = true;
    bool callback_threw = false;

    auto emit_pcm = [&](std::vector<float> & pcm) -> bool {
        if (skip_samples > 0 && !pcm.empty()) {
            const size_t drop = std::min(pcm.size(), (size_t)skip_samples);
            pcm.erase(pcm.begin(), pcm.begin() + drop);
            skip_samples -= (int64_t)drop;
        }
        if (pcm.empty()) return true;
        if (h->gain != 1.0f) {
            for (float & v : pcm) v *= h->gain;
        }
        zonos3_soft_limit(pcm.data(), pcm.size());

        jfloatArray arr = env->NewFloatArray((jsize)pcm.size());
        if (!arr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            callback_threw = true;
            return false;
        }
        env->SetFloatArrayRegion(arr, 0, (jsize)pcm.size(), pcm.data());
        const jint cont = env->CallIntMethod(callback, cb_mid, arr);
        env->DeleteLocalRef(arr);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            callback_threw = true;
            return false;
        }
        return cont != 0;
    };

    std::vector<int32_t> snapshot;
    while (!cancelled.load(std::memory_order_relaxed)) {
        int H = 0;
        int cur_eos = -1;
        bool done_now = false;
        bool failed_now = false;
        int target_end = -1;

        {
            std::unique_lock<std::mutex> lk(q_mu);
            q_cv.wait(lk, [&]() {
                if (lm_done) return true;
                const int cur_H = (int)codes.size() / ncb;
                int complete = cur_H - (ncb - 1);
                if (eos_frame >= 0) complete = std::min(complete, eos_frame);
                const int ready = prefix_ready(
                        codes.data(), cur_H, ncb, audio_pad_id, complete, eos_frame, emitted, prefill, partial_first);
                return next_chunk_end(ready, emitted, prefill) > emitted;
            });
            done_now = lm_done;
            failed_now = lm_failed;
            cur_eos = eos_frame;
            H = (int)codes.size() / ncb;
            int complete = H - (ncb - 1);
            if (cur_eos >= 0) complete = std::min(complete, cur_eos);
            if (done_now) {
                target_end = complete;
            } else {
                const int ready = prefix_ready(
                        codes.data(), H, ncb, audio_pad_id, complete, cur_eos, emitted, prefill, partial_first);
                target_end = next_chunk_end(ready, emitted, prefill);
            }
            if ((target_end > emitted || done_now) && H > 0) {
                snapshot = codes;
            }
        }

        if (failed_now) {
            ok = false;
            break;
        }

        if (target_end > emitted && H > 0) {
            const auto t_z0 = std::chrono::steady_clock::now();
            std::vector<float> pcm;
            if (!zac_stream_decode(h->zac, zst, snapshot.data(), H, target_end, pcm)) {
                ok = false;
                cancelled.store(true, std::memory_order_relaxed);
                break;
            }
            const int n_frames_chunk = target_end - emitted;
            emitted = target_end;
            chunk_idx++;
            if (chunk_idx <= 4) {
                const double z_ms = std::chrono::duration<double, std::milli>(
                        std::chrono::steady_clock::now() - t_z0).count();
                const double since_start = std::chrono::duration<double, std::milli>(
                        std::chrono::steady_clock::now() - t_synth_start).count();
                LOGI("synthesizeStream: chunk %d frames=%d samples=%zu zac=%.0fms t=%.0fms",
                     chunk_idx, n_frames_chunk, pcm.size(), z_ms, since_start);
            }
            if (!emit_pcm(pcm)) {
                cancelled.store(true, std::memory_order_relaxed);
                break;
            }
        }

        if (done_now) {
            if (zst.n_done > 0) {
                std::vector<float> tail;
                if (!zac_stream_flush(h->zac, zst, tail)) {
                    ok = false;
                } else if (!emit_pcm(tail)) {
                    cancelled.store(true, std::memory_order_relaxed);
                }
            }
            break;
        }
    }

    const bool user_cancelled = cancelled.load(std::memory_order_relaxed);
    cancelled.store(true, std::memory_order_relaxed);
    if (lm_thread.joinable()) lm_thread.join();

    if (callback_threw) return -5;
    if (!ok) return -3;
    const int final_H = (int)(codes.size() / ncb);
    const int final_complete = std::max(0, final_H - (ncb - 1));
    const bool truncated = (eos_frame < 0) ? (generated_rows >= eff_max) : (final_complete < eos_frame);
    if (!is_warmup && !user_cancelled && truncated) {
        LOGE("synthesizeStream: hit frame cap %d (eos=%d complete=%d rows=%d text_len=%zu)",
             eff_max, eos_frame, final_complete, generated_rows, raw_text.size());
        return -4;
    }
    return 0;
  } catch (const std::exception & e) {
    LOGE("synthesizeStream: native exception: %s", e.what());
    return -3;
  } catch (...) {
    LOGE("synthesizeStream: unknown native exception");
    return -3;
  }
}

} // extern "C"

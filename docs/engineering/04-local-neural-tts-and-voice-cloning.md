# 4. Low-Latency On-Device Neural TTS & Voice Cloning

Running a high-naturalness autoregressive neural TTS engine with voice cloning (Zyphra ZONOS3-Mini) directly on a smartphone imposes two simultaneous constraints: **sub-half-second time-to-first-audible-sound** for interactive previews and live phone calls, and **hard real-time safety**—zero `SIGILL` crashes on older CPUs, zero post-EOS garbage audio, bounded memory, and clean fallback when telephony deadlines hit.

This chapter details the native C++/GGML, JNI, and Kotlin engineering that cuts warm Tap→Sound latency from **>1,000 ms to ~440 ms** while hardening ZONOS3-Mini for production cellular calls.

## Architecture Overview

ZONOS3-Mini runs inside Layer's isolated `:inference` process under `LocalInferenceScheduler` (`LocalModelSlot.TTS`, `LocalWorkPriority.INTERACTIVE`) and memory admission checks. Both the UI voice-clone preview ([`VoiceCloneSection.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/ui/VoiceCloneSection.kt)) and Helm phone calls ([`LayerTtsSynthesizer.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/LayerTtsSynthesizer.kt)) bind to this single resident engine—avoiding a duplicate ~858 MB native instance inside the vault process.

```mermaid
flowchart LR
    subgraph INF[":inference Process (TtsEngine + libzonos3-jni.so)"]
        SEG["splitZonosSegments (300 spoken units)"]
        LM["lm_thread (GGML + SME2, 4 threads)"]
        Q["q_mu: atomic codes + eos_frame"]
        ZAC["Causal ZAC Q8_0 (2 threads, 2-4-4-8-15)"]
        GAIN["+5.5 dB gain + -1 dBFS tanh limiter"]
        TRIM["LeadingSilenceTrimmer (25 ms pre-roll, 4 ms fade)"]
        RES["PcmResampler (44.1 kHz -> 16 kHz)"]
        PIPE["PipeOutput (O_NONBLOCK, 30 s stall cap)"]
    end
    subgraph CLIENT["Client (Helm Call or Preview UI)"]
        HELM["LayerTtsSynthesizer -> InterruptibleAudioSink (120 s)"]
        UI["Preview player thread -> Low-Latency AudioTrack"]
    end

    SEG --> LM --> Q --> ZAC --> GAIN --> TRIM --> RES --> PIPE
    PIPE -->|"PCM16 16 kHz"| HELM
    PIPE -->|"PCM16 16 kHz"| UI
```

Inside [`TtsEngine.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/tts/TtsEngine.kt) (`Zonos3Session`), thread counts are asymmetrically partitioned (`lmThreads = 4`, `zacThreads = 2`) so autoregressive LM generation and causal ZAC vocoding overlap concurrently without oversubscribing mobile OpenMP pools. Kotlin exceptions never unwind across JNI frames: the callback captures any `Throwable` in `failure`, returns `0` to cancel native generation cleanly, and rethrows once `nativeSynthesizeStream` returns.

## 1. ARMv9.2 KleidiAI SME2 Acceleration & Baseline `SIGILL` Gate

ZONOS3-Mini's GGML CPU backend leverages Arm KleidiAI SME2 matrix kernels to synthesize faster than real-time on mobile CPUs. Compiling with `-march=armv9-a+i8mm+dotprod+fp16+bf16+sve+sve2+sme+sme2` introduces a classic Android failure mode: merely calling `System.loadLibrary("zonos3-jni")` on an ARMv8 device can trigger **`SIGILL`** inside C++ static constructors or `libggml-cpu.so` initialization before any Kotlin CPU check executes.

[`tools/build-zonos3-aar`](../../tools/build-zonos3-aar) splits `android/app/libs/zonos3-android.aar` into a two-stage loader:

1. **Baseline CPU probe (`libzonos3-cpucheck.so`):** [`zonos3_cpucheck.c`](../../android/zonos3-jni/zonos3_cpucheck.c) is compiled strictly with **`-march=armv8-a`** (zero SVE/SME instructions). It reads Linux `getauxval(AT_HWCAP)` (`HWCAP_FPHP | HWCAP_ASIMDHP | HWCAP_ASIMDDP | HWCAP_SVE`) and `getauxval(AT_HWCAP2)` (`HWCAP2_SVE2 | HWCAP2_I8MM | HWCAP2_BF16 | HWCAP2_SME | HWCAP2_SME2`).
2. **Gated engine load:** [`Zonos3Native.isAvailable()`](../../android/app/src/main/java/dev/mandel/layer/inference/tts/Zonos3Native.kt) loads `zonos3-cpucheck` first under double-checked locking. Only when `nativeHasRequiredCpuFeatures()` returns `true` does it load `omp`, `ggml-base`, `ggml-cpu`, `ggml`, and `zonos3-jni`. Incompatible devices return `false` cleanly and fall back to Supertonic or Android TTS.
3. **AAR freshness guard:** `build-zonos3-aar` embeds the SHA-256 of `zonos3_jni.cpp` + `zonos3_cpucheck.c` in `META-INF/zonos3-jni.sha256`. Gradle's `checkZonos3AarFreshness` task ([`android/app/build.gradle.kts`](../../android/app/build.gradle.kts)) runs before `preBuild` and fails the build if the prebuilt AAR drifts from native sources.

## 2. Post-Download On-Device `Q8_0` ZAC Quantization

Upstream publishes the ZAC neural vocoder (`zac-keep2.gguf`) in F16/F32 at **452.3 MB** (`452_325_440` B), wasting storage and memory bandwidth during vocoding. Rather than hosting a forked binary, [`ModelDownloader.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/ModelDownloader.kt) verifies the upstream download's exact size and SHA-256 ([`ModelCatalog.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/ModelCatalog.kt)), then quantizes it once on-device via `Zonos3Native.quantizeZacQ8()` ([`quantize_zac_q8_impl()`](../../android/zonos3-jni/zonos3_jni.cpp)):

| Tensor Class (`mossdual_istft`) | Target Type | Rationale |
|---|---|---|
| 1D biases / scales, `.dw.` depthwise convs, `*norm*`, `head.mixer.weight` | `F32` | Small parameter count; sensitive to quantization noise |
| Lookup `.table` tensors | `F16` | Halves footprint without block-quant artifacts |
| 2D+ matrices (`stage.*`, `sem_head.*`, `head.*` with `ne[0] % 32 == 0`) | `Q8_0` (`ftype = 7`) | Bulk of compute; hits fast SME2/dot-product kernels |

Output writes to a `.tmp` file, validates the exact deterministic output size (**236.6 MB** / `236_625_184` B—a **47.7% reduction**, bringing total kept weights to ~900 MB across `backbone-ptq.gguf` + `zac-keep2-q8_0.gguf` + `spk-encoder.gguf`), atomically renames to `zac-keep2-q8_0.gguf`, and deletes the 452 MB source file.

## 3. Cutting Tap→Sound from >1,000 ms to ~440 ms

Unoptimized streaming ZONOS3-Mini exceeds 1,000 ms from tap to audible sound because four delays stack sequentially: waiting for all delay-pattern codebooks (~9 extra LM frames), oversized early ZAC chunks, 350–550 ms of dead leading silence emitted by the model, and `AudioTrack` ring-buffer startup delay.

```mermaid
sequenceDiagram
    participant UI as Preview UI / Helm
    participant LM as lm_thread (C++ GGML)
    participant ZAC as ZAC + Trimmer (JNI/Kotlin)
    participant AT as Low-Latency AudioTrack

    Note over UI: t = 0 ms (Tap)
    UI->>LM: IPC + model ready (prepMs)
    LM->>LM: Prefill prompt + codebook 0 (prefix_ready)
    LM-->>ZAC: Chunk 1 (2 frames, partial codebooks)
    LM-->>ZAC: Chunks 2 & 3 (4 + 4 frames across ~360 ms silence)
    ZAC->>ZAC: LeadingSilenceTrimmer strips 350-550 ms dead air
    ZAC-->>AT: Emit 25 ms pre-roll + 4 ms fade-in + speech
    AT->>AT: writeAll() >= 60 ms prebuffer -> track.play()
    Note over AT: t ~ 440 ms (playCalledNs - tapNs + halOnlyMs)
```

### Four Latency Optimizations

1. **`prefix_ready` partial-codebook first chunk ([`zonos3_jni.cpp`](../../android/zonos3-jni/zonos3_jni.cpp)):** ZONOS3's delay pattern normally requires `ncb - 1` (~9) extra LM frames before frame 0 is complete across all codebooks. When `emitted == prefill` and `zac_partial_frames(h->zac)` is supported, `prefix_ready()` lets chunk 1 decode as soon as semantic codebook 0 is populated (`rows[(ready-1)*ncb] < audio_pad_id - 1`).
2. **Gentle `2 → 4 → 4 → 8 → 15` chunk ramp (`next_chunk_end()`):**
   ```cpp
   int need = 15;
   if (done < 2) need = 2;
   else if (done < 10) need = 4;   // chunks 2 & 3: 4 + 4 frames
   else if (done < 18) need = 8;
   ```
   Holding chunk 3 at 4 frames instead of jumping straight to 8 across ZONOS3-Mini's ~360 ms leading-silence boundary shaves **60–100 ms** off audible TTFA while emitting ~267 ms of audio—comfortably covering chunk 4's ~130 ms ZAC decode with zero underruns.
3. **`LeadingSilenceTrimmer` ([`LeadingSilenceTrimmer.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/tts/LeadingSilenceTrimmer.kt)):** Strips 350–550 ms of dead silence below `0.008f` (~−42 dBFS) while preserving a **25 ms** circular pre-roll and applying a **4 ms** linear fade-in so soft fricatives (`/h/`, `/s/`, `/f/`) are never clipped and edit edges never click.
   - **Telephony silence-glitch withholding:** UI previews pass `emitAfterCap = true` (`maxTrimMs = 900` ms) so quiet speech still plays. Telephony (`Zonos3Session`) sets `emitAfterCap = false`, calls `flush(emitQuietFallback = false)`, and asserts `check(trimmer.hasSpeech)`. If the model suffers an all-silent synthesis glitch, zero bytes enter the pipe so Helm falls back cleanly instead of mistaking 25 ms of dead air for speech. Even while trimming, `Zonos3Session` invokes the callback with empty arrays so coroutine cancellation aborts native synthesis immediately on barge-in.
4. **Decoupled `AudioTrack` preview player ([`VoiceCloneSection.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/ui/VoiceCloneSection.kt)):** Runs on a dedicated `zonos3-preview-player` thread consuming a `LinkedBlockingQueue<ShortArray>` so IPC pipe reads never stall playback. It configures `PERFORMANCE_MODE_LOW_LATENCY`, a 60 ms `prebufferSamples` threshold (`960` samples @ 16 kHz), and API 31+ `track.setStartThresholdInFrames(min(prebufferSamples, bufferSizeInFrames))` (lowered dynamically if a short utterance finishes under 60 ms) so Bluetooth A2DP/LE Audio starts immediately without waiting for the full software ring. `writeAll()` handles partial `AudioTrack.write()` returns, triggers `startPlaybackSafely()` the moment `totalSamplesWritten >= prebufferSamples`, detects write stalls (`>25 × 10 ms`), and verifies completion against `playbackHeadPosition`.

### Honest Tap→Sound Latency Accounting

Naive benchmarks either omit audio HAL delay or add Android's hidden `AudioTrack.getLatency()` directly onto `playCalledNs`, double-counting the software ring buffer. [`VoiceCloneSection.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/ui/VoiceCloneSection.kt) isolates downstream HAL delay cleanly:

```kotlin
val ringMs = (track.bufferSizeInFrames * 1000L) / sr.coerceAtLeast(1)
val halOnlyMs = if (fullLat != null) (fullLat - ringMs).coerceIn(20L, 120L) else 45L
val tapToAudibleMs = ((playNs - tapNs) / 1_000_000L).coerceAtLeast(0L) + halOnlyMs
```

Because `playNs - tapNs` already measures `prepMs` (IPC + admission) plus `synthToPlayMs` (prefill + initial chunks + silence trim + 60 ms prefill), subtracting `ringMs` from `getLatency()` yields honest Tap→Sound latency without double-counting the ring buffer or prefill:

| Stage | Typical Warm Budget | Notes |
|---|---|---|
| `prepMs` (`readyNs - tapNs`) | ~10–30 ms | Binder IPC + `LocalInferenceScheduler` slot acquisition (cold load adds model init) |
| `synthToPlayMs` (`playNs - readyNs`) | ~360–390 ms | Prompt prefill + `prefix_ready` chunk 1 + `4+4` chunks + silence trim + 60 ms prefill |
| `halOnlyMs` (`getLatency() - ringMs`) | ~20–60 ms (clamped 20–120 ms) | Downstream HAL/DSP/Bluetooth path after `track.play()` |
| **Total `tapToAudibleMs`** | **~440 ms** | Down from >1,000 ms before `prefix_ready`, `2→4→4` ramp, trimmer, and start threshold |

Cancellation on rapid re-taps is equally lock-safe: `PreviewRun.cancelAndSilence()` flips `stopFlag`, closes `readPipe` to break any blocked read, pauses and flushes `activeTrack` under `trackLock`, and interrupts the player thread; `speakPhrase(restartIfPlaying = true)` uses an atomic `playbackGen` counter and joins the prior job before starting the replacement run so two previews never overlap.

## 4. Mastering, EOS Race Fixes & Generation Bounds (`zonos3_jni.cpp`)

| Failure Mode | Root Cause | Fix in [`zonos3_jni.cpp`](../../android/zonos3-jni/zonos3_jni.cpp) |
|---|---|---|
| **Quiet telephony voice (~−22 dBFS)** | `zac-keep2` embeds `headroom_db = 3.0` (`0.708×`), leaving active speech at −20..−25 dBFS. | Multiply `zac_output_gain(zac, -1.0)` by **`1.8836f` (+5.5 dB**, net ~1.33×) ahead of `zonos3_soft_limit()` (−1 dBFS `tanh` soft-knee limiter), lifting active RMS to **~−16 dBFS** (−15..−18 dBFS) without hard clipping. |
| **~1-in-15 junk post-EOS blip** | Consumer woke on a chunk boundary after rows were appended but before `eos_frame` was published, decoding post-EOS tokens. | `lm_thread` appends `generated` rows to `codes` and latches `eos_frame = slot.eos_frame` atomically under the **same `q_mu` lock**; consumer clamps `complete = min(H - (ncb - 1), eos_frame)` under `q_mu`. |
| **Clipped final-frame EOS** | Passing `eff_max` directly to `zonos3_slot_sample()` set `slot.done` early when EOS landed on the final allowed frame. | Reserve `ncb` trailing rows (`eff_max = min(requested_max, max_with_flush - ncb)`, `flush_cap = min(max_with_flush, eff_max + ncb)`) and pass `flush_cap` from step 0 so delayed codebooks flush; non-EOS runs break at `slot.step >= eff_max` and return `-4`. |
| **Short-reply babbling** | 1–2 word replies lack full LACI rollback and could run until the 600-frame (40 s) cap. | Cap non-warmup utterances with `count_words <= 2 && size <= 24` to **`90` frames (~6 s)**. |
| **Robotic speed scaling** | DSP PCM time-stretching smears formants and degrades voice naturalness. | Map non-default `speedScale` (`<= 0.95f \|\| >= 1.05f`) onto ZONOS3's native `speaking_rate` condition bucket via `cond_edges` median scaling (`zonos3_condition_bucket`). `Zonos3Session` normalizes `request.speed / 1.25f` into `[0.6f, 1.6f]` and keeps a stable `sessionSeed` across clauses so uncloned timbre never drifts. |

The atomic producer loop in [`zonos3_jni.cpp`](../../android/zonos3-jni/zonos3_jni.cpp) pairs `flush_cap` headroom with locked `codes + eos_frame` publication, while an RAII `LmThreadGuard` ensures `lm_thread` is always cancelled and joined even if a JNI allocation or callback fails:

```cpp
// Pass flush_cap from step 0 so EOS on eff_max still gets ncb delayed-codebook flush rows.
zonos3_slot_sample(h->model, slot, sampler, logits.data(), generated, flush_cap, on_frame);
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
```

## 5. Spoken-Unit Segmentation, Voice Cloning & Telephony Integration

### Spoken-Unit Segmentation for Digit-Heavy Text

ZONOS3-Mini's 600-frame (~40 s) per-call cap can truncate digit-heavy text because a 10-digit ID, date of birth, or callback number is short in characters yet long in spoken syllables. [`splitZonosSegments()`](../../android/app/src/main/java/dev/mandel/layer/inference/tts/TtsEngine.kt) budgets **`maxChars = 300` spoken units** per segment using `spokenUnitWeight()`:

| Character Class | Spoken-Unit Weight | Examples |
|---|---|---|
| Digits (`0`–`9`) | **6** | Phone numbers, DOBs, member IDs |
| Symbols (`$%@#&/+=-*`) | **4** | Dates, currency, confirmation codes |
| Adjacent uppercase letters | **3** | Acronyms (`DOB`, `MRI`, `ABCDEF`) |
| Normal text & spaces | **1** | Standard prose |

Splitting prefers sentence boundaries while skipping common abbreviations (`Dr.`, `Mr.`, `Mrs.`, `a.m.`, `p.m.`, single-letter initials), then clause punctuation (`,;:`), then whitespace, then UTF-16 surrogate-safe hard breaks.

### Private On-Device Voice Cloning

[`VoiceCloneStore.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/tts/VoiceCloneStore.kt) and [`Zonos3Native.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/tts/Zonos3Native.kt) keep all voice biometrics strictly local:

- Records up to 10 s at 16 kHz (`VOICE_RECOGNITION`) or decodes imported audio URIs via `MediaExtractor`/`MediaCodec` supporting `PCM_16BIT`, `PCM_FLOAT`, and `PCM_8BIT`.
- Trims to ≤30 s, peak-normalizes to `0.89f` (−1 dBFS, max 8× gain), and verifies ≥128 MB free RAM above Android's low-memory threshold before loading `spk-encoder.gguf`.
- Extracts a 192-d float32 speaker embedding and atomically writes an **896-byte** NumPy v1.0 `.npy` file (64-byte aligned header + 768-byte payload) under `noBackupFilesDir/inference/voices/` so embeddings never leave the phone or enter cloud backup (`.npy` imports are bounded to 16 KB via `readBoundedBytes`).

### Two-Stage Telephony Timeout & 120 s Sink Backpressure

[`LayerTtsSynthesizer.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/LayerTtsSynthesizer.kt) bridges `:inference` into Helm's live call audio sink without tripping false fallbacks or overflowing playout buffers:

- **Two-stage timeout:** Cold-loading an ~900 MB neural TTS model routinely exceeds a 1.5 s first-audio deadline, which previously latched Android TTS fallback (after 2 failures or permanent errors). `LayerTtsSynthesizer` splits startup into two `select` deadlines:
  1. **`readyTimeoutMs = 4_000 ms`** waiting for `LiveTtsEvent.Ready`, first audio, or completion (covering model load and `LocalInferenceScheduler` admission).
  2. **`firstAudioTimeoutMs = 1_500 ms`** after `Ready`, waiting for the first aligned PCM bytes.
- **120 s sink backpressure:** Because SME2 ZONOS3 synthesizes faster than real-time, long utterances would overflow [`InterruptibleAudioSink`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/InterruptibleAudioSink.kt) (`MAX_SAMPLES = 1_920_000` = 120 s @ 16 kHz). Before every `sink.offer()`, `speakToSink()` polls `sink.availableSamples() < samples` in `20 ms` steps while checking `sink.generation == generation` and coroutine liveness. This smoothly backpressures `TtsEngine`'s non-blocking `PipeOutput` with zero dropped samples, while `TtsEngine` enforces `WRITE_STALL_TIMEOUT_MS = 30_000 ms` so abandoned pipes never wedge the `:inference` slot.

# 6. Process Isolation, Memory Admission & Council-Driven Verification

Running multi-gigabyte on-device LLMs (Gemma 4), neural ASR (Parakeet), and neural voice-cloning TTS (ZONOS3-Mini) on the same phone that hosts encrypted credential vaults, sync daemons, and live cellular calls turns ordinary native bugs—OOMs, `SIGILL` on unsupported CPU extensions, JNI unwinding crashes, or audio deadlocks—into existential reliability hazards. Layer & Helm contain these risks through strict process isolation, post-unload memory admission, build-time native freshness checks, and iterative Council-driven verification.

---

## 1. `:inference` Process Isolation

In [`AndroidManifest.xml`](../../android/app/src/main/AndroidManifest.xml), `InferenceService` is isolated into a dedicated process protected by Layer's signature permission:

```xml
<service
    android:name=".inference.InferenceService"
    android:exported="true"
    android:process=":inference"
    android:permission="dev.mandel.layer.ACCESS" />
```

### Three Isolation Invariants
1. **Crash & OOM blast-radius containment:** Multi-GB native weight mappings (`mmap`), GGML/ONNX/LiteRT-LM arenas, and Linux `lmkd` kills stay strictly inside `:inference`. A native crash never tears down Layer's main process, vault providers, or sync workers; bound clients observe `IBinder.DeathRecipient` and recover cleanly.
2. **Zero main-process initialization bleed:** [`LayerApp.kt`](../../android/app/src/main/java/dev/mandel/layer/LayerApp.kt) opens `onCreate()` with `if (getProcessName() != packageName) return`, ensuring `:inference` never boots the Go sync node, device identity, Wi-Fi watcher, or WorkManager schedulers.
3. **No duplicate engines in the UI process:** Voice-clone preview in [`VoiceCloneSection.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/ui/VoiceCloneSection.kt) deliberately routes synthesis over Binder + `ParcelFileDescriptor.createPipe()` through `LayerInference.synthesizeSpeech(...)` into `:inference` rather than instantiating a second ~858 MB ZONOS3-Mini engine inside the main vault process. It allocates both the pipe and `AudioTrack` *before* spawning `zonos3-preview-player` so any init failure releases all descriptors and native audio resources deterministically, and uses a monotonic `playbackGen` + `PreviewRun.cancelAndSilence()` for instant barge-in cancellation.

```mermaid
flowchart LR
    subgraph Main["Layer Main Process (dev.mandel.layer)"]
        Vaults["Encrypted Vaults & Sync"]
        UI["AiModelsActivity / VoiceCloneCard<br/>(AudioTrack + pipe reader)"]
    end

    subgraph Helm["Helm Process (dev.mandel.layer.helm)"]
        Call["CallManager + LayerTtsSynthesizer<br/>+ InterruptibleAudioSink"]
    end

    subgraph Inf["Isolated :inference Process"]
        Svc["InferenceService<br/>(UID check, grants, allowVoiceClone)"]
        Sched["LocalInferenceScheduler<br/>(GEMMA exclusive; ASR+TTS shared)"]
        Gemma["GemmaEngine<br/>(>= 512 MiB headroom)"]
        Asr["ParakeetRecognizer<br/>(>= 768 MiB headroom)"]
        Tts["TtsEngine<br/>(Supertonic 256 MiB / ZONOS3 1400 MiB)"]
    end

    UI -- "Binder AIDL + PCM pipe" --> Svc
    Call -- "Binder AIDL + PCM pipe" --> Svc
    Svc --> Sched
    Sched --> Gemma
    Sched --> Asr
    Sched --> Tts
```

---

## 2. Exclusive Residency & Per-Model Memory Admission

[`LocalInferenceScheduler.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/LocalInferenceScheduler.kt) coordinates native memory residency inside `:inference`:

- **Asymmetric slot compatibility:** `compatible(a, b)` returns `a != GEMMA && b != GEMMA`. Gemma 4 never coexists with ASR or TTS (and even re-checks admission across exclusive sessions), whereas `ASR` and `TTS` can stay resident together for full-duplex voice calls.
- **Priority preemption without call deadlock:** Waiters queue in a `PriorityQueue` ordered by `INTERACTIVE` before `BACKGROUND` and FIFO `seq` within class. Interactive requests signal background holders via `onPreempt`. Crucially, in `wakeNextLocked()`, if a `GEMMA` waiter is at the head of the queue while `liveAsrLocked()` is true, queued `TTS` waiters are explicitly admitted past `GEMMA`—preventing a deadlock where a live phone call must speak before it will ever release its ASR lease.
- **Two-stage memory admission checked *after* unloading:**
  - *Slot-level* ([`InferenceService.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/InferenceService.kt) `hasSafeMemoryHeadroom`): Runs inside `prepareResidentLocked()` *only after* incompatible slots finish unloading and *only* when entering a non-resident slot. Checks `!info.lowMemory` and `availMem >= threshold + headroom` with `MIN_GEMMA_HEADROOM_BYTES` = **512 MiB**, `MIN_ASR_HEADROOM_BYTES` = **768 MiB**, and baseline `TTS_MIN_FREE_BYTES` = **256 MiB**.
  - *Per-model TTS* (`hasSafeTtsMemoryHeadroom` + [`TtsEngine.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/tts/TtsEngine.kt)): Supertonic INT8 fits in 256 MiB headroom, whereas ZONOS3-Mini requires `ZONOS3_MIN_FREE_BYTES` = **1,400 MiB**. Inside `TtsEngine.synthesize()`, when switching models (`loadedModelId != spec.id`), it calls `unloadLocked()` **first** so the outgoing TTS runtime's RAM is returned before evaluating `canAdmitModel(spec.id)`. On rejection, it clears residency via `scheduler.unloadIfIdle(LocalModelSlot.TTS)` and emits `InferenceErrorCode.BUSY` cleanly instead of inviting an OOM kill.
- **Idle & OS memory-pressure reclamation:** A 30 s loop unloads models idle past `IDLE_UNLOAD_MS` (180 s). `onTrimMemory()` trims idle models (`SOFT_TRIM_IDLE_MS` = 120 s) on soft pressure while skipping TTS during active live ASR (`skipDuringLiveAsr = true`), and invokes `unloadAllNow()` on critical/low memory (safely no-oping while any active lease is held).
- **Safe CPU feature probing:** [`Zonos3Native.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/tts/Zonos3Native.kt) loads baseline `armv8-a` `libzonos3-cpucheck.so` first to verify ARMv9/SME2 support before loading SME2-compiled `libzonos3-jni.so`, avoiding `SIGILL` on older SoCs. Implicit requests (`modelId == null`) fall back to Supertonic; explicit ZONOS3 requests fail cleanly with `VERSION_UNSUPPORTED`.
- **Never unwind Kotlin exceptions across JNI:** Inside `TtsEngine.generate()`, the streaming callback catches any `CancellationException` or `IOException` into a local `failure` reference and returns `0` to stop native C++ generation cleanly—re-throwing only after the JNI call returns. Pipe writes use `Os.poll(POLLOUT, 100)` on an `O_NONBLOCK` FD (`PipeOutput`) with a 30 s `WRITE_STALL_TIMEOUT_MS` so cancelled or abandoned readers never pin a scheduler lease.

```mermaid
sequenceDiagram
    participant Caller as Helm / VoiceCloneCard
    participant Svc as InferenceService (:inference)
    participant Sched as LocalInferenceScheduler
    participant Tts as TtsEngine

    Caller->>Svc: submitLiveTts(modelId = zonos3-mini, pcmPipe)
    Svc->>Svc: Verify UID + localAllowed + allowVoiceClone
    Svc->>Tts: synthesize(req, PipeOutput, allowVoiceClone)
    Tts->>Sched: withSlot(TTS, INTERACTIVE)
    Note over Sched: Unloads GEMMA if resident;<br/>admits TTS past GEMMA if live ASR active
    Sched-->>Tts: Lease(TTS)
    Tts->>Tts: mutex.withLock { if (loaded != zonos3) unloadLocked() }
    Tts->>Svc: canAdmitModel(zonos3-mini) [>= 1,400 MiB free?]
    alt Insufficient headroom
        Tts->>Sched: unloadIfIdle(TTS)
        Tts-->>Caller: LiveTtsEvent.Failed(BUSY)
    else Admitted
        Tts->>Tts: Load Zonos3Session + stream PCM via pollWritable(100)
        Tts-->>Caller: close(pcmPipe) then LiveTtsEvent.Completed
    end
```

---

## 3. Voice-Clone Authorization & Bounded Input Validation

Personal speaker embeddings (192-d float32 `.npy`, 896 bytes) are stored under `noBackupFilesDir/inference/voices/active_voice.npy` (atomic `.tmp` + rename, excluded from cloud backups) in [`VoiceCloneStore.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/tts/VoiceCloneStore.kt).

- **Authorization gating (`allowVoiceClone`):** In `InferenceService.submitLiveTts()`, `allowVoiceClone` is granted **only** when `callerPkg == packageName` (Layer's own preview UI) **or** `store.getPreferredTtsModelId() == ModelCatalog.ZONOS3_MINI_TTS_ID` (owner explicitly activated ZONOS3-Mini as their TTS model). Another app explicitly requesting `zonos3-mini` when the owner has chosen Supertonic cannot silently synthesize in the owner's cloned voice.
- **Bounded `.npy` reader & strict validator:** `VoiceCloneStore.readBoundedBytes()` enforces `MAX_NPY_BYTES = 16 * 1024` (16 KiB) while reading user-picked `.npy` files so an accidental multi-GB file cannot OOM the app. `NpyFloat1D.decode()` verifies `\x93NUMPY` magic, v1/v2/v3 header lengths, little-endian `<f4` dtype, exact length (`192`), and rejects `NaN`/`Infinity` (`all { it.isFinite() }`).
- **Bounded MediaCodec PCM decoding:** `decodeAudioUriToMonoFloat()` caps decoded PCM output at 32 seconds (`sampleRate * channels * bytesPerSample * 32`, recomputed on `INFO_OUTPUT_FORMAT_CHANGED`), handles `PCM_16BIT`, `PCM_FLOAT`, and `PCM_8BIT` while rejecting unknown encodings with `IllegalArgumentException`, trims to 30 s + peak-normalizes to -1 dBFS (`normalizeAndPrepare`), and requires 128 MiB free headroom above `MemoryInfo.threshold` before invoking `spk-encoder.gguf`.

---

## 4. Build-Time Native AAR Freshness Guard

Prebuilt native AARs (`android/app/libs/zonos3-android.aar`) easily drift from JNI C/C++ sources when a developer edits `zonos3_jni.cpp` or `zonos3_cpucheck.c` and forgets to rebuild the AAR.

- [`tools/build-zonos3-aar`](../../tools/build-zonos3-aar) hashes both native sources (`cat zonos3_jni.cpp zonos3_cpucheck.c | sha256sum`) and embeds the digest into `META-INF/zonos3-jni.sha256` inside the AAR.
- [`android/app/build.gradle.kts`](../../android/app/build.gradle.kts) registers `checkZonos3AarFreshness` as a `preBuild` dependency that recomputes the SHA-256 and fails Gradle immediately on any mismatch.
- **Clean-checkout & CI optionality:** Both the `implementation(files("libs/zonos3-android.aar"))` block and `checkZonos3AarFreshness` (`onlyIf { aarFile.isFile }` + `.optional()` inputs) stay silent when the optional AAR is absent, allowing CI and standard checkouts to build cleanly while `Zonos3Native.isAvailable()` returns `false`.

---

## 5. Council-Driven Verification & Targeted Regression Suites

Complex concurrent, native, and telephony changes in Layer & Helm go through **iterative multi-seat independent Council reviews**—separate reviewers independently auditing concurrency/lock ordering, security/privacy boundaries, audio/JNI edge cases, and build invariants—where every defect found is locked down with a deterministic JVM or Robolectric test before merge.

| Test Suite | Subtle Bugs & Invariants Permanently Locked |
| :--- | :--- |
| [`LocalInferenceSchedulerTest.kt`](../../android/app/src/test/java/dev/mandel/layer/inference/LocalInferenceSchedulerTest.kt) | 80-coroutine randomized stress test preserving Gemma exclusivity; racing lease release vs waiter cancellation at exact handoff (zero deadlock); live-ASR TTS bypass of queued Gemma; releasing ASR lease during thermal cooldown so Gemma runs immediately. |
| [`TtsEngineTest.kt`](../../android/app/src/test/java/dev/mandel/layer/inference/tts/TtsEngineTest.kt) | Non-blocking `pollWritable(100)` cancellation never pins a scheduler lease; 30 s abandoned-reader stall timeout; `EPIPE` broken-pipe cleanup; Kotlin exceptions never unwind through JNI; unloading outgoing TTS model *before* ZONOS3 1,400 MiB admission check; `allowVoiceClone` propagation; CPU fallback vs `VERSION_UNSUPPORTED`. |
| [`Zonos3VoiceTest.kt`](../../android/app/src/test/java/dev/mandel/layer/inference/tts/Zonos3VoiceTest.kt) | 896-byte `.npy` round-trip & corrupt/NaN/wrong-length rejection; 16 KiB `readBoundedBytes` OOM guard; `PCM_16BIT`/`PCM_FLOAT`/`PCM_8BIT` decoding & unsupported-encoding rejection; `LeadingSilenceTrimmer` telephony vs preview cap and late-speech-in-same-chunk detection; spoken-unit budget splitting for digits and acronyms. |
| [`LayerTtsSynthesizerTest.kt`](../../android/helm/src/test/java/dev/mandel/layer/helm/call/LayerTtsSynthesizerTest.kt) | Real `mkfifo` named pipes (avoiding Robolectric regular-file pipe EOF); split `readyTimeoutMs` vs `firstAudioTimeoutMs` so slow cold loads don't false-fallback while post-Ready stalls do; permanent vs 2-strike transient fallback stickiness; never replaying after partial audio; backpressuring 125 s (>120 s sink cap) with zero overflow samples. |
| [`InterruptibleAudioSinkTest.kt`](../../android/helm/src/test/java/dev/mandel/layer/helm/call/InterruptibleAudioSinkTest.kt) | Zero-drop ring wrap and dynamic growth across 20 s bursts; exact 320-sample fade-out ramp on barge-in `cut()`; stale generation rejection; fractional 44.1 kHz → 16 kHz marker boundary accuracy. |
| [`CallManagerTest.kt`](../../android/helm/src/test/java/dev/mandel/layer/helm/call/CallManagerTest.kt) | Single-use `DialGrant` TTL; generation-monotone barge-in & takeover flushes; owner retaining cellular line across agent disconnect; clean EOF drain of late remote finals before `ENDED`; privacy scrubbing of `.jsonl` diagnostics and path-traversal (`../`) rejection; watchdog deferral during owner takeover. |

### Takeaway
Process boundaries (`:inference`), post-unload admission checks, and SHA-256 build guards prevent catastrophic failures at runtime; pairing independent Council audits with real-pipe, randomized-concurrency, and bit-exact audio tests ensures those invariants survive every future refactor.

# 1. On-Device Speech Recognition (ASR) & Live Turn-Taking

Layer runs all on-device ASR, batch transcription, TTS, and local LLM inference inside a single isolated `:inference` process, while Helm consumes live ASR and TTS over Binder + `ParcelFileDescriptor` pipes to drive full-duplex voice calls. The core challenge is running multi-hundred-megabyte neural speech models alongside a multi-gigabyte local LLM (Gemma 4) on a thermally and memory-constrained phone—without OOMing vaults, stalling audio pipelines, or causing clunky turn-taking.

---

## 1. `:inference` Process Isolation & Residency Scheduling

[`InferenceService`](../../android/app/src/main/java/dev/mandel/layer/inference/InferenceService.kt) is declared with `android:process=":inference"` in [`AndroidManifest.xml`](../../android/app/src/main/AndroidManifest.xml#L124-L128). Isolating native ONNX Runtime and LiteRT heaps in a dedicated process ensures that native crashes or multi-GB memory pressure never bring down Layer's vaults, sync loop, or UI.

All local model runtimes share [`LocalInferenceScheduler`](../../android/app/src/main/java/dev/mandel/layer/inference/LocalInferenceScheduler.kt), which enforces three invariants:

1. **Exclusive LLM residency vs. speech co-residency.** `compatible(a, b)` returns `a != GEMMA && b != GEMMA` ([`LocalInferenceScheduler.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/LocalInferenceScheduler.kt#L51-L52)). Gemma 4 (2.48–3.49 GB) never shares native memory with ASR or TTS; switching across the Gemma boundary awaits confirmed native unload before admitting the incoming slot. Conversely, `ASR` and `TTS` **are** compatible so a live phone call can listen and speak concurrently without thrashing weights.
2. **Priority preemption with checkpoint/yield.** Waiters sit in a `PriorityQueue` ordered by `LocalWorkPriority` (`INTERACTIVE(0)` ahead of `BACKGROUND(1)`) with monotonic FIFO aging (`seqGen`). When any `INTERACTIVE` request calls `acquire()`, every active `BACKGROUND` lease immediately receives `signalPreempt()` ([`LocalInferenceScheduler.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/LocalInferenceScheduler.kt#L135-L137)). Background transcription checks `activeLease.isPreempted` between windows and chunks, emits a resumable `BUSY` failure, and yields cleanly. Between windows, even equal-priority jobs call `yieldAndReacquireIfWaiting()` so a long podcast transcription cannot starve an interactive Gemma chat.
3. **Live-call anti-deadlock & memory-trim protection.** If `GEMMA` is waiting at the head of the queue while a live ASR session holds a lease (`liveAsrLocked()`), `wakeNextLocked()` lets queued `TTS` waiters bypass `GEMMA` ([`LocalInferenceScheduler.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/LocalInferenceScheduler.kt#L276-L283)) because a live call often needs speech output before it will ever release ASR. Likewise, both the 30 s idle sweeper (`IDLE_UNLOAD_MS = 180 s`) and `onTrimMemory()` soft-trim (`SOFT_TRIM_IDLE_MS = 120 s`) pass `skipDuringLiveAsr = true` when trimming `TTS` ([`InferenceService.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/InferenceService.kt#L158-L185)), preventing Android from evicting TTS weights during a pause between turns. Critical trims (`TRIM_MEMORY_RUNNING_CRITICAL`, `onLowMemory`) call `unloadAllNow()`, which still refuses to yank memory out from under active leases.

```mermaid
flowchart TD
    Req["AIDL Request (Gemma / Batch ASR / Live ASR / TTS)"] --> Sched["LocalInferenceScheduler"]
    Sched -->|"INTERACTIVE arrives"| Preempt["signalPreempt() on active BACKGROUND leases"]
    Sched --> Check{"compatible(resident, requested)?"}
    Check -->|"GEMMA vs ASR/TTS"| Unload["Await unloadSlotLocked() of outgoing runtime"]
    Check -->|"ASR + TTS (live call)"| CoReside["Co-resident leases admitted"]
    Unload --> Headroom{"hasSafeMemoryHeadroom()?"}
    CoReside --> Headroom
    Headroom -->|"Fail (lowMemory or below threshold)"| Busy["InsufficientMemoryException -> BUSY"]
    Headroom -->|"Pass (512M Gemma / 768M ASR / 256M-1.4G TTS)"| Run["Admit Lease & Run Native Engine"]
    Sched -.->|"GEMMA queued + liveAsrLocked()"| Bypass["Bypass: admit queued TTS so call cannot deadlock"]
```

---

## 2. Streaming Multi-Hour Audio Over Seekable Read-Only FDs

Generic inference requests pass through `materializeParts()`, which copies attachments into memory under a strict 20 MB audio / 24 MB total ceiling ([`InferenceService.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/InferenceService.kt#L1728-L1731)). To transcribe multi-hour podcasts without copying or OOMing, `InferenceService.submit()` intercepts Protocol v2 `task = "transcribe"` **before** `decodeRequest()` and `materializeParts()`, enforces `Privacy.LOCAL_ONLY`, and passes the caller's seekable read-only `ParcelFileDescriptor` straight into [`TranscriptionEngine`](../../android/app/src/main/java/dev/mandel/layer/inference/asr/TranscriptionEngine.kt).

[`AudioWindowDecoder`](../../android/app/src/main/java/dev/mandel/layer/inference/asr/AudioWindowDecoder.kt) streams bounded windows (capped at `MAX_WINDOW_SAMPLES = 90 s` at 16 kHz) via platform `MediaExtractor` + `MediaCodec`:

- **Sequential decoder reuse:** If the next window starts within `150 ms` (`SEQUENTIAL_REUSE_TOLERANCE_US`) of `currentCursorUs` and EOS hasn't been queued, the decoder keeps pumping without `seekTo()` or `codec.flush()`, preserving continuous resampler phase.
- **Unseekable VBR fallback:** If `SEEK_TO_PREVIOUS_SYNC` overshoots the target by `> 500 ms` (common in VBR MP3s lacking a Xing/VBRI table), `seekAndFlush()` resets to `0L` and decodes forward cleanly.
- **Zero-wait codec pumping:** `dequeueOutputBuffer()` uses a `0 µs` timeout whenever input made progress, falling back to a `2 ms` idle wait and a `5 s` stall guard (`STALL_TIMEOUT_NS`).

### Playhead-First Scheduling, Cold-Start Overlap & Single-Slot Prefetch

[`WindowPlanner`](../../android/app/src/main/java/dev/mandel/layer/inference/asr/WindowPlanner.kt) radiates outward from the listener's playhead `A`:

1. `P0` provisional preview `[A - 1 s, A + 5 s]` (skipped when `A == 0` to avoid decoding the first 5 s twice).
2. Radiating burst: `P1 [A, A+W]`, `P2 [A+W, A+2W]`, `P3 [A-W, A]`, `P4 [A+2W, A+3W]` (where `W = 60 s` for fast multi-worker CTC/SenseVoice models and `30 s` for `Parakeet TDT 0.6B v2`).
3. Steady state: alternates 2 forward windows from `A` for every 1 earliest-uncovered window from `0`. Live `reprioritize(anchorMs)` increments an `epoch` without discarding already-finalized union ranges.

Two pipelining tricks hide startup and I/O latency inside [`TranscriptionEngine`](../../android/app/src/main/java/dev/mandel/layer/inference/asr/TranscriptionEngine.kt):
- **Parallel cold start:** ONNX session pool warm-up, Silero VAD initialization, and Window 0 `MediaCodec` decode run concurrently *before* emitting `TranscriptionEvent.Started`, so the first chunk's ETA reflects steady-state throughput rather than model-load overhead.
- **Single-slot decode-ahead (`WindowPrefetcher`):** While window `N` runs Silero VAD + ONNX recognition, `WindowPlanner.peekNextWindow(assumingCovered = effectiveRange)` side-effect-freely predicts window `N+1` and decodes it on `Dispatchers.IO`. Enforcing at most one in-flight decode preserves strict single-owner access to `MediaExtractor`/`MediaCodec`, and any `epoch` change or preemption discards stale prefetch immediately.

---

## 3. Resampling, VAD Chunking, Multi-Worker Pool & Thermal Governance

- **Zero-trig polyphase resampling ([`PcmResampler.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/asr/PcmResampler.kt)):** Precomputes a Hann-windowed sinc FIR bank (`BASE_HALF_TAPS = 6..20`, `256` phases for fractional ratios like 44.1 → 16 kHz, and a single-phase symmetric fast path for exact integer ratios like 48 / 32 → 16 kHz). Downmixing from mono/stereo/multichannel PCM16 or PCM32F bytes is fused directly into the history buffer, keeping continuous phase across arbitrary `MediaCodec` output buffers with zero trig calls or divisions in the inner loop.
- **Pause-aligned VAD & quiet-audio mitigation ([`SileroSegmenter.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/asr/SileroSegmenter.kt)):** Feeds 512-sample (32 ms) frames to `silero_vad.onnx`, pads detected spans by 200 ms, and groups nearby speech into 24–28 s chunks. Unbroken monologues exceeding 32 s are forced-split with a `1.5 s` overlap; [`TranscriptAssembler.reconcileOverlap()`](../../android/app/src/main/java/dev/mandel/layer/inference/asr/TranscriptAssembler.kt#L94-L153) deduplicates boundaries via normalized lexical longest-match alignment within `±350 ms` (falling back to the overlap midpoint). Before ONNX inference, `normalizeQuietAudio()` boosts clips whose peak lies in `(1e-4, 0.05)` up toward `0.25` (max 20× gain), mitigating silent-output regressions on quiet audio (`k2-fsa/sherpa-onnx#4024`).
- **Multi-worker ONNX pool ([`ParakeetRecognizer.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/asr/ParakeetRecognizer.kt)):** Supports three Sherpa-ONNX architectures defined in [`ModelCatalog.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/ModelCatalog.kt#L527-L591):
  - `Parakeet 110M` (`NEMO_CTC`, 105 MB, up to **3×2** workers)
  - `SenseVoice Small` (`SENSE_VOICE`, 238 MB, multilingual + ITN, up to **2×2** workers; `sanitizeOutput()` strips residual `<|en|>`, `<|NEUTRAL|>` metadata tags from both text and timed tokens)
  - `Parakeet TDT 0.6B v2` (`NEMO_TRANSDUCER`, 662 MB, **1×4** worker)

  `recognizeBatch()` pins each coroutine to its own `OfflineRecognizer` instance and pulls chunks from a shared `AtomicInteger` work-stealing index—preserving exact chunk order with zero JNI thread contention. Single-worker threads are capped at `4` (`NORMAL_THREADS`) so ONNX OpenMP barriers stay on big/mid ARM cores instead of stalling behind LITTLE cores. Switching model, thread count, or SenseVoice language **always** releases existing sessions before creating new ones to prevent transient RAM spikes, whereas thermal downscaling (`shrinkPool(1)`) drops workers #2/#3 while keeping worker #0 warm.
- **Asymmetric thermal hysteresis ([`ThermalGovernor.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/asr/ThermalGovernor.kt)):** Escalation from `PowerManager.currentThermalStatus` is immediate, while recovery requires sustained cooldown:

| Raw `PowerManager` status | Governor state | Worker topology (interactive, ≥6 cores) | Action / Recovery hysteresis |
|---|---|---|---|
| `NONE` / `LIGHT` | `NORMAL` | `3×2` (CTC) / `2×2` (SenseVoice) / `1×4` (TDT) | Full speed (background always uses `1×4`) |
| `MODERATE` | `REDUCED` | `1×2` (`shrinkPool(1)`) | Restores `NORMAL` after **120 s** continuously `≤ LIGHT` |
| `SEVERE` | `PAUSED` | `0×0` | Background defers (`BUSY`); interactive **releases ASR lease** and polls every 2 s. Resumes to `REDUCED` after **60 s** `< SEVERE` |
| `CRITICAL`+ | `CRITICAL` | `0×0` | Immediate abort, unload backends, resumable `INTERRUPTED` |

---

## 4. Live Streaming ASR, Speculative Turn-Taking & Barge-In

For real-time voice calls, Helm streams 16 kHz mono PCM16 frames over a `ParcelFileDescriptor` pipe into [`LiveAsrEngine`](../../android/app/src/main/java/dev/mandel/layer/inference/asr/LiveAsrEngine.kt), which acquires `LocalModelSlot.ASR` with `priority = INTERACTIVE, liveSession = true` and pins `ParakeetRecognizer` via `acquireLease()` so the idle sweeper cannot unload it mid-call.

Key live-stream tricks in `LiveAsrEngine` / `LiveAsrSession`:
- **Cancellable pipe reads:** A blocking `Os.read()` on a silent pipe ignores coroutine cancellation. `LiveAsrEngine` wraps every read in `while (Os.poll(poll, 100) == 0) currentCoroutineContext().ensureActive()` ([`LiveAsrEngine.kt`](../../android/app/src/main/java/dev/mandel/layer/inference/asr/LiveAsrEngine.kt#L115-L118)).
- **Sample-clocked VAD with pre-roll:** Processes 512-sample (32 ms) frames through a dedicated 1-thread Silero VAD (`minSpeechDuration = 0.06 s`, `minSilenceDuration = 0.10 s`). An `ArrayDeque` retains `PRE_ROLL = 8` frames (256 ms) plus `ONSET = 2` frames (64 ms). Once 2 consecutive speech frames fire, the entire pre-roll is prepended so initial plosives aren't clipped, and `LiveAsrEvent.SpeechStart` is emitted immediately.
- **Linguistic endpointing + zero-duplicate speculative commit:** After `speculativeSilenceMs` (200 ms in `FAST_VOICE` / `DIRECT`, 250 ms in `PEER`, configured in [`ConversationDriver.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/ConversationDriver.kt#L27-L36)), `LiveAsrSession` decodes once and emits `Speculative`. Commit delay then adapts to the hypothesis tail (`commitDelay()`):
  - **Fast commit (350–550 ms):** Ends in `.?!` or a short complete token (`yes`, `no`, `okay`, `thanks`, `bye`, …).
  - **Standard commit (550–700 ms):** Neutral phrasing.
  - **Extended wait (900–950 ms):** Trailing hyphen, digit, or dangling word (`and`, `because`, `um`, `uh`, spoken digits `zero`..`nine`).
  - If no new speech frames arrive before commit (`speculative.speechSampleCount == speechSampleCount`), `commit()` reuses the cached `Speculative` hypothesis directly—zero redundant ONNX decode.

### Helm Turn-Taking, Speculative LLM Pre-Streaming & Clickless Barge-In

Helm's call stack ([`ScriptDriver.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/ScriptDriver.kt), [`CascadeDriver.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/CascadeDriver.kt), [`InterruptibleAudioSink.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/InterruptibleAudioSink.kt)) wires those events directly into playback and LLM streaming:

```mermaid
sequenceDiagram
    participant Remote as Remote Caller (16 kHz PCM)
    participant ASR as LiveAsrSession (:inference)
    participant Drv as CascadeDriver / ScriptDriver
    participant LLM as CallLlmClient
    participant Sink as InterruptibleAudioSink

    Remote->>ASR: Speech frames (2 consecutive = 64 ms onset)
    ASR-->>Drv: SpeechStart (with 256 ms pre-roll buffered)
    Drv->>Sink: cut(BARGE_IN) -> gen++, 20 ms linear fade-out
    Sink-->>Drv: PlaybackReceipt(playedMs) -> truncate transcript to heard %
    Remote->>ASR: 200 ms silence
    ASR-->>Drv: Speculative("Can you reschedule for Friday?")
    Drv->>LLM: Pre-stream prediction into unbounded Channel
    Remote->>ASR: 350 ms silence (terminal '?')
    ASR-->>Drv: Final (reuses Speculative hypothesis, 0 ms extra decode)
    Drv->>Drv: Exact (id, text) hit -> adopt streaming LLM tokens
    Drv->>Sink: Synthesize sentence clauses (no comma/abbr splits)
```

- **Generation-stamped clickless cuts:** `InterruptibleAudioSink.cut(BARGE_IN)` increments `generation` so any late TTS chunks still in flight from the old turn are silently dropped by `offer()`. On the next 20 ms (`FRAME = 320` samples) pull, the sink writes a linear ramp from `last` down to `0` (`fade`) to avoid audible pops, and returns a `PlaybackReceipt` containing exact `playedMs`. `ScriptDriver.finishSpeech()` slices each queued clause proportionally (`playedMs / duration`) so the LLM's conversation history records only what the remote party actually heard.
- **Speculative LLM hit & noise-barge-in recovery:** `CascadeDriver` begins streaming the LLM reply on `Speculative`, cancels it if `Partial` arrives (caller resumed speaking), and adopts the already-running stream on `Final` when `(utteranceId, text)` matches. If a `BARGE_IN` produces a blank `Final` (cough or line click), `CascadeDriver` automatically retries the interrupted `interruptedInput`.
- **Clause-boundary discipline:** `nextClause()` buffers incomplete `[DTMF:...]`, `[ASK_HELM:...]`, `[END_CALL]` directives across arbitrary token boundaries so they are never read aloud, and intentionally refuses to split on commas or abbreviations (`Dr.`, `a.m.`, `No. 5`) because mid-sentence TTS gaps invite false barge-ins. During `dtmfActive` (DTMF tones or `TestSignal`), `SpeechStart` barge-in is suppressed so echo or IVR prompts cannot truncate digits.

---

## 5. Concrete Failure Modes & Guardrails

| Failure mode | Root cause | Mechanism / Guardrail |
|---|---|---|
| OOM or vault crash from local models | 2.5–3.5 GB Gemma + ONNX native heaps in main app process | `:inference` process isolation + `LocalInferenceScheduler` (`compatible()` excludes Gemma + speech co-residency) + `hasSafeMemoryHeadroom()` |
| Live call deadlocks waiting for TTS | Background Gemma request sits at head of queue while live ASR holds lease | `wakeNextLocked()` lets queued `TTS` bypass `GEMMA` when `liveAsrLocked()` is true |
| TTS evicted mid-call between turns | Android `onTrimMemory` or 30 s idle timer fires during a long remote utterance | `skipDuringLiveAsr = true` checked under `stateLock` in `LocalInferenceScheduler.unloadIfIdle()` |
| Multi-hour podcast OOMs Binder/RAM | `materializeParts()` copies audio attachments up to 20 MB cap | Protocol v2 `task = "transcribe"` dispatches before `materializeParts()`, streaming via seekable read-only FD in 30–60 s windows |
| Stuck coroutine on quiet call pipe | Blocking `Os.read()` on `ParcelFileDescriptor` ignores coroutine cancel | 100 ms `Os.poll()` loop checking `ensureActive()` before `Os.read()` |
| Quiet speech returns empty text | Sherpa-ONNX acoustic silence floor (`k2-fsa/sherpa-onnx#4024`) | `SileroSegmenter.normalizeQuietAudio()` boosts peaks in `(1e-4, 0.05)` toward `0.25` (max 20×) |
| Thermal throttling starves Gemma | Interactive transcription sits in `PAUSED` cooldown while holding ASR lease | `awaitSafeThermalState()` discards prefetch, shrinks pool to 1, and releases the ASR lease *before* delaying |
| Stale TTS or click after barge-in | In-flight TTS audio arrives after `SpeechStart`, or abrupt zeroing pops | `InterruptibleAudioSink.cut()` bumps `generation` (drops stale chunks) and emits a 320-sample (20 ms) fade-out |

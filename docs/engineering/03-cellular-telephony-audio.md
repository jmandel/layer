# 3. Cellular Telephony Audio & Real-Time Call Pipelines

Bridging an AI voice agent onto a live PSTN cellular call on Android is fundamentally harder than VoIP or local loopback. Android's telephony audio path lives behind hidden system APIs, clocks off the cellular modem rather than a software timer, varies in sample rate and gain by orders of magnitude across routes, and can wedge inside native `AudioTrack` or HAL calls right when the owner taps **Hang up** or barges in.

This chapter documents the mechanisms in Helm's cellular voice pipeline that keep live PSTN calls crisp, barge-in responsive, deadlock-free, and empirically verifiable.

## Pipeline Architecture

Cellular media crosses a two-process boundary. [`CallBridge.java`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/CallBridge.java) runs inside `HelmServer` (under `com.android.shell` with telecom and telephony-audio privileges) and exposes two Unix pipes (`rx`, `tx`) carrying 16 kHz mono 16-bit PCM in 20 ms frames (`FRAME = 320` samples = `640` bytes) to the unprivileged Helm app process.

```mermaid
flowchart LR
    subgraph MODEM["Cellular HAL & Telecom"]
        RX_HAL["TELEPHONY_RX (AudioRecord)"]
        TX_HAL["TELEPHONY_TX (AudioTrack)"]
    end
    subgraph BRIDGE["CallBridge (HelmServer / shell)"]
        RX_RES["StreamingResampler (rxRate -> 16k)"]
        RX_PIPE["rx pipe + /proc/self/fd discard"]
        TX_PIPE["tx pipe (O_NONBLOCK)"]
        RING["UplinkRing (5/15 frames)"]
        TX_RES["StreamingResampler (16k -> txRate)"]
    end
    subgraph HELM["Helm App Process"]
        LVL["CellularRxLeveler (AGC + limiter)"]
        PORT["VoiceSession FramePort (20 ms tick)"]
        SINK["InterruptibleAudioSink (120 s cap)"]
        DRV["Drivers (Live / Cascade / Script)"]
    end

    RX_HAL --> RX_RES --> RX_PIPE -->|"640 B / 20 ms"| LVL --> PORT --> DRV
    DRV --> SINK -->|"pulled each tick"| PORT -->|"640 B atomic write"| TX_PIPE
    TX_PIPE --> RING --> TX_RES -->|"WRITE_NON_BLOCKING"| TX_HAL
```

Downlink hardware reads clock the entire pipeline: every 20 ms `AudioRecord.read()` pushes one frame into [`CellularCallTransport`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/CallTransport.kt), which ticks [`VoiceSession`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/VoiceSession.kt) and writes exactly one 640-byte uplink frame back.

## 1. Hidden Android `AudioManager` Injection & Extraction

Standard Android public APIs cannot inject PCM into a live cellular uplink or capture clean far-end downlink audio. [`CallBridge.java`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/CallBridge.java) accesses the telephony HAL from the shell-privileged server:

- **Call placement & state tracking:** Invokes `com.android.internal.telecom.ITelecomService.placeCall` as `com.android.shell`, refusing to open if `TelecomManager.isInCall()` or `MODE_IN_CALL` is active, or if the call ID was pre-cancelled (`cancelledIds`, bounded to 32 entries) before `open()` arrived.
- **Ring-time polling:** `awaitActive()` polls `AudioManager.MODE_IN_CALL` and `/system/bin/dumpsys -t 2 telecom` every 200 ms, halting its line scan before `Historical Calls` or `Event Log` so archived call states never masquerade as live `ACTIVE`. It allows 15 s to enter `MODE_IN_CALL`, then extends the ring budget to **60 s** because PSTN and voicemail lines routinely ring 25–45 s before answering.
- **Downlink extraction (`TELEPHONY_RX`):** Calls hidden `AudioManager.getCallDownlinkExtractionAudioRecord(AudioFormat)` and checks `RECORDSTATE_RECORDING` before publishing `s.record`.
- **Uplink injection (`TELEPHONY_TX`):** Calls hidden `AudioManager.getCallUplinkInjectionAudioTrack(AudioFormat)`, requests an **80 ms** track buffer (`rate * 80 / 1000` frames) via `setBufferSizeInFrames()`, and logs requested vs. actual rate, channels, buffer size, and capacity in `Telemetry`.
- **Independent non-blocking RX eviction:** A slow reader in Helm must never stall `capture()`. `CallBridge` opens a separate read-only non-blocking file description to the client end of `rx` via:
  ```java
  s.discard = Os.open("/proc/self/fd/" + read.getFd(),
      OsConstants.O_RDONLY | OsConstants.O_NONBLOCK, 0);
  ```
  A plain `dup()` would share `O_NONBLOCK` with Helm's blocking `DataInputStream.readFully()`. On `EAGAIN`, `capture()` evicts only as many stale 640-byte frames as needed through `s.discard` (incrementing `rxEvictions` and `rxEvictedBytes`). When `agentListen == false`, `capture()` writes zeroed frames instead of pausing so Helm's 20 ms uplink clock never freezes.

## 2. 48 kHz Blackman-Sinc `StreamingResampler`

`CallBridge.openAudio()` probes `RATES = {16000, 8000, 48000}`. Even when 16 kHz is preferred, telephony HALs often open `TELEPHONY_RX` or `TELEPHONY_TX` at 48 kHz (or 8 kHz), or route mismatched rates through `AudioFlinger`'s `FastMixer` resampler. Linear or stateless per-frame resampling introduces above-Nyquist aliasing, clicks at 20 ms edges, and fractional-sample drift that accumulates into `FastMixer` underruns over multi-minute calls.

[`CallBridge.StreamingResampler`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/CallBridge.java) implements a causal 33-tap (`TAPS = 33`) integer-ratio polyphase FIR filter at the higher rate:

- **Exact integer ratios (`16 kHz ↔ 48 kHz`, `16 kHz ↔ 8 kHz`):** Identity passthrough (`up == down`) returns the input buffer zero-copy when the HAL opens natively at 16 kHz; otherwise exact 3× or 2× integer phase stepping eliminates cumulative rate drift.
- **Anti-aliasing kernel:** Blackman window (`0.42 - 0.5 cos(a) + 0.08 cos(2a)`) over sinc with cutoff `0.45 / max(up, down)` (90% of the lower Nyquist frequency), normalized per polyphase branch (`kernel[i] /= gain`) for unity DC gain.
- **Verified quality & clean cuts:** [`CallBridgeTest.java`](../../android/helm/src/test/java/dev/mandel/layer/helm/server/CallBridgeTest.java) asserts bit-exact equivalence between 20 ms streaming chunks and single-shot conversion, plus >40 dB rejection of a 12 kHz alias at 48 → 16 kHz. Circular `history[33]` and `phase` persist across frames and are wiped by `txResampler.reset()` on every barge-in flush.

## 3. Speech-Qualified Downlink AGC (`CellularRxLeveler`)

At low earpiece volume (e.g., volume step 1/15), `TELEPHONY_RX` downlink PCM can sit **~16 dB quieter** than Bluetooth SCO—quiet enough to starve Silero VAD and on-device ASR. Static boost or naive AGC is worse: it pumps idle line noise between words and amplifies acoustic echo during agent speech.

[`CellularRxLeveler`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/CallTransport.kt) separates slow speech-qualified AGC from instantaneous peak limiting:

| Parameter | Value | Role |
|---|---|---|
| `targetRms` | `0.068f` (−23.3 dBFS) | Target speech RMS for downstream VAD/ASR |
| `maxGain` | `8.0f` (+18 dB) | Covers the ~16 dB quiet-earpiece deficit |
| `noiseFloor` | `0.0003f..0.015f` | Adaptive floor on quiet frames (`0.15` fast down, `0.02` slow up) |
| Hysteresis gate | Enter `max(0.0022f, 3×floor)` / Exit `max(0.00154f, 2×floor)` | Prevents steady line hiss from triggering gain boost |
| `attackUp` / `releaseDown` | `0.10` / `0.30` | Smooth upward adaptation; 3× faster attenuation on loud talkers |
| `hangoverFrames` / `decayRate` | `15` frames (300 ms) / `0.04` | Holds gain across inter-syllable dips before decaying to unity |
| `peakCeiling` | `0.85f` (−1.4 dBFS) | Instantaneous limiter: `nextApplied = min(agcGain, peakCeiling / peakNorm)` |

Three design details prevent live-call artifacts:
1. **TX echo freeze:** `CellularCallTransport` passes `freezeUp = lastTxRms > 0.015f`, halting upward gain adaptation whenever Helm is transmitting while still allowing fast downward pullback if loud barge-in arrives.
2. **Per-sample linear ramping:** Gain interpolates linearly from `prevApplied` to `nextApplied` across all 320 samples to eliminate step clicks, and resets whenever `agentListen` toggles.
3. **Raw diagnostic fidelity:** `CellularCallTransport` feeds leveled `rx` to `port.tick()`, but passes unmodified `rawRx` to `port.sent()` so diagnostic WAV recordings show true modem downlink levels.

## 4. `PIPE_BUF`-Atomic Writes & Stall-Tolerant `AudioTrack` Loop

Blocking audio I/O is the primary source of call-control deadlocks. Both halves of the uplink path are strictly non-blocking:

- **Helm → Bridge (`writeUplinkFrame`):** [`CellularCallTransport`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/CallTransport.kt) sets `O_NONBLOCK` on `txFd`. Because one 20 ms 16 kHz PCM16 frame is **`640 B <= PIPE_BUF (4096 B)`**, POSIX guarantees every `Os.write()` is atomic—either all 640 bytes enter the pipe or `EAGAIN` returns with zero partial-frame tearing. On `EAGAIN`, it polls `POLLOUT` with a **25 ms** budget; if still blocked, it drops that single stale frame (and records silence rather than phantom TX in diagnostics) so a stalled pipe can never wedge `uplink.withLock` across a flush or hangup.
- **Bridge → HAL (`inject`):** [`CallBridge.inject()`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/CallBridge.java) writes to `AudioTrack` with `AudioTrack.WRITE_NON_BLOCKING`. When the HAL buffer is full (`n == 0`), it sleeps **5 ms** and re-checks `!s.pausing && !s.ended`:
  ```java
  final long STALL_NS = 5_000_000_000L;
  long lastProgress = System.nanoTime();
  for (int pos = 0; !s.pausing && !s.ended && pos < samples.length;) {
      int n = track.write(samples, pos, samples.length - pos, AudioTrack.WRITE_NON_BLOCKING);
      if (s.pausing || s.ended) break;
      if (n < 0) throw new IOException("Uplink write: " + n);
      if (n == 0) {
          if (System.nanoTime() - lastProgress >= STALL_NS) throw new IOException("Uplink write stalled");
          Thread.sleep(5);
          continue;
      }
      lastProgress = System.nanoTime();
      pos += n;
  }
  ```
  This delivers **<= 5 ms pause/barge-in latency** instead of blocking behind an 80–200 ms write, while the **5 s (`STALL_NS`) no-progress watchdog** tolerates transient HAL startup or audio-route changes without dropping the call, throwing only when the HAL truly wedges.

## 5. `UplinkRing` Prebuffering & Epoch-Ordered Barge-In Flush

TTS and cloud drivers emit audio in bursts, whereas `TELEPHONY_TX` pulls every 20 ms. Uplink buffering spans two cooperating rings:

- **[`InterruptibleAudioSink`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/InterruptibleAudioSink.kt) (Helm):** Dynamically growing ring capped at `MAX_SAMPLES = 1_920_000` (120 s @ 16 kHz) with `prebufferFrames = 3` (60 ms), monotonic `generation` epochs (dropping stale-generation chunks in `offer()`), and a 20 ms linear fade-out on `cut()`.
- **[`CallBridge.UplinkRing`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/CallBridge.java) (Bridge):** Fixed `CAPACITY_FRAMES = 15` (300 ms) drop-oldest ring with `PREBUFFER_FRAMES = 5` (100 ms) per speech spurt and a 10 ms (`FADE = 160` sample) ramp-down on flush or underrun. Crucially, `UplinkRing` tracks **`rearms`** separately from `underruns`: when a late producer sends a silent frame that stops playback and re-arms the 5-frame prebuffer, `underruns` stays `0`, but `rearms` catches the hidden chop.

```mermaid
sequenceDiagram
    participant DRV as Voice Driver
    participant SINK as InterruptibleAudioSink
    participant TX as CellularCallTransport
    participant BR as CallBridge

    DRV->>SINK: cut(BARGE_IN) -> generation G+1
    DRV->>TX: flush(G+1)
    Note over TX: uplink.withLock serializes after in-flight tick (<=25 ms)
    TX->>BR: callFlush(id, G+1)
    BR->>BR: pauseWriter() -> track.pause() wakes inject (<=5 ms)
    BR->>BR: trackLock.tryLock(500 ms) [fair ReentrantLock]
    BR->>BR: drain(tx, false), ring.flush(), txResampler.reset()
    BR->>BR: track.flush() and track.play()
```

Serializing `CellularCallTransport.flush(epoch)` on the `uplink` mutex guarantees no pre-barge-in frame can enter the pipe *after* `callFlush()`. On the bridge side, `trackLock = new ReentrantLock(true)` (fair) prioritizes a waiting `flush()` over `inject()`'s next 20 ms loop iteration, while `epoch <= current.txEpoch` rejects stale flushes. In [`VoiceSession.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/VoiceSession.kt), 25-frame (500 ms) `recentRx`/`recentTx` rings record `rxPeakRms500` and `txPeakRms500` on every `bargeIn` event to separate human interruptions from acoustic echo.

## 6. Strict Lock Hierarchy, Deferred Finalization & `completedSnapshots`

Calling `AudioManager` IPC, `ITelecomService.endCall()`, or `AudioTrack.release()` under the `CallBridge` monitor causes severe failure modes: `state()` polling stalls `flush()`, and a wedged HAL write deadlocks `hangup()`. [`CallBridge`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/CallBridge.java) enforces strict lock ordering (`pauseWriter` → `trackLock` → brief `synchronized(this)`):

| Failure Mode | Lock Invariant Preventing It |
|---|---|
| `state()` polling delays barge-in `flush()` | `Telemetry.route()` queries `AudioManager` *before* acquiring `synchronized(this)`. |
| `snapshot()` touches a freed `AudioTrack` | `releaseTrack()` detaches `s.track = null` under `synchronized(this)`, then runs `pause()`/`flush()`/`release()` outside the monitor. |
| Wedged `AudioTrack.write()` blocks `hangup()` | `finish()` calls `pauseWriter()` and `ITelecomService.endCall()` *outside* both `synchronized(this)` and `trackLock`. |
| Replacement `open()` collides with dying track | If `finish()`'s `trackLock.tryLock(500 ms)` expires, it spawns a dedicated `"call-finalize"` thread to wait for `trackLock` (outside the monitor), release the track, and finalize the session cleanly without blocking binder threads or racing a replacement `open()`. |
| End-of-call telemetry loses final counters | `finalizeSession()` caches the terminal JSON in an 8-entry LRU `completedSnapshots` map so `CallManager.recordBridge("end")` (retrying up to 5 × 50 ms on RX EOF races) captures exact final counters even after a new call starts. |

If Helm dies (`onHelmDied()`), `CallBridge` checks `!target.mic` before hanging up—keeping the call alive if the owner already took over on the local microphone. On the Helm side, [`CallManager.requestEnd()`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/CallManager.kt) puts an **800 ms** timeout around `session.lock` for explicit user hangups; if a control call is wedged, it immediately fires `line?.hangup()` outside `lock` to unwind the transport, then completes `finish()` under `NonCancellable`.

## 7. Cellular Playout Fence & Typed `HangupOutcome`

Two end-of-call bugs occur exclusively on live cellular calls:

- **Final-word clipping on automatic hangup:** When an agent finishes speaking goodbye and triggers automatic hangup, `InterruptibleAudioSink` is empty—but 100–350 ms of speech is still in flight across `tx`, `UplinkRing`, `AudioTrack`, and the modem DSP. [`CallManager.awaitCellularPlayoutFence()`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/CallManager.kt) runs a 4-stage bounded barrier before automatic cellular hangups (aborting immediately if state leaves `ACTIVE` or `ownerInControl` flips true):
  1. `withTimeoutOrNull(120 ms) { bridge.awaitUplinkWritten() }` — wait for the last `uplink` mutex write to enter the pipe.
  2. **Pipe ingress wait** (≤120 ms, 20 ms polls) until `ringOccupancy > 0` or `txPushedFrames` advances so we do not observe a premature zero before `inject()` drains `tx`.
  3. **Ring drain wait** (≤500 ms, 25 ms polls) until `ringOccupancy <= 0`.
  4. **HAL + DSP tail sleep:** `(txBufferFrames * 1000 / txRate + 100).coerceIn(100, 220)` ms (fallback `140 ms`). It uses `txBufferFrames` rather than `playbackHeadPosition` because any prior barge-in `track.flush()` resets the playback head.
- **Typed `HangupOutcome` & owner takeover:** Once the owner takes over (`ownerInControl = control.localMic || (!control.agentOutput && !control.agentListen)`), neither an agent goodbye nor the max-duration timer may end the call. `CallManager.hangup()` returns a typed `HangupOutcome` mapped by [`CallTools.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/CallTools.kt):
  - `ENDED` → `{"ok":true}`
  - `DRAINING` → `{"ok":true,"reason":"already_ending"}` (remote already hung up; draining final ASR up to 2 s)
  - `OWNER_IN_CONTROL` → `{"ok":false,"reason":"owner_in_control"}` (call stays live; on fatal driver error, `disconnectAgent()` closes only the driver while leaving the owner on the line)

For scripted calls, [`CallTools.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/CallTools.kt) (`CallTurn`) also tracks `remoteFinalSeq` and blocks chained `callSay`/`callDtmf`/`callHangup` calls in the same turn if an earlier `callSay` was interrupted (`previous_say_interrupted`), preventing stale scripts from talking over a live caller.

## 8. Closed-Loop Voicemail Verification

Local `+999` virtual calls and Helm's stereo WAV cannot observe distortion injected *downstream* of `TELEPHONY_TX` by Android's telephony DSP, carrier AMR/EVS vocoders, and PSTN jitter buffers. Helm pairs a deterministic acoustic probe with offline reference correlation:

1. **Transmit a known reference:** On a `direct` call to a voicemail box, `call.testTone(id)` ([`ScriptDriver.testTone()`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/ScriptDriver.kt)) sets `dtmfActive = true` (preventing voicemail greetings or echo from causing barge-in) and plays [`TestSignal`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/TestSignal.kt): 1 s each of 440 Hz, 1 kHz, and a 300–3400 Hz log sweep at −12 dBFS (`PEAK = 8000`) with 10 ms raised-cosine ramps and 200 ms gaps, followed by a phonetically balanced Harvard sentence via local TTS.
2. **Capture local ground truth:** [`CallDiagnosticsRecorder`](../../android/helm/src/main/java/dev/mandel/layer/helm/call/CallDiagnostics.kt) writes a 16 kHz stereo WAV (left = raw RX, right = sent TX, capped at 5 min / `15_000` frames on cellular via a drop-oldest 128-record channel) alongside JSONL bridge counters and `maxTickMs`/`lateTicks` (>60 ms) because a WAV hides clock stalls.
3. **Correlate voicemail vs. sent audio:** Download the voicemail recording and run [`tools/helm-calls`](../../tools/helm-calls) `analyze <voicemail.wav> <call.wav>`. It resamples both signals to 8 kHz, runs FFT normalized cross-correlation per active speech second within a 60 ms window, fits **clock drift (ppm)** and flags **delay jumps ≥ 5 ms**, detects **abrupt speech chops** (10–250 ms holes ≥ 35 dB below 75th-percentile speech with sharp edges), computes **95%/99% spectral rolloff** and **echo round-trip delay**, and measures **missing active 10 ms frames** using relative level drop (`got - want < median - 15 dB`) so vocoder comfort noise cannot disguise dropped audio.

| Diagnostic Counter | Source | What It Catches |
|---|---|---|
| `trackUnderruns` | `CallBridge` `Telemetry` | `AudioTrack` starved at the HAL/FastMixer layer across all track instances |
| `txUnderruns` / `txOverflows` | `UplinkRing` | Helm produced uplink frames too late or too fast relative to modem pace |
| `txRearms` | `UplinkRing` | Silent frames stopped playback mid-turn and re-armed the 5-frame prebuffer (hidden chops invisible to `txUnderruns`) |
| `rxEvictions` / `rxDroppedFrames` | `CallBridge.capture()` | Helm fell behind reading `rx` and `s.discard` evicted stale downlink PCM |
| `maxTickMs` / `lateTicks` (>60 ms) | `CallDiagnosticsRecorder` | Scheduling or GC stalls in Helm's 20 ms frame loop that a raw WAV hides |
| `flushedRingFrames` | `CallBridge.flush()` | Exact amount of queued uplink audio discarded on each barge-in cut |

# Layer & Helm Engineering Notes: Tricks, Pitfalls & Optimizations

Layer and Helm run encrypted local vaults, multi-GB on-device AI (Gemma 4, Parakeet ASR, ZONOS3-Mini / Supertonic TTS), rootless virtual-display automation, live PSTN cellular voice calls, and a self-healing `uid 2000` ADB helper on unmodified Android smartphones. Making those subsystems coexist reliably under mobile RAM limits, thermal throttling, hidden Android audio APIs, and ephemeral Wireless Debugging lifecycles required a series of hard-won systems patterns.

This handbook distills the core architectural tricks, concrete failure modes, and regression invariants verified directly against the repository.

```mermaid
flowchart LR
    subgraph Layer["Layer (dev.mandel.layer)"]
        Main["Main Process<br/>Vaults, Sync, RemoteDoor,<br/>HelperSupervisor, VoiceClone UI"]
        Inf[":inference Process<br/>LocalInferenceScheduler,<br/>Gemma, Parakeet ASR, ZONOS3/Supertonic TTS"]
    end

    subgraph Shell["uid 2000 (app_process)"]
        Helper["AgentHelperMain<br/>127.0.0.1 + 192-bit token"]
        HelmSrv["HelmServer + CallBridge<br/>Virtual Displays & TELEPHONY_RX/TX"]
    end

    subgraph Helm["Helm (dev.mandel.layer.helm)"]
        Agent["Agent Runtime, WebView CDP,<br/>CallManager & InterruptibleAudioSink"]
    end

    Main -- "Transactional ADB / execAt" --> Helper
    Main -- "Binder + PCM pipe" --> Inf
    Helm -- "Binder + PCM pipe" --> Inf
    Helm -- "ILayerShell (biometric-gated)" --> Main
    Helper -- "setsid launch" --> HelmSrv
    Helm -- "Unix sockets / pipes" --> HelmSrv
```

---

## Chapters

1. **[On-Device Speech Recognition (ASR) & Live Turn-Taking](01-on-device-asr.md)**
   Coordinates multi-hour seekable-FD batch transcription and live streaming ASR inside `:inference` using priority-preemptive scheduling, Silero VAD chunking, and thermal governance. Enables natural full-duplex turn-taking by pairing speculative utterance finalization with generation-stamped barge-in and live-call anti-deadlock scheduling.

2. **[Agentic Browser Automation & Virtual Displays](02-browser-and-virtual-displays.md)**
   Splits rootless on-device automation across an in-process multi-profile `WebView` + Chrome DevTools Protocol stack (`web.*`) and a shell-user `app_process` virtual-display server (`ui.*` / `sh`) that drives unmodified Android apps off-screen. Enforces origin/profile boundaries and clean recovery when the underlying `uid 2000` helper restarts.

3. **[Cellular Telephony Audio & Real-Time Call Pipelines](03-cellular-telephony-audio.md)**
   Bridges AI voice agents onto live PSTN calls across a two-process `CallBridge` boundary using hidden `TELEPHONY_RX`/`TELEPHONY_TX` audio hooks, 48 kHz Blackman-Sinc resampling, speech-qualified downlink AGC, and `PIPE_BUF`-atomic PCM framing. Eliminates hangup wedges and barge-in race conditions via epoch-ordered `UplinkRing` flushes, strict lock hierarchy, and cellular playout fences.

4. **[Low-Latency On-Device Neural TTS & Voice Cloning](04-local-neural-tts-and-voice-cloning.md)**
   Accelerates Zyphra ZONOS3-Mini on mobile ARMv9.2 KleidiAI SME2 (gated behind a baseline `armv8-a` `SIGILL` probe) with post-download on-device `Q8_0` ZAC quantization and pipelined decoding to cut warm Tap→Sound latency from >1,000 ms to ~440 ms. Hardens telephony synthesis with spoken-unit segmentation, leading-silence gating, and backpressured streaming pipes.

5. **[Self-Healing Wireless ADB Helper & Remote Agent Door](05-self-healing-adb-helper.md)**
   Turns Android's ephemeral Wireless Debugging into a quiet, self-healing `uid 2000` helper using serialized `HelperSupervisor` Wi-Fi/WorkManager reconciliation, local-IP-filtered mDNS discovery with monotonic deadlines, and transactional zero-Wi-Fi self-upgrades with pre-commit revalidation. Pairs generation-guarded `RemoteDoorController` transitions and truthful 5G/Wi-Fi UX with Helm's bounded 4×1 s recovery polling loop.

6. **[Process Isolation, Memory Admission & Council-Driven Verification](06-isolation-and-verification.md)**
   Contains multi-GB native model crashes and OOMs inside `:inference` (including routing UI voice-clone preview over Binder instead of duplicating an ~858 MB engine in the vault process), enforces post-unload per-model memory admission and `allowVoiceClone` authorization, and guards against stale native AARs via Gradle SHA-256 checks. Shows how iterative multi-seat Council audits paired with randomized-concurrency and real-`mkfifo` audio tests permanently lock down subtle race conditions.

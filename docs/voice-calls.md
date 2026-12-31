# Voice Call Runtime V2

**Helm owns the call. Layer owns the connection to the voice provider.** Helm handles approval, the phone line, playout, transcripts and supervision. A voice driver runs the conversation, and the Helm chat that placed the call can supervise it.

Three rules explain most of the design:

1. **Nothing dials without the owner's tap.** Each tap creates and spends one `DialGrant`.
2. **Once the owner takes over, the agent can't end the call.**
3. **Audio is pulled, not pushed.** Each 20 ms line tick takes the next frame from the sink, so an interruption can discard everything not yet played.

## 1. Call, approval and takeover

`ACTIVE` contains two independent machines: who controls the call, and the mutual-silence watchdog.

```mermaid
stateDiagram-v2
    [*] --> AWAITING_OWNER : call.dial
    AWAITING_OWNER --> ENDED : denied or superseded by re-dial
    AWAITING_OWNER --> PREPARING : owner approves, grant redeemed once
    PREPARING --> DIALING
    DIALING --> RINGING
    RINGING --> ACTIVE : line open, driver started
    ACTIVE --> DRAINING : remote hangs up
    ACTIVE --> ENDED : hangup, goodbye, agent failure, time limit
    DRAINING --> ENDED : transcript drained, 2 s at most
    ENDED --> [*]

    state ACTIVE {
        [*] --> AgentLed
        AgentLed --> OwnerLed : owner takes over
        OwnerLed --> AgentLed : owner hands back
        OwnerLed --> OwnerOnly : agent driver fails
        note right of OwnerLed
            Agent goodbye and time limit
            cannot end the call here
        end note
        --
        [*] --> Idle
        Idle --> Waiting : new remote speech or text
        Waiting --> Idle : agent acts or nudge blocked
        Waiting --> Nudged : 3 s quiet, playout empty
        Nudged --> Waiting : new remote utterance
    }
```

The diagram shows the usual path. A setup failure or hangup can also end the call before `ACTIVE`.

**Approval**
- A pending request doesn't expire. The grant is created at the tap and redeemed immediately, before the line opens.
- Dialing again from the same chat ends the older pending request as "Superseded".
- `denyCall` works only in `AWAITING_OWNER`. It can't hang up a call that has already been approved.

**Owner control**
- `ownerInControl` is true when the owner's mic is on, or when agent output and agent listening are both off.
- **Muting only the agent is not a takeover.** It blocks nudges, but the agent or time limit can still end the call.
- An owner who mutes their own mic after taking over stays in control.
- If the driver fails, the call continues without an agent and can't be handed back.
- Calls have no default time limit. An optional positive `maxDurationSec` and the elapsed talk time both start at answer. Limits of 30 seconds or more give the agent a 15-second warning. At expiry, current speech has up to five seconds to finish. Owner control defers hangup until handback.
- An explicit hangup or the remote party hanging up still ends the call.

**Quiet pickup**

Fast Voice, Gemini Live and GPT-Live get one greeting prompt after 1.8 seconds of quiet once the line is active and the driver is ready. It requires the human phase, agent listening and output, no owner takeover and no pending lookup. Remote speech, a partial or final transcript, or agent activity closes this window.

**Mutual-silence watchdog (Gemini Live and GPT-Live only)**
- A change to remote text, including a partial, restarts the 3 s timer. A speech burst of at least 300 ms can arm it even before a transcript arrives.
- If agent audio is still queued, the watchdog waits for it to play, then requires another full 3 s of quiet.
- It sends at most one `INTERRUPT` nudge per remote utterance.
- Nudges require the `HUMAN` phase, a `READY` driver, agent output and listening on, no owner control and no pending `ask_helm`.
- `RECONNECTING → READY` re-arms it if the remote party is still unanswered. Unmuting or leaving `HOLD` doesn't; that takes new remote speech.

**Remote hangup**
- Helm sends `AUDIO_IN_EOF` and waits up to 2 s for final transcripts. Layer closes its side within 1.5 s.
- After EOF, Layer drops new agent audio and any `AGENT` turn that hadn't already started, which prevents ghost replies.

## 2. Media, drivers and supervision

```mermaid
flowchart LR
    subgraph LINE["Phone line"]
        CELL["Cellular: CallBridge"]
        VIRT["Test line: +999 VirtualLine"]
        DIAG["WAV/JSONL recorder (+999: monitor)"]
    end
    subgraph HELM["Helm"]
        PORT["FramePort: 20 ms tick"]
        SINK["Audio sink: 120 s max"]
        LIVE["Live voice driver"]
        LOCAL["Fast Voice or This chat (direct)"]
        MGR["CallManager"]
        CHAT["Supervising chat"]
    end
    subgraph LAYER["Layer"]
        BRIDGE["LiveVoiceBridge"]
        ASR["On-device speech recognition"]
    end
    subgraph CLOUD["Voice providers"]
        GEM["Gemini Live"]
        GPT["GPT-Live"]
    end
    CELL <--> PORT
    VIRT <--> PORT
    VIRT -.-> DIAG
    CELL -.-> DIAG
    SINK -->|"pulled each tick"| PORT
    PORT -->|"remote audio"| LIVE
    PORT -->|"remote audio"| LOCAL
    LIVE --> SINK
    LOCAL --> SINK
    LIVE <-->|"LiveVoiceChannel"| BRIDGE
    BRIDGE <--> GEM
    BRIDGE <--> GPT
    LOCAL <--> ASR
    LIVE <--> MGR
    LOCAL <--> MGR
    MGR -->|"wake"| CHAT
    CHAT -->|"call.answer, call.note"| MGR
```

**Line and playout**
- On cellular, incoming audio sets the 20 ms pace. On `+999` lines, a local clock does.
- The local monitor exists only on `+999` lines, and `monitor` is always off on cellular.
- Both kinds of line have a stereo WAV/JSONL recorder. It and the monitor are fed through drop-oldest queues, so neither can stall the call.
- The sink holds up to 120 s and drops any excess.

**`LiveVoiceChannel`** is one ordered socket pair between Helm and Layer:

| Direction | Packets |
|---|---|
| Helm → Layer | `AUDIO_IN`, `AUDIO_IN_EOF`, `CONTROL` (note, resolve, phase, close) |
| Layer → Helm | `AUDIO_OUT`, `FLUSH`, `TURN_END`, `EVENT` (transcripts, tool requests, state) |

Each barge-in starts a new **epoch**. Helm ignores audio from older epochs.

**Drivers**

| | Gemini Live | GPT-Live | Fast Voice (default) | This chat (`direct`) |
|---|---|---|---|---|
| **Who converses** | Gemini | OpenAI | Fast LLM | The Helm chat |
| **Speech** | `realtimeInput.audio` | `input_audio.append` | On-device Silero, Parakeet and TTS | Same on-device speech stack |
| **Lookups** | `NON_BLOCKING` tools | Client `delegation` | `[ASK_HELM: …]` directive | Uses its own tools |
| **Lookup answer** | `toolResponse` with `scheduling` set to the urgency | `commentary.append`, or `thinking.append` if `SILENT` | Added to the next LLM reply | Not needed |
| **`INTERRUPT` note** | `clientContent(turnComplete:true)` | `instructions.append` | Cuts speech, then replies | Cuts speech, adds context |
| **`WHEN_IDLE` note** | `realtimeInput.text` | `instructions.append` | Replies when idle | Adds context |
| **`SILENT` note** | `realtimeInput.text` | `thinking.append` | Adds context | Adds context |
| **Phase change** | `realtimeInput.text` | `instructions.append`, plus mute or unmute for `HOLD` | Local; `HOLD` stops replies | Local |

- Gemini gets the same message for `WHEN_IDLE` and `SILENT` notes. GPT-Live gets the same command for `INTERRUPT` and `WHEN_IDLE`.
- Fast Voice starts predicting after 64 ms of silence. Its fast, ordinary and extended endpoints are 250, 400 and 800 ms. Layer can synthesize the first clause privately. Only a matching final recognition releases audio or permits actions. Resumed speech invalidates the prediction immediately.
- On cellular, the Gemini and GPT-Live drivers start connecting before the call is dialed.

**Live provider options**

- GPT-Live accepts only `"low"`, `"medium"` or `"high"` for `driver.options.speech_eagerness`. Audio format and voice stay under Layer's control.
- Gemini Live accepts `generationConfig.thinkingConfig.thinkingLevel` and `realtimeInputConfig.automaticActivityDetection` with `startOfSpeechSensitivity`, `endOfSpeechSensitivity`, `prefixPaddingMs` and `silenceDurationMs` inside `driver.options`. Cellular calls default to `START_SENSITIVITY_LOW` unless the caller sets the start sensitivity. Layer reapplies these on reconnect. It logs ignored option names without values.
- GPT captions accumulate independently. A timestamped handoff or a gap of at least one second in the same speaker's deltas closes a caption. Audio alone never closes it. Helm finalizes remaining partials at teardown. GPT supplies no equivalent of Gemini's explicit interruption and turn boundary here.
- A Gemini `goAway` ends the open audio turn without flushing queued speech or tones. Pending lookups stay visible. Late answers and keypad results become notes on the new connection. A pending goodbye is cancelled and Gemini is asked to retry if it finished speaking.

**Supervision**
- **`ask_helm`** wakes the chat, which replies with `call.answer`.
- GPT-Live delegates to the client. A request without a prompt includes up to six recent untrusted conversation entries in the wake. Check the approved brief and transcript before acting. Non-silent answers are for speech. Steering notes use instructions. Layer splits long notes and answers into chunks of at most 1,200 UTF-8 bytes, preserving the delegation ID across chunks.
- Gemini has native keypad and hangup tools. For GPT, use `call.dtmf(id, digits)`, check `ok` and `interrupted`, then close the request with a `SILENT` answer describing the outcome. A supervisor turn can outlast a menu timeout. Prefer `gemini-live` or `direct` for keypad-heavy calls.
- After a complete goodbye, the supervisor can use `call.hangup(id)`. It drains queued speech before the cellular fence and refuses with `caller_speaking` if the caller intervenes or `playback_pending` if playback cannot finish safely. The owner's hangup button bypasses these waits.
- **`wakeOnRemoteFinal`** wakes the chat on each final remote utterance, so it can send an unprompted `call.note`. It is on by default for `direct` and off for the other drivers.
- **Quiet completion:** the chat may finish a remote-speech wake with no text. An `ask_helm` wake can end silently only after a tool call. The call-ended wake needs a written response.
- **Cancelled lookups:** if the provider cancels an `ask_helm`, a late answer is still accepted, but `INTERRUPT` is lowered to `WHEN_IDLE`.

## 3. A live call, end to end

This example uses Gemini Live on a cellular call.

```mermaid
sequenceDiagram
    participant R as Remote / phone line
    participant H as Helm driver + sink
    participant L as Layer + provider
    participant M as CallManager
    participant S as Supervising chat

    R->>H: "Do you have the member ID?"
    H->>L: AUDIO_IN
    L-->>H: REMOTE transcript
    H->>M: New remote text, start 3 s watchdog
    L-->>H: AUDIO_OUT hold cue
    H-->>R: "One moment while I check that."
    L-->>H: ask_helm request
    H->>M: Lookup pending, nudges blocked
    M->>S: Wake with ask_helm
    S->>M: call.answer
    M->>H: resolve
    H->>L: CONTROL resolve
    L-->>H: AUDIO_OUT answer
    H-->>R: Speaks the answer

    Note over M,S: Unsolicited guidance
    S->>M: call.note
    M->>H: note
    H->>L: CONTROL note

    Note over R,L: Barge-in
    R->>H: Talks over the agent
    H->>L: AUDIO_IN
    L-->>H: FLUSH with new epoch
    H->>H: sink.cut, ignore older epochs
    H->>M: SpeechStarted(generation)
    M->>R: callFlush clears cellular audio

    Note over R,M: Clean goodbye
    L-->>H: AUDIO_OUT goodbye, then end_call
    H-->>R: Goodbye plays out
    H->>H: Wait for drain + 800 ms
    alt Nobody cut in
        H->>M: CallEndRequested
        M->>R: Hang up
        M->>S: Wake with call ended
    else Caller or owner cut in
        H->>L: Stay on the line
    end
```

- **Hold cue:** cloud drivers are *instructed* to say one before a lookup in a human conversation; the runtime doesn't enforce it. Fast Voice says "One moment." if its reply takes longer than 2.8 s.
- **Barge-in clears two buffers:** `sink.cut` empties Helm's queue, and `callFlush` clears audio already sent to the cellular bridge. `+999` lines need only the first.
- **Goodbye:** Helm waits for the queue to drain and 800 ms of quiet, then separately waits for the cellular uplink and playback tail. A clean goodbye goes straight to `ENDED`; `DRAINING` is only for remote hangups.

### Silence and `CallSpine` gaps

`CallSpine` builds the call timeline. A gap runs from the end of one audible entry (remote speech, agent speech or DTMF) to the start of the next.

| Gap | Class | Meaning |
|---|---|---|
| `<2s` | `CRISP` | Natural turn-taking; hidden below 1.2 s |
| `2–4s` | `PAUSE` | Noticeable pause |
| `4–10s` | `AWKWARD` | Uncomfortable pause |
| `≥10s` | `DEAD_AIR` | Flagged on the timeline |
| `<15s` during a lookup | `LOOKUP` | Expected wait |
| `≥15s` during a lookup | `LOOKUP_DEAD_AIR` | Flagged on the timeline |

A gap counts as a lookup if an `ask_helm` is still unanswered when the gap ends. Its 15 s limit counts from the start of the gap or the request, whichever is later.

**There are two silence clocks:**
- **`CallSpine` gaps** measure what the caller hears. Supervision never resets them.
- **The watchdog** measures whether the agent side has acted. Notes, whispers and lookup answers do clear it, and it stays clear until new remote speech arrives.

**Timing fields in `metaJson`**

| Field | Meaning |
|---|---|
| `startMs`, `endMs` | Entry bounds. For cloud agent speech, `endMs` includes audio still queued to play. |
| `kind`, `requestId`, `urgency` | Supervision type, the lookup it belongs to and its delivery urgency, where applicable |
| `playedMs`, `spokenFraction` | How much was heard before an interruption (Fast Voice and `direct`) |

Older entries without timing fields get estimated durations, marked with `~`.

## 4. Call diagnostics

`tools/helm-calls` reads them through the shell-only `ServerProvider`. It lists calls without numbers, names or goals, and never prints transcript text.

| File | Contents |
|---|---|
| `<id>.wav` | 16 kHz stereo. Left is what Helm heard. Right is what Helm sent to the line. Muted or taken-over audio is silent. |
| `<id>.jsonl` | Timeline: `dial`, `open`, `active`, `driverReady`, `bargeIn`, `cut`, `flush`, `stats`, `bridge`, `end`, and `recorder` if the recorder lost or truncated anything. |

- Fast Voice records `speculative`, `specOutcome`, `llmFirstToken`, `firstClause`, `ttsFirstPcm` and `final` without utterance text. Compare monotonic `tMs` values for the same `utteranceId`. The final event also reports decoder time in `decodeMs` and the speech endpoint relative to the ASR stream in `endMs`.
- Cellular files are in private storage, `noBackupFilesDir/call-diagnostics`. `+999` files are in `externalCacheDir/call-recordings`. Each keeps the last 10 calls.
- A cellular WAV stops after 5 minutes of audio; its timeline continues. Deleting a chat deletes its cellular files.
- `bridge` events are `CallBridge.state()` counters, read when the line opens, every second, after each flush and after the call ends. Nothing reads them before a flush, because that would delay it; `flushedRingFrames` says how much was discarded.

| Counter | Meaning |
|---|---|
| `rxRate`, `txRate`, `requested…` | Rates Android gave us, and the ones we asked for |
| `trackUnderruns` | `AudioTrack` ran dry, over every track in the call |
| `txUnderruns`, `txOverflows` | Helm's audio reached the ring too late, or too fast |
| `txRearms` | Playback stopped at silence and must prebuffer again. A late producer can hide here without an underrun. |
| `txPrebufferFrames`, `txIdleFrames` | Silence played while audio was queued, or with nothing to play |
| `rxEvictions`, `rxDroppedFrames` | Incoming audio discarded because Helm read too slowly |
| `maxTickMs`, `lateTicks` (in `stats`) | Longest gap between line ticks, and how many passed 60 ms. The WAV can't show these. |

**End-to-end test:** `call.testTone(id)` on a `direct` call plays a known signal with no cloud voice. Compare a voicemail recording of it with the right channel using `tools/helm-calls analyze <voicemail.wav> <call.wav>`.

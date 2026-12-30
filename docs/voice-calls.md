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
        Idle --> Waiting : new remote text
        Waiting --> Idle : agent acts or nudge blocked
        Waiting --> Nudged : 12 s quiet, playout empty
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
- The time limit is deferred, not cancelled. If it has passed, handing back ends the call.
- An explicit hangup or the remote party hanging up still ends the call.

**Mutual-silence watchdog (Gemini Live and GPT-Live only)**
- Each change to the remote text, including partials, restarts the 12 s timer.
- If agent audio is still queued, the watchdog waits for it to play, then requires another full 12 s of quiet.
- It sends at most one `INTERRUPT` nudge per remote utterance.
- Nudges require the `HUMAN` phase, a `READY` driver, agent output and listening on, no owner control and no pending `ask_helm`.
- `RECONNECTING → READY` re-arms it if the remote party is still unanswered. Unmuting or leaving `HOLD` doesn't; that takes new remote text.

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
| **`INTERRUPT` note** | `clientContent(turnComplete:true)` | `commentary.append` | Cuts speech, then replies | Cuts speech, adds context |
| **`WHEN_IDLE` note** | `realtimeInput.text` | `commentary.append` | Replies when idle | Adds context |
| **`SILENT` note** | `realtimeInput.text` | `thinking.append` | Adds context | Adds context |
| **Phase change** | `realtimeInput.text` | `instructions.append`, plus mute or unmute for `HOLD` | Local; `HOLD` stops replies | Local |

- Gemini gets the same message for `WHEN_IDLE` and `SILENT` notes. GPT-Live gets the same command for `INTERRUPT` and `WHEN_IDLE`.
- On cellular, the Gemini and GPT-Live drivers start connecting before the call is dialed.

**Supervision**
- **`ask_helm`** wakes the chat, which replies with `call.answer`.
- **`wakeOnRemoteFinal`** wakes the chat on each final remote utterance, so it can send an unprompted `call.note`. It is on by default for `direct` and off for the other drivers.
- **Quiet completion:** the chat may finish a remote-speech wake with no text. An `ask_helm` wake can end silently only after a tool call. The call-ended wake needs a written response.
- **Cancelled lookups:** if the provider cancels an `ask_helm`, a late answer is still accepted, but `INTERRUPT` is lowered to `WHEN_IDLE`.

## 3. A live call, end to end

This example uses a cloud voice driver on a cellular call.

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
    H->>M: New remote text, start 12 s watchdog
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
    H->>H: Wait for drain + 250 ms
    alt Nobody cut in
        H->>M: CallEndRequested
        M->>R: Hang up
        M->>S: Wake with call ended
    else Caller or owner cut in
        H->>L: Stay on the line
    end
```

- **Hold cue:** cloud drivers are *instructed* to say one before `ask_helm`; the runtime doesn't enforce it. Fast Voice says "One moment." if its reply takes longer than 2.8 s.
- **Barge-in clears two buffers:** `sink.cut` empties Helm's queue, and `callFlush` clears audio already sent to the cellular bridge. `+999` lines need only the first.
- **Goodbye:** the extra 250 ms lets the last audio cross the cellular path. A clean goodbye goes straight to `ENDED`; `DRAINING` is only for remote hangups.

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
- **The watchdog** measures whether the agent side has acted. Notes, whispers and lookup answers do clear it, and it stays clear until new remote text arrives.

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

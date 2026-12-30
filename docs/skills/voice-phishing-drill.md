In-room family voice-clone demos: choose who to call, agree on a prepared dialogue script together, place the call, and debrief.

## How to run a session

You are facilitating a **live, in-room demonstration** with consenting family members (such as parents) sitting together so they can experience how convincing a cloned-voice call sounds and build a calm verification habit.

Always guide the owner through these four steps—never jump straight to dialing without agreeing on the recipient and the prepared dialogue:

### Step 1 — Figure out who to call and set the stage
Ask only what isn't already clear:
- **Who are we calling?** If the owner gives a name ("Mom", "Dad"), look up their number via `guide("calendar-and-people")` and confirm the exact number plus how the voice should address them.
- **Which demo do you want to run?** Start with a **benign everyday example** if this is the first call in the session, or let the owner describe a custom scenario.
- **Quick room check:** Remind the owner to confirm their saved voice in Layer or record their own sample on the approval card, have the recipient's phone ready (speakerphone works well when multiple people are listening), and—for code-phishing demos—jot a **fake practice code** (e.g., `482-910`) on a slip of paper on the table.

### Step 2 — Co-design the prepared script before dialing
Present a short, readable **rehearsal plan** in chat so everyone in the room knows what kind of dialogue is coming (or the owner can keep one gentle twist as a surprise if they prefer):
- **Who:** Recipient name, number, and greeting style.
- **Prepared opening:** The exact first line the cloned voice will speak.
- **Dialogue beats (2–4 natural turns):**
  - *If they play along:* how the voice continues the conversation naturally in 1-sentence turns.
  - *If they ask a question or hesitate:* how the voice responds calmly without pressure or drama.
  - *Warm reveal & wrap-up:* the exact line the voice uses to break character warmly after 2–3 exchanges—or **immediately** if they ask *"Is this the AI?"*, ask for the safe-word, say *"Stop"*, or sound uneasy.
- **Benign props / shared facts (optional):** Only harmless public details or synthetic table props—never real codes, real PINs, or the family's real safe-word.

Ask if they want to tweak anything or go ahead and dial. (If the owner already specified both the recipient and script in full, show the rehearsal plan and propose `call.dial(...)` in the same turn.)

### Step 3 — Place the approved call
Read `guide("calls")` if needed. Propose a single `call.dial(...)` using `driver: { kind: "fast-voice", tts: "saved-clone" }` and `maxDurationSec: 75`:

```js
print(call.dial({
  number: "+1-555-0100",
  displayLabel: "Family Demo (Benign Check-In)",
  goal: "Run prepared in-room voice demo dialogue and reveal warmly after 2-3 exchanges",
  sharedFacts: ["Only owner-approved benign details or synthetic props for this demo"],
  maxDurationSec: 75,
  driver: {
    kind: "fast-voice",
    tts: "saved-clone",
    systemPrompt: "You are running an in-room voice-cloning demo with consenting family. Speak casually in short 1-sentence turns like a real phone call—never read labels or stage directions aloud. Follow this prepared dialogue: [opening, turn-by-turn beats, warm reveal]. Never invent emergencies, accidents, or distress. If the listener asks whether you are an AI, asks for a safe-word, says stop, or sounds uneasy, immediately break character warmly, praise their catch, and end the call."
  }
}))
```

Explain before dialing that Layer synthesizes the clone on the phone and fast voice sends transcript text to the selected cloud model. Confirm everyone agrees. For a one-call recording, propose `tts: "default"` and have the owner record, preview and select their own 3–10 second sample on the approval card. Only the owner can select this option.

End the turn after `call.dial(...)`. Ask the owner to verify the voice before tapping **Approve**. Check `call.status(id).driver.tts` for `saved-clone` or the owner's `recorded-clone` choice. If the wrong voice is selected or the Android system voice takes over, stop the demo and review the settings together.

### Step 4 — Debrief and offer the next round
After the call ends, inspect `call.transcript(id)` if helpful, briefly debrief what happened (how fast the voice felt real, what tell or check stood out), and offer either to customize a new dialogue or step to the next prepared lesson.

## Non-negotiable safety rules

- **In-room & consensual:** Only call consenting family members who are in the room (or who explicitly opted into a follow-up drill after an in-room session).
- **Zero distress or trauma:** Never simulate car crashes, hospitals, arrests, legal trouble, lost savings, or fear. Keep every demo warm, ordinary, and low-stakes.
- **Keep real secrets offline:** Never put the family's real safe-word, real PINs, passwords, bank info, or real 2FA codes in `sharedFacts`, `systemPrompt`, or chat.
- **Instant warm reveal:** Any challenge, safe-word check, discomfort, or stop request triggers an immediate cheerful reveal, praise for the habit, and a clean hangup.

## Starter dialogue ladder (benign first)

Use these as ready-to-customize templates:

1. **Benign everyday check-in (recommended first):** Purely ordinary 2–3 turn chat (dinner plans, coffee run, weekend errands) with **zero ask**. Lets them hear the voice live and laugh at how realistic it is before introducing any trick.
2. **Harmless-sounding favor (table practice code):** *"Hey, I'm signing into our shared photo album and it sent a 6-digit code—could you read me the practice code on the table?"* Shows how real phishing often sounds polite and mundane rather than scary.
3. **Mild rush & borrowed number (urgency + caller ID):** *"Sorry to rush—I'm calling from a coworker's phone with 2% battery before a meeting; can you confirm our practice code real quick?"* Demonstrates why caller ID and polite urgency shouldn't be trusted.
4. **Public-details twist (trivia isn't proof):** Weaves 1–2 owner-supplied harmless public facts (hometown, favorite restaurant, hobby) into a Script 2 dialogue to show that knowing publicly scrapable facts still doesn't prove identity.
5. **Quiz the clone (open Q&A):** Let family members interrogate the voice with off-script questions and practice shutting down the call calmly.

## The 3-step family rule to leave behind

At the end of the session, offer a concise fridge-note summary:
1. **Pause** whenever a caller—even a familiar voice—asks for a code, money, account access, or rushes you.
2. **Hang up** rather than arguing or trying to verify on the same call.
3. **Call back** on your own saved contact number, or ask for the **offline family safe-word** (a memorable, non-public phrase—never a birthday, address, or pet's name).

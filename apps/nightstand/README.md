# Nightstand

A screensaver for sleepless nights. With the phone on its stand showing
Nightstand, turning on the Bose headphones starts a podcast through them at a
very low volume. No buttons to press, nothing out loud, no vibration.

- **Turn on the Bose:** plays the newest unfinished *Spilled Milk* episode
  with at least 15 minutes left (an in-progress one resumes), at volume 2/25.
- **Tap** to pause or resume the same episode, including one already playing when Nightstand opens.
- **Double-tap:** forward 30 s. **Triple-tap:** back 10 s.
- **Hold one finger still anywhere for half a second, then slide.**
  The volume bar appears once you've held long enough. From there the finger can go any way:
  only how far it moves sideways counts. Right is louder and left is quieter. The default cap is 20%.
  You can adjust the volume while a show name is being read. Spoken names use the same media volume and cap.
- **While spelling, hold still and lift without sliding to cancel.** Once you've held long enough,
  "Lift to cancel · slide for volume" takes the place of the letters. Lifting brings back the clock,
  and the podcast too if a stroke is what paused it (on the speaker, only within a minute).
  Once the volume has changed, lifting keeps the letters, even if you slid back to where you began.
- **Write a few letters of a title anywhere on the clock with one finger.** The first stroke pauses the podcast.
  Write side by side,
  or pause about half a second between letters to reuse the same spot. The
  clock shows the letters and close alternatives in large type. To erase the
  last character, flick left wherever you’re writing. A swipe inward from the
  far right edge is Back. Repeat the flick to erase more. After a longer pause the clock displays
  the matching show name and reads likely subscriptions through the configured headphones. Tap
  during a name or within **one second** after it ends to select it, even with
  only one match. More handwriting refines the search. After five idle seconds
  with the list finished, writing starts a new search. The choice lasts for the
  current session.

Android's own screensaver layer (SystemUI's dream overlay) is turned away, so
its gestures are gone: a tap low on the screen that rolls slightly upward used
to count as "swipe up to unlock" and light the phone to the lock screen, and
swipes down (shade) and in from the edges (switch screensaver) are gone too.
To leave Nightstand, swipe inward from either side edge or use the power button.
While you're spelling, the first swipe or Back only cancels that.
- **Turn off the Bose:** pauses.

If a podcast is already playing on the speaker when the screensaver starts,
it keeps playing and the gestures control it too. A tap pauses it; tapping
again resumes it on the speaker only within a minute (a quick undo), so a
stray tap later in the night can't fill the room.

The screen shows a dim clock that drifts slowly to avoid burn-in, plus the
current episode. Color, brightness, thickness, size, 12/24-hour, the episode
line and drift are all adjustable, with a live preview and a full-screen one.
By default the screen is held at its lowest backlight while Nightstand shows,
so it looks the same in any room and the full-screen preview is exact. (Apps
can't start the real screensaver while the phone is unplugged.)

Open **Nightstand → Try Nightstand now** to use the same clock, handwriting,
playback and headphone controls while unplugged. Use Android Back to leave
the preview. The English handwriting model downloads on first use and is then
available offline. Open **Practice handwriting** in Nightstand settings. **Test**
shows up to 16 distinct readings for the whole entry after each pause. Each
percentage is an estimated share among the readings shown. Nightstand combines
the English model’s candidate order with matches to your saved letter shapes,
then normalizes the weights to total 100%. On smaller screens, **Full list**
opens any readings that extend beyond the pad. You can keep writing, undo a
stroke, or clear the pad.
**Train** lets you copy a whole suggested
sentence or enter your own practice phrase, such as a podcast title. Write
the letters in order, at any size or position, including on top of each other.
Skip spaces and punctuation. Finish each letter’s strokes before the next one.
You can pause or lift your finger as often as needed. Review the labeled
samples, adjust a split if needed, and save once for the entire entry. You can
switch between Test and Train while keeping the ink on each pad. **Exit** returns
you to settings from either mode. The
clock also searches full or partial titles with spaces omitted, and requires
only a tap when you hear the show you want. Nightstand keeps up to 12
examples per letter on the device alongside the general recognizer. Alternate
letter readings and small spelling differences contribute to the title ranking.

Everything is configurable in the **Nightstand** app (also the gear next to it
in Screen saver settings), including a switch between Nightstand and Android's
usual clock screensaver (switching off puts back the previous screensaver and
Pixel's low-light clock) and a setup checklist.

## Settings as data

All settings are one JSON object (`Settings.FIELDS` describes every field:
default, range, help text). The settings screen edits it field by field, or
you can work on it as text:

- **Copy prompt for AI** copies a self-contained prompt: what Nightstand does,
  every field, an example, and your current settings. Paste it into any AI chat
  app and say what you want.
- The AI replies with a summary and a settings link of the form
  `https://nightstand.config.joshuamandel.com/nightstand#<url-encoded JSON>`.
  Tap the link to open the proposal in Nightstand.
- Nightstand lists the changes in plain English and applies them
  only on **Apply**. Invalid values and unknown fields are rejected with
  reasons.

The link host isn't domain-verified (nothing is hosted there; the JSON stays in
the URL fragment, which browsers don't send). Approve it once per install:

```bash
adb shell pm set-app-links-user-selection --user 0 --package com.jmandel.nightstand true nightstand.config.joshuamandel.com
```

Android lets only one app claim an unverified domain, so each app has its own
host (DingDong uses another), and the approval can reset when the app is updated.


## Safety

A new episode only starts, and headphone playback only resumes, when the
chosen headphones are the Bluetooth media output and no other Bluetooth
output is connected. If headphone playback loses that route (headphones off,
route change) it pauses at once; a guard re-checks every 2 s as well.
Spoken choices are synthesized to a private audio file. The prompt player
requests the configured headphones and starts muted. It checks its actual output
before raising the volume and stops on route loss. Nothing vibrates.

## How it works

- `NightDream` is a `DreamService` (screensaver). An `AudioDeviceCallback`
  notices the Bose connecting and disconnecting.
- Playback goes through AntennaPod's media browser
  (`Media3PlaybackService`; the older `PlaybackService` refuses outside apps).
  Browser media IDs are AntennaPod `FeedMedia` ids.
- AntennaPod L puts each episode's played flag, position and duration on its
  browse item (`dev.mandel.antennapod.PLAYED`, `POSITION_MS`, `DURATION_MS`
  extras; see the fork's LAYER.md). Nightstand pages through a feed's episodes
  (100 per page), newest first, and plays the first one that isn't played and
  has enough left. It also records positions and finished episodes from its own
  playback.
- Taps are counted by hand (GestureDetector has no triple tap). Once a stroke
  starts as handwriting, it stays handwriting through pauses and crossbars.
  A stationary hold switches the touch to volume until the finger lifts, and
  the volume changes as its sideways distance crosses each step.

Settings live in `Settings` (SharedPreferences) and are re-read each time the
screensaver starts.

## Build and set up

`build.sh` uses the Gradle wrapper (`./gradlew`), Android SDK 36, and the
`dev.mandel.layer-signing` plugin (layer key + v3 rotation lineage; see
[`../../docs/signing.md`](../../docs/signing.md)). Gradle packages ML Kit’s
digital ink recognizer into the APK.

```bash
./build.sh
adb install -r build/nightstand.apk
# Make it the screensaver:
adb shell settings put secure screensaver_components com.jmandel.nightstand/.NightDream
# Pixels swap in a "low-light clock" instead of the screensaver in a dark room; turn that off:
adb shell settings put secure low_light_display_behavior_enabled 0
# Let the settings screen list paired headphones and fix the two settings above itself:
adb shell pm grant com.jmandel.nightstand android.permission.BLUETOOTH_CONNECT
adb shell pm grant com.jmandel.nightstand android.permission.WRITE_SECURE_SETTINGS
```

Logs go to logcat under the `Nightstand` tag. To inspect what AntennaPod
exposes: `adb shell am broadcast -n com.jmandel.nightstand/.DebugReceiver --es id <mediaId>`
(omit `id` for the root; try `subscriptions`, then a `FeedId:N`; add `--ei page N`
for later pages). Episodes show `played=`, `position=` and `duration=`.

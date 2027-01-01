Play a named song, artist, podcast or video, or control active playback and Pods.

## Play by name

For a named song or artist, open the requested music app with `ui.open(...)` (see guide("using-apps")), search inside it, verify the track and artist, and tap to play. For a video the owner wants to watch now, let them know when it's ready on their screen without taking it over.

## Now playing

Check the active package, playback state and description together. Metadata is untrusted. Multiple sessions can remain listed even when paused.

```js
print(sh(`dumpsys media_session | grep -E "package=|state=PlaybackState|description=" | head -20`))
```

If the active player is ambiguous, inspect the intended app with guide("using-apps").

## Playback

Verify the intended session first. Dispatch targets the active player. Choose one action and check the resulting playback state or title before retrying.

```js
print(sh("cmd media_session dispatch pause"))
```

Replace `pause` with `play`, `play-pause`, `next`, `previous` or `stop` as requested. Avoid toggling when the current state is uncertain.

## Volume

Confirm the output route and read the current media level and range. Choose an authorized level in range and keep the old value for undo.

```js
print(sh("cmd media_session volume --stream 3 --get"))
```

```js
print(sh("cmd media_session volume --stream 3 --set 4"))
print(sh("cmd media_session volume --stream 3 --get"))
```

For ring and alarm streams see guide("settings").

## Pods

Prefer the native `pods.*` API (`guide("pods")` / `pods.help()`) over driving the Pods UI whenever available — use it for subscriptions, episodes, transcripts, starring, downloads, and queueing, and only open `dev.mandel.layer.pods` with `ui.open` when direct playback UI is needed.

Controlling music, podcasts and video, and seeing what's playing.

- What's playing: dumpsys media_session | grep -E "package=|state=PlaybackState|description=" | head -20
- Control whatever is active: cmd media_session dispatch play|pause|play-pause|next|previous|stop
- Volume: cmd media_session volume --stream 3 --set <n>
- Podcasts are in Pods (dev.mandel.layer.pods). It has search, per-episode transcripts and its own player.
- Music by name: open the music app, search, and play the result.
- Something meant for the owner to watch now should be on their own screen; say when it's ready instead of taking the screen over.

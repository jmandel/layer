Getting through an app's screens quickly and reliably. Load before any job inside an app you haven't used in this chat.

- Go straight to the right place with a link when you can: https links for the app's own site often open inside it with open(target "<url>", app "<package>"). Others: geo:0,0?q=<place>, google.navigation:q=<place>, mailto:, sms:<number>?body=<text>, tel:, market://details?id=<package>.
- Find screens an app offers: cmd package query-activities --brief -a android.intent.action.VIEW <package> ; dumpsys package <package> | grep -A2 -E "scheme|Action:" . Start one with am start and --display only through the open tool; plain am start opens on the owner's screen.
- First run: skip tours, dismiss tips, decline notifications and ratings.
- Search beats browsing. After typing, press enter or pick the first exact suggestion.
- If a tap changes nothing, look at the picture: a pop-up may cover the page, or the control may only be drawn, not listed.
- Lists load as you scroll. Stop when the same rows come back twice.
- Before you send, book, buy or post, read the final screen back and check names, dates, times, amounts and recipients against the goal. Afterwards, find the confirmation before you report success.
- Stuck on a sign-in, a CAPTCHA or a fingerprint? Reply with what you need. The owner can tap the live screen and do it, then you go on.

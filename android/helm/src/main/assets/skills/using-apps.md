Working through an app's screens when it isn't going smoothly: links that don't land, controls that don't respond, first-run pages, sharing a link.

- Go straight to the right page. An https link for the app's own site usually opens inside it: ui.open("<url>", {app: "<name>"}). Others: geo:0,0?q=<place>, google.navigation:q=<place>, mailto:, sms:<number>?body=<text>, tel:, market://details?id=<package>. Check you landed there: some apps drop a link and show their home page. If Canary starts on New Tab, wait for startup and check again. If still there, open the link once more and verify the destination.
- Find the screens and links an app takes: sh("dumpsys package <package> | grep -A2 -E 'scheme|Action:'").
- Screen actions automatically return the settled screen when the program ends. Usually end right after ui.open, ui.tap, or navigation—do not add sleep() or trailing print(ui.see()).
- Look first. Wait for expected controls and verify one change at a time. Omit seconds ordinarily. Use timeLeft() before another edit.
    ui.type("Search", "<words>", true); ui.wait("<something the results have>"); print(ui.rows());

## Waiting for a screen to change

Use `ui.wait(...)` for a brief navigation or loading delay.

For a change that may take minutes, use a Live Watch. It keeps the
current hidden screen open and resumes this chat when the condition
matches or the timeout expires. The owner can keep chatting meanwhile.

First inspect the semantic text:

```js
const s = ui.snapshot();
print(s.lines);
```

Choose a condition that distinguishes the desired state from the
current screen. Then arm the watch:

```js
print(live.watch({
  purpose: "Wait for the task to finish",
  check: `return sample.lines.includes("Complete")
    ? {status: "Complete"}
    : false`,
  timeoutSeconds: 300
}));
```

End the program after arming. Never use a sleep loop, repeated
ui.see(), screenshots, OCR, or shell polling to monitor the screen.

The check runs in isolation with only sample.app, sample.text,
sample.lines, and sample.truncated. It cannot call tools or read keep.
Return false to wait, true or a small JSON object to wake.

On wake, read liveWake and verify the current screen before acting.
A timeout means the condition was not confirmed. Do not claim success.

Use live.status() to inspect the current watch and live.stop() to
cancel it. Opening another app or taking control ends screen watching.

For longer, recurring, or restart-safe work, read guide("scheduled-jobs").

## Working with controls

- Name controls by their words, not numbers, when a program goes on past the first change: numbers are only good for the screen you last saw.
- Read a whole list with ui.rows() before you say what's best, cheapest, newest or missing. Sort and compare in the program. If it picks the wrong list, name one by the id shown: ui.rows("id:<id>").
- What to do depends on what comes up: const x = ui.find("Not now"); if (x) x.tap();
- A clock or calendar pop-up: look for a button that switches it to typing, then type the value.
- First run: skip tours, dismiss tips, decline notifications and ratings.
- "(no words)" means the app draws something there without saying what. ui.ocr() reads it, with where each line is; a character may be wrong, so look closely, ui.look(x), when an exact figure matters. A whole list of it, without what's around it:
    do { const list = ui.find("id:<id>"); for (const row of list.kids) print(ui.ocr(row).map(l => l.text).join(" · ")); } while (ui.find("id:<id>").scroll());
  To tap a drawn word: ui.tap(ui.ocr().find(l => /<word>/.test(l.text))).
- For exact Unicode use ui.setText(field, text, {mode:"replace",verify:"exact"}) on an editable field. Use "selection" only for a known plain-text range. Check "verified" before Enter. On "unsupported" or "uncertain", inspect before retrying. ui.keys types keyboard characters at the cursor.
- ui.report("auto") shortens repeated views except after navigation. Use ui.report("summary") for highlights or ui.report("none") to skip the automatic view for this program, even after open, back or enter. Errors, popups and confirmation prompts still show. ui.report("full") keeps all controls. All automatic views shorten long field values. Read them with ui.see() and print the relevant slice. Leave menus closed when you only want a shorter report.
- For rich text focus the destination first. ui.paste({text, html}) shares the clipboard and restores simple text only when possible. Verify the destination and formatting. Keep private material off the clipboard. If Android blocks readback, use ui.setText or ui.keys for ASCII.
- A tap did nothing: try el.do("click") (Accessibility click, useful on modal/WebView/secure dialogs), or ui.look() to see if a pop-up covers the page or what you want is only drawn (ui.tap(px, py)). On FLAG_SECURE screens, screenshots and OCR are hidden; use ui.see() / ui.all() and el.do("click").
- Before you send, book, buy or post, read the final screen back and check names, dates, times, amounts and recipients against the goal. Afterwards, find the confirmation before you report success.
- Stuck on a sign-in, a CAPTCHA, a fingerprint, or a private screen that won't respond? Reply with what you need. The owner can tap the live screen or open the app on their phone to step in, then return it to you.
- Read links from a visible share sheet or address bar and verify the target. Copy link and clipboard shortcuts affect the owner's clipboard. Avoid them and never paste unknown contents.
- For document tabs, formatting and tables read guide("documents-and-spreadsheets"). After navigation get a fresh ui.look() before tapping coordinates.

For a private temporary image of your own visible hidden screen, use const shot = ui.capture(element,{format:"png"}). Omit the target for the whole screen, or pass [left,top,right,bottom] in integer screen pixels, excluding right and bottom. These are independent of ui.look scaling. JPEG accepts quality 1–100 (default 92). Protected or blank screens cannot be captured. No fallback.

Use copy(shot.path,"linux:/tmp/photo.png") to edit a document, or ui.open(shot.path,{app:"com.example.editor",action:"android.intent.action.SEND"}) to request import into one destination. Default action is VIEW. Check the recipient and verify insertion visually. Never assume a share inserted at the cursor. Image paste is unsupported. Keep the opaque path in keep only for this run. Limit 16 images, 32 MiB total and 30 minutes.

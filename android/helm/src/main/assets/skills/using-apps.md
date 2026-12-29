Using installed apps, search, deep links and screen controls.

Prefer web.* for websites when available.
Use ui.open(url) for Chrome Canary or ui.open(url, {app: "<name>"}) for native apps.

- Find apps with apps("word"). Open by name with ui.open("<name>"). Use in-app search, filters or AI. Verify against the underlying details.

- Go straight to the right page. An https link for the app's own site usually opens inside it: ui.open("<url>", {app: "<name>"}). Others: geo:0,0?q=<place>, google.navigation:q=<place>, mailto:, sms:<number>?body=<text>, tel:, market://details?id=<package>. Check you landed there: some apps drop a link and show their home page. If Canary starts on New Tab, wait for startup and check again. If still there, open the link once more and verify the destination.
- Find the screens and links an app takes: sh("dumpsys package <package> | grep -A2 -E 'scheme|Action:'").
- Screen actions automatically return the settled screen when the program ends. Usually end right after ui.open, ui.tap, or navigation—do not add sleep() or trailing print(ui.see()).
- Look first. Wait for expected controls and verify one change at a time. Omit seconds ordinarily. Use timeLeft() before another edit.
    ui.type("Search", "<words>", true); ui.wait("<something the results have>"); print(ui.rows());

## Waiting for a screen to change

Use `ui.wait(x, seconds)` for a control needed later in this program.
For minutes of monitoring, `watch` keeps the hidden screen open while the owner chats. Read `guide("watches")`.

```js
print(ui.snapshot().lines);
```

Choose a line specific to completion, then end the program after arming.

```js
print(watch({purpose:"Wait for completion", on:{screen:true},
  check:'return ui.snapshot().lines.includes("Complete") ? {status:"Complete"} : false'}));
```

On wake, check watchWake and verify the screen. A timeout leaves success unconfirmed.
For restart-safe work read `guide("scheduled-jobs")`.

## Working with controls

- On long pages or complex screens, search with ui.findAll(/term1|term2/i) or ui.see({around: /term1|term2/i}) instead of slicing ui.see() across turns. Look for (collapsed) sections if details are missing.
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

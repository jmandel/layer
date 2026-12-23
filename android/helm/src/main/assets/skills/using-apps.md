Working through an app's screens when it isn't going smoothly: links that don't land, controls that don't respond, first-run pages, sharing a link.

- Go straight to the right page. An https link for the app's own site usually opens inside it: ui.open("<url>", {app: "<name>"}). Others: geo:0,0?q=<place>, google.navigation:q=<place>, mailto:, sms:<number>?body=<text>, tel:, market://details?id=<package>. Check you landed there: some apps drop a link and show their home page.
- Find the screens and links an app takes: sh("dumpsys package <package> | grep -A2 -E 'scheme|Action:'").
- First look, then write the rest in one program. Once you know the labels:
    ui.type("Search", "<words>", true); ui.wait("<something the results have>"); print(ui.rows());
- Name controls by their words, not numbers, when a program goes on past the first change: numbers are only good for the screen you last saw.
- Read a whole list with ui.rows() before you say what's best, cheapest, newest or missing. Sort and compare in the program. If it picks the wrong list, name one by the id shown: ui.rows("id:<id>").
- What to do depends on what comes up: const x = ui.find("Not now"); if (x) x.tap();
- A clock or calendar pop-up: look for a button that switches it to typing, then type the value.
- First run: skip tours, dismiss tips, decline notifications and ratings.
- "(no words)" means the app draws something there without saying what. ui.ocr() reads it, with where each line is; a character may be wrong, so look closely, ui.look(x), when an exact figure matters. A whole list of it, without what's around it:
    do { const list = ui.find("id:<id>"); for (const row of list.kids) print(ui.ocr(row).map(l => l.text).join(" · ")); } while (ui.find("id:<id>").scroll());
  To tap a drawn word: ui.tap(ui.ocr().find(l => /<word>/.test(l.text))).
- The cursor is in a field that isn't listed: ui.keys("<text>"), then ui.key("enter").
- A tap did nothing: ui.look(). A pop-up may cover the page, or what you want is only drawn: ui.tap(px, py).
- Before you send, book, buy or post, read the final screen back and check names, dates, times, amounts and recipients against the goal. Afterwards, find the confirmation before you report success.
- Stuck on a sign-in, a CAPTCHA or a fingerprint? Reply with what you need. The owner can tap the live screen and do it, then you go on.
- To give the owner a link to something, open its page and use Share: the link is in the share sheet, or Copy link puts it in a text field you can paste into. In a browser, tap the address bar and read it. Never build one from memory.

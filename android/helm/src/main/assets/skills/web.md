Getting facts from the web, and doing things on websites.

- For a fact or an API, http("https://...") returns the text. It's much faster than a browser. A page that needs scripts comes back nearly empty: web in linux, or your browser. One that needs a sign-in: your browser.
- JSON sources that need no key: api.open-meteo.com (weather by coordinates), en.wikipedia.org/api/rest_v1/page/summary/<title>, nominatim.openstreetmap.org/search?format=json&q= (places).
- Your browser is Chrome Canary: ui.open("<url>", {app: "Chrome Canary"}). Always name it, or the link opens in the owner's own browser. The owner has signed it in only to the sites they want you to use.
- A site there asks for a sign-in: say which one, and stop. The owner can sign in on the live screen if they want you to have it. Don't go to their own Chrome instead, unless they asked for Chrome by name. If Chrome Canary isn't installed, use Chrome for public pages only.
- Search: ui.open("https://www.google.com/search?q=...", {app: "Chrome Canary"}). Open the source itself; don't rely on the summary at the top.
- Strip a page to text: http(url).replace(/<(script|style)[\s\S]*?<\/\1>/g,'').replace(/<[^>]+>/g,' ').replace(/\s+/g,' ')
- A form, all in one program: ui.type("<label>", "<value>") for each field, ui.set("<label>", true) for boxes and radio buttons, then read them back before you submit.
- Close tabs you opened when you're done.
- Check anything that matters (prices, opening hours, times) on the page of whoever runs it, and give the date if it may have changed.

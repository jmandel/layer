Getting facts from the web, and doing things on websites.

- For a fact or an API, http("https://...") returns the text. It's much faster than a browser. Pages that need scripts or a sign-in come back nearly empty; use Chrome for those.
- JSON sources that need no key: api.open-meteo.com (weather by coordinates), en.wikipedia.org/api/rest_v1/page/summary/<title>, nominatim.openstreetmap.org/search?format=json&q= (places).
- Search in Chrome: ui.open("https://www.google.com/search?q=...", {app: "Chrome"}). Open the source itself; don't rely on the summary at the top.
- Strip a page to text: http(url).replace(/<(script|style)[\s\S]*?<\/\1>/g,'').replace(/<[^>]+>/g,' ').replace(/\s+/g,' ')
- A form in Chrome, all in one program: ui.type("<label>", "<value>") for each field, ui.set("<label>", true) for boxes and radio buttons, then read them back before you submit.
- Forms, bookings and shopping: Chrome has the owner's sign-ins and saved details. Close tabs you opened when you're done.
- Check anything that matters (prices, opening hours, times) on the page of whoever runs it, and give the date if it may have changed.

Choosing an app, phone browser or public web source.

## Choose a route

1. Start in the installed app when sign-in, location, history, reviews, live prices or ETAs matter, or its search or AI can narrow the results.
2. For search engines and anti-bot sites use the app or Chrome Canary below. Never scrape them with http, Linux scripts or Playwright.
3. Use http(url) for public APIs and static pages. For known public JavaScript pages use linux('web "https://example.org"') when ready. Chromium starts signed out.
4. Check the content. On the first 403/503, JS wall (even 200), CAPTCHA or challenge (even 202), sign-in wall or limited view, switch immediately to the app, approved browser or a direct public source. Don't retry with another engine or Playwright. If blocked, report what you verified.

## Public HTTP

Use JSON.parse for JSON. Children lack phone access and saveTo. Refer app and browser tasks to the coordinator.

- JSON sources that need no key: api.open-meteo.com (weather by coordinates), en.wikipedia.org/api/rest_v1/page/summary/<title>, nominatim.openstreetmap.org/search?format=json&q= (places).
- Strip a page to text: http(url).replace(/<(script|style)[\s\S]*?<\/\1>/g,'').replace(/<[^>]+>/g,' ').replace(/\s+/g,' ')
- Check anything that matters (prices, opening hours, times) on the page of whoever runs it, and give the date if it may have changed.

## Browser and downloads (coordinator with phone access)

- Your browser is Chrome Canary, and web links open there: ui.open("<url>"). The owner has signed it in only to the sites they want you to use.
- A site there asks for a sign-in: say which one, and stop. The owner can sign in on the live screen if they want you to have it. Don't go to their own Chrome instead, unless they asked for Chrome by name. If Chrome Canary isn't installed, use another browser for public pages only.
- Search: ui.open("https://www.google.com/search?q=..."). Open the source itself; don't rely on the summary at the top.
- To compare or revisit pages, save URLs from the address bar and use ui.open(savedUrl). In single-page apps, ui.back() can reload content or restore a stale scroll position.
- If a control is missing after navigation, check the URL and whether the page is still loading before tapping again.
- Work in verified steps. Omit seconds ordinarily. For a form use ui.type("<label>", "<value>") for each field, ui.set("<label>", true) for boxes and radio buttons, then read them back before you submit.
- Close tabs you opened when you're done.
- Read visible URLs directly. Avoid Copy link and clipboard workarounds. For a blocked request or sign-in response use the supported browser route. http(url) returns text. With Commands and phone control use http(url, {saveTo:"report.pdf", expectedType:"application/pdf"}) for a public HTTPS GET. Check status, contentType, bytes and path. Redirects stop after five and cross-origin requests drop supplied headers. A sign-in page is a failed download.

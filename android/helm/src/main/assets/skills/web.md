Getting facts from the web, and doing things on websites.

## Choose a route

1. For public data, APIs and static pages start with http(url). Check the returned content before extracting facts.
2. For retailer prices, inventory, carts or accounts, prefer the retailer’s Android app with phone access. Confirm location, variant and seller. For signed-in web flows use the owner-approved Android browser below.
3. For public pages that need JavaScript, use linux('web "https://example.org"') when Linux is ready. Chromium starts signed out. Use --shot page.png for a screenshot and look("linux:page.png") to inspect it.
4. On 403 or 503 stop that route. web prints the refusal page and throws with the status. Switch to the Android app, a supported public source or the owner-approved browser. If none works, report what you could verify. Avoid retries against a block.

## Public HTTP

Use http(url, options) for response text and JSON.parse for JSON. For pages that require scripts, try web in Linux if capabilities().linux is "READY". Children have no phone browser or saveTo. Refer sign-ins to the coordinator.

- JSON sources that need no key: api.open-meteo.com (weather by coordinates), en.wikipedia.org/api/rest_v1/page/summary/<title>, nominatim.openstreetmap.org/search?format=json&q= (places).
- Strip a page to text: http(url).replace(/<(script|style)[\s\S]*?<\/\1>/g,'').replace(/<[^>]+>/g,' ').replace(/\s+/g,' ')
- Check anything that matters (prices, opening hours, times) on the page of whoever runs it, and give the date if it may have changed.

## Browser and downloads (coordinator with phone access)

- Your browser is Chrome Canary, and web links open there: ui.open("<url>"). The owner has signed it in only to the sites they want you to use.
- A site there asks for a sign-in: say which one, and stop. The owner can sign in on the live screen if they want you to have it. Don't go to their own Chrome instead, unless they asked for Chrome by name. If Chrome Canary isn't installed, use another browser for public pages only.
- Search: ui.open("https://www.google.com/search?q=..."). Open the source itself; don't rely on the summary at the top.
- Work in verified steps. Omit seconds ordinarily. For a form use ui.type("<label>", "<value>") for each field, ui.set("<label>", true) for boxes and radio buttons, then read them back before you submit.
- Close tabs you opened when you're done.
- Read visible URLs directly. Avoid Copy link and clipboard workarounds. For a blocked request or sign-in response use the supported browser route. http(url) returns text. With Commands and phone control use http(url, {saveTo:"report.pdf", expectedType:"application/pdf"}) for a public HTTPS GET. Check status, contentType, bytes and path. Redirects stop after five and cross-origin requests drop supplied headers. A sign-in page is a failed download.

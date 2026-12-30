Chat answers, show() file delivery, mobile HTML and inline Vega-Lite charts.

## Choose the format

- Answer a simple question directly. For one small chart, use a closed vega-lite fence with valid JSON, inline data.values, readable labels and units. State the takeaway in text so the answer stands on its own even in clients that display the JSON.
- Use self-contained HTML for a mobile comparison, interactive calculator or explorable report. Use XLSX for editable data and formulas, DOCX for editable prose and PDF for a fixed printable layout. See guide("documents-and-spreadsheets").
- Preview images and PDF pages with look() during development. Deliver only the final version with show().

## Deliver a file

Verify contents, privacy and the requested format before delivery. Each show() attaches a snapshot immediately. Choose one source. For a finished Linux workbook per guide("linux"):

```js
const book = show("linux:Water-Wow.xlsx", {title:"Water comparison"})
print(book)
```

For a phone file with phone access:

```js
print(show("/sdcard/Download/report.pdf", {name:"report.pdf"}))
```

Inline content needs neither Linux nor phone access. Use text for plain notes or html for a self-contained page.

```js
print(show({name:"notes.txt", text:"Summary of findings"}))
```

```js
const page = '<meta name="viewport" content="width=device-width, initial-scale=1"><style>:root{color-scheme:light dark}</style><h1>Options</h1><p>Rail 45 min · Bus 60 min</p>'
print(show({name:"comparison.html", title:"Compare options", html:page}))
```

Linux paths are chat-relative unless absolute. Private-data restrictions block phone paths. Supply name, title or mime as needed. Use at most eight files per program, 64 MiB per file and 10 MiB for inline content.

Each receipt includes id, name, title, mime, size, link and warnings. Inspect warnings for remote resources. Use the exact returned link in Markdown, for example [Download the workbook](helm:file/<id>) with the real ID. Never invent IDs or use file:, sandbox: or phone paths as links. The owner can open, share or save the card to Downloads.

## Mobile HTML

Include <meta name="viewport" content="width=device-width, initial-scale=1"> and use :root { color-scheme: light dark }. Check contrast in both themes. Use responsive widths, legible text and tap targets at least 48px across and tall. Wrap wide tables in a horizontally scrollable region. Avoid hover-only controls.

Embed CSS, scripts, data and images in the file. Avoid CDN assets, network requests and local file dependencies. Escape untrusted values and use textContent for data. Keep essential information visible without scripts.

When Linux is available, write the page there and verify before delivery:

```js
print(linux('web --size 412x915 --shot mobile.png "file://$PWD/comparison.html"'))
look("linux:mobile.png")
```

Check clipping, wrapping and control spacing. Fix issues before calling show().

## Inline charts

Use a closed `vega-lite` fence with a title and a JSON spec up to 64 KiB. For example:

```vega-lite
{"title":"Orders by day","data":{"values":[{"day":"Mon","count":3},{"day":"Tue","count":5}]},"mark":"bar","encoding":{"x":{"field":"day","type":"ordinal"},"y":{"field":"count","type":"quantitative"}}}
```

Use `data.values` for small inline arrays. Both `data.url` and `data.name` accept `scratch:<key>` for chat scratch or `file:<name>`, `file:<id>` and `helm:file/<id>` for an existing JSON, CSV or TSV attachment on this branch. Use up to 2 MiB per dataset and 10,000 JSON rows. Helm freezes chat scratch when the answer finishes, up to six charts and eight datasets per entry. Use `format.property` for nested arrays. Deliver Linux files with show() first. Remote URLs and local paths are unavailable.

In Helm’s offline HTML viewer, optional scripts are available in this order at `/_lib/vega.min.js`, `/_lib/vega-lite.min.js`, `/_lib/vega-interpreter.min.js` and `/_lib/vega-tooltip.min.js`. Use `vega.parse(vegaLite.compile(spec).spec, null, {ast:true})` with `expr: vega.expressionInterpreter` in the View options. These paths work only inside Helm.

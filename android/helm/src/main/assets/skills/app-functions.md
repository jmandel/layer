Calling an app's own functions directly, with no screens. Check here first when a job names an app.

Android 17 lets apps publish functions the shell can call. Many apps have none, and it takes one step to find out. With js:
  const all = JSON.parse(sh("cmd app_function list-app-functions"));
  for (const [pkg, list] of Object.entries(all)) for (const f of list) { const s = JSON.stringify(f); const id = s.match(/"functionId":\["([^"]+)"/); if (id) print(pkg, id[1], s.includes('"enabledByDefault":[false]') ? "(off by default)" : ""); }
For one app add --package <package>. Print that function's whole entry to see its description, parameters and their types before you call it. Then:
  cmd app_function execute-app-function --package <package> --function '<functionId>' --parameters '{"title":"Milk"}' --brief-yaml
Parameters are one JSON object; quote it with single quotes. An app may need cmd app_function set-enabled --package <package> --function '<id>' --state enable first. cmd app_function help lists every option.
Check the result, since a function can succeed without doing what you meant. If it errors, use the app's screens.

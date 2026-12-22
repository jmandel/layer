Calling an app's own functions directly, with no screens. Your instructions list the apps that have some.

See what an app offers, then print the whole entry of the one you want for its description, parameters and their types:
  const list = Object.values(JSON.parse(sh("cmd app_function list-app-functions --package <package>")))[0];
  for (const f of list) { const s = JSON.stringify(f); print(s.match(/"functionId":\["([^"]+)"/)?.[1], s.includes('"enabledByDefault":[false]') ? "(off by default)" : ""); }
Then:
  sh(`cmd app_function execute-app-function --package <package> --function '<functionId>' --parameters '{"title":"Milk"}' --brief-yaml`)
Parameters are one JSON object; quote it with single quotes. An app may need cmd app_function set-enabled --package <package> --function '<id>' --state enable first. cmd app_function help lists every option.
Check the result, since a function can succeed without doing what you meant. If it errors, use the app's screens.

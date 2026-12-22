Searching texts and call history, and sending messages.

- Texts: content query --uri content://sms --projection address:date:type:body --where "body LIKE '%train%'" --sort "date DESC" | head -20   (type 1 received, 2 sent)
- With one person: --where "address LIKE '%5551234%'" using the last 7 digits, since formats vary.
- RCS chats and group texts may be missing there; then open Messages. WhatsApp, Signal and the like only through their apps.
- Calls: content query --uri content://call_log/calls --projection name:number:date:duration:type --sort "date DESC" | head -20   (type 1 in, 2 out, 3 missed)
- Dates are milliseconds: date -d @$((ms/1000))
- To send, open the conversation and send from the app, so it's in the owner's history: open(target "sms:<number>?body=<text>") fills it in, then tap Send. Check the recipient on screen first, and that it shows as sent after.
Write as the owner would: read their last few messages to that person and match the length and tone.

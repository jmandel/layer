Schedule Helm to do work later on this phone. For a ringing alarm or timer use alarms-and-timers.

Use print(schedule.list()) first. Don't duplicate an existing job. Never sleep until a scheduled time. A change is pending until the owner accepts the card. Say what to tap, never that pending work is scheduled.

Examples (each is a call from js):
print(schedule.add({name:"Morning brief", when:{weekdays:"07:00"}, lateSeconds:600, ask:{prompt:"Summarize yesterday's chats", memory:true}}))
print(schedule.add({name:"Check build", when:{everySeconds:3600}, js:{code:'const b = JSON.parse(http("https://build.example/status")); if (b.failed) { notify("Build failed", "See Helm"); ask("Explain these failures", b.errors) }'}}))

- Use exactly one when field. at takes ISO-8601 with offset or epoch milliseconds. inSeconds counts from approval. daily and weekdays take local "HH:mm". weekly takes {days:["MO","WE","FR"],time:"08:30"}. Missing DST times are skipped, repeated times run once. everySeconds is flexible, at least 900. Timed jobs default to lateSeconds:60. Android can delay them. Give the owner the next local time and late window.
- Choose js:{code:"..."} for known steps. A fresh engine has the ordinary tools. No keep between runs. print logs locally. notify(title,body) requests a notification. ask(prompt,data) requests one model follow-up after success. Check state before acting, verify results, throw on failure. Don't repeat a possibly completed action.
- Choose ask:{prompt:"..."} for a decision. New chat by default. Optional chatId must be idle. The creating model is the default. Optional model:{accountId,modelId}, maxSteps (model turns), memory:true and off:["SCREENS","COMMANDS","LINUX","MEMORY"] go inside ask or js. Omit off to inherit tools. Memory defaults off.
- schedule.get(id) shows one of this chat's jobs. To edit, pass a complete replacement to schedule.add with the existing id. schedule.pause(id), schedule.resume(id), schedule.remove(id) and schedule.runNow(id) also request an owner tap. Running a one-shot early consumes it. Never schedule from a scheduled run.
- Runs survive screen lock after first unlock. Phone control, connectivity or app sign-in may be needed. Keep secrets out of scripts and prompts. Chat content may sync.

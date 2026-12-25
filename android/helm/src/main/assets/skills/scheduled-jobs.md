Schedule Helm to do work later on this phone. For a ringing alarm or timer use alarms-and-timers.

Use print(schedule.list()) first. Don't duplicate an existing job. Use sleep only for brief pauses within a step. Omit JS seconds ordinarily. Check timeLeft() in milliseconds before starting another change. The job deadline still applies. Verify any partial changes before retrying.

For a short check-in, print(schedule.wait(120, "Check the build and report back")) and end this turn. Helm releases the chat and returns with the latest conversation once it's idle. This keeps the model and tool restrictions, including the chat's memory setting. It requires alarm access and no approval. A new run starts with a fresh keep. Include enough context to find and verify progress without evaluating old programs. A new wait replaces this chat's pending wait. print(schedule.cancelWait()) cancels it.

Use whole seconds from 5 to 1800 and a nonblank prompt. Android may delay delivery. The default late window is 300 seconds. Override it with a third argument {lateSeconds:600} or use schedule.wait({seconds:120,prompt:"Check again",lateSeconds:600}). Check hop and maxHops in the result. A check-in may wait again or cancel a wait until the fifth check-in, which must finish.

For longer delays, repeating work or separate jobs use schedule.add. A proposal is pending until the owner accepts the card. Say what to tap, never that pending work is scheduled.

Examples (each is a call from js):
print(schedule.add({name:"Morning brief", when:{weekdays:"07:00"}, lateSeconds:600, ask:{prompt:"Summarize yesterday's chats", memory:true}}))
print(schedule.add({name:"Check build", when:{everySeconds:3600}, js:{code:'const b = JSON.parse(http("https://build.example/status")); if (b.failed) { notify("Build failed", "See Helm"); ask("Explain these failures", b.errors) }'}}))

- Use exactly one when field. at takes ISO-8601 with offset or epoch milliseconds. inSeconds counts from approval. daily and weekdays take local "HH:mm". weekly takes {days:["MO","WE","FR"],time:"08:30"}. Missing DST times are skipped, repeated times run once. everySeconds is flexible, at least 900. Timed jobs default to lateSeconds:60. Android can delay them. Give the owner the next local time and late window.
- Choose js:{code:"..."} for known steps. A fresh engine has the ordinary tools. No keep between runs. print logs locally. notify(title,body) requests a notification. ask(prompt,data) requests one model follow-up after success. Check state before acting, verify results, throw on failure. Don't repeat a possibly completed action.
- Choose ask:{prompt:"..."} for a decision. New chat by default. Optional chatId must be idle. The creating model is the default. Optional model:{accountId,modelId}, maxSteps (model turns), memory:true and off:["SCREENS","COMMANDS","LINUX","MEMORY"] go inside ask or js. Omit off to inherit tools. Memory defaults off.
- schedule.get(id) shows one of this chat's jobs. To edit, pass a complete replacement to schedule.add with the existing id. schedule.pause(id), schedule.resume(id), schedule.remove(id) and schedule.runNow(id) also request an owner tap. Running a one-shot early consumes it. Ordinary scheduled jobs cannot wait or change schedules.
- Runs survive screen lock after first unlock. Phone control, connectivity or app sign-in may be needed. Keep secrets out of scripts and prompts. Chat content may sync.

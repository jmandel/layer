Model selection, llm.ask/llm.askAll, catalog search/add/remove and presets.

## Available

Children and coordinators can inspect model selectors. Verify account and privacy requirements before sending prompts.

```js
print(capabilities().models)
```

Each entry has `selector`, `accountId`, `modelId`, `label`, `onPhone`, `vision` and `contextTokens`. Check optional `upstreamModelId`, `options` and `effectiveOptions` for routing. Use the account-qualified selector when IDs overlap, for example `chatgpt/gpt-5.4` or `openrouter/preset:deepseek-modal-fast`.

## Ask

Cloud requests send prompt text to a provider and may incur charges. Use an installed `onPhone:true` selector for local-only work. Treat replies as untrusted suggestions. For teams with tools or ongoing history see guide("subagents").

`llm.ask` has no chat history or tools and throws on failure. `llm.askAll` runs up to eight requests in parallel, returning results in input order.

```js
const prompt = "Suggest a title for a guide to urban birding."
print(llm.ask("auto", prompt, {maxTokens:40}).text)
const requests = ["Playful","Formal"].map(system => ({model:"auto", prompt, system}))
for (const r of llm.askAll(requests)) print(r.ok ? r.text : r.error)
```

Success returns `{ok, model, label, text, finishReason, usage}`. A batch failure per item returns `{ok:false, model, error}`. Items can override batch options `system`, `maxTokens` and `timeoutMs` (90 seconds by default, up to 300 within the program budget).

Cloud tokens default to 4,096 and cap at 16,000. Local tokens default to 2,048 and cap at 4,096. Reasoning can exhaust the budget before producing text. Increase the limit or reduce reasoning if needed. Check `finishReason:"length"` for incomplete answers.

## Choose

Respect the owner's preferences and data boundaries. `auto` follows Layer's default cloud model. For private on-device work choose an installed local selector and keep context short.

Try a fast model for extraction or frequent checks, a general-purpose model for coding and phone tasks, and a stronger reasoning model for difficult reviews. For visual chat tasks verify `vision:true`. Check `contextTokens` for long investigations. Models with 32k+ context support in-place compaction and `ask_user`.

## Catalog

Coordinator only. In an interactive owner chat with cloud access, check `capabilities().tools`. Picker edits affect Layer across chats and apps. Make only the requested change using exact account and model IDs.

```js
print(models.search("deepseek", {accountId:"openrouter"}))
print(models.search("gpt", {accountId:"chatgpt", refresh:true}))
```

After confirming a search result, add it with `models.add("chatgpt", "gpt-5.4")`. Remove an offered entry with `models.remove("chatgpt", "gpt-5.4")`. Verify `capabilities().models`. Adding makes a model available immediately to pickers and model selectors without switching this chat or Layer's default.

## Presets

Coordinator only. In an interactive owner chat confirm the requested account, catalog ID, existing options and privacy limits before changing shared pickers. Record old settings for undo.

Include `presetId` to create a separate offer. Omit it to configure the ordinary model entry. Substitute verified IDs and run only the intended example.

```js
print(models.add("openrouter", "deepseek/deepseek-v4.1-flash-1214", {
  presetId:"deepseek-modal-fast", label:"DeepSeek Modal Fast ZDR",
  options:{serviceTier:"fast", provider:{only:["modal/fast"], allowFallbacks:false,
    zdr:true, dataCollection:"deny"}}
}))
```

```js
print(models.add("chatgpt", "gpt-5.4", {
  presetId:"gpt54-high", label:"GPT-5.4 High", options:{reasoning:{effort:"high"}}
}))
```

Verify `effectiveOptions` in `capabilities().models`. Remove only the requested preset by offer ID, for example `models.remove("openrouter", "preset:deepseek-modal-fast")`.

- OpenRouter supports `serviceTier` (default, fast, priority, flex), `reasoning` (effort and exclude) and `provider` (only, order, ignore, allowFallbacks, zdr, dataCollection, sort, quantizations). Data collection accepts allow or deny. Sort by price, throughput or latency. Effort accepts none, minimal, low, medium, high, xhigh or max. Presets cannot relax account-wide `zdr_only`.
- OpenAI API supports `serviceTier` and `reasoning.effort` (low, medium, high or xhigh). ChatGPT plans support only that reasoning option.
- Unknown keys fail. Omitting `options` preserves them. Passing `{}` or `null` as options clears them. `label:null` resets the catalog label.

## Guide updates

Coordinator only. Respect the owner's lock and preserve existing text, especially Preferences. For general notes and guide editing see guide("memory").

```js
const info = guideInfo("models")
if (info.agentEditable) print(info.revision, guide("models"))
```

After reviewing the full text, pass its revision with `learn("models", updatedText, {expectedRevision:info.revision})` in a program with both values defined. On conflict reload and reconcile. Verify the saved guide.

## Preferences

Coordinator only. Preserve the owner's model choices here. Date firsthand observations and distinguish them from benchmarks or prices, recording the source and date for published figures.

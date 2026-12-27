Choosing a model for a chat, difficult task, or scheduled routine, and managing offered cloud models.

## Check what is available

Start with `print(capabilities().models)`. These are the choices currently offered on this device, each with `selector`, `accountId`, `modelId`, `label`, `onPhone`, `vision`, `contextTokens`, and (when configured) `upstreamModelId`, `options`, and `effectiveOptions`.

When the same model ID exists on more than one account, pass the account-qualified `selector` (for example `chatgpt/gpt-5.4`, `openrouter/anthropic/claude-sonnet-5.6`, or `openrouter/preset:deepseek-modal-fast`) to `schedule.add({ model })` or other model parameters.

## Choosing a model

- **Auto** follows the owner's configured default cloud model in Layer.
- **Everyday coding & multi-step phone tasks:** start with Sonnet or the owner's usual general-purpose cloud model.
- **Hard debugging, architecture, or careful review:** consider Opus or the strongest available reasoning model.
- **Lightweight extraction, classification, or frequent routine checks:** try Haiku, GPT mini, or another fast model first.
- **Private on-device work:** pick an installed local model (`onPhone: true`). Keep prompts, tool outputs, and context tight.
- **Screenshots or long threads:** verify `vision: true` before sending images, and check `contextTokens` before long investigations (models with 32k+ context support in-place compaction and `ask_user`).

## Finding & managing cloud models (OpenRouter, ChatGPT, OpenAI API)

In interactive owner chats with cloud access, `models.search`, `models.add`, and `models.remove` appear in `capabilities().tools`:

```js
print(models.search("deepseek", { accountId: "openrouter" }));
print(models.search("gpt", { accountId: "chatgpt", refresh: true }));
models.add("openrouter", "deepseek/deepseek-v4.1-flash-1214");
models.remove("openrouter", "deepseek/deepseek-v4.1-flash-1214");
```

- Always use exact `accountId` and `modelId` returned by `models.search()`.
- `models.add` and `models.remove` update Layer's offered picker list across chats and apps; change them only when the owner wants that.
- Adding a model makes it immediately available in pickers and `resolveModel`, without switching the current chat or changing Layer's default active model.

## Per-model routing options & named presets

`models.add(accountId, modelId, { presetId?, label?, options? })` can either attach routing/reasoning options directly to an ordinary model entry, or create a separate named preset (`offerId = "preset:<slug>"`) alongside the default model:

```js
// Named preset on OpenRouter pinned to Modal Fast + ZDR without changing account-wide ZDR:
models.add("openrouter", "deepseek/deepseek-v4.1-flash-1214", {
  presetId: "deepseek-modal-fast",
  label: "DeepSeek V4.1 Flash (Modal Fast ZDR)",
  options: {
    serviceTier: "fast",
    provider: {
      only: ["modal/fast"],
      allowFallbacks: false,
      zdr: true,
      dataCollection: "deny",
    },
  },
});

// Named preset on ChatGPT or OpenAI API with explicit reasoning effort:
models.add("chatgpt", "gpt-5.4", {
  presetId: "gpt54-high",
  label: "GPT-5.4 (High)",
  options: { reasoning: { effort: "high" } },
});

// Remove a preset by its offerId:
models.remove("openrouter", "preset:deepseek-modal-fast");
```

Allowed `options` fields (strictly validated; unknown keys fail closed):
- **OpenRouter:** `serviceTier` (`"default" | "fast" | "priority" | "flex"`), `provider` (`only`, `order`, `ignore`, `allowFallbacks`, `zdr`, `dataCollection: "allow" | "deny"`, `sort: "price" | "throughput" | "latency"`, `quantizations`), `reasoning` (`effort: "none" | "minimal" | "low" | "medium" | "high" | "xhigh" | "max"`, `exclude`).
- **OpenAI API:** `serviceTier`, `reasoning.effort` (`"low" | "medium" | "high" | "xhigh"`).
- **ChatGPT plan:** `reasoning.effort` (`"low" | "medium" | "high" | "xhigh"`). (`serviceTier` is not supported on ChatGPT plan.)
- **Replacement semantics:** omitting `options` preserves existing options on update; passing `options: {}` or `options: null` clears options; passing `label: null` resets to the catalog label.
- **Account privacy floor:** if the OpenRouter account has `zdr_only` enabled in Layer, presets can tighten routing further but cannot relax ZDR (`effectiveOptions` shows what Layer actually sends).

## Updating this guide

This guide is editable by both the owner (in Helm → Skills) and Helm (unless the owner locks it). Before updating it, read its current revision and pass `expectedRevision` so you never clobber a newer edit:

```js
const info = guideInfo("models");
const current = guide("models");
learn("models", updatedText, { expectedRevision: info.revision });
```

## Owner preferences & notes

Keep dated observations here when a model works especially well or poorly for a task. Distinguish firsthand experience from published benchmarks, record source and date for any benchmark or price, and always preserve the owner's preferences when updating this guide.

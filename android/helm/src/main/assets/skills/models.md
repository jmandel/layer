Choosing a model for a chat, difficult task, or scheduled routine, and managing offered cloud models.

## Check what is available

Start with `print(capabilities().models)`. These are the choices currently offered on this device, each with `selector`, `accountId`, `modelId`, `label`, `onPhone`, `vision`, and `contextTokens`.

When the same model ID exists on more than one account, pass the account-qualified `selector` (for example `chatgpt/gpt-5.4` or `openrouter/anthropic/claude-sonnet-5.6`) to `schedule.add({ model })` or other model parameters.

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

## Updating this guide

This guide is editable by both the owner (in Helm → Skills) and Helm (unless the owner locks it). Before updating it, read its current revision and pass `expectedRevision` so you never clobber a newer edit:

```js
const info = guideInfo("models");
const current = guide("models");
learn("models", updatedText, { expectedRevision: info.revision });
```

## Owner preferences & notes

Keep dated observations here when a model works especially well or poorly for a task. Distinguish firsthand experience from published benchmarks, record source and date for any benchmark or price, and always preserve the owner's preferences when updating this guide.

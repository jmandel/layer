package dev.mandel.layer.helm

import org.json.JSONObject

internal enum class TriggerState {
    Triggered,
    Triaging,
    Working,
    Waiting,
    NeedsOwner,
    Unresolved,
    Resolved,
    Dismissed,
    Failed;

    val closed
        get() = this == Resolved || this == Dismissed

    val attention
        get() = this == NeedsOwner || this == Unresolved || this == Failed
}

/** Script decisions and agent calls have distinct entry states, even when they produce the same outcome. */
internal enum class TriggerAction(val from: TriggerState, val to: TriggerState, val event: String = to.name) {
    Triage(TriggerState.Triggered, TriggerState.Triaging),
    Escalate(TriggerState.Triaging, TriggerState.Working, "Escalated"),
    ScriptResolve(TriggerState.Triaging, TriggerState.Resolved),
    Resolve(TriggerState.Working, TriggerState.Resolved),
    NeedsOwner(TriggerState.Working, TriggerState.NeedsOwner),
    Update(TriggerState.Working, TriggerState.Working, "Update");

    companion object {
        fun agent(name: String) =
            when (name) {
                "resolve" -> Resolve
                "needsOwner" -> NeedsOwner
                "update" -> Update
                else -> error("Unknown trigger operation")
            }
    }
}

internal data class Occurrence(
    val id: String,
    val job: String,
    val revision: Int,
    val slot: String,
    val created: Long,
    val updated: Long,
    val state: TriggerState,
    val chat: String?,
    val version: Int,
    val name: String,
    val summary: String = "",
    val quiet: Boolean = true
)

internal data class TriggerEvent(
    val seq: Int,
    val at: Long,
    val actor: String,
    val kind: String,
    val data: String?,
    val runId: String?,
    val summary: String = if (seq == 1) "" else triggerSummary(data)
)

// Shared by copies of one execution. Only the transaction that appends an event advances the version.
internal class TriggerLease(val id: String, @Volatile var version: Int)

internal fun triggerPayload(json: String): String {
    require(json.toByteArray().size <= 16384 && ScratchStore.valid(json)) { "Expected plain finite JSON up to 16 KiB" }
    return json
}

internal fun triggerContext(input: String?, agent: String? = null, last: String? = null): String = buildString {
    append("""{"triggerData":${input ?: "null"}""")
    if (agent != null) append(""","agentData":$agent""")
    if (last != null) append(""","previous":$last""")
    append('}')
}

internal fun triggerSummary(data: String?): String {
    if (data == null) return ""
    val obj = runCatching { JSONObject(data) }.getOrNull()
    return listOf("question", "reason", "outcome", "finding", "status")
        .firstNotNullOfOrNull { obj?.opt(it) as? String }
        ?.take(180)
        .orEmpty()
}

internal const val TRIGGER_BRIDGE =
    """
const trigger = Object.freeze({
  resolve: (...args) => {
    if (args.length < 1 || args.length > 2) throw new Error('trigger.resolve(data, {done?}?)');
    const a = {action: 'resolve', json: _encode(args[0])};
    if (args.length === 2 && args[1] !== undefined) {
      const opts = args[1];
      if (!opts || typeof opts !== 'object' || Array.isArray(opts)) throw new Error('trigger.resolve options must be an object');
      const keys = Object.keys(opts);
      if (!keys.length) throw new Error('trigger.resolve options cannot be empty');
      for (const k of keys) {
        if (k !== 'done') throw new Error('Unknown trigger.resolve option: ' + k);
      }
      if (typeof opts.done !== 'boolean') throw new Error('done must be a boolean');
      if (opts.done) a.done = true;
    }
    _op('trigger', a);
  },
  needsOwner: (...args) => {
    if (args.length !== 1) throw new Error('Pass only data');
    _op('trigger', {action: 'needsOwner', json: _encode(args[0])});
  },
  update: (...args) => {
    if (args.length !== 1) throw new Error('Pass only data');
    _op('trigger', {action: 'update', json: _encode(args[0])});
  },
});
"""

internal fun Execution?.triggerAgent(guest: Boolean, script: Boolean): Execution? =
    this?.takeIf { !guest && !script && it.lease != null && it.spec.kind == JobKind.ROUTINE }

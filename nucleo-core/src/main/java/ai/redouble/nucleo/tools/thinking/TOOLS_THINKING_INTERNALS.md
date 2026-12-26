# Inside the thinker families

This page is for people working on the runtime itself: the classes of
`ai.redouble.nucleo.tools.thinking` seat by seat and the contracts local to them. The guide
for choosing and writing a thinker is [The thinker families](PACKAGE.md); the doctrine the
families share - what the model is shown, how tools are offered, when an answer is accepted -
is in [Tools, thinkers and doers](../PACKAGE.md) and [Inside tools, thinkers and
doers](../TOOLS_INTERNALS.md).

## The family

| Class | Seat |
|-------|------|
| `Thinker` / `AbstractThinker<I,O>` | The LLM loop over a `ToolRegistry` and a `ConversationContext` from `ConversationService`: per-turn reconcile hooks, tool definition blocks, two-phase parallel tool execution (every call of a turn submitted before any is awaited; a `ConversationAware` or `ToolRegistryAware` tool completes before the next call is submitted) with the tool_use/tool_result pairing invariant, compaction, artifact custody, the read-only binding. |
| `SingleObjectiveThinker<I,O>` | Goal-directed: one objective, iterations until a final answer, validation guardrails on the candidate answer, artifact resolution, the final answer of a top-level thinker streamed as one done `ContentStreamEvent` chunk (its text when it is a string, else the typed answer as JSON), `submitThinkingCall` as the scripted-turn test seam. |
| `SubThinker` | Runtime delegate any thinker can spawn: inherits the parent's provider INSTANCES and the parent's grade, drops the tools it registered for itself that the parent does not hold, answers its catalog hooks with what the parent's hooks returned when it was built so its own `request_tools`/`request_skill` doors offer the parent's catalog, names its parent through `worksFor()` so `ToolHub` judges its requests as the parent first, answers with `SubThinkerOutput` at its own `STANDARD` rung, and raises its `delegationThreshold()` to THOROUGH. |
| `ReactiveThinker` | One chat turn over a durable conversation: the `Inbox` accept-or-refuse handshake over message blocks, injection draining, the closing turn at the iteration cap, and the abnormal-end discipline (roll back to the last user utterance, record the outcome as a marker). |
| `ChatThinker` | The durable-chat seat over `ReactiveThinker`: marks the conversation non-temporary and publishes each answer as one content event carrying the answer object and the artifacts it selected. |
| `ChatAnswer` | The answer of a chat exchange: `message_text` beside the inherited `artifact_refs`, extended by an application for fields of its own. `stored` reads an answer back from a stored assistant message. |
| `AbstractToollessThinker<I,O>` | One call, no loop, no tool definitions: the answer schema is the output POJO's own, guardrail refusals return as correction turns under `MAX_GUARDRAIL_CORRECTIONS`, and `addTool` is refused outright. |
| `LLMCall<T>` | The one dispatched LLM exchange every thinker turn is, an `AbstractModelDependentTool` over the thinker's conversation: the conversation's seat (grade or pin) wired at requirements time, the exchange through the base's `converse`, so the corrections and the truncation escalation are the base's, and the base's `client(resources)` seam for tests. It records no tool output metadata: the answer is already on the job as the call's recorded response. |
| `ToolHub` | Process-wide singleton: system-wide tools, package scans cached forever, the compatible catalog resolved once per thinker class (widened by hot registration), and lazy admission for `request_tools` / `request_skill` - a guardrail's denial travels to the model as the reason, a guardrail's own crash as an internal error, never as a verdict. A request from a thinker that works for another (`worksFor()`, a `SubThinker`) is judged as that thinker first and up the whole chain, then as itself, and registers nothing in the parent's registry. It also holds the process's `Sommelier`, which answers `find_tools`, and `catalogOf(thinker)`, the one catalog both `request_tools` and `find_tools` read. |
| `ThinkingResponseHandler<T>` | The answer-shape boundary: parses native blocks or the JSON envelope, keeps every tool_use as a `ToolCall` (unresolvable ones carry their parse error so no id is orphaned), mints ids for text-parsed calls, and refuses any answer the declared type cannot hold with a correctable refusal composed from the contract, never from the payload. |
| `ThinkerDeclaration` | The compile-enforced seat declaration: grade plus answer size, required by every thinker constructor. |
| `ThinkingResponse<T>` | The envelope: `final_answer`, `answer`, `tool_calls`, reasoning. |
| `ThinkerInput` / `ThinkerOutput` / `ThinkerObjective` / `ArtifactThinkerOutput` / `VoidThinkerInput` / `VoidThinkerOutput` / `SubThinkerInput` / `SubThinkerOutput` | The I/O shapes: input carries depth and conveyed `artifactRefs`; outputs carry reasoning and artifact custody. |

## Contracts worth naming

- **Every thinker declares.** The `ThinkerDeclaration` (grade + answer size) is a
  constructor argument on every family member; there is no undeclared thinker.
- **The pin reaches every call.** `newLLMCall` is the one factory every family builds its
  calls through; pinning a thinker pins its whole conversation to one entry, which is what
  `Benchmark` races (`ThinkerPinTest`).
- **A run leaves its transcript.** `transcript()` is the last run's conversation as
  `Transcript` text - every message, tool call and tool result in order - taken as the run
  ended, before the conversation went back to the service; null before the first run. A
  caller holding the thinker after its job completed reads what the run did without the
  conversation store; `Benchmark` hands it to the judge (`TranscriptTest`, `BenchmarkTest`).
- **The palette is per-turn state.** `reconcileToolRegistry()` runs before every turn's
  definitions are built and is idempotent; the sweep of a bound thinker's ceiling runs
  after it, and the per-call check of that ceiling runs beside `validateToolCall` at
  submission (`ThinkerPaletteContractTest`, `ImpactPaletteTest`).
- **Results always pair.** A turn with N tool_use blocks produces a results turn with N
  tool_result blocks, however the tools fail; unanswered ids are backfilled at
  reconciliation (`ToolResultReconciliationTest`,
  `ThinkingResponseHandlerToolUseTest`).
- **A result larger than the window is refused.** A tool result of more tokens than the
  window the thinker works within (the smaller of its comfort window and the model's
  context) is not added to the conversation; the model reads a
  `ToolResultTooLargeException` with both sizes in its place and calls again for less. A
  result that fits the window is delivered however full the conversation is
  (`ToolResultTooLargeTest`).
- **Corrections are bounded and typed.** Parse and required-field failures go back to the
  model under `ResponseCorrection`'s budget; on exhaustion either failure surfaces, a parse
  failure as `JsonParseException` and a missing required field as
  `ResponseValidationException`, so no caller receives an answer lacking a required field
  (`LLMCallCorrectionTest`, `AbstractToolCorrectionTest`).
- **The turn ends cleanly or says why.** `ReactiveThinker` rolls an abnormal end back to
  the last user utterance and records the LLM-readable reason as a marker, an `InfoBlock`
  in that utterance's turn, so a resumed model never sees a question hanging unanswered and
  a replay never shows the marker as the person's words
  (`ReactiveThinkerAbnormalEndTest`, `ReactiveThinkerInboxTest`).

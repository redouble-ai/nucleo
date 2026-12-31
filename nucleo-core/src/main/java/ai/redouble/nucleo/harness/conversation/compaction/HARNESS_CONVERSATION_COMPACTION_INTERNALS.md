# Inside compaction

This page is for people working on the runtime itself: how a compaction decides its
level, the failure discipline of the levels, how exchanges are cut and summarized, the pairing check, the summary job, and the
classes of the package. The guide is [Compaction](PACKAGE.md).

---

## The two numbers

`ContextWindowManager` governs a conversation with two numbers, each resolved from three
levels, and neither derivable from the provider's limits:

- **The comfort window** - the prompt size past which a model's answers are observed to
  degrade, well below its hard `max_context_tokens`. Resolution: the thinker's override
  (`ThinkerDeclaration.setComfortContextTokens`, or the thinker's own setter after
  construction), else the catalog entry's `comfort_context_tokens`, else
  `DEFAULT_COMFORT_CONTEXT_TOKENS` (128K, the point past which Anthropic models were seen
  to misbehave when the number was set; it stands until an entry says otherwise). The
  effective limit is the smaller of the comfort window and the hard context.
- **The compaction trigger** - the fraction of the hard context past which a conversation
  is compacted whatever its round, the margin for an estimate that runs low: the thinker's
  override (`ThinkerDeclaration.setCompactionTrigger`, or the
  thinker's own setter), else `DEFAULT_COMPACTION_TRIGGER` (0.92). A ratio with no model
  in it, so it has no catalog level.

Every decision reads one `TokenLedger`, the model's estimate of the conversation
(`ModelSpec.estimate`, [Tokens](../../tokens/PACKAGE.md)), and reads its `inputTokens()`
alone. Compaction shrinks input and nothing else, so the room a call needs for its answer is
no part of its arithmetic: if the input is small and the reserve is what does not fit, no
compaction can help, and the client's pre-flight is the check that says so. `needsCompaction` answers yes when the history before the newest exchange (`history` less
`newestExchangeTokens`) is over its room (`historyLimit`), or the whole input is over
`max_context_tokens` times the trigger. The newest exchange is measured only for a history
that is over its room with it. A conversation still above the
comfort window after every level is accepted as long as its input fits `max_context_tokens`;
only that failure is a `ContextOverflowException`, and it names the input by part. A caller
that already holds the estimate passes it in, so one estimate serves one decision; the
thinker's per-turn check estimates once and hands the ledger to the warning, the trigger and
the compaction. Its plan estimates a copy of the conversation once with the results LIGHT
summarizes emptied and once more for each exchange it counts, and the conversation itself is
estimated once after the planned level and once after each harsher one. The
summary jobs' own conversations are estimated by their bindings when they are priced; the
window manager is never applied to them, so compaction does not recurse.

## How a compaction decides its level

`ensureFits` aims to leave the history before the newest exchange at `AIM_FRACTION` of its
room (`aim`). After the removal of the artifacts shown before the model's latest turn it
decides the level with no call to a model (`plan`, a `Plan` of level, chosen exchanges,
expected size and aim), "fits" meaning the history before the newest exchange at the aim
and the whole request within `max_context_tokens` times the trigger:

- no level, when the conversation fits as it stands;
- LIGHT, when it fits on a copy in which every result LIGHT summarizes
  (`LLMContextCompactor.summarizedAtLight`) is emptied
  (`LLMContextCompactor.emptyWhatLightSummarizes`) and counted back in as `SUMMARY_TOKENS`;
- MODERATE, when it fits with exchanges removed from that copy and counted back in as
  `SUMMARY_TOKENS` each, from the oldest (`LLMContextCompactor.summarizableExchanges`),
  an exchange under `SUMMARIZED_FROM` as LIGHT leaves it passed over. The plan holds the
  place of each exchange chosen, and stops at the first count that fits;
- AGGRESSIVE otherwise, and always when a summary asked ahead covers the conversation.

A result that carries `ToolResultBlock.summarized` and a summary message, which stands in
the opening exchange or among the followers of an earlier one, are never emptied or
removed, so a summary that exists is counted at its size. The planned level then runs:
LIGHT, and for MODERATE `ContextCompactor.summarizeExchanges` with the planned places,
which LIGHT does not move because it rewrites results inside their messages. One estimate
follows, and the result is accepted when `needsCompaction` no longer holds, at the aim or
not. Only otherwise does it go on, ending as soon as `needsCompaction` no longer
holds: AGGRESSIVE, the removal of the newest exchange's artifacts, then MAXIMUM. It is the
one compaction the framework has: the thinker loop's per-turn check
(`AbstractThinker.performCompactionLoop`) delegates here and decides no level of
its own. That check also warns the user, at every turn whose input is at or past 80% of the
effective limit, compactable or not, and on an overflow logs at DEBUG what filled the window, the input by
part, every objective block, every message's length as the model reads it and every
artifact, before the refusal propagates. A conversation that never resolved a model and has
no prior spec has nothing to account under and is returned unchanged; the compaction a
pre-flight overflow forces (`AbstractThinker.forceCompaction`) refuses such a conversation
with `IllegalStateException`, since an overflow was measured under some model and none is in
reach, and refuses a non-compactable one with `NonCompactableContextException`.

MAXIMUM summarizes the newest exchange and, with the history, every message marked
`CompactFrom.MAXIMUM`, which is the mark of a person's words. The overflow refusal is left
for a conversation in which what no compaction touches exceeds the hard limit by itself:
the system part and the tool definitions, messages the application marked
`CompactFrom.NEVER`, and a newest exchange without tool results.

### Failure discipline: best effort below MAXIMUM, loud at MAXIMUM

LIGHT, MODERATE (whole, or for the oldest exchanges) and AGGRESSIVE are
best-effort. A summary job that fails keeps the
original messages - the conversation is never left worse than it arrived, the failure
lands in the log with its cause, and the compaction goes on; the absolute
fit check above is the guard behind all of them. The compactor's internal rule that an
empty summary is a failed compaction (not a summary) exists so failed output never
REPLACES content.

MAXIMUM is not best-effort: it is the last line before the overflow refusal, so its
failures propagate as LLM-readable exceptions - a runtime `LLMReadable` cause travels
as itself, a checked one re-wrapped in its runtime sibling. An interrupt is never
best-effort at any level: a dying turn must stop compacting, so it re-raises the
interrupt flag and propagates.

## Exchanges, pairing and age

The compactor cuts the history into exchanges (`LLMContextCompactor.Exchange`): an assistant
turn and the outgoing turns that answer it, up to the next assistant turn. The outgoing
messages before the first assistant turn form the opening exchange, which has no assistant
turn and no pairing and is compacted message by message. A tool call lives on an assistant
turn as a `ToolUseBlock` and its result on the next outgoing turn as a `ToolResultBlock`
with the same id, and it is always the next turn: the thinker appends one batched results
message per assistant turn (`AbstractThinker`'s tool execution), and the framework's own
notes, a legend or a tool announcement, are appended after it. So the exchange is exactly
the pairing unit, and the newest exchange is the anchor.

Every level runs `requirePaired` over the list it built: every `tool_use` id answered in the
message right after it, every `tool_result` id issued in the message right before it. An
orphan on either side is a compactor bug, thrown as `IllegalStateException` naming the id.

- **LIGHT** summarizes each tool result of a compactable exchange before the anchor on its
  own, one `ToolResultTask` per `ToolResultBlock`, and the summary replaces the payload
  inside a copy of the block that keeps its id (`OutgoingMessage.copyWithBlocks`) and is
  marked `ToolResultBlock.summarized`. A result under `ContextWindowManager.SUMMARIZED_FROM`,
  counted by the tokenizer of the conversation's model, is given no task and
  stays unmarked: its summary would free little (`LLMContextCompactor.summarizedAtLight`). The request of a task shows the one call
  that asked for the result, with the text and the reasoning of its turn
  (`LLMContextCompactor.callWithReasoning`), and none of the turn's other calls. A block that carries the mark is given no task, so a
  compaction summarizes only the results added since the one before it; the mark is stored
  with the conversation (`ContentBlockSnapshot`). Nothing moves; every pairing
  holds by construction.
- **MODERATE** summarizes each compactable exchange before the anchor as one `ExchangeTask`:
  the assistant turn with its calls and the turns that answered it become one summary
  message. The opening keeps its non-compactable messages in place and collapses the rest
  into one summary.
- **AGGRESSIVE** collapses every compactable exchange before the anchor, and the opening's
  compactable messages, into one summary of the whole history, with the non-compactable
  messages verbatim ahead of it. The anchor stays as it is: its results are what the model
  is about to read.
- **MAXIMUM** is AGGRESSIVE, and the anchor is summarized on its own as the trailing
  `[Recent exchange]` message when it may be compacted and any turn answering it carries a
  tool result, a legend or announcement after the results included; otherwise, a plain
  answer or a pinned exchange, it stays as it is.

A conversation of fewer than three messages, or one whose newest exchange has no outgoing
turn to anchor on, is returned as it is at every level. The summary model gets its bearings
from a window around the exchange's first message, the five messages before it and the four
after it (`extractContextWindow`), the exchange's own left out and each of the rest clipped to
300 characters, ahead of the exchange itself. Those neighbours are orientation and no part of
what is summarized, so their size is fixed; nothing that is summarized is cut.

## A summary request fits its model

Every summary a `CompactionJob` writes is asked with a `SummaryPrompt`: the material, one
piece a message (`LLMContextCompactor.piece`; for a tool result, the call and the payload),
between the text that introduces it and the text that says what to do with it.
`LLMContextCompactor.summarize` sends the request whole first. When that fails,
`inPartsWhenTooLarge` reads the model the job resolved (`CompactionJob.model`) and decides by
measuring: the request is too large when `CompactionJob.tokensNeeded` for that model, its
estimated input plus `outputReserve`, is more than `getMaxContextTokens()`, the sum the
binding's pricing and the client's pre-flight hold against the window, or when the failure
carries a `TokenEstimateExceedsLimitException`, the provider's own refusal. Any other
failure is rethrown as it came. `runSummaries` does the same for each parallel job that
fails.

A summary read in parts is a chain of jobs pinned to that model, each made a part by
`CompactionJob.setPart` and worded by `SummaryPrompt.part`: the instruction, the summary the
part before returned, a run of consecutive pieces, and whether more follow. `leadingPart`
takes pieces while their tokens, by the model's `TokenCounter`, fit the window less what a
part with no piece needs; a first piece larger than that is cut by `TextSplitter` and its
cuts go back to the head. The part is then measured as the request it becomes, and `shrink`
gives back its last piece, or the second half of its only piece, until it fits; a provider's
refusal of a request that measured as fitting shrinks it the same way. A part of one
character that still does not fit fails the summary with the model and both sizes named.
The chain ends because every answered request consumes at least one character of the
material. No number of the compactor's own bounds a part: the window, the reserve and the
estimate are the serving model's.

An exchange is compactable only when every message of it is: a preserved assistant turn pins
the results it called for, and preserved results pin the turn that called for them. An
exchange's position sets how terse its summary is asked to be:

| Exchange position | Summary detail |
|-------------------|----------------|
| Oldest quarter | Very concise - 1-2 lines |
| Second quarter | Concise - 2-3 lines |
| Third quarter | Moderate - 3-5 lines |
| Newest quarter | Most details preserved |
| The anchor | Never touched below MAXIMUM |

Every prompt the summary model reads is rendered through `ModelText`: a tool call with its
name and input, a tool result with its payload, never the placeholder form of
`getRawContent()`. Summaries run as parallel `CompactionJob`s.

## What compaction never touches

Compaction rewrites the MESSAGE list in place: the main objective and declared tools
are not its business. A message says from which level it may be shortened with its mark,
`Message.setCompactFrom` - a message marked `CompactFrom.NEVER` survives every level
verbatim, as the same instance, and one marked for a later level survives the levels
before it the same way. A conversation opts out entirely via
`ConversationContext.setCompactable(false)`. No summary is written from an artifact:
`ensureFits` begins with `ConversationContext.removeShownArtifactsBeforeNewestExchange`,
which takes the notes of artifacts out of every message before the model's latest turn and
settles those messages so that no rendering shows them again, estimates once, and returns
without running a step when the conversation is then at its aim. The results that answer the
latest turn keep their notes through `LIGHT`, the summaries of earlier exchanges and
`AGGRESSIVE`, which leave that exchange alone: the model is about to read them. Before
`MAXIMUM`, which summarizes that exchange, `ConversationContext.removeShownArtifacts`
takes the notes out of every message, and `ensureFits` estimates again and returns when
that was enough. The forced compaction (`AbstractThinker.forceCompaction`) runs `MAXIMUM`
alone and removes them from every message before it. Whatever changed a message the model has read, that removal or a
level, ends with `ConversationContext.dropThinking`: every turn of the model is replaced by
`IncomingMessage.withoutThinking`, because a thinking block is valid only after the content
it was produced after. A level that returned every message as the instance it was given
changed nothing, and the thinking stays. A prompt that shows a summary model a turn of the
model renders it through `LLMContextCompactor.withReasoning`: the turn's
`IncomingMessage.thinkingText` under `LLMContextCompactor.REASONING_HEADER`, read from the
turn itself, or from the turn of the same message id in the copy the compactor was given
(`LLMContextCompactor.setUncompacted`, which `ContextWindowManager` and the forced
compaction both set) when an earlier step already dropped it. A turn that stays has no
summary to carry its reasoning and gets none: its thinking is dropped and nothing is added
to the conversation for it. Every summary prompt carries
`LLMContextCompactor.KEEP_REFERENCES`: keep the reference of each artifact the summary
relies on, and say with each one what the artifact is and how it was obtained. After each level
`ContextWindowManager` calls `ConversationContext.releaseUnnamedArtifacts`, which rebuilds
the registry from the references the conversation's text still names
(`ArtifactRegistry.retain`).

## Every summary is a real LLM call

`CompactionJob` is an `AbstractModelDependentTool<Void, CompactionResult>`, the base every
exchange with a model in the runtime is built on: resolved through the picker at the
compactor's grade (`Grade.SMALL` unless the constructor says otherwise) at `Depth.STANDARD`
with a `STANDARD` answer declared, reserved, admitted and recorded like any other call, a
`UTILITY` job (the runtime's own work, never a tool a model called) with a 6-minute hung-call
ceiling. It wires its one
conversation once and re-wires a fresh binding per attempt, so the client's truncation
escalation and the correction turns reach a re-run. `CompactionResult` is the typed answer:
one required `summary` field. An answer that does not parse into that object, or parses
without the field, goes back to the model as a correction turn under `ResponseCorrection`'s
budget and fails the summary past it; a summary that parses but is blank is refused by
`requireSummary`. Either way prose outside the shape never replaces content, and a model
that cannot produce the shape fails the summary, which the level's failure rule then decides.

Every `CompactionJob` is built by `LLMContextCompactor.newJob`, which hands it the window
the compactor was given with `setDeclaredWindow`; the job sets it on its binding
(`ModelBinding.setContextWindow`), and a compactor given none declares none.
`ContextWindowManager.newCompactor` gives `effectiveLimit()`, and
`AbstractThinker.forceCompaction` gives the same number for its thinker.

## The summary of the whole history is the conversation's own model's

`ensureFits` takes `ConversationContext.copy()` of the conversation before it removes the
artifacts, and hands it to the compactor with the manager's model
(`LLMContextCompactor.setOwnModel`). The copy renders exactly as the conversation did, head,
tools, turns and handlers, and shares nothing a compaction rewrites: outgoing turns are
copied, the registry is a second one holding the same artifacts.

At AGGRESSIVE and MAXIMUM, `compactWholeHistory` asks `summarizeByOwnModel` first. It copies
the kept conversation again, so MAXIMUM can ask again after AGGRESSIVE, adds
`OWN_MODEL_SUMMARY_REQUEST` to the turn about to be sent, sets
`StringResponseHandler.instance` as its handler, clears the turn's requested output and
declares a `STANDARD` answer. The request fits when its estimated input plus
`outputReserve` for the model is within `getMaxContextTokens()`; one that does not fit is
not sent, and the summary is written by `summarize` at the compactor's grade, as it is when
no own model was given. A request that fits runs as an `OwnModelSummaryJob`: an
`AbstractModelDependentTool<Void, String>` pinned to the model, a `UTILITY` job with the
same 6-minute ceiling, at the depth the conversation declares. The conversation still
declares its tools, so an answer that calls one is refused as no summary, and so is a blank
answer; the level's failure rule then decides, and no second model is asked. The anchor's
own summary stays a `CompactionJob`.

A forced compaction sets no own model: the conversation it compacts was just refused as too
large for that model.

### Asked for a round early

`AbstractThinker.performCompactionLoop` asks `wholeHistorySummaryExpected` of the
conversation it is about to send: the history is over `historyLimit`, and `plan`, the
decision the compaction itself acts on, is AGGRESSIVE. The plan is made of the conversation
as the next compaction will find it: its declarations moved to the head, without the
artifacts it shows, and with a reply after it, so its last exchange counts among those that
may be summarized.

When that holds, `AbstractThinker.answered` makes the request before it submits the call
(`SummaryAhead.requestFor`), while the conversation is the thinker's alone. The request is
`LLMContextCompactor.summaryAheadRequest`: a copy of the conversation, whose last turn keeps
its handler and so renders its reply instructions as the call sends them, then one message
with `SUMMARY_AHEAD_REQUEST`, marked `Cacheability.NEVER`. `CacheBreakpointPlacement`
chooses nothing on or after a `NEVER` turn, so the request carries the breakpoints the call
carries and stores no prefix of its own. The artifacts the conversation shows are written
into it before the copy (`ConversationContext.keepShownArtifacts`): the note that shows a
turn's artifacts carries the moment it was written, and a copy taken before the call's
render would write a second note, at which the request would stop matching the call.

`answered` then submits the call and hands it to `SummaryAhead.askWhile`, which waits on
the call's future until `SummaryAhead.DELAY` has passed since the call started
(`JobSnapshot.getStartedAt`), and returns without asking when the call is answered or fails
first. The request runs as an `OwnModelSummaryJob`.

`SummaryAhead.covers` holds for a conversation with exactly one more turn of the model than
the one sent. `ensureFits` then skips LIGHT and the summaries of exchanges, and
`summarizeByOwnModel` returns `SummaryAhead.summaryFor`, waiting for a request still
running. A failed or blank summary is logged and `summarizeByOwnModel` asks as before. The
thinker drops the summary after the compaction, when the next round needs none, and when
its run ends; `drop` cancels a request still running.

## Classes

| Class | Role |
|-------|------|
| `ContextWindowManager` | The two numbers, `effectiveLimit`, the room of the history and the aim, and `ensureFits`, which decides each step on a fresh estimate |
| `ContextCompactor` | The compaction strategy interface: in-place, level-driven |
| `LLMContextCompactor` | The shipped compactor: exchanges, the pairing check, age weighting, parallel jobs |
| `CompactionLevel` | LIGHT / MODERATE / AGGRESSIVE / MAXIMUM |
| `CompactionJob` | One summary as a model-dependent tool, corrected like any typed answer |
| `CompactionResult` | The LLM's typed answer |
| `OwnModelSummaryJob` | The summary of the whole history, asked of the conversation's own model |
| `SummaryAhead` | That summary asked for while the model answers, a round before the compaction that needs it |

Related packages: [conversation](../PACKAGE.md) (the messages being compacted, the
`compactable` flags, `ContextOverflowException`), [tokens](../../tokens/PACKAGE.md) (the
estimate the trigger and the fit check read, and `ModelText`), [schema](../../schema/PACKAGE.md)
(the `Summarizer` strategies that field-level summarization uses - a separate concern
from message-history compaction).

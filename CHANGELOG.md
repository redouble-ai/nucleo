# Changelog

Every release of Nucleo, newest first. Released artifacts are on Maven Central under the
group `ai.redouble`; a published version is never changed in place.

## Unreleased

- **A compaction now decides which level it needs before it asks for any summary.** It used
  to run `LIGHT`, measure, summarize the oldest exchanges, measure, and go on to
  `AGGRESSIVE` when the aim was still not reached. It now counts what each level would
  leave (`ContextWindowManager.plan`), a summary not yet written as 1,000 tokens
  (`SUMMARY_TOKENS`) and a summary an earlier compaction wrote at its own size, and runs the
  mildest level expected to bring the history before the newest exchange to the aim: `LIGHT`
  alone, or `LIGHT` and a summary of each of the oldest exchanges as far as the aim needs,
  or `AGGRESSIVE` at once. What the level leaves is accepted unless a compaction would be
  started for it again. `LIGHT` now leaves a tool result under 2,000 tokens
  (`SUMMARIZED_FROM`) as the tool returned it, where the line used to be 1,000. On four
  recorded runs of 39 to 200 calls the summaries asked for fell from 98, 460, 1,226 and
  1,692 to 90, 127, 595 and 938, and the summaries of a whole history from 0, 1, 1 and 2 to
  0, 0, 0 and 1. The summary asked for ahead (`SummaryAhead`) is now asked exactly when that
  plan, made for the conversation with an empty reply added, is `AGGRESSIVE`. Breaking:
  `ContextCompactor.summarizeOldestExchanges(ConversationContext, int)` is replaced by
  `summarizeExchanges(ConversationContext, List<Integer>)`, which is given the place of the
  model's turn that opens each exchange to summarize; an implementation of the interface
  provides it in place of the other.
- **The results a model has not read yet no longer start a compaction.** A compaction
  started when the whole history, the newest tool results included, was over the comfort
  window by more than the conversation's average round, a figure kept per conversation and
  never taken as less than a tenth of the window. It now starts when the history before the
  newest exchange is over the comfort window (`ContextWindowManager.needsCompaction`): the
  newest results are sent as they are and shortened at the next call, when they are history.
  Whether the next call compacts is therefore known when a conversation is sent, and a
  summary asked for ahead (`SummaryAhead`) is asked only for a compaction that comes.
  `MAXIMUM`, which summarizes the newest exchange, now runs only for a request over the
  model's hard context times the trigger. The aim stays a fifth of the comfort window.
  Breaking: `ConversationContext.measuredBeforeCall`, `measuredAfterCompaction` and
  `averageRoundTokens` are removed, as nothing reads an average round any more; a caller
  drops the calls.
- **The summary of a whole history is now written while the model answers.** A compaction
  that replaces the history with one summary (`AGGRESSIVE`) asked for it at the start of the
  round that needed it, after the milder steps had run and not reached the aim, and the run
  waited for all of it. A thinker now sees that compaction a round ahead
  (`ContextWindowManager.wholeHistorySummaryExpected`) and asks the conversation's model for
  the summary two seconds after it sent the conversation (`SummaryAhead`). The request is
  the conversation as sent with one message added, so a provider's cache serves it. At the
  next round the summary is in place and the milder steps do not run. A summary that is not
  needed is dropped, and a failed one leaves the compaction as it was. A thinker asks unless
  it is told not to, by `setSummaryAhead(false)` on the thinker or on its
  `ThinkerDeclaration`.
- **A large tool result no longer makes a compaction summarize the whole history.** The aim
  of a compaction was compared with the whole history, the newest exchange included, which
  no step before `MAXIMUM` shortens. When that exchange was larger than the aim by itself,
  no step could reach the aim, and every such compaction went on to `AGGRESSIVE` and made
  one summary of the earlier history, replacing the summaries `LIGHT` had just written. The
  aim (`ContextWindowManager.aim`) is now for the history before the newest exchange, a
  fifth of the comfort window, and a compaction ends at the mildest step that reaches it
  and leaves the whole where no compaction would be started
  ([#103](https://github.com/redouble-ai/nucleo/issues/103)).
- **A long chat can now be compacted to fit.** What a person said used to be kept word for
  word at every level of compaction, so a chat grew until its questions alone exceeded the
  model's context and the call was refused with `ContextOverflowException`.
  `ConversationContext.addUtterance` now marks a person's words `CompactFrom.MAXIMUM`
  (`ConversationContext.OF_AN_UTTERANCE`): they stay word for word through `LIGHT`,
  `MODERATE` and `AGGRESSIVE`, and `MAXIMUM` writes them into the one summary of the
  history. A conversation stored before this change loads with the same mark. An
  application that wants a message kept at every level marks it `CompactFrom.NEVER`
  ([#102](https://github.com/redouble-ai/nucleo/issues/102)).
- **A message now says from which level of compaction it may be shortened.** The yes or no
  a message carried is replaced by a mark, `CompactFrom`, that names the first level allowed
  to shorten it: `LIGHT` (the mark of a message nobody marked), `MODERATE`, `AGGRESSIVE`,
  `MAXIMUM` or `NEVER`. A level before the mark sends the message word for word, and an
  exchange is shortened at the latest mark among its messages. What was compacted before is
  compacted the same way now: a message that was marked "no" is `NEVER`, and a conversation
  stored before this change loads with the marks its messages had. Breaking:
  `Message.isCompactable()` and `Message.setCompactable(boolean)` are removed; call
  `getCompactFrom()` and `setCompactFrom(CompactFrom)`, with `CompactFrom.NEVER` where the
  code said `setCompactable(false)`. `ConversationContext.setCompactable` is unchanged.
- **A conversation that moves to another model no longer carries the first model's
  thinking.** A thinking block is signed or encrypted for the model that produced it, and
  another model refused the request that carried it, so a job moved to another model failed
  on its first call there. `ModelBinding.resolve` now drops the thinking when the entry that
  served the conversation last is another model; the same model on another endpoint keeps it.
- **A job is no longer served by a weaker model than it declared unless the deployment says
  so.** `ModelSettings.fallbackToWeaker` (`nucleo.model.fallback-to-weaker`) is now off by
  default. A request with nothing callable at its grade or above used to run on the nearest
  grade below with a warning in the log, so a missing credential showed as answers of lower
  quality with nothing in them to say why. It is now refused with a `ModelResolutionError`
  that names what to provide. A request declaring `Grade.CEILING` is served from the
  strongest entry downward as before. Breaking: a deployment that relies on the weaker
  model, one small model serving every grade for example, sets the property to `true`
  ([#100](https://github.com/redouble-ai/nucleo/issues/100)).
- **A ping the provider answers with an overload is now classified as busy.**
  `CatalogPing.classify` used to report an `OverloadRetryException` as `AVAILABILITY`, the
  classification of a model that is down, so an overloaded ping counted toward turning a
  healthy model off. It is now `THROTTLE`, as a rate limit is.
- **A probe can now record an entry it did not ping because the deployment cannot call it.**
  `ProbeOutcome.Status.NOT_CALLABLE` stands beside `EXCLUDED`: neither a success nor a
  failure, with what is missing in the outcome's error message. A picker counts it toward
  nothing. Breaking: a `switch` over `ProbeOutcome.Status` that names every value needs an
  arm for it.
- **A tool or a skill can now depend on other tools and skills.** `@Requires` and
  `@Suggests` on a tool class, and `requires` and `suggests` in a `SKILL.md`, name them. A
  required dependency is held from the first turn wherever its dependent is offered, and a
  suggested one joins what the model may pull in. A dependency grants nothing: it passes the
  admission a declaration would. A tool or skill whose required dependency is refused or
  missing is not available, and the model that asks for it or calls it is told which
  dependency and why. Tools and skills now share one name space under the new `Capability`
  interface, and a tool's description is now a `Prompt` the prompt guardrails check.
  Breaking: `ToolProvider.description()` returns a `Prompt`, so a caller that wants the
  text reads `Capability.descriptionText(provider)`; `Skill.suggestedTools()` gave way to
  `Skill.dependencies()`, where `allowed-tools` is read as suggested; a tool without a
  description, which used to be described as `Tool: <name>`, is now refused; a tool and a
  skill can no longer share a name
  ([#99](https://github.com/redouble-ai/nucleo/issues/99)).
- **A compaction that makes one summary of the history now releases the tools and skills
  the model took from its catalogs.** A tool activated with `request_tools` and a skill
  admitted with `request_skill` used to be sent with every call until the run ended, and
  such a tool's definition is often several times the size of a tool the thinker starts
  with. After `AGGRESSIVE` and after `MAXIMUM`, each of these tools now leaves the thinker
  and the tool definitions, and each of these skills leaves the conversation, when its
  catalog still offers it and admission grants it again at that moment; a tool also stays
  while a message the compaction kept holds a call to it. The turn sent next carries a
  note that names each released tool and skill with its description, and `request_tools`
  and `request_skill` bring them back. A tool or skill the thinker starts with, or that
  its code adds, is never released. Breaking: a tool declared to a `ConversationContext`
  could never be removed, and `ConversationContext.releaseTools` now removes one
  ([#101](https://github.com/redouble-ai/nucleo/issues/101)).
- **The comfort window is now a measure of the history, and a compaction moves late tools,
  skills and reply formats to the start of the request.** A compaction used to start, and
  aim, by the size of the whole request, so an agent with a long system prompt or many
  tools had that much less room and was compacted that much more often; with a fixed part
  over half the window its aim could not be reached at all. It now starts when the turns of
  the conversation are over the comfort window by more than one average round, and aims at
  the turns alone; where the model's context window leaves the turns less room than the
  comfort window, that room is the measure. The model's context window applies to the
  whole request as before. A tool declared after the first call, a skill admitted after it
  and a reply format first asked for after it used to stay in the turn they were written
  into, and were written again at the end of the conversation each time a summary replaced
  that turn. A compaction now moves them into the system prompt and the tool definitions
  (`ConversationContext.moveDeclarationsToHead`), where they stay; what is declared after
  it goes into the turn being sent, as before. Breaking: `ContextWindowManager.aim` takes
  the estimate as well as the conversation
  ([#98](https://github.com/redouble-ai/nucleo/issues/98)).
- **The JSON a model reads of an object is now compact.** A tool's result and an artifact
  shown with its fields used to be indented, one field per line, and the line breaks and
  indentation were counted as tokens on every call that carried them: 18.8% of the tokens
  of the tool results in 650 recorded steps. They are now written with no line break or
  indentation between fields. The value of a text field is written as it was, its own line
  breaks included. `SchemaSettings.indentModelJson` (`nucleo.schema.indent-model-json`)
  set to `true` brings the indentation back. A test that compared the text of
  `NucleoJsonSerializer.writeSummarized` or `writeSummarizedWithRefs` with an indented
  literal now fails; compare with the compact text, or parse both
  ([#97](https://github.com/redouble-ai/nucleo/issues/97)).
- **Fixed: a `LIGHT` compaction no longer asks for summaries that free nothing.** A tool
  result of 1,000 tokens or fewer, the size a summary is counted as, now stays as the tool
  returned it; it used to cost a call to a model and come back about as long. The request
  for the summary of one result now shows the one call that asked for it, with the text and
  the reasoning of its turn; it used to repeat every call of the turn, so a turn of eight
  calls sent its eight calls eight times
  ([#96](https://github.com/redouble-ai/nucleo/issues/96)).
- **A compaction now runs only when it can leave the conversation room for several calls.**
  It used to start as soon as the conversation passed the trigger and stop at the first
  level that brought it back under, however little room was left, so a long run was
  compacted on every second call. It is now measured in the conversation's own rounds: it
  starts when the conversation is over the comfort window by more than one average round,
  and aims to leave the history before the newest exchange at a fifth of the comfort window.
  `LIGHT` runs first; the oldest exchanges
  then become one summary each, only as many as the aim needs, sized before any summary is
  asked for; and `AGGRESSIVE` follows when that is not enough. On four recorded runs of 44
  to 200 calls the compactions fell from 11, 29, 61 and 98 to 7, 13, 36 and 48. Requests
  now reach one average round above the comfort window, and the compaction trigger applies
  to the model's own context window alone. Breaking: `ContextCompactor` gains
  a method that summarizes exchanges, `summarizeExchanges` in its final form, which an
  implementation of the interface has to provide; `ContextWindowManager.needsCompaction` answers by the new rule
  ([#89](https://github.com/redouble-ai/nucleo/issues/89)).
- **`AGGRESSIVE` now leaves the newest exchange as it is, and `MAXIMUM` is the one level
  that summarizes it.** `AGGRESSIVE` used to replace the results of the model's latest tool
  calls by a summary before the model had read them, and `MAXIMUM` did the same as
  `AGGRESSIVE`. A compaction now reaches `MAXIMUM` only when the conversation is still more
  than one average round over the comfort window after `AGGRESSIVE`. The compaction forced
  by a request that did not fit the model runs `MAXIMUM`, so a summary that fails there
  fails the call where it used to leave the conversation as it was. Breaking: a caller of
  `ContextCompactor.compact` at `AGGRESSIVE` that relied on the newest exchange being
  summarized passes `MAXIMUM`.
- **Fixed: a compaction no longer hides from the model the artifacts its latest tool calls
  returned.** A compaction used to begin by removing the artifacts every message showed,
  the results the model had not read yet included, so the model was sent bare references
  and had to call `read_artifacts` to see what its tools had just found. It now removes the
  artifacts shown before the model's latest turn
  (`ConversationContext.removeShownArtifactsBeforeNewestExchange()`, new), and those of the
  newest results only before `MAXIMUM`, the one level that summarizes them
  ([#95](https://github.com/redouble-ai/nucleo/issues/95)).
- **A compaction summary is now asked to say what each artifact it keeps is.** A summary
  could keep a reference such as `«artifact:link:cite~a1b2c3»` and drop the words that said
  what was searched for and found, leaving the model a type and an id. Every summary
  prompt now asks, with each kept reference, for a few words on what the artifact is and
  how it was obtained
  ([#94](https://github.com/redouble-ai/nucleo/issues/94)).
- **Fixed: a final answer that cannot be read is no longer dropped without telling the
  model.** A reply that did not state `final_answer` was read as `final_answer: false`, so a
  final answer whose JSON object closed before its last field was answered with a request to
  call a tool, and the model, believing it had answered, could repeat it until the turn limit.
  A reply that stated `final_answer: true` with no answer ended the run without one. Both are
  now put to the model as a correction naming what was missing, within the budget of every
  correction of a reply, and its next readable reply is accepted. With no tool call, text that
  cannot be parsed now goes to the correction as well when a thinking block stands beside it;
  before, it was filed as reasoning. Breaking: `ThinkingResponse.isFinalAnswer()` is now
  `getFinalAnswer()`, returning a `Boolean` that is null when the reply did not say, and
  `setFinalAnswer` takes a `Boolean`
  ([#93](https://github.com/redouble-ai/nucleo/issues/93)).

- **A compaction now asks for a stored prefix that ends on what it wrote.** The last
  message a compaction writes ahead of the exchange being answered states
  `Cacheability.PREFERRED`, so on a provider that takes cache breakpoints the compacted
  part of the conversation is read from the cache by later requests even when the turns
  after it change. Before, a summary stated nothing and the only moving breakpoint was the
  one at the end of the conversation
  ([#92](https://github.com/redouble-ai/nucleo/issues/92)).

- **Fixed: the discovery no longer adds a shipped model a second time when the deployment's
  file names it under an id of its own.** A shipped entry was matched to the file by id alone,
  so a file whose entry for the same wire id on the same provider key had another id gained
  the shipped entry beside it on every run. The file's entry is now the model's entry and
  the shipped one is left out
  ([#91](https://github.com/redouble-ai/nucleo/issues/91)).
- **The shipped catalogs now carry the newest model of each family.** Added beside the
  entries already shipped: `claude-fable-5-2-direct`, `claude-opus-5-6-direct`,
  `claude-sonnet-5-6-direct` and `claude-haiku-5-5-direct` on Anthropic's API, the same four
  on Bedrock (`claude-fable-5-2-bedrock`, `claude-opus-5-6-bedrock`,
  `claude-sonnet-5-6-bedrock`, `claude-haiku-5-5-bedrock`), and `gpt-6.3-astra`,
  `gpt-6.2-sol`, `gpt-6.1-terra` and `gpt-6-luna` on OpenAI. Fable 5.2 and Opus 5.6 are
  marked `requires_lax`: their providers serve them only with data retention.

- **Fixed: the estimate of a conversation on OpenAI's own endpoints no longer counts a tool
  definition at the whole of its JSON.** OpenAI rewrites the definitions into a shorter form
  before a model reads them and bills that, so a request that is a quarter tool definitions
  was estimated about 6% high. A definition is now counted at
  `OpenAIContextEstimator.TOOL_DEFINITION_BILLED_SHARE`, 0.77 of its text form; an
  OpenAI-compatible endpoint counts it whole as before. Breaking: the constructor of
  `OpenAIContextEstimator` takes that share as a second argument, and
  `AbstractContextEstimator` has the new overridable `countToolDefinition`
  ([#90](https://github.com/redouble-ai/nucleo/issues/90)).

- **A chat's exchange can now start with a block of any kind that comes from outside the
  conversation:** `ReactiveThinker.addMessage(ContentBlock)` takes a note no person typed
  (`InfoBlock`), an image, a file, text, JSON or an object, beside `addMessage(String)` for a
  person's words. The block keeps its type in the stored conversation, is kept verbatim through
  compaction, and is the point an abnormal end rolls back to. A block only the conversation
  writes, such as a tool result, is refused with `IllegalArgumentException`. Breaking: a
  subclass that overrides `processMessage` now receives the message as a `ContentBlock`
  ([#84](https://github.com/redouble-ai/nucleo/issues/84)).

- **Fixed: the estimate of a conversation on an OpenAI reasoning model no longer counts an
  encrypted reasoning item as text.** A reasoning item the Responses API returned is sent
  back on every later call, and `OpenAIContextEstimator` ran its encrypted content through
  the encoding, which gave it up to twenty times what OpenAI bills, so an agent that reasons
  between tool calls was estimated up to four times high and compacted early. The item is
  now counted by its length, at `OpenAIContextEstimator.REASONING_ITEM_CHARS_PER_TOKEN`, the
  characters OpenAI bills as one token
  ([#86](https://github.com/redouble-ai/nucleo/issues/86)).

- **An artifact reference is now written only in ASCII letters, digits and underscores, with
  `:` between an alias's segments and `-` between an id's**, so it stands in a markdown link,
  an address or a file name as it is. `nucleo-processor` refuses any other `@TypeAlias` at
  compile time and `TypeAliasRegistry` at registration; an artifact whose reference the
  application set is refused when registered; only a well-formed reference is read in text.
  Breaking: an alias with a hyphen no longer starts. Rename it with underscores
  ([#83](https://github.com/redouble-ai/nucleo/issues/83)).
- **Fixed: the estimate of a conversation on a Claude model from Opus 4.7 on no longer runs
  about a third under what Anthropic bills.** One density, 1.10 over `cl100k_base`, served
  every Claude model, and Anthropic introduced a denser tokenizer with Claude Opus 4.7. The
  density is now the catalog entry's `token_density`, and 1.50 when the entry states none, on
  the Anthropic providers and for Claude on Bedrock Converse. The thinking of earlier turns,
  which Anthropic bills as input, is now counted on every assistant turn, except on an entry
  that declares `strips_earlier_thinking`, where it is counted on the newest turn only. The
  shipped Claude Haiku 4.5 entries state both. Breaking: `AnthropicContextEstimator.INSTANCE`,
  `AnthropicContextEstimator.COUNTER` and `BedrockContextEstimator.CLAUDE_COUNTER` are
  removed; use `AnthropicContextEstimator.forSpec`, `AnthropicTokenCounter.forSpec` and
  `BedrockClaudeTokenCounter.forSpec`. The no-argument constructors of
  `AnthropicTokenCounter`, `BedrockClaudeTokenCounter` and `AnthropicContextEstimator` are
  replaced by ones that take the density, a counter and whether earlier thinking is stripped
  for the estimator. `ModelSpec` has the two new methods `getTokenDensity()` and
  `stripsEarlierThinking()`, which an implementation of the interface must provide. A catalog
  entry of a Claude model before Opus 4.7 should state `"token_density": 1.1`, and one of
  Claude Haiku 4.5 also `"strips_earlier_thinking": true`
  ([#85](https://github.com/redouble-ai/nucleo/issues/85)).
- **Fixed: a conversation that was compacted is no longer refused by a Claude model that
  checks its thinking.** Claude Sonnet 5.6, Opus 5.6 and Fable 5.2 answer 400, "bound to a
  different conversation", when a thinking block comes back after content that has changed
  since the model produced it, and a compaction changes that content. A compaction that
  changes a conversation now drops the model's thinking from every turn it keeps, at every
  level and for every provider; what the turns say and the tools they called stay as they
  were. `ConversationContext.dropThinking()` is the new method that does it. Every
  summary that replaces a turn is now shown the text of that turn's thinking (the new
  `IncomingMessage.thinkingText()`) as one more part of the turn, and decides for itself
  what of it to keep. A turn that is kept keeps none of its thinking as text: Claude Sonnet
  5.6 refuses, with `reasoning_extraction`, a request that carries it.
  `LLMContextCompactor.setUncompacted(ConversationContext)` is new.
- **Fixed: the summary of a tool result at `LIGHT` is now shown the reasoning of the
  call's turn.** It used to be written from the call and its result alone, and the
  thinking was then dropped unread. A turn a compaction keeps now continues without its
  thinking and nothing is written in its place.
- **Fixed: a `LIGHT` compaction no longer summarizes again a tool result an earlier
  compaction summarized.** Each compaction used to ask for one summary per tool result the
  conversation had ever held, 22, 45 and 69 requests over three compactions of one run;
  it now asks only for the results added since, 23, 24 and 22 on the same run.
  `ToolResultBlock` has the new component `summarized`, stored with the conversation; the
  constructor of three arguments stays for a result as its tool returned it
  ([#87](https://github.com/redouble-ai/nucleo/issues/87)).
- **Fixed: a compaction summary is no longer written from cut text, and no longer fails
  because what it reads is large.** The summary of a whole history used to read the first
  500 characters of each message whenever the conversation's own model could not write it,
  and a request larger than its model's window failed, which after a context overflow ended
  the run. Every request a compaction sends now fits the model that serves it, and nothing
  it summarizes is cut: what is too large for one request is read in several, each with
  the summary of the parts before it, sized by that model's context window and its own
  estimate. A compaction whose requests fit makes the same calls as before. The splitting
  of a text by a model's tokenizer is now the public `TextSplitter`.
- **Fixed: an agent on a Claude model that checks its thinking is no longer refused on the
  call after it admits a skill.** Every provider wrote all admitted skills into the system
  prompt on every call, so a skill admitted in the middle of a conversation changed the
  system prompt, and Claude Sonnet 5.6, Opus 5.6 and Fable 5.2 answered 400, "bound to a
  different conversation". A skill admitted after the first call is now a `SkillBlock` of
  the turn it was admitted in, on every provider, and the system prompt keeps the skills it
  was first sent with (the new `ConversationContext.getSystemSkills()`). The two Anthropic
  providers send that block as a system message after its turn for a model whose entry says
  `supports_conversation_system_messages`, and every other client sends it as text of the
  turn. A stored conversation now restores a `SkillBlock` in its turn, and a skill whose
  turn a compaction replaced is carried by the next turn. Breaking: a provider client
  written outside Nucleo that builds its system prompt from
  `ConversationContext.getLoadedSkills()` reads `getSystemSkills()` instead and encodes
  the `SkillBlock` of a turn.
- **Fixed: a model found by a discovery is no longer held to the limits its entry was
  first proposed with until the process restarts.** `Models.reload()` now gives every rate
  limiter that exists the `tpm` and `rpm` of its model's entry in the new catalog, in
  place, so a call the account's quota admits is admitted in the process that ran the
  discovery.
- **Fixed: a conversation on a Claude model that checks its thinking is no longer refused
  on a turn that asks for a reply format no earlier turn asked for.** The definition of
  every format was written into the system prompt, so a format first asked for after the
  first call changed it. Its definition is now written into the turn that asks for it, as
  the new `ContentBlocks.ReplyFormatBlock`, on every provider, and the system prompt keeps
  the definitions of the formats asked for by the first call. Breaking: code that switches
  over the sealed `ContentBlocks.ContentBlock` has the new type to cover.
- **Fixed: a tool declared after the first call of a conversation that had no tool is no
  longer refused with "All tools cannot be deferred".** For a model whose entry says
  `supports_conversation_system_messages`, the Anthropic providers sent such a tool
  withheld with a tool addition, and the API refuses a request all of whose tools are
  withheld. Such a conversation is now sent its tools in the `tools` parameter.
- **The catalog discovery now measures whether a model takes a system message between the
  turns**, and writes `supports_conversation_system_messages` from the answer. Every open
  chat entry of an Anthropic provider, new or already in the deployment's file, is sent
  one in an exchange of two short calls; a model that answers gets the field, one the
  provider refuses loses it, and the report's new `SYSTEM MESSAGES BETWEEN THE TURNS` block
  lists each change and each entry it could not check. A catalog written before the field
  existed gets it at its next discovery run. `ClientProvider.sendsConversationSystemMessages()`
  is the new method by which a provider says its client sends such a message, and
  `CatalogDiscovery.Result` has the new component `conversationSystemMessages`. Breaking:
  code that constructs a `CatalogDiscovery.Result` passes the new list. The shipped entries
  of Claude Opus 5 on Bedrock now carry the field, as measured.
- **A catalog entry now says whether its model takes a system message between the turns of
  a conversation**, with `supports_conversation_system_messages`
  (`ModelSpec.supportsConversationSystemMessages()`). For a model that says so, the two
  Anthropic providers now add a tool declared after the first call inside the conversation:
  the definition stands withheld in the `tools` parameter and a system message after the
  turn of its declaration offers it, so the tools sent before stay as they were. Claude
  Sonnet 5.6, Opus 5.6 and Fable 5.2 refuse a call whose `tools` differ from those their
  thinking was produced under, and an entry with the field is no longer refused there. An
  entry without the field is sent the tool as before. Breaking: a class that implements
  `ModelSpec` itself, instead of extending `AbstractModelSpec`, has the new method to
  implement.
- Security: the BOM now pins `io.projectreactor:reactor-core` 3.8.10, past two published
  advisories (CVE-2026-47857, CVE-2026-47863) that 3.8.0 to 3.8.6 are open to. Nucleo's own
  use of Reactor, in the MCP transport, calls neither operator the advisories name
  (`Flux.windowTimeout`, `Flux.bufferTimeout`); an application that imports the BOM got
  3.8.3 for everything in it that runs on Reactor, and takes the fix with this release.

## 0.1.7 (2026-12-22)

- **A tool says whether what it changes can be undone.** `@Impact` declares one of three
  values of `ToolImpact`, `READ_ONLY`, `REVERSIBLE` or `IRREVERSIBLE`, and a thinker
  constructed with a `ToolImpact` is offered and may call only the tools at or below it, so
  an agent can be bound to the tools whose changes can be undone. The model reads the impact
  in the tag after a tool's description, and a tool served over MCP publishes it as
  `readOnlyHint` and `destructiveHint`. A tool that declares nothing is held to be
  irreversible, is named once in a warning, and reads `impact unspecified` to the model.
  `@ReadOnly`, `ToolProvider.readOnly()` and `ReadOnlyScope` are deprecated and read as
  before until 1.0. Breaking: `ReadOnlyPalette` is now `ImpactPalette`; its
  `sweep(ToolRegistry, String)` is now `sweep(ToolRegistry, ToolImpact, String)` and its
  `requireReadOnly(ToolRegistry, String, String)` is now
  `require(ToolRegistry, String, ToolImpact, String)`
  ([#82](https://github.com/redouble-ai/nucleo/issues/82)).
- **A sub-agent holds at most its parent's tools.** It starts with the tools its parent holds,
  without the clock, the artifact tools or `sub_thinker` where the parent gave them up, and
  adds from the catalog only what its parent would be granted and it is granted itself: a
  rule registered with `ToolHub.registerAdmission` or `registerSkillAdmission` for a thinker
  class now holds for that thinker's sub-agents, where before the sub-agent was granted what
  its parent was refused. Such a rule's guardrail may run from several threads at once, and a
  rule whose guardrail cannot be built refuses the grant instead of failing the turn.
- **A tool input field with two capitals in a row reaches the tool.** A field such as
  `eventAId` or `sourceURL` is named in the schema exactly as the call is read back
  (`event_aid`, `source_url`), so the value the model sends always arrives; before, it was
  dropped and a required field refused every call
  ([#60](https://github.com/redouble-ai/nucleo/issues/60)).
- **Every thinker can ask what time it is.** `get_current_time` is on every thinker's palette
  with the artifact tools, and no longer has to be declared; a thinker that should not have it
  takes it off with `toolRegistry.unregister(CurrentTimeTool.class)`.
- **The demo has a concepts page**, on both of its hosts and on the models set up in its first
  step: scope, artifacts, exceptions, admission and the benchmark, each running. Admission is
  now a race: the same calls retried on a 429, and with their tokens reserved before they are
  sent. `nucleo-concepts-demo` still serves the page alone, on port 8081.
- **The Quarkus extension now builds a native image on Apache HttpClient 5.6 and later.** The
  substitution written for HttpClient 5.5 is gone, since the class it patched links without
  it, and the build workflow now compiles the demo's native image on every change
  ([#63](https://github.com/redouble-ai/nucleo/issues/63)).
- **A native image now discovers Claude on Bedrock.** An application that carries
  `nucleo-provider-bedrock` without the Anthropic add-on now gets Claude from the discovery as
  entries of `bedrock-converse`, reading images and whole documents. The model that writes an
  entry is now told the application's providers, and an entry that names one the application
  leaves out is written on a provider that listed the model and can call it
  ([#66](https://github.com/redouble-ai/nucleo/issues/66)).
- **The native demo now completes its first discovery.** The image now carries the query that
  orders the grades by a measured run
  ([#64](https://github.com/redouble-ai/nucleo/issues/64)).
- **The links of every artifact on Maven Central lead somewhere.** Each module's source link
  is this repository and its project link is `https://redouble.ai`; before, both ended in the
  module's name, which is no page.
- Security: the BOM now pins `org.apache.httpcomponents.client5:httpclient5` 5.7 past a published
  advisory (GHSA-72q8-9rgw-5g6j), with `httpcore5` and `httpcore5-h2` at 5.5.1, the version it
  is built on. Nucleo's own calls go through the classic client, which the advisory does not
  touch; an application that imports the BOM and uses the async client takes the fix with
  this release.

## 0.1.6 (2026-12-15)

- **A refusal never repeats the model's own wrong argument back to it.** The model reads what
  was refused and why; the value it sent, the identifier that names nothing, the scope a call
  claimed, goes to the log
  ([#58](https://github.com/redouble-ai/nucleo/issues/58)).

- **A concepts demo shows scope, artifacts, exceptions, admission and the benchmark running**
  on one page, on the models your own credentials reach: `nucleo-concepts-demo`, port 8081
  ([#59](https://github.com/redouble-ai/nucleo/issues/59)).

- **The artifacts shown after a tool's result or an object in a turn are a note.** They are
  kept in the turn as an `InfoBlock` with no text for a person, so an application that
  replays a stored conversation no longer shows them as a message the person sent. The model
  reads them in the note's `details`, an array of the artifacts each with its reference, in
  place of the `=== ARTIFACTS ===` text block; the objective still shows its artifacts under
  that header in the system text. `ContentProcessor.isArtifactsNote` tells such a note apart.
  A stored conversation saved before this keeps its text blocks, which a compaction no longer
  removes.

- **Any number of texts are embedded in as few provider calls as the model allows.**
  `EmbedCall.forTexts(parent, texts, purpose)` returns one job per call to the embeddings
  model, cut by what the catalog entry says one call carries (`max_inputs_per_call`,
  `max_tokens_per_call`); an entry that states neither is sent one text per call, as before
  ([#81](https://github.com/redouble-ai/nucleo/issues/81)).

- **An embeddings call reports the rate limits its endpoint states.** The response of a call
  through `OpenAICompatibleEmbeddingsClient` or `AzureOpenAIEmbeddingsClient` carries the
  endpoint's response headers under `getProviderHeaders()` and the limits they state under
  `getRateLimitInfo()`, and a discovery run writes those limits into the embeddings entry's
  `tpm` and `rpm`, as it does for a chat entry
  ([#53](https://github.com/redouble-ai/nucleo/issues/53)).

- **An example shows a scope that holds across agents.** In
  `ai.redouble.examples.workflowscope` a principal allowed to read every customer is kept to
  the one customer a reply is about, two agents below the binding.

- **A note the runtime adds to a user turn is a block of its own, `InfoBlock`.** It is
  stored under its own type, so an application that replays a stored conversation to a
  person no longer shows the note as a message that person sent. `ConversationContext.addInfo`
  adds one: text for the model, an optional text for a person, and a severity; it is stamped
  with the time it is added. The model is sent the note as a JSON object in its place in the
  turn, as text, so no provider client changes. `ReactiveThinker` writes its notes with it (a
  failed or cancelled exchange, the exhausted tool budget, the empty turn), and so does the
  correction sent back for a reply that does not parse. The legend of the schema notation
  and the announcement of tools declared after the first request are notes too, each with
  its structure as JSON: the legend's example, the names of the new tools. Changed wording
  the model reads: the notes of an unanswered message lose their "System note: " prefix, and
  the tools announcement reads "Additional tools are now available. Their definitions
  follow." A custom `ContentFormatter` or block encoder with a switch over every block type
  needs a case for `InfoBlock`; it is never handed one, since `ContentProcessor` lowers the
  block to text first.

- **A request declares the context window it needs, and the picker serves it from an entry
  that large.** `ModelBinding.setContextWindow(tokens)` passes over every smaller entry: the
  next of the grade's order serves, then the nearest grade above, never a weaker one, and a
  window nothing holds refuses the request with both sizes named. A custom picker's answer
  is held to the same window.
- **Compaction of a thinker with a large comfort window is written by a model that can
  read it.** Each summary declares the conversation's window, so a comfort window larger
  than the compaction grade's first entry no longer fails the summaries. The one summary of
  the whole history, at `AGGRESSIVE` and `MAXIMUM`, is written by the conversation's own
  model from the conversation at its full length, which a provider's prompt cache already
  holds; a conversation too large for that is summarized as before.
  `ConversationContext` gains `copy()`
  ([#79](https://github.com/redouble-ai/nucleo/issues/79)).
- **A call at `Depth.ULTRA_THOROUGH` reasons at the highest effort its model accepts.** A
  catalog entry states it as `top_effort` (`xhigh`, `max`), and every client that sends an
  effort word sends that one at the deepest depth; an entry that states none sends `high` as
  before. `ModelSpec` gains `getTopEffort()`
  ([#80](https://github.com/redouble-ai/nucleo/issues/80)).
- **Shutting the dispatcher down no longer drops events an observer was still working
  through.** `JobDispatcher.shutdown(timeoutMs)` waits for every observer to receive what was
  published before the call, however long its queue takes; the timeout bounds one event, so
  only a stuck observer is interrupted. The fixed five seconds per observer are gone, and
  `MessageBus` gains `stop(timeoutMs)`
  ([#57](https://github.com/redouble-ai/nucleo/issues/57)).
- **A rule registered on the hub decides a `request_tools` and a `request_skill`.** Its
  guardrail failed to start while the thinker ran, and the model was told of an internal
  error; a catalog tool called by name was not affected
  ([#56](https://github.com/redouble-ai/nucleo/issues/56)).
- **`request_tools` tells the model that a tool it already has needs no second request.** A
  conversation that continued on a new thinker spent a round asking again for tools it was
  shown as granted.
- **A tool result larger than the thinker's context window no longer ends the run.** The
  model reads a correctable `ToolResultTooLargeException` with the result's size and the
  window's in its place, and calls again for less
  ([#78](https://github.com/redouble-ai/nucleo/issues/78)).
- **A model calls a tool of its catalog by name.** A call to a catalog tool that was not
  requested first is admitted through the admission rules and runs, where it was answered
  "Unknown tool"; a conversation that continues on a new thinker keeps using its tools
  ([#55](https://github.com/redouble-ai/nucleo/issues/55)).
- **A read-only thinker asks for the read-only tools of its catalog.** It keeps
  `request_tools` and `find_tools`, which list and grant only tools marked read-only
  ([#54](https://github.com/redouble-ai/nucleo/issues/54)).

- **Breaking: a model is shown an artifact in the result that returned it.** The
  `=== ARTIFACT REGISTRY ===` turn that closed every request is gone. The tool results of a turn, and an
  object in a turn or in the objective, are followed by an `=== ARTIFACTS ===` section with
  the artifacts they refer to, in a text block of its own, so what was sent before never changes and a provider's prompt
  cache keeps it. The section is written into the conversation when its turn is first sent
  and saved with it, so an artifact that is returned again with other values is shown with
  them in the later result and the earlier result keeps what it showed. A reference a tool writes into a text of its own shows nothing. The new
  tool `read_artifacts`, in every thinker's palette, reads held artifacts whole by their
  references and refuses a reference that is not held. A conversation holds the artifacts
  its text names: after a compaction and before a save,
  `ConversationContext.releaseUnnamedArtifacts` keeps those with everything they contain and
  releases the rest, so a saved conversation no longer stores every artifact it ever
  touched. A compaction begins by removing the artifacts every message shows
  (`ConversationContext.removeShownArtifacts`) and summarizes only when the conversation is
  still too long without them; a summary is written from the references and keeps the ones
  it relies on. The artifacts a
  thinker is handed are listed in its objective (`ThinkerObjective.getArtifacts()`) and
  shown after it. A thinker whose own code put an artifact into its conversation's registry
  to have it shown must hand it over with `AbstractThinker.hand(artifact)`: an artifact
  that is only registered is held and shown nowhere. Removed:
  `PreparedConversation.registrySection()`, `ContextPart.ARTIFACT_REGISTRY`,
  `ContentProcessor.buildArtifactRegistrySection()`; `CompactionJob`'s constructor takes the
  conversation's `ArtifactRegistry`. A prompt of yours that points a model at the
  "ARTIFACT REGISTRY" section must name `=== ARTIFACTS ===` instead
  ([#77](https://github.com/redouble-ai/nucleo/issues/77)).
- The build writes the project version into `ai/redouble/nucleo/nucleo.properties` in
  `nucleo-core`, as the property `version`, so a process can say which Nucleo it runs
  whether its classes came from a released jar or from a build folder.
- A dispatcher has an identity and shows the jobs it holds. `JobDispatcher.getId()` is
  generated at start and shared with no other dispatcher; `getLiveJobs()` returns a snapshot
  of every job from its submission to its last event, and `isLive(jobId)` answers for one.
  An orchestrator idle between two messages now reads `IDLE` from `JobContext.getState()`,
  where it read `RUNNING`. `MessageBus.stop()` logs an error that names each observer it
  stopped with events still queued, and how many
  ([#52](https://github.com/redouble-ai/nucleo/issues/52)).
- `@LLMSummarizable` has a contract, and keeps it. The annotation is legal only on a field
  declared in a class that implements `Artifact`. A model is always shown such a field as
  the summary its annotation describes, whatever the type of the field: a text is
  summarized as it is, any other value as its JSON. And the model can always read the full
  value, with `get_artifact_field`. Before, a model could be shown the summary of a field
  it had no way to read in full, a field that was not text was sent whole, and a field
  that asked for a model's summary was often shown as its first few hundred characters.
  A field has one summary: the static phrase, else what the field's own summarizer
  returns, else the start of the text for content marked `llmSafe = false` or longer than
  200,000 characters, else a model's summary, written once by a summarization job when a
  conversation is sent to a model
  ([#51](https://github.com/redouble-ai/nucleo/issues/51)).
- A field can name the class that summarizes it. `@LLMSummarizable(summarizer = ...)` names
  a `FieldSummarizer<T>`, a new interface that `Summarizer` extends for text, for a value
  with a structure of its own: JSON, a stack trace, a list of identifiers. The serializer
  hands that class the field's value when it is longer than `threshold`, and the field is
  never sent to a model for its summary
  ([#76](https://github.com/redouble-ai/nucleo/issues/76)).
- No summarizer fails a call. When a field's summarizer or a summarization job fails, the
  failure is logged, the value is shown as its start for that call, and the next call asks
  again. A cancelled job asks for no further summary.
- A misplaced `@LLMSummarizable` is an error that names the field: at compile time, once
  the new `nucleo-processor` module is on the compiler's `annotationProcessorPaths`; in a
  Quarkus build; and when `JobDispatcher` starts, with a
  `SummarizableOutsideArtifactException`.
- A persisted conversation keeps every artifact whole and the summaries a model was shown.
  A snapshot used to store a prompt object as the model saw it, summarized, so a restored
  conversation had lost the value. `ConversationPersistenceSnapshot` stores each artifact
  with its full values, the summaries kept on it beside the registry, and a prompt object
  with its artifacts as references; a restored conversation asks for no summary again.
  `toJson()` and `fromJson(String)` are its stored form.
- `get_artifact_field` returns a field that is no text as its JSON, where it returned Java's
  `toString()`, and reads a value inside a field by a path (`data/results/0/title`).
  `search_artifact_content` searches the texts inside such fields and reports each match
  under that path. Neither reads a field marked `@LLMContextIgnore`, which the registry
  section no longer shows either.
- A thinker's answer can be an artifact. An answer class that extends
  `ArtifactThinkerOutput` is written by its model, with no reference of its own to fill in,
  and reaches the thinker that called it as one artifact together with the artifacts it
  holds and selected.
- `LiteratureAggregationOutput`, `EPOClaimsOutput` and `EPODescriptionOutput` are artifacts.
- Breaking: a class with an `@LLMSummarizable` field that is no artifact stops the
  dispatcher from starting; make the class an artifact (extend `AbstractArtifact` or
  `ArtifactThinkerOutput`, add a `@TypeAlias`) or remove the annotation.
- Breaking: `NucleoJsonSerializer.writeSummarized` and `writeSummarizedWithRefs` no longer
  take a `Summarizer`, and `ConversationContext.setSummarizer` and `getSummarizer` are
  gone; drop the argument and the calls.
- Breaking: `Artifact.getCachedSummary` and `cacheSummary` and the class `SummarizedField`
  are replaced by `Artifact.getSummaries()`, an `ArtifactSummaries`; a class that
  implements `Artifact` directly returns one, as `AbstractArtifact` does.
- Breaking: `ContentBlockSnapshot.fromBlock` and `toBlock`, and `MessageSnapshot.fromMessage`
  and `toMessage`, take the conversation's `ArtifactRegistry`. A store that serialized a
  `ConversationPersistenceSnapshot` itself calls `toJson()` and `fromJson`.
- Breaking: the schema keyword `x-nucleo-summarizable` and
  `NucleoSchemaKeywords.SUMMARIZABLE` are removed; a consumer of a served schema makes no
  summaries from it.

## 0.1.5 (2026-11-23)

- The demo's first discovery orders each grade by a measured run. A catalog a discovery had
  just written had no order, so every grade was served by its cheapest callable model, often
  one that cannot follow a reply format. The discovery that creates `models.json`, from the
  page's button or the `discover` command, now runs the demo's benchmark once on every
  callable model and writes each grade's order: the judge's best score first, the cheaper list
  price among scores within half a point of each other, and a newer version of a model above
  an older one. A model the catalog had no entry for, whose grade the discovery's classifying
  model guessed, stands behind the grade's familiar models, and a model that scored under half
  marks stands behind every model that did not. A model whose run failed is in no
  order. A discovery into a file that exists changes no order. The demo's
  `discover` command also writes its module's `models.json` when no file exists yet, where it
  used to stop and ask for `--out`. `NucleoSpringApplication.run` has an overload that takes
  the application's own command for the `discover` argument
  ([#75](https://github.com/redouble-ai/nucleo/issues/75)).
- A benchmark in a deployment whose strongest grade has no order chooses the model it measures
  against. The reference run of a `Grade.CEILING` job and the judge used to run on that
  grade's cheapest callable entry, the picker's choice for a grade with no order. They now
  run on the entry the new `Yardstick` ranks first: an Anthropic or OpenAI model before any
  other, the newest version of a model, then the dearer list price. When the reference run
  on that entry fails, the benchmark runs it on the next. A grade with an order is served as
  before, by the order's first callable entry. `ClientProvider.vendor(ModelSpec)` is new and
  says who made an entry's model; its default reads the vendor a Bedrock wire id names.
- A thinker on a model that writes its tool calls as text survives compaction and restore.
  Such a model has no tool channel, so its assistant turn held text and no `ToolUseBlock`,
  while each result was a `ToolResultBlock` under the id Nucleo gave the call. Compaction
  refused every such conversation ("Compaction left tool_result ... without its tool_use"),
  and a restore dropped its tool results. The thinker now records each of those calls on
  the assistant turn as a `ToolUseBlock` with the new component `fromText` set. The turn's
  text already holds the call, so that block is not sent to a model and counts no tokens.
  `ToolUseBlock` keeps its three-argument constructor, and a conversation of a model with a
  tool channel is unchanged
  ([#46](https://github.com/redouble-ai/nucleo/issues/46)).
- A tool, a type and a field are named and described the same way. `@LLMDescription` on a
  tool class is the tool's description, as it already is for a type and a field, and the new
  marker `@ReadOnly` declares a tool read-only. `@DisplayName` may now stand on a field, whose
  JSON Schema carries it as `title`. `@ToolDescription` is deprecated, for removal in 1.0: a
  tool that carries it is read as before, and a tool that carries both descriptions is
  described by `@LLMDescription`
  ([#45](https://github.com/redouble-ai/nucleo/issues/45)).
- What a tool tells the model can be changed without a release. A deployment sets an
  `AnnotationResolver` with `Annotations.setResolver`, and from then on the description of a
  tool, of a class or field of its input and output (`@LLMDescription`, `@LLMExample`), the
  display name of a tool or a field and a tool's weight are read from the deployment's store when
  it holds something under the annotation's key, `<class name>@<Annotation>` or
  `<class name>.<field>@<Annotation>`, and from the code otherwise. A stored override is the
  annotation's `value` as text and, apart from it, a JSON object of its other attributes. A
  store restates an annotation the code carries and cannot add one the code does not have,
  and whether a tool is read-only is never stored. A
  tool served over MCP carries the stored text. `Annotations.changed()` tells Nucleo the
  store changed, and `ClassToolProvider.annotationKeys()` lists what can be stored for a
  tool. With no resolver set nothing changes
  ([#44](https://github.com/redouble-ai/nucleo/issues/44)).
- A thinker finds the right tool in a catalog of hundreds. A thinker with more than 30 tools
  to ask for (`SommelierSettings.listedTools`) is no longer shown them: its `request_tools`
  names no tool, and it has a new tool, `find_tools`, to which its model states what it
  needs and which answers with the tools that fit. The deployment's `Sommelier` does the
  finding. The shipped `ModelDrivenSommelier` has a model of the `SMALL` grade read every tool in
  full, in parts of about 50,000 tokens for a long catalog; it is measured with Claude Haiku
  5.5 and stronger models, and a deployment names another model with a `ModelRole` or sets
  its own `Sommelier` on `ToolHub`. A thinker with 30 tools or fewer is unchanged. For a
  thinker with more, the definition of `request_tools` changes: it no longer enumerates the
  catalog ([#43](https://github.com/redouble-ai/nucleo/issues/43)).
- A search tool tells the model how much it found. `SearchResultArtifact`, alias
  `search_result`, is a new artifact a tool returns in place of a bare list: the total of
  matching rows in the whole store, and one window of them as a `ListArtifact`. The model is
  shown the total and the list's digest whatever the size of the window, and every row is
  held under its own reference ([#39](https://github.com/redouble-ai/nucleo/issues/39)).
- A model reads the rows of a list it holds. A list is shown to a model as its count and
  first few rows, and until now the model had no way to see the others. Every thinker has a
  new tool, `read_rows`: the model names the list, the first row and how many, ten by
  default, and sees those rows in full from then on
  ([#40](https://github.com/redouble-ai/nucleo/issues/40)).
- A date in a tool result reaches the model as a date. Every `java.time` value was written
  in Jackson's numeric form, so a model read `[ 2021, 7, 28 ]` for a date and
  `1779987029.597415000` for a timestamp, while the tool's schema told it to write
  `"2021-07-28"`. A `LocalDate` is now written `"2021-07-28"`; an `Instant`, `OffsetDateTime`
  or `ZonedDateTime` as ISO-8601 text with its offset and no zone name; a `LocalDateTime` and
  a `LocalTime` as ISO-8601 text with none. A timestamp read keeps the offset it was written
  with, where it used to be moved to UTC. An `Instant` field's schema is now a string of
  format `date-time` (it was published as an object), and a `LocalTime` or `OffsetTime`
  field's a string of format `time` (it was `date-time`), which the MCP input check enforces.
  Anything that stores or sends
  what `NucleoJsonSerializer` writes carries the new text from now on: a consumer outside
  Java that read a timestamp as a number reads a string. Values stored in the numeric forms
  are still read ([#41](https://github.com/redouble-ai/nucleo/issues/41)).
- A tool whose base class declares its own type parameters gets its real input type. The
  input and output of a tool were read by position from the first generic superclass, so a
  tool extending `AbstractLookupTool<Row, Input>` was published with the schema of `Row`
  and failed every call from a model with a `ClassCastException`. They are now the types
  bound to `I` and `O` of `Tool<I, O>`, traced through the hierarchy
  ([#42](https://github.com/redouble-ai/nucleo/issues/42)).
- The artifacts a called thinker selects reach the thinker that called it. A thinker that ran
  as another thinker's tool answered with references the calling model could read and its
  registry did not hold: an artifact tool given one answered that the artifact was not found,
  and a calling answer that named one left without it. The called thinker's answer is now
  written for the calling model with the selected objects in the place of `artifact_refs`,
  each as `{"@ref": ...}`, and that write registers them in the calling conversation
  ([#50](https://github.com/redouble-ai/nucleo/issues/50)).
- An answer that names a reference its registry does not hold is refused. Such a reference
  was logged and skipped, and the answer left with fewer artifacts than it named. The model
  is now told which reference names nothing and asked again, under the same budget as a
  missing required field; past the budget the call fails with `ResponseValidationException`.
  `ChatAnswer.stored` still reads an answer an earlier release stored with such a reference
  ([#50](https://github.com/redouble-ai/nucleo/issues/50)).
- Breaking: `ThinkerOutput.resolveArtifacts(registry)` is
  `resolveArtifacts(registry, violations)` and is called by the reply gate,
  `ThinkingResponseHandler.heldArtifacts`. A thinker of your own that extends
  `AbstractThinker` and called it after reading the answer drops the call
  ([#50](https://github.com/redouble-ai/nucleo/issues/50)).
- Security: `nucleo-demo-poi` declares `commons-lang3` 3.20.0 and `log4j-api` 2.26.1 as its
  own dependencies. The module, and a host that included it without a platform BOM, took
  3.16.0 (CVE-2025-48924) and 2.24.3 (CVE-2026-49844) from Apache POI 5.4.0. The two demo
  hosts already resolved fixed versions of both, and the module is not published.

## 0.1.4 (2026-11-19)

- A thinker publishes no reasoning notification for a reply that carries no reasoning. A
  `SingleObjectiveThinker` published one titled "Reasoning" with a null message after every
  such reply: a model whose thinking is native that wrote no thinking block, or a reply that
  was its JSON and nothing else
  ([#49](https://github.com/redouble-ai/nucleo/issues/49)).
- Breaking: `SingleObjectiveThinker.logReasoning` is gone. Both thinkers publish through
  `AbstractThinker.publishReasoning(response, title, context)`; a subclass that overrode
  `logReasoning` overrides that method
  ([#49](https://github.com/redouble-ai/nucleo/issues/49)).
- Security: `nucleo-bom` manages `httpcore5-h2` at the version it manages `httpcore5`. An
  application on Spring Boot 4.0 that imported the BOM first resolved `httpcore5` 5.4.4 beside
  `httpcore5-h2` 5.3.6, the version CVE-2026-54428 names.
- Security: the two demo hosts move past ten published advisories. Spring Boot goes from
  4.1.1 to 4.1.2, which takes the Spring Boot demo to Tomcat 11.0.27 (CVE-2026-65182,
  CVE-2026-65637, CVE-2026-65905, CVE-2026-68525) and Jackson 3.1.7 (CVE-2026-68497,
  CVE-2026-91776, CVE-2026-91777, CVE-2026-89407, CVE-2026-89425). The Quarkus demo manages
  `log4j-api` at 2.26.1 (CVE-2026-49844). The demos are run from a checkout and are not
  published; no artifact on Maven Central carried any of the three libraries.
- A reply format is sent once per request. The format of a structured reply, a sentence and
  the reply's schema, was appended to every turn that asked for a reply, on every render, so
  a conversation carried one copy per model call it had made: 35 copies in one measured
  request, half of its input. The format is now defined once, in the system content, under a
  name built from its classes (`OrderAnswer` for a one-object reply,
  `ThinkingResponse_of_OrderAnswer` for a thinker's), and each asking turn ends with one line,
  `Reply in the JSON format <name>, defined above.` A thinker with tools says in that line
  that the reply is a tool call or the final answer. The definition is written at each render
  for the model the render is for and is stored nowhere, so the same conversation sent to a
  model with other capabilities carries that model's definition, and a request never holds
  two definitions of one name. A one-call structured reply moves the same way: its format is
  in the system content and its user turn ends with the line.
- Breaking: `ResponseHandler` states its reply format through `formatName()`,
  `formatDefinition(ResponseRequirements)` and `replyInstructions(ResponseRequirements)`.
  `responseInstructions()`, `responseInstructions(boolean, boolean)` and
  `usesSchemaNotation()` are removed. A handler of your own returns its format's name (null
  for a plain-text reply, which is what `usesSchemaNotation()` returning false meant), the
  text that defined the reply as its definition, and the line to put after a turn;
  `ResponseRequirements` carries the two flags the old overload took, and a later provider
  requirement becomes a component of it. Two reply classes with the same simple name asked
  for in one conversation share a format name, and the first one's definition stands: give
  them different names.
- A restored conversation renders the turns the model had answered as it did before the
  save: each ends with the reply line again, taken from the handler the conversation is
  asked with now. Since 0.1.3 such a turn rendered as its content alone, so a thinker's
  first turn, which holds nothing but that line, was empty after a restore and the request
  started with the model's turn, which a provider refuses.
- `ContextEstimator.rendering(conversation, spec)` returns the rendering an estimate counts.
  An estimator of your own that extends `AbstractContextEstimator` has it; one that
  implements the interface directly adds it.

## 0.1.3 (2026-11-14)

- Security: the BOM pins three dependencies past a published advisory.
  `io.micrometer:micrometer-core` 1.16.6 (GHSA-g3pr-3p32-fp23, GHSA-w737-wx49-qj23),
  `org.apache.httpcomponents.client5:httpclient5` 5.6.3 (GHSA-hjcp-jmpx-g3qm) and
  `io.opentelemetry:opentelemetry-api` 1.67.0 (GHSA-ccrj-gw8r-854m). An application that
  imports the BOM takes them with this release.
- A chat exchange whose closing call still asks for tools fails the turn. When a chat
  spent its tool budget and the one call instructed to answer returned tool calls again,
  the exchange was saved as a success, ending in tool calls with no results, and the
  provider refused every later turn of that conversation. The exchange now ends as any
  failed exchange does: the conversation is rolled back to the person's message
  ([#22](https://github.com/redouble-ai/nucleo/issues/22)).
- A turn no model answers is sent as its content alone. Every turn restored from a stored
  conversation and every compaction summary carried the plain-text response handler, so
  each was sent with `Response must be a string` after it. A restored turn that was
  answered before the save and a summary carry no handler; the summary that replaces the
  turn about to be answered takes that turn's handler and output budget
  ([#22](https://github.com/redouble-ai/nucleo/issues/22)).
- Deprecated, to be removed no later than 1.0: `MessageSnapshot.setEnableCache(boolean)`
  and the reading of a plain-string answer in `ChatAnswer.stored`. Both read conversations
  stored by a release before 0.1.3.
- A cancel reaches a job that is starting, and a chat holds its sub-agents to its own
  depth: `JobDispatcher.cancel` missed a job handed to the executor and not yet running
  ([#24](https://github.com/redouble-ai/nucleo/issues/24)), and the depth limit of a
  sub-agent was skipped when the caller was a chat
  ([#21](https://github.com/redouble-ai/nucleo/issues/21)). A role whose entry is of
  another kind, or on no rung, is served from the role's grade
  ([#20](https://github.com/redouble-ai/nucleo/issues/20)).
- The spec classes choose a catalog entry's class, and the catalog names none. An entry is
  loaded into every spec class on the classpath, each answers `match()` (0 for an entry that
  is not its own, a higher number for a narrower fit, `AbstractModelSpec.DEFINITELY_MINE`
  for the entry it was written for), and the highest answer is kept; on equal answers a
  superclass is kept over its subclass. So a spec class shipped after a catalog was written
  takes the entries it recognizes without the file being touched. A class is found by
  naming it in `META-INF/services/ai.redouble.nucleo.harness.models.AbstractModelSpec`. The
  runtime's load warns once of the properties entries state that their class has no field
  for. Breaking: `spec_type` is no longer read, and a catalog that states it is warned of
  it as an unread property; `ClientProvider.specTypes()`, `ClientProviders.specClass` and
  `AnthropicModelSpec` are removed, the Anthropic entries being standard ones; a subclass
  of `AbstractModelSpec` has to implement `match()`; an entry with no platform on record
  loads whatever its catalog said of its class
  ([#30](https://github.com/redouble-ai/nucleo/issues/30)).

- An artifact a thinker's answer refers to in a text field is selected for every answer
  class. The references in the text were looked for in the answer's `toString()`, which for
  an answer class that does not override it holds no reference, so an artifact named in a
  text field and not repeated in `artifact_refs` was dropped without a word. They are now
  read from the reply as the model wrote it, before it becomes an object: every string
  value, at any depth, and no field name. `ArtifactRegistry.refsWrittenIn` does the
  reading. Breaking: `ArtifactResponse.canonicalizeArtifactRefs` takes the references found
  in the reply in place of an answer text; `ThinkerOutput.resolveArtifacts` resolves
  `artifact_refs` and reads no text, so an answer object built in code selects what its list
  names; `ChatAnswer.toString()` is no longer its JSON
  ([#48](https://github.com/redouble-ai/nucleo/issues/48)).
- The discovery learns a new entry's thinking mode from the provider. A new model was
  written with the mode of its older relative and pinged with thinking off, so
  `claude-haiku-5-5` inherited `EXTENDED`, was reported reachable, and refused the first
  call that asked it to think. The mode is now the one the provider's listing states
  (Anthropic's does), else the one the model accepts on a call that asks it to think; the
  report lists each correction under `THINKING MODES`. Every chat entry is asked, an entry
  written `NONE` and an entry already in the deployment's file included, and a way of
  thinking counts only when the answer carries reasoning; `ClientProvider.thinkingModes()`
  says which ways a provider's client can ask. Breaking: `DiscoveredModel` gains
  the component `thinkingMode` and `CatalogDiscovery.Result` the component `thinkingModes`
  ([#28](https://github.com/redouble-ai/nucleo/issues/28)).
- A model's spec computes what a call on it costs: `ModelSpec.cost(TokenLedger)`, a default
  method holding the rule every shipped spec prices by. A spec class of your own overrides
  it to price a model its provider bills by another rule (a long-context rate, a deployment
  zone, a service tier), and a reported usage, a reservation and a spending cap all follow
  it. Breaking: `Cost.of(ModelSpec, long, long, long, long)` is replaced by
  `Cost.of(TokenLedger)` ([#25](https://github.com/redouble-ai/nucleo/issues/25)).
- A catalog entry keeps every rate its provider's price list states for the model, as
  `listed_rates`: the row's name as the provider writes it to the rate per million, tiers
  and long-context rates included. The discovery writes them for Bedrock entries from the
  AWS price list; `ModelSpec.getListedRates()` returns them. Nothing prices a call from
  them unless a spec class of your own does. Breaking: `ModelSpec` gains
  `getListedRates()`, which an implementation outside `AbstractModelSpec` has to add;
  `DiscoveredModel` gains the components `listedRates` and `priceOptions`
  ([#26](https://github.com/redouble-ai/nucleo/issues/26)).
- The discovery reads Microsoft's public retail price list for an Azure AI Foundry resource
  and writes the rates of each deployment's base model into `listed_rates`, Global and Data
  Zone side by side. It writes no price, because the listing does not say which type a
  deployment is; the report names an entry whose typed price is neither type's. Breaking:
  `CatalogDiscovery.Result` gains the component `pricesThatAreNoOption`
  ([#27](https://github.com/redouble-ai/nucleo/issues/27)).
- A chat's answer is an object, and only the artifacts it selects leave the chat. A chat
  answered with a string, which had no place for a selection, and `ChatThinker` published
  every artifact any tool had registered in the conversation with each answer. The answer
  is now a `ChatAnswer`: `message_text`, the markdown for the person, beside `artifact_refs`.
  The model selects artifacts as it does in every other thinker, by naming them in
  `artifact_refs` or writing a reference in a field, and the answer's `ContentStreamEvent`
  carries the answer object and those artifacts keyed by reference. An application extends
  `ChatAnswer` for fields of its own. `ChatAnswer.stored` reads an answer and its selection
  back from a stored assistant message; an answer stored as a string reads as its text with
  no artifacts. Breaking: `ReactiveThinker` and `ChatThinker` take the answer class as a type
  parameter and a constructor argument; `streamResponse` takes the answer object in place of
  a string and a map; the model writes `{"answer": {"message_text": "..."}}` where it wrote
  `{"answer": "..."}`; a reader of `ContentStreamEvent.getArtifacts()` receives the selection
  where it received the registry. `SingleObjectiveThinker.resolveArtifacts` moved to
  `ThinkerOutput.resolveArtifacts(registry)`
  ([#47](https://github.com/redouble-ai/nucleo/issues/47)).

- A provider fault that outlasts a job's retries is no longer retried again by every job
  above it. When a model call spent its upstream retries, the doer or thinker awaiting it
  found the spent signal in the failure's cause chain and ran its own whole body again, and
  so did the job above that: with the default of three retries, a call under a thinker under
  a doer was sent 64 times where 4 were meant, and every step of the doer ran four times,
  the ones that write included. `LLMReadableCheckedException.unwrap` and `wrapWithContext`
  now rethrow a retry signal only when nothing LLM-readable lies above it in the chain, so a
  job's exhausted failure travels up as a failure and each job above runs once. The same
  holds for a second output truncation, for the correction backstop, and for a job that
  timed out or was cancelled with a signal in hand; a chat turn reported to its user as
  failed is no longer run again by the job above it; and a stream that failed after
  delivering text stays unretried through a tool's broad catch. The three failures now name
  the job whose retries were spent. Behaviour change: code that wraps a retry signal in an
  LLM-readable exception of its own ends that call's retry, and a parent that wants to retry
  a failed child says so in its own retry policy
  ([#29](https://github.com/redouble-ai/nucleo/issues/29)).

- A failed model call states the request id the provider gave it, the id the provider's
  support asks for. When an error response carries one, the exception a client builds from
  it ends in `(request id <id>)`, in its message and in the details quoted when a job's
  retries end; every failed chat call logs one WARN line with the job, the model, the
  endpoint, the failure and the id; and the failed call's record carries the id in
  `LLMResponse.getProviderRequestId()`. Read by the Anthropic client (direct and on
  Bedrock, where the id was in a response header and nowhere in the failure), the Bedrock
  Converse and Cohere embeddings clients, and the OpenAI SDK clients. A prompt the provider
  refused as too long now keeps the provider's failure as the cause of
  `TokenEstimateExceedsLimitException`. **Breaking** for a class that implements `Client`,
  `LLMClient`, `EmbeddingsClient` or `DecisionClient` directly: it implements
  `providerRequestId(Exception)`, returning null when it reads no id. A client that extends
  one of the abstract clients needs no change
  ([#29](https://github.com/redouble-ai/nucleo/issues/29)).
- Cancelling a job no longer fails when another job starts or ends at the same moment.
  `JobDispatcher.cancel` walked the running jobs without their lock, so under load it threw
  `ConcurrentModificationException` and left the job it was asked to stop running.
- A conversation longer than three turns is cached to its end on Anthropic. The client gave
  its cache breakpoints to the first three turns and never moved them, so from the fourth
  call on nearly all of each request was billed at the full input price. A message now
  states how cacheable it is, `Cacheability` (`ALWAYS`, `PREFERRED`, `AUTO`, `UNLIKELY`,
  `NEVER`), and each provider's client decides what to do with that; the Anthropic client
  puts a breakpoint on the system content, on the first turn and on the last turn, which
  moves forward with every call. Breaking: `Message.setCache(boolean)` and
  `isEnableCache()` are replaced by `setCacheability(Cacheability)` and
  `getCacheability()`, where `setCache(true)` is `Cacheability.PREFERRED`;
  `ProcessedMessageData.cacheEnabled` is replaced by `cacheability`. A stored conversation
  is read as before.
- OpenAI models that take cache breakpoints, GPT-5.6 and later, are cached by them, on the
  Responses and the Chat Completions API. Such a model is told to store only what is marked,
  and the client marks the system content, the end of the conversation and the messages
  the conversation's `Cacheability` values allow, so a message stated `NEVER` is not
  stored. The catalog says which models these are: `cache_breakpoints` is now a field of
  every entry (`ModelSpec.getCacheBreakpoints()`), set on the shipped `gpt-5.6` and
  `gpt-6-astra` and on their Azure AI Foundry deployments, and the Anthropic client takes
  its count from it. A response's usage reports the tokens a call stored
  (`cache_write_tokens`), which these models bill at 1.25 times the input price and which
  was counted as plain input until now; the shipped entries state that price
  (`cache_write_price_per_million`). Breaking:
  `OpenAITokenLedger`'s constructor takes the cache-write count, and a `ModelSpec`
  implemented outside `AbstractModelSpec` has `getCacheBreakpoints()` to implement.
- A chat thinker no longer writes assistant turns of its own. After a final answer it added
  a second assistant message holding the answer's text, behind the reply the model had
  given, so every later call replayed each answer twice, the second copy ending in
  `Response must be a string`, and a model several turns into a chat wrote its replies the
  same way: the reply object, the answer again as prose, and that line. The model's reply is
  now the only record of an answer. When an exchange fails, the note saying why is added
  after the person's message on the user side, worded as the runtime speaking; it was an
  assistant message in the model's voice
  ([#22](https://github.com/redouble-ai/nucleo/issues/22)).
- A sub-agent started with `sub_thinker` works at most one level of depth below its caller,
  the step stopping at `STANDARD`, so a chain of sub-agents ends whatever depth the model
  asks for. A thinker that needs its sub-agents at its own depth overrides
  `AbstractThinker.subAgentsWorkOneLevelBelow()`
  ([#21](https://github.com/redouble-ai/nucleo/issues/21)).
- A model role names the model for one kind of work, wherever that work is done:
  `ModelRole(name, catalogId, grade)`, a constant the application declares once and every
  call doing the work declares in place of a grade, through `requireModel(ModelRole, ...)`,
  `ThinkerDeclaration(ModelRole, ...)` or `ConversationContext.setRole`. The picker serves
  the role's entry when it can and the role's grade otherwise, with one warning per role and
  reason, and the call record carries the role's name. The documentation now recommends one
  home per kind of choice: the deployment's choice per grade in the catalog's `pins`, the
  application's choice for one kind of work in a role; Nucleo's own pickers name no model.
  Breaking: `Seat` gains a `role` component (the three-argument constructor stays for a
  grade seat), `CostLedger.Call` a `role` component after `servedModelId`, and
  `AbstractModelPicker` gains the protected `whyNot`, `whyNotProvisioned` and
  `whyNotCallable` ([#20](https://github.com/redouble-ai/nucleo/issues/20)).
- The shipped picker always serves the best model available. A request is served from its
  grade, else from the nearest grade above, else from the nearest grade below, with a
  warning in the log each time the picker moves, and fails only when no entry the walk
  reached can be called; an entry the compliance envelope refuses or the availability probe
  reports down is passed over like one with no credential. `ModelSettings.fallbackToStronger`
  and `ModelSettings.fallbackToWeaker`, both on by default, switch the two directions off.
  `Grade.CEILING` is a request for the strongest model the application may call, served
  from `MEGA` downward. Breaking: the gate no longer refuses an entry below the seat's grade,
  no longer lowers a seat to `ModelPicker.ceiling()`, and hands a `CEILING` seat to the
  picker as declared, so a picker of your own that switches over the grade needs a `CEILING`
  case; `ModelPicker.ceiling()` is read for reporting and by the benchmark alone
  ([#19](https://github.com/redouble-ai/nucleo/issues/19)).
- The catalog discovery prices every Bedrock entry from the AWS price list, the public files
  AWS publishes per region, instead of inheriting prices from an older entry or keeping what
  a person typed: the regional rate for a `us.` or `eu.` profile, the global rate for a
  `global.` profile, cache rates where the list states them, and the report shows each
  entry's rates before and after. A listed price replaces a typed one on an entry already in
  the deployment's file, the one fact of such an entry a run rewrites. Breaking:
  `DiscoveredModel` gains a `prices` component, and `CatalogDiscovery.EntryReport` a
  `prices` component between `rpmAfter` and `wireBefore`
  ([#18](https://github.com/redouble-ai/nucleo/issues/18)).

## 0.1.2 (2026-10-16)

- The conversation composes the turn the model answers. A caller adds what it has through
  `ConversationContext`, `addText`, `addPojo`, `addImage`, `addFile`, `addToolResult` or
  `addUtterance`, and every add writes into the turn about to be sent; `setResponseHandler`
  names the handler the answer is parsed with and `setRequestedOutputTokens` caps the one
  call. The schema legend and a tool declared after the first call are blocks of that turn,
  so a provider never receives two user messages in a row, and caching every turn is the
  conversation's policy, `setCacheTurns`. Hand-built messages stay legal for a history
  another system holds. Breaking: `ResponseCorrection.exchange` throws
  `IllegalStateException` when the last outgoing message has no response handler; the legend
  and a tool announcement are no longer messages of their own in `getMessages()`; a thinker's
  `cacheAllMessages` is applied through `setCacheTurns`, not written onto each message
  ([#1](https://github.com/redouble-ai/nucleo/issues/1)).
- A tool call that leaves an `@LLMRequired` field out, or blank, is refused by the field's
  name before the tool runs, the same correctable refusal a value of the wrong type gets, so
  the model corrects its call instead of the tool failing on a null. The MCP server gives an
  outside client the same validation error. Breaking: `ClassToolProvider.parseInput` throws
  `InvalidInputException` for such an input ([#1](https://github.com/redouble-ai/nucleo/issues/1)).
- A catalog entry closed as `UNLISTED` or `UNREACHABLE` that a later discovery lists again is
  pinged with its spec already reopened, so it comes back instead of being closed again on
  every run. The command-line discovery starts the dispatcher its probes run on and shuts it
  down after the run ([#1](https://github.com/redouble-ai/nucleo/issues/1)).
- An embeddings or decision ping reports the first classifying signal in its cause chain, as
  a chat ping does; the character-based counter prices the floor only for a payload that is
  not base64. Breaking: `new ImageBlock(null, ...)` and `new FileBlock(null, ...)` throw
  `IllegalArgumentException`, and `TokenCounter.countImageTokens`, `countFileTokens` and
  `ImageDimensions.of` no longer accept a null block
  ([#1](https://github.com/redouble-ai/nucleo/issues/1)).
- Token accounting is one `TokenLedger` per call, in the new `ai.redouble.nucleo.harness.tokens`
  package: `ModelSpec.estimate(conversation)` returns the estimate the compaction trigger, the
  reservation and the client's pre-flight all read, and `LLMResponse.getUsage()` returns the
  usage the provider reported in the same shape. Counting is the provider module's: each
  `ClientProvider` supplies a `ContextEstimator` and a `TokenCounter` for its models, so tool
  calls, tool results, images, thinking blocks and cache counters are counted by the provider's
  own rules, and OpenAI's own endpoints count on `o200k_base`. Breaking: `LLMResponse` loses its
  scalar usage getters and setters (`getActualInputTokens`, `getActualOutputTokens`,
  `getCacheCreationInputTokens`, `getCacheReadInputTokens`, `getLastOutputTokens`, `hasCache`,
  `getCacheHitRate`, `setUsage(int, ...)`, `setAdditiveUsage`, `setActualInputTokens`);
  `ConversationContext.getTotalTokens`, `Message.getEstimatedTokens`, `Message.getTokens`,
  `Message.getActualTokens`, `TokenizerFactory` and `ContextWindowManager.absoluteLimit` are
  gone; `ModelBinding.getReservation()` returns the ledger; the token counters move to the new
  package and `Cl100kTokenCounter` becomes `TiktokenCounter`; `PreparedConversation` carries its
  registry section as a component; the pre-flight now reserves the thinking budget on a thinking
  model ([#1](https://github.com/redouble-ai/nucleo/issues/1)).
- An image is priced by its provider's published rule from the pixel size in its header: OpenAI's
  85 tokens plus 170 per 512-pixel tile after scaling, Anthropic's pixels over 750 after scaling
  with a ceiling of 1600, on Bedrock too. Breaking: `TiktokenCounter` takes four constructor
  arguments, the per-tile allowance is gone, and `Cost.reserved` is removed, since a reservation
  is a `TokenLedger` that prices itself ([#1](https://github.com/redouble-ai/nucleo/issues/1)).
- Compaction works on exchanges, an assistant turn with the turns that answer it, so a tool call
  and its result leave or stay together and the provider never sees one without the other; a
  tool result is detected by its block, its payload is what the summary model reads, LIGHT
  shrinks the payload inside the block, and every level checks the pairing before it replaces
  the conversation. A summary model's answer must be the asked-for object; an answer outside that
  shape is a failed summary, never prose that replaces content. Compaction measures the input
  alone: the room a call needs for its answer is the pre-flight's question. A conversation
  marked non-compactable is never compacted on any
  path; when it does not fit the model it fails with the new `NonCompactableContextException`,
  distinct from `ContextOverflowException`, which says compaction was tried and was not enough
  ([#1](https://github.com/redouble-ai/nucleo/issues/1)).
- Every exchange with a model inside the runtime is a tool built on `AbstractModelDependentTool`:
  a thinker's turn (`LLMCall`), a compaction summary, each call of `SummarizationTool`, which is
  now a doer submitting one `SummaryCall` per exchange, and the catalog's probes. One door means
  one correction protocol: a compaction summary that answers outside its shape is corrected like
  any typed answer, up to twice, before it fails; a probe keeps its own rule of one call with no
  retries of any kind. The summarizer cuts an oversized text by the model's own tokenizer at
  every step, down to characters, so a text with no paragraph or sentence breaks is chunked
  rather than refused again. Breaking: `LLMCall` extends
  `AbstractModelDependentTool`, so a subclass overriding `client(JobResources)` declares it
  `protected`; `SummarizationTool` has no timeout of its own, its calls carry the 6-minute guard;
  `CatalogPing.harvest` takes any `LLMResponse` and `CatalogPing.classify` any `Throwable`
  ([#1](https://github.com/redouble-ai/nucleo/issues/1)).
- A thinker's input reaches the model as the JSON of its fields inside the objective, and
  `ThinkerInput` has no rendering method to override
  ([#2](https://github.com/redouble-ai/nucleo/issues/2)).

## 0.1.1 (2026-10-02)

- Every published artifact carries a CycloneDX software bill of materials, attached as
  `<artifact>-<version>-cyclonedx.json` and signed with it.
- `NOTICE` carries the copyright and licence only. The statement on Redouble AI's patents
  is in the README's License section, where it can be explained.
- A model can no longer author an artifact: an artifact-typed field takes a reference, and
  the caller receives the registry's object (GHSA-m8pq-5898-5q8j).
- `WebFetchTool` declares its address policy itself and applies it to every redirect
  (GHSA-5h79-cgv5-c74w).
- An answer still missing a required field after its corrections fails the call
  ([#13](https://github.com/redouble-ai/nucleo/issues/13)).
- A cancelled job that then fails settles as cancelled and releases its caller
  ([#14](https://github.com/redouble-ai/nucleo/issues/14)).
- The demo's extract, pricing and decision runs read the corpus the demo ships, located by
  the engine; no request names a folder to read or a file to write, and the pricing report
  is the response alone. The page shows the folder in place of an input.

## 0.1 (2026-10-01)

The first public release.

- The runtime: jobs on virtual threads with capacity admission, typed tools, thinkers and
  doers, scopes and guardrails, byte-identical artifacts, prompt and skill registries, the
  model catalog with its discovery, and the observability bus.
- Provider modules: Anthropic, OpenAI and OpenAI-compatible endpoints, Azure AI Foundry,
  AWS Bedrock through Converse and through the Anthropic SDK, and System One decision
  models.
- Hosts: `nucleo-spring-boot-starter` for Spring Boot 4 and `nucleo-quarkus` for Quarkus,
  the latter building to a native image.
- `nucleo-examples`, a demo running the same work on both hosts, and the documentation
  site at [docs.redouble.ai](https://docs.redouble.ai/).

Known gaps, each tracked as an issue:

- [#1](https://github.com/redouble-ai/nucleo/issues/1): the `MAXIMUM` compaction level runs
  the same collapse as `AGGRESSIVE`, so a conversation whose non-compactable messages
  alone exceed the context limit is refused rather than made to fit.
- [#2](https://github.com/redouble-ai/nucleo/issues/2): `ThinkerInput.toLLMString` renders
  a thinker's input as ad-hoc text rather than strict JSON.

What is unstable at 0.1: the public API has not been through a second release, so a 0.2
may change signatures where a first consumer shows a better shape. Each such change will
be named here.

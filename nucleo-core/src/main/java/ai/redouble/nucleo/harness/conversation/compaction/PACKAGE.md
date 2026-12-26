# Package: ai.redouble.nucleo.harness.conversation.compaction

Every call sends the whole conversation ([Conversations](../PACKAGE.md)), and every model
has a limit on how much it reads at once, its context window. A long agent run or a chat
that goes on for days reaches that limit. Well before it, answers get worse: a model given
a very long prompt starts to lose track of what it read.

Compaction makes room. When a conversation comes close to its limit, older messages are
replaced by summaries of them, written by a model, until the conversation fits again. The
messages you mark as essential stay word for word, and so do the instructions, the tools
and the artifacts. A thinker checks this before every call to its model, so you do not
call anything yourself; what you decide is where the limit sits and what must survive.

## When compaction starts

Two numbers decide it, and `ContextWindowManager` applies them:

- **The comfort window** is the prompt size past which a model's answers are seen to
  degrade, usually well below its hard limit. A thinker sets its own with
  `setComfortContextTokens` (on the thinker, or on its `ThinkerDeclaration`); otherwise
  the model's catalog entry gives it as `comfort_context_tokens`; otherwise it is
  `DEFAULT_COMFORT_CONTEXT_TOKENS`, 128,000 tokens. The limit Nucleo keeps to is the
  smaller of the comfort window and the model's hard limit.
- **The compaction trigger** is the share of that limit at which compaction begins:
  `setCompactionTrigger` on the thinker or its declaration, otherwise
  `DEFAULT_COMPACTION_TRIGGER`, 0.92.

With the defaults, on a model whose hard limit is larger than 128,000 tokens, compaction
starts once the conversation passes about 118,000 tokens.

## How much is summarized

The unit of compaction is the exchange: one answer of the model together with the messages
your side sent in reply to it, up to the model's next answer. When the model called a tool,
the call is in its answer and the result in the reply, and a provider refuses a request that
carries one without the other, so an exchange is compacted whole or kept whole. The messages
before the model's first answer form the opening, which has no call to pair and is compacted
message by message: each message you marked stays where it is, the rest are summarized
together.

Compaction goes up a ladder of four levels, `CompactionLevel`, and stops at the first
level after which the conversation is back under the trigger:

| Level | What is summarized |
|-------|--------------------|
| `LIGHT` | Only tool results: each result's payload becomes a summary inside the result itself, so every call keeps its result; a result an earlier compaction summarized stays as that summary; everything else stays as it was |
| `MODERATE` | Each exchange becomes one summary, the call and what it returned together; the older the exchange, the shorter its summary |
| `AGGRESSIVE` | Everything that may be compacted becomes one summary of the whole conversation |
| `MAXIMUM` | The last level before the conversation is refused |

`@TODO` [gh-1](https://github.com/redouble-ai/nucleo/issues/1): `MAXIMUM` runs the same
collapse as `AGGRESSIVE` today, so it cannot yet guarantee a fit that `AGGRESSIVE` did not
reach.

The newest exchange is left as it is below `AGGRESSIVE`; at `AGGRESSIVE`, when it may be
compacted and the turns answering the model carry tool results, the call and its results get
one summary of their own, so the model keeps what it just learned. That summary stands in
for the turn about to be answered, so it carries that turn's response handler and output
budget; every other summary carries no handler and renders as its text alone. What the summary model
reads is what your model read: a call with its input, a result with its payload. Below
`MAXIMUM`, a summary that fails keeps the original messages and the ladder moves to the next
level, so compaction never leaves a conversation worse than it found it. A failure at
`MAXIMUM` fails the call.

Compaction measures the conversation's input alone, as the model's own provider counts it
([Tokens](../../tokens/PACKAGE.md)). A conversation that is still above the comfort window
after the ladder is accepted as long as its input fits the model's hard limit. When it does
not fit, the call fails with `ContextOverflowException`, which names the part of the input
that filled the window and which the agent above sees and can act on. Whether the call's
answer also fits is a separate check, made by the client before it sends.

## What must survive

Compaction rewrites the list of messages; the objective and the tools are never touched.
The artifacts are no part of what is summarized. A compaction begins by removing the
artifacts every message shows, and when the conversation then fits, nothing is summarized
at all. Otherwise the levels run on the text that is left, where an artifact is named by its
reference alone, and a summary keeps the reference of every artifact it relies on. After each level the conversation releases the artifacts its text no longer names
(`ConversationContext.releaseUnnamedArtifacts`); a kept reference keeps its artifact with
everything it contains, and the model reads it whole with `read_artifacts`.

- **A message marked `setCompactable(false)` is kept word for word** at every level. The
  chat thinkers mark the user's messages this way, so the dialogue itself survives and the
  tool output around it is what shrinks. A marked message keeps its exchange with it: a
  preserved answer keeps the results of the tools it called, preserved results keep the
  answer that called for them, and a person's message keeps the answer it replies to.
- **The model's thinking does not survive a compaction that changes the conversation.** A
  model that thinks ties each thinking block to everything that preceded it, and a provider
  may refuse a block sent back after content that has since changed. So a compaction that
  changed any message, by removing the artifacts it showed or at any level, drops every
  `ThinkingBlock` and `RedactedThinkingBlock` from the turns it keeps
  (`ConversationContext.dropThinking`), a turn marked
  `setCompactable(false)` and the newest turn included: what such a turn says and the tools
  it called stay word for word. The thinking it returns afterwards is kept as before. A
  compaction that changed nothing keeps the thinking.
- **What the model reasoned is shown to the model that writes a summary.** A summary that
  replaces a turn reads the text of that turn's thinking as one more part of the turn, and
  the summary of a tool result at `LIGHT` reads it with the call that asked for the result; a
  turn whose thinking an earlier step of the compaction dropped is read from the copy taken
  before the compaction began. No prompt says what to do with it: the summary model decides
  what of it the summary keeps. The conversation's own model, when it writes the summary of
  the whole history, reads its thinking as it stands in the conversation. Redacted thinking
  has no readable text and is shown nowhere.
- **The reasoning of a turn that is kept continues in a note.** No summary replaces such a
  turn, so when its thinking is dropped, by the removal of the artifacts or at any level, a
  model of the compactor's grade is sent the kept turns with their reasoning and writes one
  summary of that reasoning: what the model concluded, decided, planned and doubted. The
  summary is added to the turn about to be sent as a note the model reads
  (`ConversationContext.addInfo`), under `LLMContextCompactor.REASONING_NOTE`. So no
  thinking leaves a conversation before a summary model was sent its text. A turn is noted
  once in a compaction, and a turn that still holds its thinking is not noted. When that
  summary fails the compaction fails, at every level: the thinking is gone by then.
- **The thinking's own text is never written back.** Claude Sonnet 5.6 refuses, with the
  category `reasoning_extraction`, a request that carries the text of the model's own
  thinking as text of a turn, and a request that asks the model to state its reasoning. The
  note carries a summary in another model's words, and the request to the conversation's
  own model names neither thinking nor reasoning.
- **A conversation marked `setCompactable(false)`** on its `ConversationContext` is never
  compacted, at any level and on any path. When such a conversation does not fit the model,
  the call fails with `NonCompactableContextException`, which says that compaction was not
  allowed; `ContextOverflowException` is the other failure, that compaction was tried and was
  not enough.

## What it costs

Every summary is a call to a model, run as a job of its own, admitted against rate limits,
recorded and costed like any other call. Which model writes it depends on the summary:

- **The summaries of `LIGHT` and `MODERATE`, and of the newest exchange at `AGGRESSIVE`,**
  are each a `CompactionJob` at the `Grade.SMALL` grade unless the compactor is built with
  another, at `Depth.STANDARD` with a `STANDARD` answer, corrected like any other typed
  answer when the model answers outside the asked-for shape, up to twice before the summary
  fails. The job declares a context window to the picker
  ([Models](../../models/PACKAGE.md)): the limit of the conversation being compacted, the
  smaller of its comfort window and its model's hard limit. A thinker given a comfort
  window larger than the grade's first entry holds therefore has its summaries written by
  an entry that is large enough, of that grade or of a stronger one. At `LIGHT` the
  summaries of the separate tool results run in parallel, at `MODERATE` those of the
  separate exchanges.
- **The one summary of the whole conversation, at `AGGRESSIVE` and `MAXIMUM`,** is written
  by the model the conversation runs on. It is sent the conversation as it stood before
  compaction began, every message at its full length and every artifact still shown, with
  a request for the summary added to the turn about to be sent, and it answers in plain
  text with a `STANDARD` answer. This is the form the model has read all along, so a
  provider that caches a conversation's prefix serves it from the cache. When that request
  does not fit the model's hard limit, it is not sent: a `CompactionJob` writes the summary
  as above, from the conversation as the earlier levels left it, every message whole. The
  same holds for the compaction forced after a call was refused as too large for its model.
- **Every request a model of the compactor's grade is sent fits that model, and nothing it
  summarizes is cut.** A request is sent whole first, which is all there is to it whenever
  it fits. One the model cannot hold is read in parts: consecutive messages, each part sent
  with the summary of the parts before it, on the model the first request resolved. A part
  is sized by that model alone, its context window less the room the call books for its
  answer, by its own estimate, and a single message larger than a request is cut at a
  paragraph, a sentence, a word and last a character (`TextSplitter`). A request the
  provider refuses as too long although the estimate admitted it is sent again with less.
  A model that cannot hold the instruction and one character of the material fails the
  summary with an `UncorrectableRuntimeLLMException` that names it and both sizes.
- **The compacted part of the conversation stays in the provider's cache.** A compaction
  that changed the conversation states `Cacheability.PREFERRED` on the last message it
  wrote ahead of the exchange being answered: the last summarized tool results at `LIGHT`,
  the last summary at `MODERATE`, the one summary at `AGGRESSIVE` and `MAXIMUM`. A
  provider's client that marks where a stored prefix ends
  ([Conversation](../PACKAGE.md)) spends a mark there, so later requests read everything
  up to the summary from the cache even when the turns after it change. No message the
  compaction was given is marked, and a compaction that changed nothing marks nothing.

## How it works inside

The failure rules of each level, how the history is cut into exchanges and weighted by age,
the pairing check and the summary job are in
[Inside compaction](HARNESS_CONVERSATION_COMPACTION_INTERNALS.md), for those working on the
runtime itself.

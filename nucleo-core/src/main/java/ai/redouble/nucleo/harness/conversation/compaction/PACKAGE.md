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
- **The compaction trigger** is the share of the model's hard limit past which a
  conversation is compacted whatever else holds: `setCompactionTrigger` on the thinker or
  its declaration, otherwise `DEFAULT_COMPACTION_TRIGGER`, 0.92. It is the margin for an
  estimate that runs low, kept where a request too long fails.

The limit is a measure of the history: the turns of the conversation, which are all a
compaction shortens. The system prompt with the objective, and the tool definitions, are no
part of it. A thinker given a long prompt or many tools therefore works in the same room as
one with few, and is not compacted the more often for them. Where the model's hard limit
leaves the history less room than the comfort window, after the system prompt and the tool
definitions, that room is the limit.

Compaction does not start at the limit itself. It is measured in the conversation's own
rounds, a round being one call to the model with the results of the tools it asked for:

- **The average round** is the number of tokens the conversation has gained per round since
  it began. It is never taken as less than a tenth of the limit, 12,800 tokens with the
  default comfort window, nor as more than the limit, so an agent
  with very large rounds is left alone at most up to twice the limit.
- **Compaction starts** when the history is over the limit by more than one average
  round. Closer to the limit it is left alone, because a compaction there buys less than it
  costs: it rewrites messages the model has read, which drops the model's thinking and ends
  the prefix the provider had cached.
- **Compaction aims** to leave the history before the newest exchange at a fifth of the
  limit, 25,600 tokens with the default comfort window, so that the calls after it are not
  each compacted in turn. The newest
  exchange, the model's latest turn and the results that answer it, is no part of the aim:
  no step before `MAXIMUM` shortens it, so a large tool result is never the reason the
  earlier history is summarized harder. It counts in one way only: what a step leaves, the
  newest exchange included, is also something no compaction would be started for. A fifth
  leaves four fifths of the limit to grow into, which is three rounds for an agent whose
  round is a quarter of the limit.
- A conversation whose whole request, system prompt and tool definitions included, is over
  the model's hard limit times the trigger is compacted whatever its round.

With the defaults, an agent that adds 25,000 tokens per round is compacted when its history
is at about 153,000 tokens, and its history is left at about 78,000.

## What a compaction moves into the system prompt

A tool declared after the first call, a skill admitted after it and a reply format first
asked for after it are written into the turn that was being sent at that moment, so that
the start of the request, which the provider has cached, stays as it was
([Conversations](../PACKAGE.md)). A compaction ends that cache past the start whatever
else it does, so it is the moment they are moved: before its first step, a compaction
takes every tool definition, skill and reply format out of the turns, with the note that
announced the tools and the notation legend when a turn carries it
(`ConversationContext.moveDeclarationsToHead`). The next call writes them where a first
call writes them, in the system prompt and the tool definitions, and from then on that
part stays as it is until the next compaction. What is declared in between goes into the
turn being sent, as before. A compaction that finds none of these in the turns leaves the
system prompt and the tool definitions byte for byte as they were.

## What a compaction releases

A tool the model activated from its catalog with `request_tools`
([Tool registry](../../../tools/registry/PACKAGE.md)) is sent with every call from then
on, and its definition is often several times the size of a tool the thinker starts with.
Once a compaction has made one summary of the history, at `AGGRESSIVE` or at `MAXIMUM`,
the thinker releases those tools: each leaves the thinker and the tool definitions of the
request. A compaction that ends at a milder step releases none.

A tool is released only when the model is sure to get it back. All of these hold at that
moment, or the tool stays:

- the model activated it from the catalog during this run. A tool the thinker was built
  with, or that its code added, is never released
- the thinker's catalog still offers it
- the admission that `request_tools` runs grants it to this thinker again
- no message the compaction kept holds a call to it. After `AGGRESSIVE` that is the newest
  exchange; after `MAXIMUM` no call is left

A skill the model asked for with `request_skill` is released at the same two steps, and
leaves the conversation: the system prompt and every turn. It is released only when all
of these hold, or it stays:

- the model asked for it during this run. A skill the thinker starts with, or that the
  application admitted with `ConversationContext.addSkill`, is never released, and neither
  is one that a tool or skill the thinker offers requires
- the thinker's skill catalog still offers it
- the admission that `request_skill` runs grants it to this thinker again

Nothing in a conversation shows that the model is following a skill, so a skill has no
counterpart of the kept call: the model that still needs it asks for it again.

The turn sent after the compaction carries one note that names each released tool and
skill with its description and says that `request_tools` activates a tool again and
`request_skill` admits a skill again. Getting one back is the same as the first time,
admission included.

`ContextWindowManager` calls a `CatalogReleaser` for this, which a thinker sets
(`AbstractThinker` does); a manager without one releases nothing.

## How much is summarized

The unit of compaction is the exchange: one answer of the model together with the messages
your side sent in reply to it, up to the model's next answer. When the model called a tool,
the call is in its answer and the result in the reply, and a provider refuses a request that
carries one without the other, so an exchange is compacted whole or kept whole. The messages
before the model's first answer form the opening, which has no call to pair and is compacted
message by message: each message you marked stays where it is, the rest are summarized
together.

There are four levels of summary, `CompactionLevel`:

| Level | What is summarized |
|-------|--------------------|
| `LIGHT` | Only tool results: each result's payload becomes a summary inside the result itself, so every call keeps its result; a result of 1,000 tokens or fewer stays as the tool returned it, because a summary would be no smaller; a result an earlier compaction summarized stays as that summary; everything else stays as it was |
| `MODERATE` | Each exchange becomes one summary, the call and what it returned together; the older the exchange, the shorter its summary |
| `AGGRESSIVE` | Everything before the newest exchange that may be compacted becomes one summary |
| `MAXIMUM` | The same, and the newest exchange becomes a summary too: the last level before the conversation is refused |

A compaction first moves what was declared after the first call into the system prompt
(above), then takes the mildest steps that reach its aim, and stops at the first that does:

1. `LIGHT` summarizes the tool results not yet summarized.
2. The oldest exchanges become one summary each, as at `MODERATE`, only as many as the aim
   needs. How many is worked out before any summary is asked for, from the sizes of the
   exchanges, a summary counted as 1,000 tokens. The later exchanges stay as `LIGHT` left
   them, with the model's calls and one summary per result.
3. `AGGRESSIVE` makes one summary of everything before the newest exchange, and the tools
   and skills the model can get again are released (above).

`AGGRESSIVE` is the last step that leaves the model the results it has not read yet. What
it leaves is accepted as long as it is within one average round of the limit, which is
where a compaction would not have been started. Only past that does `MAXIMUM` run.

`MAXIMUM` also summarizes, with the rest of the history, every message marked
`CompactFrom.MAXIMUM`, which is the mark of a person's words: a chat of any length can be
made to fit. A conversation is still refused when what no compaction touches exceeds the
model's hard limit by itself: the system part and the tool definitions, messages the
application marked `CompactFrom.NEVER`, and a newest exchange without tool results.

The newest exchange is left as it is below `MAXIMUM`, because its results are what the
model is about to read; at `MAXIMUM`, when it may be compacted and the turns answering the
model carry tool results, the call and its results get one summary of their own. That summary stands in
for the turn about to be answered, so it carries that turn's response handler and output
budget; every other summary carries no handler and renders as its text alone. What the summary model
reads is what your model read: a call with its input, a result with its payload. Below
`MAXIMUM`, a summary that fails keeps the original messages and the compaction moves to its
next step, so compaction never leaves a conversation worse than it found it. A failure at
`MAXIMUM` fails the call.

The one summary of the whole history is asked for a round early when it can be seen coming.
When a thinker sends a conversation whose history is already over its room, and counting
every exchange as one summary would still leave it over the aim, the next compaction needs
that summary (`ContextWindowManager.wholeHistorySummaryExpected`). The thinker then asks the
conversation's model for it two seconds after the call started, while the model answers
(`SummaryAhead`). The request is the conversation as it was sent with one message added, so
a provider that caches a conversation's beginning serves all of it from there. At the next
round the summary takes the place of everything that was sent, the model's reply and the
results that answer it stay as they are, and neither `LIGHT` nor the summaries of exchanges
run. A summary that is not needed is dropped: the call was answered within the two seconds,
the reply was the final answer, or the next round needs no compaction. One that failed
leaves the compaction to ask for its summary itself.

Compaction measures the conversation's input alone, as the model's own provider counts it
([Tokens](../../tokens/PACKAGE.md)). A conversation that is still above the comfort window
after every step is accepted as long as its input fits the model's hard limit. When it does
not fit, the call fails with `ContextOverflowException`, which names the part of the input
that filled the window and which the agent above sees and can act on. Whether the call's
answer also fits is a separate check, made by the client before it sends.

## What must survive

Compaction rewrites the list of messages; the objective and the tools are never touched.
The artifacts are no part of what is summarized. A compaction begins by removing the
artifacts shown by every message before the model's latest turn, and when the conversation
is then at its aim, nothing is summarized at all. The results that answer that turn keep
the artifacts they show, because the model is about to read them; they lose them only
before `MAXIMUM`, the one level that summarizes those results. Otherwise the steps
run on the text that is left, where an artifact is named by its reference alone, and a
summary is asked to keep the reference of every artifact it relies on and to say with each
one what the artifact is and how it was obtained. After each step the conversation releases the artifacts its text no longer names
(`ConversationContext.releaseUnnamedArtifacts`); a kept reference keeps its artifact with
everything it contains, and the model reads it whole with `read_artifacts`.

- **A message carries a mark that names the first level allowed to shorten it**
  (`Message.setCompactFrom`, `CompactFrom`); a level before it sends the message word for
  word, and `CompactionLevel.reaches` is the rule.

  | Mark | What it means |
  |------|---------------|
  | `LIGHT` | Any level may shorten it. The mark of a message nobody marked |
  | `MODERATE` | `LIGHT` leaves its tool results as the tools returned them |
  | `AGGRESSIVE` | `LIGHT` and `MODERATE` leave it word for word |
  | `MAXIMUM` | Only `MAXIMUM` summarizes it |
  | `NEVER` | No level shortens it |

  Each level shortens in its own way whatever the mark, as the table of levels above says.
  A marked message holds its exchange with it, since a call and its results travel
  together: the exchange is shortened at the latest mark among its messages. So a kept
  answer keeps the results of the tools it called, kept results keep the answer that called
  for them, and a person's message keeps the answer it replies to.
  `ConversationContext.addUtterance` marks a person's words `MAXIMUM`
  (`ConversationContext.OF_AN_UTTERANCE`), and the chat thinkers add the user's messages
  with it, so the dialogue itself survives every level before the last and the tool output
  around it is what shrinks first. At `MAXIMUM` what the person said becomes part of the
  one summary of the history, the question the model is answering included when tool
  results have followed it.
- **The model's thinking does not survive a compaction that changes the conversation.** A
  model that thinks ties each thinking block to everything that preceded it, and a provider
  may refuse a block sent back after content that has since changed. So a compaction that
  changed any message, by removing the artifacts it showed or at any level, drops every
  `ThinkingBlock` and `RedactedThinkingBlock` from the turns it keeps
  (`ConversationContext.dropThinking`), a turn its mark kept word for word
  and the newest turn included: what such a turn says and the tools
  it called stay word for word. The thinking it returns afterwards is kept as before. A
  compaction that changed nothing keeps the thinking.
- **What the model reasoned is shown to the model that writes a summary.** A summary that
  replaces a turn reads the text of that turn's thinking as one more part of the turn, and
  the summary of a tool result at `LIGHT` reads it with the one call that asked for the
  result, and no other call of that turn; a
  turn whose thinking an earlier step of the compaction dropped is read from the copy taken
  before the compaction began. No prompt says what to do with it: the summary model decides
  what of it the summary keeps. The conversation's own model, when it writes the summary of
  the whole history, reads its thinking as it stands in the conversation. Redacted thinking
  has no readable text and is shown nowhere.
- **A turn that is kept continues without its thinking, and nothing is written in its
  place.** When the thinking of such a turn is dropped, by the removal of the artifacts or
  at any level, the model goes on from what its turns say and what the tools answered, as
  a model whose reasoning cannot be read always does. No model is asked to restate that
  reasoning: a restatement would be read by the model as its own earlier conclusions, with
  nothing left to check it against.
- **The thinking's own text is never written back.** Claude Sonnet 5.6 refuses, with the
  category `reasoning_extraction`, a request that carries the text of the model's own
  thinking as text of a turn, and a request that asks the model to state its reasoning. The
  request to the conversation's own model names neither thinking nor reasoning.
- **A conversation marked `setCompactable(false)`** on its `ConversationContext` is never
  compacted, at any level and on any path. When such a conversation does not fit the model,
  the call fails with `NonCompactableContextException`, which says that compaction was not
  allowed; `ContextOverflowException` is the other failure, that compaction was tried and was
  not enough.

## What it costs

Every summary is a call to a model, run as a job of its own, admitted against rate limits,
recorded and costed like any other call. Which model writes it depends on the summary:

- **The summaries of `LIGHT` and `MODERATE`, and of the newest exchange at `MAXIMUM`,**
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

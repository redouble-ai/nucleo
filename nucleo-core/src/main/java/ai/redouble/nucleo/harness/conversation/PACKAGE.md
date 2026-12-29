# Package: ai.redouble.nucleo.harness.conversation

A model remembers nothing between calls. Every request has to carry everything the model
is to know: its instructions, what has been said so far, the tools it may call and what
those tools returned. An agent answering one question may call its model a dozen times,
and each call sends the whole exchange again with one more round added.

In Nucleo that exchange is a `ConversationContext`, the conversation. It is the state of an
agent's work, and every call to the model is built from it. It outlives a single call
because the next call is made from it. It can outlive a job: a doer hands it from one
thinker to the next, and the next continues where the first stopped. It can outlive the
process: saved to a store, it is resumed after a redeploy, or tomorrow, by the same user.

A thinker ([The thinker families](../../tools/thinking/PACKAGE.md)) creates and manages its
conversation for you. You meet this package when you decide what the model is always told,
what is worth caching, or how a conversation is kept beyond one run.

## What a conversation holds

- **The main objective**: the standing instructions, which a provider calls the system
  prompt. The model reads it before anything else on every call.
- **The messages**, in order. An `OutgoingMessage` is what your side sends: a question, the
  results of the tools the model called. An `IncomingMessage` is what the model answered.
- **The tools** declared to the conversation, which the model may call.
- **The artifact registry**: the artifacts the conversation's text names, kept exactly as
  they came out of the tools ([Artifacts: data the model cannot alter](../artifacts/PACKAGE.md)).
- **What its seat asked for**: the grade of model, the depth of thinking and the size of
  the answer ([The catalog, grades and the picker](../models/PACKAGE.md)).

A message is a list of content blocks, one per part: `TextBlock` for text, `PojoBlock` for
a Java object, `ImageBlock` and `FileBlock` for attachments (each refuses to exist without
its base64 payload), `ToolUseBlock` for a call the
model made and `ToolResultBlock` for what the tool returned, `ThinkingBlock` for the
model's own reasoning, `InfoBlock` for a note the runtime or the application writes into a
user turn. They are declared in `ContentBlocks`, and each provider's client
turns every kind into that provider's format.

## Composing a turn

What the model is sent next is one message, the turn, and the conversation composes it for
you. You add what you have, and you say how the answer is to be read:

```java
conversation.addText("Which of these invoices is overdue?");
conversation.addPojo(invoices);
conversation.setResponseHandler(new PojoResponseHandler<>(OverdueReport.class));
```

Every add writes into the turn about to be sent: the last message when it is an outgoing
user message, a new one otherwise. So the results a thinker returns for the model's tool
calls (`addToolResult`), the question it asks next, an image (`addImage`) or a file
(`addFile`), and whatever the runtime itself has to say, a tool declared since the last
call for one, all travel in the same message, and a provider that insists on strict
user and assistant alternation gets exactly that. Once the model has answered, the next add
opens the next turn.

`setResponseHandler` names the handler the answer is parsed with, which is also the
contract of the reply's format. The runtime defines that format once, in the system content,
under a name built from the handler's classes (`OverdueReport` here,
`ThinkingResponse_of_OverdueReport` in a thinker), and ends every turn that asks for a reply
with one line naming it, so a conversation of many turns carries one definition. The last
handler set is the one that parses, and a turn with none is refused before anything is sent.
`setRequestedOutputTokens` caps this one call's answer. `addUtterance` adds a person's own
words: a turn carrying them is kept verbatim through compaction, whatever else it carries.
`addUtterance(ContentBlock)` does the same for a message of one block from outside the
conversation (a note, an image, a file, text, JSON or an object, as `isMessageBlock` says),
and refuses a block only the conversation itself writes.

`addInfo(text, humanText, severity)` adds a note: text for the model to read that no person
typed, such as "the message above got no answer". Use it, and never `addText`, for anything
your code says to the model inside a user turn. A note is an `InfoBlock`:

- The model is sent it as a JSON object in its place among the turn's blocks, holding its
  type (`info`), severity, the time it was added and `text`. It travels as text, so no
  provider client knows the block
- A stored conversation keeps it under its own type. `ContentBlockSnapshot` states `info`
  with both texts, the severity and the time, so whatever shows the conversation to a person
  tells the note from the person's words
- `humanText` is what a person may be shown in the note's place, and is never sent to the
  model. Pass null for a note that is the model's business alone, and a person is shown
  nothing

`setCacheTurns(true)` has the conversation cache its turns: a message that states no
`Cacheability` of its own is rendered `AUTO`, where it is `UNLIKELY` otherwise.

You may still build messages by hand, `new OutgoingMessage<>(handler)` added through
`getMessages()`, when you replay a history another system holds; the runtime does not
merge consecutive messages of one role for you, so two user messages in a row reach a
provider as two user turns.

## The objective: what the model is always told

The objective is a set of named slots. You fill one with `putMainObjective`:

```java
conversation.putMainObjective("task", "Answer customer questions about their orders.");
```

Putting a key that is already there replaces its value where it stands, so any part of
your code may put the same slot again without checking whether someone already did. A new
key adds a slot after the others. The keys stay on your side; the model sees the values,
in order.

The objective stops changing once the conversation has been sent to a model. The start of
a request is what providers cache (below), and an instruction that changed halfway would
throw that cache away on every later call. After the first call, putting a slot again with
the same text costs nothing, and putting anything else is ignored and logged as an error
with the stack trace of the code that tried. To change what the model should do in the
middle of a conversation, say it in a message, where the model reads it as news.

What goes into the objective is instruction: the task, framework guidance, and the
configuration of your application, even when an administrator typed it into a settings
form. What stays out is data: retrieved documents, search results, the state of this turn.
Data rides the user messages, where the model weighs it as input and is not bound to obey
it, and where it does not disturb the cached start of the request.

## How the tools and the answer are shown to the model

A thinker declares its tools with `addTools`, and a tool is declared once: declaring the
same name again changes nothing. At the first call, the tools join the objective, preceded
by a short guide to the cost annotation each tool carries. A tool declared later, once the
objective has been sent, arrives in the turn being sent at that point: a note that names the
new tools, followed by their definitions. So the start of the request stays the same and the
record shows the tool appearing when it appeared.

How a definition reaches the model depends on the provider. Anthropic and OpenAI have a
tools parameter of their own, and their clients send every definition there; the model
answers with a `ToolUseBlock` under an id the provider assigns. For a Claude model whose
catalog entry says `supports_conversation_system_messages`, the Anthropic clients send a
tool declared later as a tool addition: a system message directly after the turn the tool
was declared in, which offers a definition that stands withheld in the tools parameter. The
tools the model was offered before are sent as they were, which the Claude models that check
their thinking against the tools require. A conversation that declared no tool before its
first call has nothing a tool addition could stand beside, so its tools go into the tools
parameter for every model. The Bedrock Converse client
writes the definitions into the text instead, the model writes its tool calls into its
answer, and Nucleo gives each call an id so its result can be matched to it. When the
thinker runs those calls it records each on the assistant turn as a `ToolUseBlock` under
that id, with `fromText` set. A conversation therefore holds every call as a block,
whichever way the model wrote it, and compaction and restore pair a result with its call
the same way for every model. The turn keeps its text, which already holds the call, so a
block with `fromText` set is not sent to a model and counts no tokens.

A [skill](../../prompt/skill/PACKAGE.md) follows the same rule as a tool. One admitted
before the first call is written into the system prompt by the provider's client
(`ConversationContext.getSystemSkills`). One admitted later is a `SkillBlock` of the turn
being sent at that point, so the system prompt of a conversation is the same at every call.
The Anthropic clients send that block as a system message directly after its turn for a
model whose entry says `supports_conversation_system_messages`; every other client sends it
as text of the turn. A stored conversation restores the block in its turn, and an admitted
skill whose turn is gone is carried again by the next turn sent.

So does the definition of a reply format. A format a turn asks for by the first call is
defined in the system prompt. A format first asked for later is defined in the turn that
asks for it, as a `ReplyFormatBlock` every client sends as text of that turn, and the
system prompt stays as it was first sent.

A compaction moves all of these into the start of the request: every tool definition,
skill and reply format a turn carries goes into the system prompt and the tool definitions,
where a first call writes them, and stays there
([Compaction](compaction/PACKAGE.md)). What is declared after a compaction is written into
the turn being sent again.

A declared tool stays declared: `addTool` with a name the conversation holds changes
nothing. The one way a tool leaves is `releaseTools`, which a compaction that made one
summary of the history calls for the tools the model can activate again. The same
compaction calls `releaseSkills` for the skills the model asked for
(`addRequestedSkill`, recorded in `skillsRequested`) and can ask for again; a skill
admitted with `addSkill` stays.

The shape of the answer you declared ([Answers as Java objects](../schema/PACKAGE.md)) is
appended to the outgoing message. Two fields of it are left out when they would make the
model do needless work: the field for tool calls, when the provider has native tool calls,
and the field for the model's reasoning, when the model thinks natively and its reasoning
arrives in a thinking block.

## What one call sends

When a client is about to call its model, it asks the conversation for
`prepareMessagesForLLM`, which returns a `PreparedConversation`: the objective rendered as
text, the tool definitions, and the turns, each one a user turn or an assistant turn.
Objects are serialized on the way, with every artifact replaced by its reference, and the
artifacts an object or a tool result refers to are shown right after it, in the same turn,
in a note (`InfoBlock`) that holds them by reference. Nothing is appended after the turns, so what was sent before
stays byte for byte what a provider's prompt cache stored.

That split is made once, here, for every provider. A client writes the objective into its
provider's place for instructions (Anthropic's `system` parameter, Converse's system
blocks, a leading system message on OpenAI) and the turns as turns. Because the decision is
never made twice, no provider can end up with an instruction duplicated or dropped.
[Model clients and rate limits](../llm/PACKAGE.md) is the page about the clients.

## Prompt caching

Most of each request repeats the one before it: the same instructions, the same tools, the
same history, with one more round at the end. Providers can keep the processed start of a
request for a few minutes, and a later request that begins with exactly the same content
reads it from that cache. The cached part costs a fraction of the normal price and comes
back faster. For an agent that calls its model a dozen times per question, caching is most
of its input bill.

A provider's cache stores a prefix of a request: everything from its first byte through
some point. You say what is stable, and the provider's client decides how to have it
stored.

- **The objective is cached by default.** The tool definitions, the skills and the
  objective are stored together. `setCacheMainObjective(false)` turns it off for a
  conversation whose instructions are used only once.
- **A message states how cacheable it is.** `message.setCacheability(...)` takes one of
  five values:

  | `Cacheability` | What it says |
  |---|---|
  | `ALWAYS` | a stored prefix must end on this message |
  | `PREFERRED` | a stored prefix ending here is worth more than usual |
  | `AUTO` | no opinion: it may sit inside a stored prefix and may end one |
  | `UNLIKELY` | fine inside a stored prefix, a poor place to end one |
  | `NEVER` | must not be stored: no stored prefix contains it |

- **A message that states nothing takes the conversation's default.** That is `AUTO` when
  the conversation caches its turns (`setCacheTurns(true)`, which a thinker sets from
  `setCacheAllMessages(true)`) and `UNLIKELY` when it does not.

On Anthropic (direct or on Bedrock) a stored prefix is asked for with a breakpoint, as many
per request as the model's catalog entry states (`cache_breakpoints`, four today), and a
cache write is billed at 1.25 times the input price and a read at a tenth of it, so a
prefix pays for itself from its second use. The client spends them in this order: the
objective, every `ALWAYS` message, the last message a prefix may end on, `PREFERRED`
messages from the latest backwards, the first message of the conversation. It places none
on or after a `NEVER` message. The breakpoint at the end moves forward with every call, so
each call reads what the previous one sent and writes only what was added since.

OpenAI has two kinds of model, and the catalog entry says which one a model is. An entry
with `cache_breakpoints` is a model that takes breakpoints, GPT-5.6 and later. Its client
tells OpenAI to store only what is marked and marks in the same order as on Anthropic, with
one addition: the message that ended the previous request is marked again beside the end,
because OpenAI looks an earlier entry up only where the request carries a breakpoint. Only
a message of yours can carry one there, its text, pictures and tool results; a model's
reply cannot. An entry without `cache_breakpoints` is a model that caches the start of
every request on its own, with nothing to mark and no charge for the write: on such a
model `NEVER` cannot be honoured, since the provider stores what it chooses.

Whatever the provider, the fixed objective is what keeps the cache valid from one call to
the next.

Each `LLMResponse` reports what the cache did for that call on its usage ledger
(`getUsage()`): `cacheWriteTokens()` for what was written, `cacheReadTokens()` for what was
read, and `cacheHitRate()`. The price of cached tokens comes from the model's catalog entry
([Tokens](../tokens/PACKAGE.md)).

## How much the model may answer

Every call sends a limit on the length of the answer, and Nucleo reserves the same number
against the provider's rate limit before the call goes out. The limit comes from the seat:
the answer size the thinker declared, translated by the model's catalog entry, or a limit
set on the single message. There is no default: a conversation that declares no size fails
with a message that says so. The limit never exceeds what the model can produce, and it
includes room for the model's thinking when the call reasons.

When an answer is cut off at the limit, the call is repeated once with the model's full
output ceiling. An answer that was already cut at the model's ceiling fails, since a
larger limit does not exist.

## When a conversation grows too long

A model reads only so much at once, and it answers worse well before that limit. Nucleo
estimates the size of the conversation before each call, as the model's own provider counts
it (`ModelSpec.estimate`, [Tokens](../tokens/PACKAGE.md)), and when it comes close to the
limit, older parts are summarized to make room:
[Compaction](compaction/PACKAGE.md). You choose how long a message survives word for word:
its mark, `Message.setCompactFrom`, names the first level of compaction that may shorten
it, from `CompactFrom.LIGHT`, the mark of a message nobody marked, to `CompactFrom.NEVER`.
`addUtterance` marks a person's words `MAXIMUM`, so they stay word for word until the last
level; the chat thinkers add the user's messages with it, and the answer a message replies
to stays with it.
`ConversationContext.setCompactable(false)`
keeps a whole conversation as it is; when such a conversation does not fit, the call fails
with `NonCompactableContextException`. A conversation that cannot fit even after the
strongest compaction fails with `ContextOverflowException`. The parent agent sees either
and can act on it.

## Keeping a conversation beyond one run

Every thinker's conversation is kept by `ConversationService`, and a thinker says which
conversation it works on in one of three ways:

- **By default** its conversation is temporary: new, named after the thinker's job, and
  gone once that job's retention ends.
- **`mintConversationId()`** starts a new durable conversation, for a chat that will be
  resumed. It is written to the store at the first user message, titled from that message.
- **`setConversationId(id)`** resumes an existing one, and fails if no store holds it.

One job owns a conversation at a time. A second thinker that asks for it waits until the
first releases it, up to 30 seconds, so two writers never collide and a handed-over
conversation continues exactly where the previous thinker left it.

To keep conversations across restarts, give the service a store:
`setPersistentStore` for a durable one, and `setSessionStore` for a fast one consulted
first. Both are interfaces your application implements over the storage it already has;
every call names the user acting, and a conversation belongs to its user. The service saves
at each boundary of the exchange: a user message in, an answer out, or an exchange that
ended abnormally. A store writes what `ConversationPersistenceSnapshot.toJson()` gives it and
reads it back with `fromJson`. A restored conversation brings back its messages, objective,
tools, artifacts and declarations. Each artifact comes back with its whole values and with the
summaries a model was shown of it, so none is made a second time; the thinker that resumes it supplies the rest, and the next
call picks its model again. Only a last turn still waiting for its answer takes the
response handler the restore is given. A restored turn that the model answered before the
save carries none, and renders as it did while the conversation was live: its content, then
the reply line of the handler the conversation is asked with now. A turn followed by
another turn, a summary or a message added while the model worked, renders as its content
alone.

## Reading a conversation as text

`Transcript.render(conversation)` writes a conversation out for a person or a judge: each
message under its role, tool calls with their arguments, tool results against the call
they answer. A thinker keeps its last run's transcript as `transcript()`, and a benchmark
shows it to the judge.

## How it works inside

The channel contract, the objective map and its freeze, the cache breakpoint placement, token
accounting, the output budget chain, persistence and ownership are in
[Inside conversations](HARNESS_CONVERSATION_INTERNALS.md), for those working on the runtime
itself.

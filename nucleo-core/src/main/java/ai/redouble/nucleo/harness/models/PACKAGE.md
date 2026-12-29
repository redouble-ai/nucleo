# Package: ai.redouble.nucleo.harness.models

Code that names a model breaks in three ordinary ways. The model retires and the name stops
answering. The application moves to a customer whose account reaches the same model through
another provider, under another name. Or a cheaper model turns out to be good enough, and
the name is written in forty places. In each case the fix is an edit to code that had
nothing wrong with it.

Nucleo keeps model names out of code. A job says how much model its work needs, and the
deployment says which model that is. The first half is a **grade**, the second is the
deployment's **catalog** of models, and the part of the runtime that joins them for every
call is the **picker**. This page explains all three, in the order you meet them.

## Grades: how much model the work needs

A grade is a rung on a ladder of capability, from the smallest model to the strongest:
`MICRO`, `SMALL`, `MEDIUM`, `LARGE`, `XL`, `MEGA`. A job declares the lowest rung that can
do its work, as `Grade.SMALL` does in [Hello, model](../../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/hello/PACKAGE.md)
and in [Your first agent](../../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/agent/PACKAGE.md).
The grade is the rung the work asks for. The job is served by a model of that grade when the
deployment can call one; otherwise by the nearest grade above, and when nothing above can be
called either, by the nearest grade below, with a warning in the log each time the picker
moves. A model call that is not served is worse than one served by a weaker model with a
warning, so the picker never fails while the deployment can call any model at all.

Which rung a model sits on is decided by its vendor's own tier and its generation, never by
its price: the nano, micro and lite tier is `MICRO`; mini, small, haiku, flash and luna
`SMALL`; medium, sonnet and terra `MEDIUM`; large, and a flagship one generation behind, `LARGE`; the
vendor's current flagship `XL`; and `MEGA` is above the flagship. An open-weight model with
no tier name goes by its parameters, the active ones per token for a mixture of experts. The
discovery applies this rule when it writes an entry
([Discovering an account's models](discovery/PACKAGE.md)), and a person moves a model in
the catalog when it is wrong.

Two things follow. A job asking for less than the deployment can call is served from above,
with a warning, so a deployment with one strong model runs every job up to that model's
grade on it. A job asking for more than the deployment can call is refused with a
`ModelResolutionError` naming what to provide: work that runs on a weaker model than it
declared loses quality with nothing in its result to say why, and a missing credential is
better seen as an error. Both directions are settings. `ModelSettings.fallbackToWeaker`, off
by default, lets the nearest grade below serve such a job with its warning, which is how a
deployment with one small model runs code written for the whole ladder.
`ModelSettings.fallbackToStronger`, on by default, switches the upward direction off for a
deployment that would rather refuse than stray.

One more value sits beside the rungs: `Grade.CEILING`, the strongest model this application
may call, whatever that is. A job that always wants the best model available, a chat with a
person waiting on it for example, declares `CEILING`; it is served from `MEGA` downward,
whatever the fallback flags say, so it runs on `MEGA` where the deployment can call a `MEGA`
model the application's compliance envelope permits and on `XL` where it cannot. `CEILING`
is never a grade a model carries.

## The catalog: which models exist and what they cost

The catalog is a file, `models.json`, with one entry per model the deployment may call.
An entry is one model on one provider: the same Claude model reached through Anthropic's
API and through Amazon Bedrock is two entries, with two ids, two prices and two sets of
limits, and the same identity. An entry from the Anthropic library's shipped catalog reads:

```json
{ "id": "claude-opus-5-direct", "identity": "opus-5", "grade": "XL", "provider_key": "anthropic-direct",
  "wire_model_id": "claude-opus-5", "max_context_tokens": 1000000, "max_output_tokens": 128000,
  "supports_vision": true, "supports_documents": true, "thinking_mode": "ADAPTIVE",
  "tpm": 2000000, "rpm": 1000, "input_price_per_million": 5.0, "output_price_per_million": 25.0 }
```

- `id` is the name the deployment uses for the entry: in its pins, in the log, on the record
  of every call the entry served.
- `provider_key` names the **provider**, the library that knows how to call this model on
  this service (Anthropic's API here; the provider pages later in this part describe each
  one), and `wire_model_id` is the name that provider sends.
- `grade` is the entry's rung on the ladder.
- `tpm` and `rpm` are the account's tokens and requests per minute on this endpoint, which
  the runtime stays under before it sends anything.
- The prices are per million tokens, in the currency the entry states or inherits from its
  provider's defaults (`USD` here). Nucleo never converts between currencies: costs add up
  per currency, and a spending cap in one currency refuses a call priced in another.
- `listed_rates`, where an entry has it, is every rate the provider's price list states for
  the model, written by the discovery: the record of what the provider charges, tiers and
  long-context rates included. No call is priced from it unless a
  [price rule of your own](#a-price-rule-of-your-own) reads it.
- `supports_vision` and `supports_documents` say whether the model reads pictures and whole
  files such as PDFs.
- `supports_conversation_system_messages` says whether the model's API takes a system
  message between the turns of a conversation (`ModelSpec.supportsConversationSystemMessages`).
  An entry without it is a model that takes none. The [discovery](discovery/PACKAGE.md)
  writes it from the model's own answer. The Anthropic clients read it: for a model
  that says so, a tool declared after the first call is added inside the conversation, as
  the [Conversations](../conversation/PACKAGE.md) page describes.
- `cache_breakpoints` is how many prompt-cache breakpoints one request to the model may
  carry. An entry without it is a model that takes none: it caches by itself or not at all.
  What a client does with them is on the
  [Conversations](../conversation/PACKAGE.md) page.
- `max_inputs_per_call` and `max_tokens_per_call`, on an embeddings entry, are the most
  texts and the most input tokens one call to the model may carry, as the provider's API
  documentation states them. An entry without `max_inputs_per_call` is sent one text per
  call. `ModelSpec.embeddingCalls(texts)` cuts any number of texts into the lists that each
  fill one call, closing a call at these two limits or at `tpm`, whichever comes first
  ([Embedding texts as jobs](../../tools/embedding/PACKAGE.md)).
- `top_effort` is the highest reasoning effort word the endpoint accepts, such as `xhigh` or
  `max`. A call at `Depth.ULTRA_THOROUGH` sends it. An entry without it sends `high` at that
  depth, the same word as `Depth.THOROUGH`. State only a word the provider documents for that
  model on that endpoint: a word it refuses comes back as the provider's error.
- `token_density` is the density of the model's tokenizer: the tokens the provider meters for
  a text, over the tokens the encoding it is counted with gives it. Claude's tokenizer is not
  public and Anthropic changed it between generations, so a Claude entry may state its own. An
  entry without it is counted at the density of the provider's current tokenizer, 1.50 for
  Claude, the tokenizer of Claude Opus 4.7 and every later model. State `1.1` on an entry of
  a Claude model before Opus 4.7. A density of 0 or below is refused at load, and no other
  family's counter reads the field.
- `strips_earlier_thinking` says the provider drops the thinking of every turn but the newest
  before it meters a request, so an estimate counts thinking on the newest turn alone. An
  entry without it has the thinking of every turn counted, which is what Anthropic bills on
  its current models. State `true` on an entry of Claude Haiku 4.5.

**Where the file comes from.** Every provider library ships a small catalog of its own: the
current model of each family, with its public facts, list prices and the provider's
entry-tier limits. With nothing else present, the runtime runs on those, with a warning at
start-up naming the file to write. Your account reaches different models at different limits,
so the deployment writes its own file, and a run called the discovery writes it for you by
asking each provider what your credentials can call
([Discovering an account's models](discovery/PACKAGE.md)). When the deployment's file
exists it is the whole catalog, and nothing shipped in a library is read beside it. The
runtime finds it the way logback finds its configuration, the same way on every machine: the
file `-Dnucleo.models` names when it is set, else `models.json` on the classpath. An
application carries it in `src/main/resources`, as it carries `logback.xml`, and the property
is the override.

**Closing an entry.** An entry's `status` says whether it may serve new work: `OPEN` (the
default), `DISABLED` (the deployment's own decision), `DEPRECATED` (the vendor retired the
model), `UNLISTED` (the account no longer lists it) or `UNREACHABLE` (its provider is not
served where this deployment points). A closed entry is never removed: past calls priced
against it still find their price. Kept is all it is: nothing picks a closed entry.

## Pins: the deployment's choice per grade

`pins`, in the same file, is where the deployment says which entries serve each grade, in
its order of preference:

```json
"pins": {
  "SMALL": ["claude-haiku-4-5-direct", "gpt-5-mini"],
  "MEDIUM": ["claude-sonnet-5-direct"],
  "embeddings": "text-embedding-3-small",
  "decision": "kev-local"
}
```

The first id under a grade is the grade's default; the ones after it are what the
deployment wants next when the default cannot serve a request, because its credential is
missing, or because the request sends pictures the default cannot read. An id may name an
entry of a higher grade than the one it serves, never a lower one, and each id appears once
under a grade. The catalog refuses to load when a pin breaks one of these rules, so a
mistyped id fails at start-up and never at the first call. `CEILING` cannot be pinned: it
is a request, never a grade an entry carries.

`embeddings` names the one model that turns text into vectors, and `decision` the one
decision model (the third kind of model, in [Decision models](../../tools/deciding/PACKAGE.md)).
Each must name an entry of its own kind, and a `pins` key that is neither a grade nor one
of these two is refused, so a misspelled key also fails at start-up.

Pins are where a deployment's choice of model belongs: per grade, for embeddings and for
decisions. The loader checks every pin before the first call, a person changes the choice
without a build, and the discovery reports on every pinned entry. A picker class can name
models too, and a deployment is free to write one that does; what it gives up is the
check at start-up, since a model named in code is judged only when a request reaches it.
The pickers Nucleo ships name none.

## A model for one kind of work

Sometimes one kind of work is measured and found to run as well on a particular model as
on the grade's default: parsing a table row, say, at a seventh of the price. That choice
belongs to the work, not to the deployment's catalog and not to every job of the grade,
and the work is often done from several classes. A **model role** states it once:

```java
public static final ModelRole TABLE_ROW = new ModelRole("table-row", "<catalog id of the measured entry>", Grade.MEDIUM);
```

The role names the work, the entry it prefers and the grade that stands in when the entry
cannot serve. Every call doing the work declares the role where it would declare a grade:
`requireModel(TABLE_ROW, Depth.STANDARD, ...)` in a job's requirements,
`new ThinkerDeclaration(TABLE_ROW, OutputSize.COMPACT)` in a thinker, or
`conversation.setRole(TABLE_ROW)` on a conversation an `LLMCall` runs. Work done from one
class declares the role in that class; work shared by many classes shares one constant.
Nothing is registered.

The picker serves a role from its entry when the entry can serve the request: it is in
this deployment's catalog, open, its provider's library is on the classpath with a
credential, the compliance envelope permits it, it accepts what the request sends, and the
availability probe has not reported it down. Overload failover applies to it as to any
pick. Otherwise the log says once, per role and reason, which entry cannot serve and why,
and the request is served from the role's grade like any other. An entry absent from the
catalog is one of those reasons: an application ships to deployments whose catalogs it did
not write. The entry may be of any grade, since the role chose it by measurement, and the
call record carries the role's name beside the model that served it, so cost and quality
can be read per role.

## How a request finds its model

When a job is about to run, the picker chooses an entry for each model call it declared.
The shipped picker, `DefaultModelPicker`, reads the pins, and needs no code from you. It
serves a request from the first entry, in this order, that the deployment can call and that
accepts everything the request sends:

1. The grade's pinned entries, in the order written. One that cannot be called is skipped,
   and the log says once which one and why.
2. The grade's other entries, cheapest first by list price. The log says once which entry it
   chose, and that the choice was not the deployment's; pinning it makes the choice
   deliberate.
3. The same two steps at the next grade up, and so on up the ladder, the log saying once
   per job class that the grade is served from above.
4. The same two steps at the next grade down, and so on down the ladder, the log saying once
   per job class that the grade is served from below.

"Can call" means the entry is open, the provider's library is on the classpath, its
credential is present, a model served only when prompts are shared with the provider has the
Bedrock Mantle project that allows it configured (`ModelSettings.mantleLaxProject`), the
application's compliance envelope, below, permits it, and the deployment's availability probe
has not reported it down. Only when nothing the walk reached qualifies does the job fail,
with a `ModelResolutionError` that names, per provider, the credential that would serve it.
A deployment that has pinned nothing still runs: every grade is served by its cheapest
callable entry, or by the nearest grade that has one.

**Pictures and documents.** A request that sends images or whole files says so before it
runs, on the `ModelBinding` its requirements return:

```java
ModelBinding binding = wireConversation(req, Depth.IMMEDIATE, this::build);
binding.setSends(Set.of(Input.IMAGES));
```

The picker then serves it only from an entry that accepts pictures (`supports_vision`), or
whole files for `Input.DOCUMENTS` (`supports_documents`). Declaring it is required: a
request whose conversation carries an image it did not declare is refused before it is
sent. The model a request gets is therefore decided by what the code declared, and a
conversation never changes model because of something in its history.

**A context window.** A request that knows how much it may have to read declares it the
same way, in tokens:

```java
ModelBinding binding = wireConversation(req, Depth.STANDARD, this::build);
binding.setContextWindow(700_000);
```

The picker then passes over every entry whose `max_context_tokens` is smaller, exactly as
it passes over one that cannot be called: the next entry of the grade's order serves, then
the grade's other entries, then the nearest grade above. A window never moves a request to
a weaker grade. When entries could serve the request and none at or above its grade is
large enough, or stronger fallback is off and the grade has none, the request is refused
with an `UncorrectableRuntimeLLMException` that names the window declared and the largest
entry there was. The window is declared, never measured: the picker does not count the
conversation, and a request that declares none is served as before. Compaction declares
the window of the conversation it summarizes
([Compaction](../conversation/compaction/PACKAGE.md)).

**The checks every answer passes.** Whichever picker answered, the runtime checks the entry
before the call goes out: it is of the kind the request asked for (a chat model, an
embeddings model or a decision model), the compliance envelope permits it, it accepts what
the request sends, it is at least as large as the context window the request declared, and
it is open. The grade is the picker's to honour, and a picker that
serves a request from another grade says so in the log.

**The compliance envelope** is the application's standing rule about which models may see
its data at all. The host sets it once, before the dispatcher starts, with
`JobDispatcher.sealComplianceEnvelope`, and it holds for the life of the process; a
dispatcher started without one uses a fresh `DefaultComplianceEnvelope`.
`DefaultComplianceEnvelope` covers the usual rules: only these provider keys, never these
provider keys, never these models, and whether a model that is served only when prompts
are shared with the provider may be used (`setAllowDataShare`, off by default). An entry
the envelope refuses is one the shipped picker cannot call, passed over like one with no
credential; a picker of your own that answers with a refused entry is asked again at the
nearest grades, above first, then below, and a `CEILING` request from `MEGA` down.

## Embeddings and decision models

Vectors stored from one embeddings model can be compared only with vectors from the same
model, so the embeddings model is chosen once. The `embeddings` pin names it; without one,
the picker takes the first embeddings entry it can call and warns that every vector stored
from then on is tied to it. Once a process has used an embeddings model it refuses to
switch to another; changing it means migrating the stored vectors.

A decision seat is served by the `decision` pin, or without one by the first decision
entry the deployment can call whose endpoint serves that model, with a warning naming the
pin to write.

## Naming one exact entry

A job may name the entry it runs on: `requireModel(ModelSpec, Depth, ...)` in its
requirements, or `pinModel(spec)` on a model-dependent job. The picker is then skipped, and
every check above still applies except the grade, since a named entry declares none. The
spec is handed over by code that enumerated the catalog or by a person's choice, never
spelled as an id in the job. A named entry has no fallback when it is busy or down, so this
is for the rare job that must run on one model, and for measuring models one against
another, which is what [the benchmark](../../tools/benchmark/PACKAGE.md) does; work that
prefers one model but must still run when it is down declares a model role instead.

## A picker of your own

A picker class is policy over the catalog's entries: which endpoints may stand in for each
other, how availability or price weighs, what the pins cannot say. `AbstractModelPicker` is
the base: a subclass implements `pick(Seat, Situation)`, where the `Seat` is the job class,
its grade, the kind of model and the role when the work declared one, and the `Situation`
is everything known about the request (its depth, what it sends, earlier attempts, the
envelope). A request declaring `CEILING` reaches `pick` as declared, for the picker to serve
from the strongest grade it can; a request with a role reaches `pick` only when the role's
entry cannot serve it. The base keeps out a model the deployment's availability probe
reports down (`isTurnedOff`, or `whyNot` for every reason an entry cannot serve, lets a
policy pass such a model over instead), and moves new work off an overloaded endpoint onto
the same model on another endpoint; `eligibleForFailover` is where the subclass says which
endpoints may stand in for each other. `OpenModelPicker` lets any endpoint stand in, and the
Bedrock library ships `BedrockOnlyModelPicker` and `ZdrOnlyModelPicker`, which keep
substitutes on Bedrock, and on Bedrock at zero data retention. A deployment whose only
policy is the failover route extends `DefaultModelPicker` and overrides
`eligibleForFailover` alone, keeping the pins.

### What to do when a model call fails is the picker's decision

When a model call of a job fails, whatever the failure, the dispatcher asks the picker again
which entry serves the job, with the failed attempt in `Situation.getAttempts()`: the entry
that was called and the exception it raised. The picker interprets it:

- **It answers with another entry.** The job is run again on that entry, and a
  `ModelChangeRetryEvent` names the two entries and the failure
  ([Retry events](../../events/retry/PACKAGE.md))
- **It answers with the entry that failed.** The job ends as it would have: run again after
  the wait when the failure is a retry signal
  ([Retry signals](../errors/retry/PACKAGE.md)), failed with the failure when it is any other
- **Every re-run counts on the job's `getUpstreamRetries()`**, the one counter the retry
  signals count on. A job with none left fails without the picker being asked

The pickers Nucleo ships answer a failure that is no retry signal with the entry that failed,
so a deployment that has written no policy of its own sees its jobs fail where they always
did. Whether a job moves to another model after a rejected credential or a withdrawn model,
to which one and across which providers, is a deployment's own decision, and its picker is
where it is written. The resolution gate judges the picker's answer after a failure as it
judges its first one.

A policy built on `AbstractModelPicker` reads the failed attempt in `beforePick(seat,
situation)`, which runs first in every answer, before a role's entry is served and before
`pick`. What it records there with `recordProbe` is judged in the same answer, so an entry it
turns off is passed over at once.

A conversation that moves to another model continues without the first model's thinking:
`ModelBinding.resolve` drops it (`ConversationContext.dropThinking`) when the entry that
served the conversation last is another model, since a thinking block is one model's own and
another refuses the request that carries it. An entry of the same identity, the same model
on another endpoint, keeps it.

The picker is not asked in four cases: a call that already delivered streamed text to its
consumer, which is never run again; a guardrail's refusal or a provider's refusal of the
content, because routing around a refusal defeats it; a seat pinned to one entry, which is
not the picker's to answer; and a job that ended on anything but a model call.

The deployment declares its picker once, at start-up, with `ModelPickers.use(picker)`, or
names a class without constructor arguments in `ModelSettings.pickerClass`. A picker may
name models; when it does, those choices are checked only when a request reaches them,
where a pin is checked at start-up.

## A price rule of your own

What a call costs is computed by the model's spec, `ModelSpec.cost(TokenLedger)`, and every
figure the runtime reports comes from it: the cost of a finished call, the most a
reservation can cost, the spend a cap is checked against. The rule every shipped spec prices
by reads the entry's four prices: uncached input at the input price, cache writes and reads
at their rates, output at the output price.

Providers bill some models by rules those four numbers do not express: a higher rate for
the whole call once the prompt passes a length, a rate per deployment zone or service tier,
a cache write priced by how long it is held. Nucleo ships none of those rules. A spec class
of your own states one by overriding `cost`, and claims the entries the rule is for by
overriding `match`:

```java
public class LongPromptSpec extends StandardModelSpec {
    private Integer longPromptTokens;

    public Integer getLongPromptTokens() {return longPromptTokens;}

    public void setLongPromptTokens(Integer longPromptTokens) {this.longPromptTokens = longPromptTokens;}

    @Override
    public int match() {
        return longPromptTokens != null ? super.match() + 1 : 0;
    }

    @Override
    public Cost cost(TokenLedger usage) {
        Cost standard = super.cost(usage);
        return usage.inputTokens() > longPromptTokens ? new Cost(standard.amount() * 2, standard.currency()) : standard;
    }
}
```

The catalog names no class. Every entry is loaded into every spec class on the classpath,
each class says how well it fits, and the best fit is kept:

- `match()` is asked of an instance the entry has already filled, so a class answers from
  its own fields. Above, an entry that states `long_prompt_tokens` is this class's, and any
  other entry is not.
- 0 means the entry is not this class's. `StandardModelSpec` answers 1 for every entry, so
  an entry no class claims is a standard one. A subclass answers `super.match() + 1` when
  its own check passes. `AbstractModelSpec.DEFINITELY_MINE` is the answer of a class written
  for exactly this entry, and is kept over any other.
- On equal answers the class with fewer classes between it and `AbstractModelSpec` is kept,
  and of two at the same distance the one whose name sorts first. A superclass is therefore
  kept over its subclass, and the choice is the same on every start. So a subclass that
  overrides `cost` and not `match` is never chosen, and prices stay as they were.
- A class is found by naming it in
  `META-INF/services/ai.redouble.nucleo.harness.models.AbstractModelSpec`. It needs a public
  constructor without arguments.
- A property an entry states that its class has no field for is passed over, and the
  runtime's load names it in one warning. That is how facts a provider adds wait in the
  catalog for the class that reads them: the class ships later, and the entries become its
  own without the catalog being touched.

- The usage is one call's, never a sum of calls, because a provider applies its rule to a
  request. Totals are sums of costs.
- The usage is the provider's own ledger class, so a spec can read a fact that ledger
  carries beyond the four token counts.
- The rates a rule needs are on the entry: `getListedRates()` returns every rate the
  provider's price list states for the model, by the name the provider gives the row, as
  the [discovery](discovery/PACKAGE.md) last read them; it is null for an entry with none.

## How it works inside

The catalog loader, provider links, per-entry token translations, the resolution gate in
full, availability probes and overload failover are in
[Inside the catalog and the picker](HARNESS_MODELS_INTERNALS.md), for those working on the
runtime itself. How a conversation's tokens are counted, which the spec hands to its
provider, is in [Tokens](../tokens/PACKAGE.md).

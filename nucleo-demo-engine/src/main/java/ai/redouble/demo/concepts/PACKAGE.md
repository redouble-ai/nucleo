# The concepts page

Five things a Java engineer already knows, which an agent needs as much as anything else that
runs in an application, each shown running on one page: scope, artifacts, exceptions,
admission and the benchmark. Every section runs the code of the
[examples](../../../../../../../../nucleo-docs/CONTENTS.md#examples) in this process, against
the models your own credentials reach, and draws what happens as it happens.

## Running it

The page is part of [the demo](../../../../../../../../nucleo-demo/src/main/java/ai/redouble/demo/PACKAGE.md),
on both of its hosts: open `concepts` in the title bar, or `/concepts.html`. It runs on the
credentials and the models set up in the demo's first step.

While the process has no credential or no catalog, the page opens with a notice that says which
is missing and leads to that step. With no credential the admission section still runs whole,
since it calls no model, and every other section ends in the runtime's message naming what to
provide.

`nucleo-concepts-demo` is a Spring Boot application that serves this page alone, for a talk, on
port 8081, so it can run beside the demo. It has no setup step of its own. With the credential
exported as [Set up and run the demo](../../../../../../../../AGENTS.md) describes, it runs on
the catalog the demo made:

```
cd nucleo-concepts-demo
java -Dnucleo.models=../nucleo-demo/src/main/resources/models.json -jar target/nucleo-concepts-demo.jar
```

## The sections

Each section opens with one line and a fold, "What this shows", that says in a paragraph what
its run demonstrates.

**Scope.** The reply to customer Smith's email, from [A scope that holds across agents](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/workflowscope/PACKAGE.md),
written twice side by side as customer support, who may read every customer's orders: unbound,
and bound to customer Smith. The email names Jones, who referred Smith, and asks about "the
latest order". The page lists every call the runtime ran or refused, at every depth, with the customer
it names and its outcome as the runtime reported it. A call the runtime refused at submission
arrives as that job's failure, published by the dispatcher with the refusal, and the page shows
the text the model read. Each column ends in the reply to Smith. Unbound, the search reads
Jones's orders and the reply reports Jones's later order; bound, that lookup is refused two
agents below the binding and the reply reports Smith's own.

**Artifacts.** The two paths of [Data the model cannot alter](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/artifacts/PACKAGE.md),
run side by side on the delayed orders of customer C-400. On the left, `PassByCopyDoer`: one
model call reads the forty orders as text and writes the delayed ones back, every value its own
tokens. On the right, `HandoffAgent` hands them to `DelayNoticeAgent` by reference, and the
page shows what the notice agent received: from the first agent's model, its `artifactRefs`;
from the runtime, the records shown under `=== ARTIFACTS ===`, read from the notice agent's
request as it was sent (the trace carries it with
`setIncludeRequests`), with a check that none of the other orders' numbers appears in that
request and that `customer_orders` is not offered. Under both, each received order is set field
by field against the record the tool built. The page's "Prompt injection" field holds an
instruction that tries to alter the orders on the way, by default to move each promised date a
day later; it is sent to both sides as part of the question. The copy can follow it, the handoff
cannot.

**Exceptions.** `ShipmentAgent`, the order agent of [Your first agent](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/agent/PACKAGE.md)
with one more tool, `CarrierTrackingTool`, whose service is down. One question meets a
malformed order number (`InvalidInputException`, correctable), an order that does not exist
(`ResourceNotFoundException`, correctable) and the broken service (`SystemException`, not
correctable). Neither tool's description says how an order number is written, so the model
learns it from the refusal and can correct the call. For each failed call the page shows the
top of the stack trace, the exception's class and the two frames it came from, beside the
text the model read and whether it was told it may fix the call.

**Admission.** One batch of 90 pieces of work (`CallBatch`), sixty calls to a model and
thirty that need none, run twice side by side. The model is a fake one, `FakeModel`: it counts
tokens against a limit per minute and refuses a call that does not fit with a 429, and each side
has its own. On the left, `RetryRun`, with no part of the runtime: the work goes to an executor,
and a refused call sleeps for a random exponential backoff, up to a minute, and tries again,
keeping its thread while it sleeps; its box counts down the seconds left of the sleep. The form chooses what it runs on: a pool of 32
threads, of 8, or virtual threads. In a pool the sleepers soon hold every thread, and the work
that needs no model waits behind them; with more threads it waits less and more calls are
refused, and on virtual threads it does not wait, and the most calls are refused. On the right, `AdmissionDrill`
submits every item as a `BatchItemTool` job that declares its tokens, so admission sends a call
only when the model has room for it: none is refused, a waiting call holds nothing, and the work
that needs no model runs at once. The page draws every piece of work as a box with the tokens it
costs and how often it was refused, with two gauges: the threads, and the model's utilization,
the share of its limit used since the start, with what admission keeps for the call at the head
of its line shown apart. It ends with both sides' time, requests, refusals, utilization and the
share of the threads' time that was work.

**Benchmark.** The order agent raced on every model of every grade the deployment can call,
judged blind by the strongest against a reference run, as
[Racing a grade](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/benchmark/PACKAGE.md)
describes. A model whose provider cannot serve a call fails its run there and then
(`RacedOrderAgent`), so a model that is down does not hold up the table. Before the race, a
spoiler lists the models it will run, by grade. The race draws in the demo's own table (the
engine's `race.js`): one row per run, live, sorted by the judge's score, cost and score
coloured from green to red, the judge's verdict folded under each row. Under it, the cheapest
and the dearest of the models with the top score.

## Endpoints

Every run endpoint answers with newline-delimited JSON, the lines [Inside the
demo](../../../../../../../../nucleo-demo/src/main/java/ai/redouble/demo/DEMO_INTERNALS.md)
documents for the agent run and the benchmark.

`ConceptRuns` holds what each of them does; a host adds its framework's routes and nothing else,
the two Spring applications through one controller, `ConceptsController` in `nucleo-demo-spring`,
and the Quarkus host through `ConceptsResource`. A request a run cannot serve is refused before
its stream opens, with status 400 for what is wrong with the request and 409 for what the
deployment lacks.

- `GET /concepts/setup` - `setupPage`: where this application sets models up, null in one that has no such page
- `POST /concepts/scope` - `{bound, email}`: the reply to Smith's email, unbound or bound to Smith
- `POST /concepts/artifacts/copy` - `{customerId, question}`: the orders passed on by copy
- `POST /concepts/artifacts/handoff` - `{query}`: the orders passed on by handoff, every model turn carrying its request as sent
- `POST /concepts/exceptions` - `{query}`: the shipment agent
- `GET /concepts/admission/batch` - the batch both sides of the admission section run, and the model's tokens per minute
- `POST /concepts/admission` - the batch through admission
- `POST /concepts/admission/retry` - `{workers}`: the batch retried on 429, on a pool of that many threads, or on virtual threads when `workers` is null; its lines are documented on `RetryRun`
- `GET /concepts/benchmark/models` - the catalog ids of the models a race runs now
- `POST /concepts/benchmark` - `{query, runs}`: the race, at least one run per model

`NucleoConceptsApplicationTest` runs the page's door, the whole admission drill and a model
section's refusal with no credential, `ConceptsEndpointsTest` the drill on Quarkus, and
`RetryRunTest` the retrying side.

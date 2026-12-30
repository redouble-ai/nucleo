# Package: ai.redouble.nucleo.tools

Your application already has operations it trusts: look up an order, file a claim, send a
notice. A model is good at a different thing: deciding which order a customer means, what to
check next, and when it knows enough to answer. This package is where the two meet. It gives
you three kinds of work to write, and every agent in Nucleo is built from them.

## Tools, thinkers and doers

A **tool** is one of your operations, packaged so that a model can ask for it to be run. It
takes an input bean, returns an output bean, and carries a name and a description the model
reads to decide when to use it. It does the actual work - a query, an API call, a
calculation - and while it runs it holds what the work needs, a database connection or an
HTTP client, and gives it back when it ends. [Your first
tool](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/tool/PACKAGE.md)
writes `OrderStatusTool`, which finds an order by its number.

A **thinker** is an agent. It gives a model an objective - its instructions and the input it
was given - and a set of tools, its palette, and runs a loop: the model reads the situation
and either asks for tools to be called or answers. Nucleo runs the calls, shows the model what
came back, and asks again, until the model answers in the class the thinker declared. [Your
first agent](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/agent/PACKAGE.md)
writes `OrderAgent`, whose palette is `OrderStatusTool`.

A **doer** does the same job as a thinker - it calls tools and agents and returns a typed
answer - with the order of the work written in Java instead of chosen by a model. [Your first
doer](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/doer/PACKAGE.md)
writes `CustomerReportDoer`, which looks up every order of a customer at once and then asks a
model one question over the results.

Thinkers and doers are tools themselves: `Thinker` and `Doer` both extend `Tool`. Anything
that can call a tool can call an agent or a doer. Your code runs all three the same way - set
the input, submit it to the `JobDispatcher`, wait for the result - and an agent's palette can
hold another agent or a doer beside plain tools.

### Choosing between a thinker and a doer

The question is who decides what happens next: your code or the model.

| The work | Write |
|----------|-------|
| Known steps over data that varies | a doer (`AbstractDoer`) |
| Steps the model should choose from what it reads | a thinker (`AbstractThinker`) |
| Branching you can write as if/else | a doer |
| Behavior that adapts to what the tools return | a thinker |
| Retrying with backoff | a doer |
| Correcting itself when a tool refuses its input | a thinker |

Both hold no resources, both can run for hours, and both can be called as tools.

## Why thinkers and doers hold nothing

An agent runs for minutes, waiting on a model most of that time. A database connection
should be held for milliseconds. If an agent held a connection while it waited, a hundred
agents running at once would exhaust any connection pool.

So Nucleo splits the work in two. Tools do the work and hold resources while they do it.
Thinkers and doers - orchestrators, together - coordinate and hold nothing: they submit jobs,
wait on the handles, and each job gets its own resources, runs, and gives them back.

| | **Tools** | **Thinkers and doers** |
|---|-----------|-------------------|
| **Purpose** | Do a single thing | Coordinate many things |
| **Resources** | Held while the tool runs | None |
| **Duration** | Milliseconds to seconds | Minutes to days |
| **Timeout** | Always one | None: they only wait on tools, and every tool has its own |
| **Examples** | Search a database, call an API, extract text | Run the tool loop, fan out and in, pipelines |

The result is that you write plain, single-threaded Java. You write a tool that queries the
database and a thinker that calls tools, and you never manage connection pools, threads,
timeouts or cleanup. Nucleo:

1. **provides resources** when your code runs, and not before,
2. **releases them** when your code finishes, and not after,
3. **enforces a timeout** if your code takes too long,
4. **isolates failures**, so one tool cannot break another.

A tool's timeout is 30 minutes unless its constructor sets another with `setTimeout`; the
built-in tools set their own, from one second for the clock to six minutes for a model call.
An orchestrator refuses a timeout: `setTimeout` on a thinker or doer throws. While an
orchestrator waits on a handle it blocks a virtual thread, which costs next to nothing.

## Writing a tool

[Your first tool](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/tool/PACKAGE.md)
shows the whole shape: extend `AbstractTool<I, O>`, name and describe the class with
`@ToolName` and `@LLMDescription`, ask for resources in `getRequirements()`, and do the work
in `execute`. Every tool needs a public constructor taking the parent,
`public MyTool(Identifiable parent)`: when a model calls the tool, Nucleo builds a fresh
instance through it, with the calling agent as the parent, so each call has an instance of
its own.

A tool, its input, its output and their fields are all described the same way:
`@LLMDescription` is what the model is told, and `@DisplayName` is the name people see. On a
field the name is also written into the schema as `title`, so the model learns the word a
person will use for it.

What `@LLMDescription` says is the default. A deployment can keep its own wording of a
tool's description, and of its input's and output's fields, outside the code:
[Descriptions kept outside the code](../harness/annotations/PACKAGE.md).

`@ToolDescription`, the earlier way to describe a tool and mark it read-only, is deprecated
and will be removed in 1.0. A tool that still carries it is read as before.

Every tool needs a description: a tool class that carries neither annotation is refused when
it is registered, and so is a tool an MCP server lists without one. The description reaches
the model as a `Prompt`, so the prompt guardrails of the application check it as they check
any other text the model reads.

### A tool that needs another tool or a skill

A tool can depend on other tools and on skills. `@Requires` names what it cannot work
without, `@Suggests` what it works better with:

```java
@ToolName("search_cases")
@LLMDescription("Searches the support cases")
@Requires("record-search")
@Suggests("get_case_thread")
public class CaseSearchTool extends AbstractTool<CaseSearchInput, CaseSearchResult> {
```

The rules, wherever a thinker is offered the tool, in its palette or in the catalog its model
pulls from:

- **Required** - the dependency is held from the first turn: a required tool is in the
  palette, a required skill in the conversation
- **Suggested** - the dependency is added to what the model may pull in; the tool is
  offered whether or not its suggested dependencies are
- A dependency grants nothing. It passes the same admission a declaration would: the
  application's admission rules, the sub-agent's caller and the thinker's impact ceiling
- A tool whose required dependency is refused, or that no tool or skill of the process
  provides, is not available. It stays out of the palette, and the model that asks for it
  or calls it is told which dependency is missing and why, so it can decide what to do
  instead. A suggested dependency that is refused or missing is left out
- Dependencies are transitive, and two capabilities may require each other

A dependency is a name, so it can name a tool an MCP server offers. Tools and skills share
one name space: a skill cannot be registered under a
tool's name, nor a tool under a skill's. Both annotations are inherited, so a base class
states what all its tools need. A skill states its dependencies in its `SKILL.md`:
[How an agent gets a skill](../prompt/skill/PACKAGE.md#how-an-agent-gets-a-skill).

### A result with a long field

A tool whose result holds a text or a structure too long to show a model in full returns an
artifact: the output class extends `AbstractArtifact`, carries a `@TypeAlias`, and marks the
long field `@LLMSummarizable`. The model then holds the result by reference, sees the field
as a summary, and reads the whole value with `get_artifact_field` when it needs it
([Artifacts](../harness/artifacts/PACKAGE.md), [Answers as Java
objects](../harness/schema/PACKAGE.md)). A tool that returns many items returns a
`ListArtifact` of them. A thinker's answer with a long field extends
`ArtifactThinkerOutput` for the same reason ([The thinker
families](thinking/PACKAGE.md)).

`@LLMSummarizable` on a field of a class that is no artifact is refused: the dispatcher does
not start. To be told at compile time, on the line of the field, give the compiler the
annotation processor:

```xml
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-compiler-plugin</artifactId>
    <configuration>
        <annotationProcessorPaths>
            <path>
                <groupId>ai.redouble</groupId>
                <artifactId>nucleo-processor</artifactId>
                <version>${nucleo.version}</version>
            </path>
        </annotationProcessorPaths>
    </configuration>
</plugin>
```

### Saying how far a tool's effect goes

A tool declares its impact with `@Impact`, one of the three values of `ToolImpact`, in order:

1. `READ_ONLY`: the tool changes nothing
2. `REVERSIBLE`: it changes something, and what was there before the call can be restored
3. `IRREVERSIBLE`: what it changes cannot be put back

`OrderStatusTool` declares the first:

```java
@ToolName("order_status")
@LLMDescription("Look up one order by its number: its status, its customer, the date it was promised for")
@Impact(ToolImpact.READ_ONLY)
```

The declaration is a promise the author makes and a reviewer can check. It decides where the
tool may run: a thinker bound to a ceiling (below) is offered the tools at or below it and
nothing else. It is what the model reads about the tool, in the tag after its description.
And it is what a client is told when the tool is served over MCP.

A tool that declares nothing is held to be `IRREVERSIBLE` wherever a rule is enforced, so a
tool nobody reviewed and a tool that deletes never have to be told apart. Nucleo names it in a
warning in the log, once, when it is first registered, and the model reads `impact unspecified`
in its tag: nobody asserted more about it.

The declaration lives in the code and nowhere else. `@Impact` is never read through the
deployment's annotation store ([Descriptions kept outside the
code](../harness/annotations/PACKAGE.md)), so nothing stored outside the code can set or
change a tool's impact. It is not inherited: a subclass of a tool declares its own.

A tool is read-only when nothing anyone observes afterwards has changed. Reads of every kind
qualify: database SELECTs, HTTP GETs and search endpoints, pure computation, model calls,
reading files, reading the artifact registry. A model call qualifies because the model
returns text and changes nothing the next caller can see. A tool that writes or deletes
database rows or files, sends mail or messages, or otherwise leaves the environment
different from how it found it is not read-only.

What counts is the observable result, whatever bytes were written along the way. Bookkeeping
a service creates in order to answer a read does not count: a search engine caching the page
it fetched, or a document-parsing service holding an uploaded copy and a job record so it
can return the text, are how the read works, and nothing downstream differs because they
happened. That is why a document-parsing tool is read-only although it uploads bytes and gets
job ids back: it is how an agent reads a PDF. Producing a new document from an input is a
read as well, since the input and everything else stay untouched.

A tool is reversible when no call to it destroys anything: whatever existed before the call
still exists after it, and whatever the call added can be taken away again.

- Adding a comment, a note, a tag or a draft is reversible
- Changing a value is reversible when the earlier value is kept and can be restored, and
  irreversible when it is overwritten
- Deleting is irreversible, unless the record is only marked as deleted and can be restored
- Anything that leaves the application is irreversible: mail, a message, a payment, an order
  placed with another system. It destroys nothing, and it cannot be recalled

A doer or a thinker may declare `READ_ONLY` or `REVERSIBLE` only when everything it can reach
is at or below that impact. For a doer that means every job it submits. For a thinker it
means its whole palette, through any agents in it, and a palette that cannot grow above that
impact. The way to make that hold is to bind the thinker to the same ceiling in its
constructor (below): its catalog, what `request_tools` can grant it and every sub-agent it
starts are then held to it. A fan-out doer running a worker the caller chose can never
declare either.

`sub_thinker` has the impact of the thinker that holds it. A sub-agent takes everything
from the thinker that calls it, its ceiling included, so a call to `sub_thinker` can change
what its holder can change: in a thinker bound to a ceiling it reads that ceiling and stays
in the palette, and in a thinker nothing binds it reads `irreversible`.

`request_tools`, `find_tools` and `request_skill` are read-only whatever they list: showing
the tools there are and activating one changes the thinker's own palette and nothing outside
it. What a bound thinker can be granted is held by its catalog, which holds the tools within
its ceiling alone, and by the check at every call.

A tool that is not a class of your own states its impact through `ToolProvider.impact()`,
which answers null when nothing declared one.

`@ReadOnly`, the earlier mark of a tool that changes nothing, is deprecated and will be
removed in 1.0. A tool that still carries it is read as `@Impact(ToolImpact.READ_ONLY)`, and
a tool that carries it beside an `@Impact` that says otherwise is refused when it is
registered. `ToolProvider.readOnly()` is deprecated with it: a provider that overrides it is
read as before.

### Telling the model how heavy a tool is

The model sees each tool's description with a short tag after it, such as
`[api call, weight: 10, read-only]`. The last word is the tool's impact: `read-only`,
`reversible`, `irreversible`, or `impact unspecified` for a tool that declared none.
`@ToolWeight` sets the rest: the kind of work
(`ToolType.IN_MEMORY`, `DATABASE`, `API_CALL` or `THINKER`), a weight from 0 to 100 as `min`
and `max`, and for an agent the `level`, how many layers of agents sit beneath it. The model
uses it to spend effort in proportion, for example to skip a heavy agent for a trivial
question. A tool without the annotation is tagged as an API call of weight 10, and an agent
as a thinker of weight 20 to 80. `@DisplayName` gives the tool the name that progress
notifications show a person.

### Values known only at runtime

A tool's input schema is generated from its input class. The class can state a parameter's
type and meaning, but not a set of values that exists only once the application is running:
the columns of a table, the names in a registry. A model told "a column name" guesses one, is
refused and calls again; a model told the names never guesses. For such a parameter, declare
`@SchemaRefinedBy(SomeRefiner.class)` on the tool. The `SchemaRefiner` (with a public
no-argument constructor) is given the input class and the generated schema, and writes the
names in as an `enum`.

The refiner runs once per tool provider, and the one refined schema then reaches everyone who
reads it: the tool definition the model sees, the MCP publication in every dialect, and the
check that judges a call, which refuses a wrong name with the accepted names listed and the
guess left out. A refiner that fails is a defect of the tool and throws, so a tool never
publishes the schema that invites the guessing the refiner exists to end. A typical use is a
refiner per table: the sortable columns written in under the sort parameter, the grouping
columns under the grouping, every visible column under the filter.

### When a tool fails

A tool reports failure by throwing a typed exception that says whose problem it is, and the
thinker passes its explanation to the model. `InvalidInputException` means the caller asked
the wrong way, and its message says how to ask right, so the model can correct the call and
try again. `ResourceNotFoundException` means the thing asked for by its id does not exist.
`ExternalServiceException` means a service the tool depends on failed, and trying the same
call again will not help. The whole family is in [Failures that
behave](../harness/errors/EXCEPTIONS.md).

`execute` declares `throws LLMReadableCheckedException`, so the body ends with one catch for
everything else it can throw:

```java
catch (Exception e) {
    throw LLMReadableCheckedException.unwrap(e);
}
```

`unwrap` passes typed failures through unchanged, reports anything else as a failure the
caller can read, and lets the runtime's own retry signals through - upstream throttling, a
correction of the model's answer, an escalation after a truncated answer - so the broad catch
never turns something the dispatcher knows how to retry into a failure. A signal is let
through only for the job whose own body raised it. The failure of a job you awaited, its
retries spent, comes through `unwrap` as that failure, and your job does not run again.

A tool that calls an external service with a value the model supplied wraps that one call
with the parameter it was made for:

```java
String xml;
try {
    xml = client.getAsXml(path);
}
catch (Exception e) {
    throw LLMReadableCheckedException.wrapWithContext(e, "EPO OPS", "patentNumber", input.getPatentNumber(), "fetching the claims");
}
```

`wrapWithContext` keeps the distinction between what the model can fix and what it cannot. A
failure the model can fix (a 400, a 404 on a fetch) comes back as an `InvalidInputException`
naming the parameter as the model knows it, so the model knows which of its inputs to change.
Any other failure, or a raw `IOException`, comes back as an `ExternalServiceException` naming
the service and the step. Retry signals pass through it as through `unwrap`. The tool's own
checks (a missing parameter, a status it classifies itself) stay outside the wrap, and the
catch with `unwrap` stays for the rest of the body. `EPOClaimsTool`, `PubMedFetchTool` and
`WebFetchTool` are written this way.

### A tool that asks a model one question

Some tools are one exchange with a model: summarize this text, classify this message. Such a
tool extends `AbstractModelDependentTool<I, O>`, passes the grade of model it needs to the
constructor, and lets Nucleo hold the model for it. `AnalyzeViolationTool`, which judges
whether a guardrail refusal was the agent's mistake or an attempt to steer it, is the whole
pattern:

```java
public AnalyzeViolationTool(Identifiable parent) {
    // A small, fast grade suffices for security analysis
    super(parent, "ANALYZE-VIOLATION", Grade.SMALL);
    // 6 min: hung-call guard for one LLM call - cold start, long reasoning, and in-call retry
    // can run far past the typical few seconds. A ceiling, not expected latency (matches LLMCall).
    setTimeout(Duration.ofMinutes(6));
}

@Override
public JobRequirements getRequirements() {
    JobRequirements req = new JobRequirements();
    // ViolationAnalysisOutput is a verdict with a short explanation: a handful of fields
    wireConversation(req, Depth.STANDARD, OutputDeclaration.of(OutputSize.COMPACT), ViolationAnalysisOutput.class, INSTRUCTIONS);
    req.setRequiresTransaction(false);
    return req;
}

@Override
public ViolationAnalysisOutput execute(JobResources resources, JobContext<ViolationAnalysisOutput> context) throws LLMReadableCheckedException {
    try {
        context.publish("Calling security analysis model", 30);
        ViolationAnalysisOutput output = converse(resources);
        context.publish("Analysis complete", 100);
        return output;
    }
    catch (Exception e) {
        throw LLMReadableCheckedException.unwrap(e);
    }
}
```

`wireConversation` builds the request once: the tool's input written out as the prompt,
followed by the instructions, with the output class as the answer the model must give.
`converse` sends it and returns the answer as that class. An answer that does not fit goes
back to the model as a correction, up to twice, exactly as an agent's answer does ([Answers as
Java objects](../harness/schema/PACKAGE.md)). A tool whose request the prompt cannot express,
one carrying images or files, builds the conversation itself and passes it to the other
`wireConversation`, and is corrected the same way. `QuickLLMQuestionTool` is the reference
implementation. A tool that calls no model at all stays on `AbstractTool`. Every exchange
with a model inside Nucleo itself goes through this same base, an agent's turn included, so
what is said here about wiring, reservation and correction holds for every call the runtime
makes.

### Running on one exact model

Everything that holds a model seat - a thinker, a one-call tool, the call a thinker makes each
turn - implements `ModelDependent`. It declares a grade, and `pinModel` can pin it to one
exact catalog entry for a run instead. Pinning a thinker pins every call it makes, so its
whole conversation runs on that entry. A pin skips the picker and nothing else: the checks on
what may serve the work still apply. [Measuring the grade a job
needs](benchmark/PACKAGE.md) uses this to race one job on every model of its grade, and [The
catalog, grades and the picker](../harness/models/PACKAGE.md) explains grades.

## Writing a thinker

[Your first agent](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/agent/PACKAGE.md)
shows the shape of a thinker working toward one answer: extend
`SingleObjectiveThinker<I, O>`, whose input extends `ThinkerInput` and whose answer extends
`ThinkerOutput`, and then

- pass a `ThinkerDeclaration` to the constructor (below),
- set the answer handler in the constructor, `setAnswerHandler(new PojoResponseHandler<>(OrderAnswer.class))`;
  without one the first turn fails, since the thinker cannot read an answer whose type it
  does not know,
- return the instructions from `getSystemPromptText()`, annotated `@StaticPrompt` so a
  deployment can substitute them ([Prompts](../prompt/PACKAGE.md)),
- return the palette from `declareDefaultTools()`.

`declareDefaultTools()` runs inside the base class's constructor, before your constructor's
body, so it cannot read fields your constructor sets. A palette that depends on the input
belongs in `reconcileToolRegistry()` (below).

Beside the tools you declare, every thinker is given `get_current_time`, since a model does not
know what day it is, four tools for reading its artifacts in full, `get_artifact_field`,
`search_artifact_content`, `read_rows` and `read_artifacts` ([Artifact
tools](../harness/artifacts/tools/PACKAGE.md)), `sub_thinker` for delegating part of the work
(below), and any tool registered for all thinkers with
`ToolHub.getInstance().registerSystemWideTool`. When it declares tools or skills the model
may ask for, it is also given `request_tools` and `request_skill` ([Palettes and the tool
registry](registry/PACKAGE.md)), and `find_tools` when the tools it may ask for are too many
to list ([Finding a tool in a long catalog](sommelier/PACKAGE.md)).

### What a thinker declares

Every thinker states three things about the model it needs, and none has a default: a
thinker without its `ThinkerDeclaration` does not compile.

- **Grade**: the lowest rung of model that can do the work, from `Grade.MICRO` to
  `Grade.MEGA`, or `Grade.CEILING` for the strongest model the deployment serves. The
  deployment's picker turns the grade into a model on every call. A thinker doing the work
  of a `ModelRole` declares the role in place of the grade, `new ThinkerDeclaration(TABLE_ROW,
  OutputSize.COMPACT)`, and the picker serves the role's entry when it can
  ([A model for one kind of work](../harness/models/PACKAGE.md)). A caller may raise the
  grade for a particular run with `setGrade`, which drops a declared role. `QuickLLMQuestionTool` is the one tool whose
  grade comes with its input: it is how code or a model asks one question without writing a
  thinker, so the asker names the rung in `QuickLLMQuestionInput.grade`, which is required.
- **Output size**: how much answer each turn may produce. It becomes the turn's `max_tokens`
  and the amount reserved against the provider's rate limit. Choose it by the shape of your
  answer class, sized for the largest turn the thinker produces, since a turn may be a tool
  call or the final answer: `OutputSize.VERDICT` for a label, a boolean or a one-field class;
  `COMPACT` for a class with a handful of fields, a short list, a tool call with its
  arguments; `STANDARD` for a rich class, a list of records or a table, the typical final
  answer; `EXTENDED` for a written section, a report or a long list of extractions; `MAX` for
  as much as the model can produce. Unless the catalog entry declares its own budgets, the
  rungs are 1,024, 4,096, 16,384 and 32,768 tokens, each capped at the model's own limit. A
  thinker whose answer fits no rung declares a count instead: `new ThinkerDeclaration(grade,
  tokens)`, or `setOutputBudget(int)` later.
- **Depth**: how hard to work, from `Depth.IMMEDIATE` to `Depth.ULTRA_THOROUGH`. It comes with
  the input, `ThinkerInput.depth`, `STANDARD` unless the caller sets another, and a thinker
  called by another thinker never works deeper than its caller (a sub-agent of a thinker
  above `STANDARD`, one level below it). The model reads the depth as
  an instruction, and the catalog entry turns it into a budget of reasoning tokens.

`OutputSize.STANDARD` and `Depth.STANDARD` share a name on purpose. Import neither enum
statically, so every line says which STANDARD it means.

A turn that runs out of room is re-run once with the model's full output allowance. That is a
safety net for a thinker one rung too low. When a deployment records its model calls, the
output tokens of a thinker's calls show its real size, and the smallest rung above the
largest is the declaration; a thinker whose calls stop on `MAX_TOKENS` needs the next rung.
The declaration can also carry a comfort window, a compaction trigger and whether the
summary of a whole history is asked for ahead (`setSummaryAhead`) for long
conversations ([Conversations](../harness/conversation/PACKAGE.md)).

### What happens on each turn

The model is sent the objective, the conversation so far and the definitions of the tools in
the palette. It replies with tool calls or a final answer.

Tool calls of one turn run at the same time: every call is submitted before any is awaited,
so a turn that asks for three lookups waits for the slowest one. A tool that changes the
turn's own palette or conversation, such as `request_tools`, finishes before the next call
is submitted. Each result goes back to the model, and so does each failure, as the
explanation of the exception the tool threw: the model sees why a call failed and whether
trying again can help, and nothing in your thinker has to handle it.

A final answer is read into your answer class. A final answer that cannot be read goes back
to the model as a correction, whatever made it unreadable: a reply that does not state
`final_answer` is not in the format, and a reply that states `final_answer: true` with no
answer has nothing to read. A reply that states `final_answer: false` and calls no tool is
answered with a request to call a tool or give the final answer. An answer that does not fit
goes back to the model to be corrected ([Answers as Java
objects](../harness/schema/PACKAGE.md)); the artifacts it names are looked up
([Artifacts](../harness/artifacts/PACKAGE.md)); and the checks the thinker declares in
`declareValidationGuardrails()` run against it while the conversation is still open. A check
that refuses the answer sends the reason to the model as a correction, and the model answers
again with everything it knows ([Scope and the trust boundary](guardrails/PACKAGE.md)).

A thinker stops after `SingleObjectiveThinker.DEFAULT_MAX_ITERATIONS` turns, 50, unless
`setMaxIterations` sets another limit. A run that reaches the limit ends without an answer,
and the thinker's result is null. A conversation that outgrows the model's window is compacted
first ([Conversations](../harness/conversation/PACKAGE.md)).

The final answer of a thinker your code submitted is also published as a `ContentStreamEvent`,
for a frontend watching the run. A thinker called as a tool returns its answer to the thinker
that called it instead.

### Changing the palette while the agent runs

`addTool` and `removeTool` change a thinker's palette from outside. For a palette that follows
the thinker's own state, override `reconcileToolRegistry()`: it runs before every turn, and
what it leaves registered is exactly what the model sees and may call. Keep it idempotent -
the same state produces the same registry however often it runs - which is easy because
`ToolRegistry.register` and `unregister` do nothing when the registry is already as asked.
Call `super.reconcileToolRegistry()`, which offers `sub_thinker`, `request_tools` and
`request_skill`. [Palettes and the tool registry](registry/PACKAGE.md) covers the catalog a
model may request tools from and the rules that admit them.

### A thinker that can only look

A supervisor, an auditor or a reviewer should observe without acting. Any thinker can be bound
to tools that change nothing by passing `true` as the third argument of its constructor:

```java
public class MySkeptic extends SingleObjectiveThinker<SkepticInput, SkepticOutput> {
    public MySkeptic(Identifiable parent) {
        super(parent, new ThinkerDeclaration(Grade.MEDIUM, OutputSize.STANDARD), true);   // read-only for its whole life
        setAnswerHandler(new PojoResponseHandler<>(SkepticOutput.class));
    }

    @StaticPrompt
    @Override
    protected String getSystemPromptText() {
        return """
            Check every order status the reply states against the order itself, and say
            which statements the lookup confirms and which it does not.
            """;
    }

    @Override
    protected List<Class<? extends Tool>> declareDefaultTools() {
        return List.of(OrderStatusTool.class);
    }
}
```

`SkepticInput` and `SkepticOutput` are the author's own `ThinkerInput` and `ThinkerOutput`.

A bound thinker is harmless by construction instead of by the care of whoever chose its
tools. The model is never shown a tool that changes things, and a call to one is refused as a
mistake it can correct. That lets a caller hand over a superset: the tools of every thinker a
doer supervises can be passed in wholesale, and what survives is exactly their observational
part. The caller does not curate, and so cannot curate wrongly. Each tool withheld is logged,
so a palette that shrank can be told apart from one that was never filled - which matters
when a skeptic reports it could not verify something.

The binding is a constructor argument held in a `final` field, because what makes a
supervisor trustworthy is that it never ran anything that changed something; a switch could
only promise "read-only from now on". It is available on `AbstractThinker`,
`SingleObjectiveThinker`, `ReactiveThinker`, `ChatThinker` and `AbstractToollessThinker`, so
it combines with any shape of thinker. It also travels: every sub-agent of a bound thinker,
every agent it calls as a tool, and their own descendants are bound too, which is why a
bound thinker keeps `sub_thinker`, and a flow bound to
one case keeps both its case and its binding through every delegation ([Scope and the trust
boundary](guardrails/PACKAGE.md)).

### A thinker that can work and cannot do lasting damage

Between a thinker that may only look and one that may do everything stands one bound to the
tools whose changes can be undone. The third constructor argument takes a `ToolImpact`, the
ceiling the thinker is held to for its whole life:

```java
public class OrderDesk extends SingleObjectiveThinker<DeskInput, DeskOutput> {
    public OrderDesk(Identifiable parent) {
        super(parent, new ThinkerDeclaration(Grade.MEDIUM, OutputSize.STANDARD), ToolImpact.REVERSIBLE);
        setAnswerHandler(new PojoResponseHandler<>(DeskOutput.class));
    }
}
```

1. The thinker is shown, granted and allowed to call only the tools whose declared impact is
   at or below its ceiling. Under `REVERSIBLE` those are the read-only and the reversible ones
2. A tool that declared no impact is withheld and refused, like one declared irreversible
3. A call to a tool above the ceiling is refused as a mistake the model can correct, however
   the tool reached the thinker
4. The ceiling travels as the read-only binding does. Where a thinker has a ceiling of its own
   and inherits another, the lower one holds: a flow can narrow what it was given and can
   never widen it

Passing `true` is the same as passing `ToolImpact.READ_ONLY`. A ceiling of
`ToolImpact.IRREVERSIBLE`, like no ceiling, withholds nothing. `getImpactCeiling()` answers
the ceiling a thinker is held to, its own or an inherited one, and null when nothing binds it.

### Other shapes of thinker

`SingleObjectiveThinker` works toward one answer. A chat turn over a conversation that lasts
is a `ReactiveThinker` or a `ChatThinker`, and a single model call with no tools that still
wants a thinker's declaration and checks is an `AbstractToollessThinker`. [The thinker
families](thinking/PACKAGE.md) compares them.

A decision model writes no text: it reads a state and typed questions and answers each with a
probability over options the caller declared. An agent on one is `DecisionThinker`, an
orchestrator over a palette of tools that turn artifacts into artifacts: code computes the
legal moves from the types, the model ranks them, and the answer is the artifacts it selects.
[What a decision model is](deciding/PACKAGE.md) says what a decision model is good and bad at,
and when to use it instead of the thinkers above.

## Agents calling agents

Because a thinker is a tool, it can sit in another thinker's palette. The coordinator's model
sees every entry as a tool it may call, and Nucleo handles the difference between a tool that
answers in a second and an agent that works for minutes:

```java
public class ResearchCoordinator extends SingleObjectiveThinker<ResearchQuery, Report> {
    public ResearchCoordinator(Identifiable parent) {
        super(parent, new ThinkerDeclaration(Grade.LARGE, OutputSize.EXTENDED));
        setAnswerHandler(new PojoResponseHandler<>(Report.class));
    }

    @StaticPrompt
    @Override
    protected String getSystemPromptText() {
        return """
            Answer the research question from the literature, the web and the data, using
            the agents and the tool you are given.
            """;
    }

    @Override
    protected List<Class<? extends Tool>> declareDefaultTools() {
        return List.of(
            LiteratureAggregator.class,    // Thinker - runs for 5 minutes
            WebAggregator.class,           // Thinker - runs for 3 minutes
            DataAnalysisTool.class         // Tool - runs for seconds
        );
    }
}
```

`LiteratureAggregator` is the literature agent of `nucleo-ext-lit` ([Literature
search](../../../../../../../../nucleo-ext-lit/src/main/java/ai/redouble/nucleo/ext/lit/PACKAGE.md)).
`ResearchQuery`, `Report`, `WebAggregator` and `DataAnalysisTool` stand for the author's own
input, answer, agent and tool.

Three things change when a thinker is called as a tool:

- **It works no deeper than its caller.** The depth the caller's model gives it is lowered to
  the caller's own when it asks for more.
- **It sees only the artifacts it is handed.** The data its caller holds does not flow in on
  its own: the caller's model lists the references of the artifacts it passes in the input's
  `artifactRefs`, and the called agent can read those and nothing else. The artifacts it
  selects for its own answer come back to the caller exactly as its tools produced them
  ([Artifacts](../harness/artifacts/PACKAGE.md)).
- **Its failure is its caller's information.** When it fails, the caller's model reads the
  failure as the result of that call and can try another way.

### Letting the model delegate: `sub_thinker`

Every thinker working at `Depth.STANDARD` or deeper is offered `sub_thinker`, which starts a
sub-agent on a part of the problem the model chooses. The model writes the sub-agent's
objective, the depth it should work at, the references of the artifacts it hands over, and a
list of exclusions. As with any agent called as a tool, the sub-agent can read only the
artifacts listed in `artifact_refs`; a reference that appears in the objective alone is not
handed over. The sub-agent has every tool of its parent, works at its parent's grade, and
answers with a `SubThinkerOutput`: a summary of its findings, its reasoning, and the artifacts
it found, which reach the parent intact.

A sub-agent works at most one level of depth below its caller: the depth the model asks for
is lowered to that. The step stops at `STANDARD`, so a `STANDARD` thinker's sub-agents work
at `STANDARD`. A sub-agent may itself delegate only when it was started at
`Depth.THOROUGH` or deeper, so a `THOROUGH` thinker's sub-agents, working at `STANDARD` at
most, do their work directly, and an `ULTRA_THOROUGH` thinker gets two levels. Every chain of
sub-agents ends, whatever the model asks for. A thinker whose sub-agents must work at its own
depth overrides `AbstractThinker.subAgentsWorkOneLevelBelow()` to return false; its
sub-agents are then capped at its own depth, their own sub-agents step down again, and
bounding the chain is that author's to do. It carries its
parent's scope and read-only binding.

```json
{
  "tool": "sub_thinker",
  "input": {
    "query": "Investigate hepatotoxicity signals for «artifact:link:patent~a7f3b2»",
    "depth": "STANDARD",
    "artifact_refs": ["«artifact:link:patent~a7f3b2»"],
    "exclusions": ["mechanism of action", "pharmacokinetics"]
  }
}
```

The exclusions keep parallel sub-agents apart. When a model starts several over the same
material, it lists in each the topics the others are covering, and the sub-agent's
instructions tell it to leave those alone and pick searches that steer away from them. Without
that, sub-agents over one corpus tend to find the same top results and reach the same
conclusions.

A thinker changes when it offers `sub_thinker` by overriding `delegationThreshold()`.

## Writing a doer

[Your first doer](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/doer/PACKAGE.md)
shows the shape: extend `AbstractDoer<I, O>` and write `execute(JobContext<O> context)`,
which declares `throws LLMReadableCheckedException`. Waiting on a handle throws checked
exceptions of its own, so the body sits in a `try` whose catch is
`throw LLMReadableCheckedException.unwrap(e)`. The code reads as sequential Java, and every
job the doer submits gets its own resources for as long as it runs; a doer that takes two
hours wastes nothing.

A doer submits its jobs through three helpers, which record the order the work ran in:

- **`submitInStep(job)`** for work done one after another. Each call is the next step, so a
  doer that calls A, then B, then C records them as steps 1, 2 and 3.
- **`nextStep()`, then `submitInCurrentStep(job)`** for work done at the same time. Claim a
  step once with `nextStep()` and submit every parallel job with `submitInCurrentStep`: jobs
  that share a step are recorded as having run in parallel.
- **`submitInCurrentStep(job, dependencies)`** for work that must wait for other jobs: the job
  is held until every job in `dependencies` has finished, and reads their results through
  `JobContext.getDependencyResults()`.

Submit every child through these helpers. A job submitted straight to the dispatcher carries
no step, and the record of the run has no place for it. A thinker's turns are numbered the
same way without your help: each turn's model call and the tools it asked for share the
turn's number.

## Putting agents together

Nucleo imposes no topology. The patterns are built from the pieces above:

| Pattern | Built as |
|---------|----------------|
| **Pipeline** (A → B → C) | A doer waiting on each job before submitting the next |
| **Fan-out / fan-in** | A doer submitting N jobs in one step and collecting their results |
| **Hierarchy** | A thinker with other thinkers in its palette |
| **Router** | A doer or thinker choosing one specialist for the input |
| **Debate** | A doer running a proposer and a critic, then a judge over both answers |
| **Voting** | A doer running N solvers and an aggregator that depends on all of them |
| **Escalation** | A doer running a job at a small grade, and again at a larger one (`setGrade`) when the answer falls short |

### Pipeline

```
Input → [Job A] → [Job B] → [Job C] → Output
           │          │          │
           └── get ───┴── get ───┘
```

Each job waits for the one before it: the doer submits A, waits, submits B, waits, submits C.

### Fan-out / fan-in

```
                 ┌─► [Job 1] ─┐
                 │            │
Input → [Doer] ──┼─► [Job 2] ─┼──► Aggregate → Output
                 │            │
                 └─► [Job N] ─┘
                   (parallel)
```

The doer submits one job per item, collects every result and combines them.

A fan-out is general enough to write once, as a doer of your own that serves every list: the
calling thinker passes the reference of a list artifact, the name of a worker tool and an
instruction; the doer runs a fresh worker per item (a tool or a thinker alike), checks every
typed result, and returns a new `ListArtifact` in the order of the items. `nextStep` and
`submitInCurrentStep` are all it needs from Nucleo.

### Hierarchy (agents as tools)

```
                    [Coordinator Thinker]
                            │
              ┌─────────────┼─────────────┐
              ▼             ▼             ▼
        [Sub-Thinker]   [Tool]      [Sub-Thinker]
              │                           │
        ┌─────┴─────┐               ┌─────┴─────┐
        ▼           ▼               ▼           ▼
     [Tool]      [Tool]          [Tool]      [Tool]
```

The coordinator's model decides which agents to call, and each runs its own tool loop.

### Router

```
                 ┌─► [Legal Specialist] ────┐
                 │                          │
Input → [Router]─┼─► [Medical Specialist] ──┼─► Output
                 │                          │
                 └─► [Financial Specialist]─┘
                   (one path per request)
```

The router classifies the input and hands it to one specialist; only that path runs.

### Voting

```
        ┌─► [Solver A] ─► answer₁ ─┐
        │                          │
Input ──┼─► [Solver B] ─► answer₂ ─┼─► [Vote] → Output
        │                          │
        └─► [Solver C] ─► answer₃ ─┘
              (parallel)
```

The same input goes to several solvers (different models or instructions), and the answers are
combined by majority, by weighted vote or by a judging model.

### Escalation

```
Input → [Cheap/Fast] ──► confident? ──yes──► Output
                              │
                              no
                              │
                              ▼
                       [Expensive/Capable] ──► Output
```

A small, fast model answers first; when its confidence falls below a threshold, a larger model
answers.

### Debate

```
        ┌─► [Proposer] ─► position ─┐
        │                           │
Input ──┤                           ├─► [Judge] → Output
        │                           │
        └─► [Critic] ───► critique ─┘
```

Two agents argue positions, and a judge picks one or combines them. The exchange can repeat.

## When things fail

Tools throw `LLMReadableCheckedException` subclasses. Code where a checked exception cannot
propagate - a stream, a callback, reading an enum - throws `CorrectableRuntimeLLMException` or
`UncorrectableRuntimeLLMException`. The thinker hands either kind to the model: a correctable
failure lets it fix its parameters and try again, an uncorrectable one tells it to take
another approach.

The loop itself fails in a few ways:

- **The model returns no response.** The thinker fails with
  `ExternalServiceException("LLM", ...)`.
- **The model answers with neither tool calls nor a final answer.** A `SingleObjectiveThinker`
  tells it so and asks again. A `ReactiveThinker` asks once for the answer, and fails with
  `SystemException("AgentLoop", ...)` when the second reply is empty too.
- **The conversation no longer fits the model.** It is compacted at once, everything that may
  be summarized into one summary, and the call is retried; when it still does not fit, the
  thinker fails with `ContextOverflowException`. A conversation marked non-compactable is not
  touched and fails with `NonCompactableContextException` instead. In a chat, the user's
  messages are kept word for word, each with the answer it replies to.

Where a failure ends up depends on how the thinker was called:

| Called as | What happens |
|-----------|--------------|
| A chat turn (`ReactiveThinker`) | The turn fails with the cause; the conversation is rolled back to the last user message and keeps a marker saying why, and the next message resumes it |
| A tool of another thinker | The caller's model reads the failure as the result of that call |

## Threads

| Part | How it is used |
|------|----------------|
| `ToolRegistry` | Safe to share between threads |
| A thinker | One thread, one conversation per instance |
| A tool | One instance per call |

## Tools that come with Nucleo

[Built-in tools](builtin/PACKAGE.md) lists the tools any thinker can declare: exact date and
rate calculators, the clock, one question to a model, summarizing text of any length, and
fetching a web page. Tools on an MCP server join a palette the same way as a class
([Calling MCP servers](../mcp/PACKAGE.md)). A question for a decision model - which team, is this
urgent, how severe, are these two the same - is one job, `DecisionCall`: a `DecisionRequest`
in, the answers with their probabilities out, on the deployment's decision model. It is never
in a palette ([What a decision model is](deciding/PACKAGE.md)). Texts are embedded by
`EmbedCall`: `EmbedCall.forTexts` turns any number of texts into the jobs that embed them,
one per call to the embeddings model
([Embedding texts as jobs](embedding/PACKAGE.md)).

## How it works inside

The class hierarchy, the model-seat and one-call tool mechanics, the benchmark's internals,
how the read-only binding is enforced, the loop turn by turn, the answer-shape boundary, the
reconcile hooks and the meta-tool providers are in [Inside tools, thinkers and
doers](TOOLS_INTERNALS.md), for those working on the runtime itself.

> **Example:** [Your first tool](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/tool/PACKAGE.md),
> [Your first agent](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/agent/PACKAGE.md) and
> [Your first doer](../../../../../../../../nucleo-examples/src/main/java/ai/redouble/examples/doer/PACKAGE.md) - one
> order lookup as a tool, handed to a model as an agent's palette, and fanned out by a doer.

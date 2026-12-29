# Package: ai.redouble.nucleo.tools.registry

A thinker's palette is the set of tools its model is shown and may call ([Tools, thinkers and
doers](../PACKAGE.md)). Which tools those are is a decision about what an agent may do, so it
is made in code, before the model sees anything. This page explains how a palette is built:
the tools a thinker always has, the tools its model may ask for while it runs and the rules
that decide whether it gets them, the skills it may pull in the same way, and what a
read-only binding does to all of it.

## The tools a thinker always has

A thinker's palette starts with what it declares:

- **`declareDefaultTools()`** returns tool classes, as in `OrderAgent`.
- **`declareDefaultProviders()`** returns tools that are not classes of your own, such as the
  tools of an MCP server ([Calling MCP servers](../../mcp/PACKAGE.md)). A tool that is not a
  class reaches a palette as a `ToolProvider`, the description Nucleo keeps of every tool: its
  name, its description, the schema of its input, its impact, and how to build
  it for a call. `addTool(provider)` adds one to a running thinker.

To these every thinker adds the tools registered for all thinkers
(`ToolHub.getInstance().registerSystemWideTool`), `get_current_time`, the four artifact tools
`get_artifact_field`, `search_artifact_content`, `read_rows` and `read_artifacts`, and
`sub_thinker` while it works at `Depth.STANDARD` or deeper.

## Tools the model may ask for: `request_tools`

A palette that holds every tool a thinker might ever need costs tokens on every turn and
distracts the model. The alternative is a catalog: tools the thinker is allowed to use but
that are not loaded until its model asks. A thinker declares its catalog by overriding
`declareCompatibleTools()` and returning a `ToolSelector`:

```java
@Override
protected ToolSelector declareCompatibleTools() {
    ToolSelector sel = new ToolSelector("ai.redouble.nucleo.ext.lit");
    sel.addToolPackage("ai.redouble.nucleo.ext.patent.epo");
    sel.addClass(SomeSpecificTool.class);
    return sel;
}
```

A selector takes tool classes, whole packages (every class in the package itself, not its
subpackages, that carries `@ToolName`), and providers. While the catalog is not empty, the
thinker's palette holds `request_tools`. Its input lists the catalog's tool names, each with
the tool's own description, as the only values the model may send, so the model can ask for
what the catalog holds and nothing else. A tool it asks for is checked by the admission rules
(below), added to the palette, and callable from the next turn on; a refused name comes back
with the reason. The catalog is shown to the model only through that input, never as text in
the prompt.

A model that already knows a catalog tool may call it by name without asking first. Such a
call is checked by the same admission rules, the tool is added to the palette, and the call
runs; a refusal comes back with the reason and nothing runs. A conversation that continues
on a new thinker still shows the model the tools it was granted earlier, and this is how it
goes on using them. The description of `request_tools` tells the model so: a tool already
among its tools is called directly, without being activated again. A name that is in neither the palette nor the thinker's catalog for the
turn is answered "Unknown tool".

A tool the model activated does not stay for the whole run. When a compaction makes one
summary of the conversation's history, the thinker releases the tools that came from the
catalog on the model's request: they leave the palette, and their definitions are no longer
sent ([Compaction](../../harness/conversation/compaction/PACKAGE.md)). A tool goes only
when the catalog still offers it and admission grants it again at that moment, so the model
gets it back the way it got it the first time, with `request_tools` or with a call by name.
The turn after the compaction names each released tool with its description.
`ToolRegistry.admittedFromCatalog` is the record of which tools came that way; a tool the
thinker declares, or that its code adds, is not among them and is never released. A skill
the model asked for with `request_skill` is released at the same moment and under the
same conditions, and `request_skill` brings it back.

A catalog of more than `SommelierSettings.listedTools` tools, 30 as shipped, is not listed.
The input of `request_tools` then names no tool and takes any name, a name the catalog does
not hold comes back rejected, and the palette also holds `find_tools`, to which the model
states what it needs and which answers with the tools that fit
([Finding a tool in a long catalog](../sommelier/PACKAGE.md)).

`ToolHub` resolves a thinker class's catalog once and keeps it. Code that connects a tool
source while the application runs, an MCP server for example, widens a thinker class's catalog
with `ToolHub.getInstance().registerCompatible(thinkerClass, providers...)` or
`registerTool(thinkerClass, toolClass)`, without rebuilding any thinker. A thinker narrows its
catalog per turn by overriding `reconcileCatalog`: a tool removed there is neither listed nor
admitted.

## The rules that admit a requested tool

A tool in the catalog is not yet granted. When the model asks for it, `ToolHub` runs the
admission guardrails that apply, and the tool joins the palette only when every one of them
passes. Rules are registered on the hub for a thinker class (or `null` for every thinker) and
match the requested tool by its class, by its name or a glob of names such as `"github_*"`, or
by a predicate over its provider:

```java
ToolHub.getInstance().registerAdmission(ResearchCoordinator.class, "github_*", CodeAccessGuardrail::new);
```

`ResearchCoordinator` and `CodeAccessGuardrail` stand for your own thinker and admission
guardrail. The third argument builds a fresh guardrail per check from the requesting thinker.
The guardrail runs as that thinker's child and gives one answer whichever way the model reaches
the tool, through `request_tools` or by calling it by name.
The admission guardrails a tool class declares itself run as well. A guardrail's refusal reaches the model
as the reason the tool was not granted, and a guardrail that crashes, or a rule whose guardrail
cannot be built, reaches it as an internal error, never as a verdict. The rules registered on
the hub run when a tool is asked for and at no other time; a call to a tool the thinker
already holds meets only the admission guardrails the tool declares itself.

A sub-agent holds at most its parent's tools. It starts with those its parent holds, and adds
from the catalog only what its parent would be granted and it is granted itself: `ToolHub`
judges a `SubThinker`'s request as the thinker that started it first, with every rule and
guardrail that thinker would meet and up the whole chain of sub-agents, and then as the
sub-agent. A rule registered for `SubThinker` governs what sub-agents add and leaves what they
started with. The guardrails that judge a request as the parent run as the parent's children
and are recorded under it, so one thinker's rule may run from several threads at once. A
thinker closes its catalog to its sub-agents in `reconcileCatalog`; removing a tool in
`reconcileToolRegistry` leaves it in the catalog. Outside the guarantee: a named thinker held
as a tool is its own agent with its own palette, a `ToolRegistryAware` tool that writes to the
registry it is handed is the application's own code, and a tool the parent removes after a
sub-agent was built stays with that running sub-agent. Every grant and refusal goes through this one door, so the record
of what a model asked for and what it got is complete. [Scope and the trust
boundary](../guardrails/PACKAGE.md) explains the kinds of guardrail.

## Skills the model may pull in: `request_skill`

A skill is a packaged set of instructions ([Skills and skilljars](../../prompt/skill/PACKAGE.md)).
A thinker names skills it always runs with in `declareDefaultSkills()`, and skills its model
may pull in while it runs in `declareCompatibleSkills()`, which returns a `SkillSelector`:

```java
@Override
protected SkillSelector declareCompatibleSkills() {
    SkillSelector sel = new SkillSelector("delegation");
    sel.addBundle("ai.redouble.skills.");
    return sel;
}
```

A selector names skills exactly, by a prefix of their bundle id (so one line offers a whole
skilljar), or all skills the registry holds (`addAll()`). It is read when `ToolHub` first
resolves the thinker class's catalog, and the catalog is kept from then on;
`ToolHub.getInstance().registerCompatibleSkills` widens it later. A name the registry does not
hold is logged and skipped, so a missing bundle never takes the thinker down.

While the catalog is not empty, the palette holds `request_skill`, built like `request_tools`:
the catalog's names are the only values its input accepts. A skill the model asks for passes
the skill admission rules (`ToolHub.registerSkillAdmission`, by skill name or glob, or by a
predicate over the skill) and is then attached to the conversation: its instructions go with
every later call. `reconcileSkillCatalog` narrows the catalog per turn.

## Read-only palettes

A thinker bound to tools that change nothing ([Tools, thinkers and doers](../PACKAGE.md)) has
every tool not declared read-only removed from what its model is shown, each removal logged,
and any call to such a tool refused. The check at the call is the one that holds, since a
palette can grow after the model was shown it: through `request_tools`, a system-wide tool, or
a direct `addTool`.

The catalog of a read-only thinker holds only its tools declared read-only. Its `request_tools`
and `find_tools` therefore list, find and grant those and no other, a request by name for a
tool that changes something is refused, and so is a call to one. `request_skill` stays as it
is, because admitting a skill changes the conversation's instructions and nothing outside it.

## Palettes under a ceiling

Read-only is the lowest of the ceilings a thinker can be bound to. A thinker bound to
`ToolImpact.REVERSIBLE` is held by the same rules one step up:

1. Its model is shown the tools declared `READ_ONLY` or `REVERSIBLE` and no other, each
   removal logged
2. Its catalog holds those alone, so `request_tools` and `find_tools` list, find and grant
   those and no other
3. A call to a tool declared `IRREVERSIBLE` is refused, and so is a call to a tool that
   declared no impact

`request_tools` itself is read-only whatever its catalog holds, as `find_tools` and
`request_skill` are, so it stays in every bound palette: listing tools and activating one
changes nothing outside the palette. The ceiling is held by the catalog, which for a bound
thinker holds nothing above it, and by the check at every call.

## How it works inside

The `ToolProvider` contract, the registry's rules for names and duplicates, the two
enforcement points of the read-only binding, the meta-tools behind `request_tools` and
`request_skill`, and the tests that pin them are in [Inside palettes and the tool
registry](TOOLS_REGISTRY_INTERNALS.md), for those working on the runtime itself.

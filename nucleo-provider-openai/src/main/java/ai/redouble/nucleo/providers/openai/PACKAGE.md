# ai.redouble.nucleo.providers.openai

OpenAI's API is also the API many other services speak: self-hosted model servers,
aggregators that route to many vendors, Microsoft's Azure. This library,
`nucleo-provider-openai`, calls all of them. It connects to OpenAI itself, to any endpoint
that speaks OpenAI's API, to Azure AI Foundry, and to Azure OpenAI's embedding models.

## What it connects to, and the credential each needs

| Provider key | Connects to | Credential |
|---|---|---|
| `openai` | OpenAI's chat models, on its Responses API | `OPENAI_API_KEY` |
| `openai-chat-completions` | the same models on OpenAI's older Chat Completions API, for an entry that must be called there | `OPENAI_API_KEY` |
| `openai-embeddings` | OpenAI's embedding models | `OPENAI_API_KEY` |
| `openai-compatible` | any endpoint that speaks Chat Completions | `OPENAI_COMPATIBLE_API_KEY` and `OPENAI_COMPATIBLE_API_KEY_HOST` |
| `openai-compatible-responses` | such an endpoint that speaks the Responses API | the same |
| `openai-compatible-embeddings` | the embedding models of such an endpoint | the same |
| `azure-foundry-openai` | the chat models deployed on an Azure AI Foundry resource | `AZURE_FOUNDRY_API_KEY` and `AZURE_FOUNDRY_API_KEY_HOST` |
| `azure-openai-embeddings` | embedding deployments on an Azure OpenAI resource | `OPENAI_API_KEY` and `OPENAI_API_KEY_HOST` |

In a secret store of the deployment's own, the three credentials are `openai-api-key`,
`openai-compatible-api-key` and `azure-foundry-api-key`, each with its key and, where the
table names one, its host. [Set up and run the demo](../../../../../../../../../AGENTS.md)
says how a credential reaches the runtime.

**OpenAI's two APIs.** OpenAI serves its models on two APIs. The Responses API is the one
where a reasoning model can reason and call tools in the same turn, so `openai` uses it;
`openai-chat-completions` exists for an entry that must be called on the older one.

**An OpenAI-compatible endpoint.** The host is the API root the paths are appended to. The
Hugging Face router, `https://router.huggingface.co/v1` with a Hugging Face access token
that has the "Inference Providers" permission, reaches every model the router serves. A
local server works the same way, `http://localhost:11434/v1` for Ollama. A root without a
scheme is refused with the accepted forms named. The library ships no catalog entries for
these providers, because the models behind such an endpoint are the deployment's to know:
an endpoint that lists its models, as the router does, is filled in by the discovery, and
one that does not needs its entries written in the deployment's `models.json`. A deployment
with several such endpoints subclasses `OpenAICompatibleProvider` once per endpoint, each
with its own provider key and credential id.

**Azure AI Foundry.** The key is the resource key and the host is the resource's hostname,
such as `my-resource.services.ai.azure.com`. The provider serves the models deployed on the
resource under OpenAI's API: the Azure OpenAI models and the other vendors Azure sells in
that form. The discovery lists the resource's deployments by the names the people who
created them gave them; the library ships no entries, since those names are the
deployment's. Claude on Foundry is served under a different API and is not this provider's.
The discovery also reads Microsoft's public retail price list for the region the resource
answers from, and writes onto each deployment's entry every rate the list states for its
base model, the Global and the Data Zone rates side by side (`listed_rates`). It writes no
price: the listing does not say which type a deployment is, so the entry's prices stay as a
person typed them, and the report names an entry whose price is neither type's.
Embedding deployments on an Azure OpenAI resource are not listed at all: their entries are
written in the deployment's `models.json`, and the discovery keeps them as written.

## What it serves

Chat with tool calls in OpenAI's own format, pictures, streaming through OpenAI's own
client, and the reasoning effort of the request's depth on reasoning models (`low`, `medium`
and `high`, and at `Depth.ULTRA_THOROUGH` the `top_effort` the catalog entry states); and
embeddings. The library ships a small
catalog of OpenAI entries with the public facts and OpenAI's tier-1 limits, used when the
deployment has no `models.json` of its own. OpenAI lists no rate limits; each response
carries the account's limits in its `x-ratelimit-*` headers, and the discovery's one call per
model writes them into the catalog. An embeddings call through `OpenAICompatibleEmbeddingsClient`
or `AzureOpenAIEmbeddingsClient` reports them the same way: its `EmbeddingsResponse` carries the
response headers under `getProviderHeaders()` and, when the endpoint states a limit, the limits
under `getRateLimitInfo()`, so an embeddings entry's `tpm` and `rpm` are measured as a chat
entry's are.

**Prompt caching.** A model whose catalog entry states `cache_breakpoints` is one that
takes cache breakpoints, GPT-5.6 and later, on OpenAI and on Azure AI Foundry alike; the
shipped entries of those models state four, and the price of a cache write, which these
models bill at 1.25 times the input price. Such a model is told to store only what is marked
(`prompt_cache_options.mode: explicit`), and the client marks the content parts the
conversation's messages allow, on both APIs: the system content, the end of the
conversation and the message before it, the messages stated `ALWAYS` or `PREFERRED`, and
the first message. A message stated `NEVER`, and everything after it, is sent without being
stored. A model whose entry states none is sent no cache field and caches the start of
every request by itself. What a
message can state is on the
[Conversations](../../../../../../../../../nucleo-core/src/main/java/ai/redouble/nucleo/harness/conversation/PACKAGE.md)
page.

Whatever an endpoint answers is checked before your code sees it. An answer that is not an
answer, a body that is not JSON, a reply with no message, a tool call with no name, fails
by name and is never passed on as empty. A rate limit, an exhausted quota, a server error
and an unreachable endpoint each reach the runtime as what they are, so it waits, retries or
stops accordingly. Neither the key nor the conversation appears in any failure's message.
Through OpenAI's own client, a failure of a chat call states the request id OpenAI gave it
(the `x-request-id` header of the error response), which is what OpenAI's support asks for;
a failed embeddings call carries the id in its call record.

## How it counts tokens

OpenAI's own chat models tokenize with `o200k_base`, which the runtime ships, so the `openai`,
`openai-chat-completions` and `azure-foundry-openai` providers count a conversation exactly.
An OpenAI-compatible endpoint serves models of other families whose tokenizers are not known
here, so `openai-compatible`, `openai-compatible-responses` and the embeddings providers count
with the neutral `cl100k_base` at 1.0. Tool definitions, tool calls and tool results go as
native JSON and are counted as their text form, the name or call id with the JSON they carry.
OpenAI rewrites a tool definition into a shorter form of its own before a model reads it and
bills that, so on OpenAI's own endpoints a definition is counted at 0.77 of its text form
(`OpenAIContextEstimator.TOOL_DEFINITION_BILLED_SHARE`), the least share measured against
billed input; a compatible endpoint counts it whole.
An image is priced by OpenAI's published rule: scaled to fit 2048 pixels on its long
side and 768 on its short side, cut into 512-pixel tiles, 85 tokens plus 170 per tile; an
image whose size cannot be read from its header costs 85 or four tokens per KB of its bytes,
whichever is more. A thinking block is never sent and costs nothing; a reasoning item the
Responses API returned is replayed, and since its content is encrypted it is counted by the
length of its JSON, at the 28.67 characters OpenAI bills as one token
(`OpenAIContextEstimator.REASONING_ITEM_CHARS_PER_TOKEN`). A response's usage takes the
provider's prompt total as the input, its cached count as the cache reads, null when the
response carries no cached detail, and its cache-write count as the cache writes, zero when
the response carries none, as on a model that caches by itself. How the
runtime uses these numbers is in
[Tokens](../../../../../../../../../nucleo-core/src/main/java/ai/redouble/nucleo/harness/tokens/PACKAGE.md).

## How it works inside

The encoders, the two dialects and their transports, the Azure Foundry wiring, the rules a
third party's answers are held to and the listings are in
[Inside the OpenAI provider](PROVIDERS_OPENAI_INTERNALS.md), for those working on the
runtime itself.

# Package: ai.redouble.nucleo.tools.embedding

Embedding texts as jobs. The contract:

1. `EmbedCall.forTexts(parent, texts, purpose)` takes any number of texts and returns the
   jobs that embed them, one per call to the deployment's embeddings model, in the order
   of the texts. It submits nothing: you submit the jobs
2. The texts are cut into as few calls as the model's catalog entry allows. A call closes
   at whichever limit it reaches first: `max_inputs_per_call` texts, `max_tokens_per_call`
   input tokens, or the model's tokens per minute (`tpm`). An entry that states no
   `max_inputs_per_call` gets one text per call
3. Each job is one provider call. It is admitted on the model's limits with the tokens of
   its own texts, retried on its own, and recorded with what the provider billed for it
4. An `EmbedResult` holds one vector per text of its job, in order, and `firstIndex`: where
   the job's first text stood in the list you passed
5. A text that alone is more than one call may carry is refused by `forTexts`, naming its
   position, before any job exists

## Embedding the chunks of a document

In a doer, with the chunks in hand:

```java
nextStep();
List<JobHandle<EmbedResult>> handles = new ArrayList<>();
for (EmbedCall call : EmbedCall.forTexts(this, chunks, EmbeddingPurpose.DOCUMENT)) {
    handles.add(submitInCurrentStep(call));
}
List<float[]> vectors = new ArrayList<>();
for (JobHandle<EmbedResult> handle : handles) {
    vectors.addAll(handle.get().vectors());
}
```

`vectors.get(i)` is the vector of `chunks.get(i)`: the jobs come back in the order of the
texts, and each result holds its vectors in the order of its texts. The 2,000 chunks of a
long manual are 21 jobs on Cohere Embed v4 on Bedrock, which takes 96 texts in a call.

A job that must wait for some of the vectors, such as the one that stores them, is submitted
with the handle of the call it needs as its dependency
(`submitInCurrentStep(job, dependencies)`), and finds the `EmbedResult` among its dependency
results. `firstIndex` tells it which of your texts the vectors belong to.

## Classes

| Class | Role |
|---|---|
| `EmbedCall` | one call to the embeddings model as a job; `forTexts` is the way in for any number of texts, and `pinModel` names one exact embeddings entry in place of the deployment's declaration |
| `EmbedRequest` | the texts of one call, their `EmbeddingPurpose` and `firstIndex` |
| `EmbedResult` | the vectors of one call, `firstIndex` and the catalog id of the model that produced them |

`EmbedCall` carries no tool name, so no thinker's model can call it.

## Integration points

- `ModelSpec.embeddingCalls(texts)` is the cut `forTexts` makes, for code that wants the
  lists without the jobs
  ([The catalog, grades and the picker](../../harness/models/PACKAGE.md))
- `EmbeddingsClient.embed(List<String>, EmbeddingPurpose)` is the call each job makes
  ([Model clients and rate limits](../../harness/llm/PACKAGE.md))

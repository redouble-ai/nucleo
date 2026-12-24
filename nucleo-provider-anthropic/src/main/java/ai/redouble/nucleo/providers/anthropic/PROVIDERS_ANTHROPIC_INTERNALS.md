# Inside the Anthropic provider

This page is for people working on the runtime itself. What the provider connects to, the
credential it needs and what it serves are in [the guide](PACKAGE.md); this page documents
its encoders - how the parts of a Nucleo message become Anthropic's native shapes
(`B = com.anthropic.models.messages.ContentBlockParam`); the encoder model they follow is
the parent
[encode/PACKAGE.md](../../../../../../../../../nucleo-core/src/main/java/ai/redouble/nucleo/harness/llm/encode/PACKAGE.md).

| Class | Role |
|-------|------|
| `AnthropicTextWrapper` | The one Anthropic text wrap: string -> `ContentBlockParam.ofText`. Injected into the shared text encoders (text/json/skill ride those base classes unchanged). |
| `AnthropicImageBlockEncoder` | Native base64 image; owns the MIME -> SDK media-type mapping, reused by the file encoder. |
| `AnthropicFileBlockEncoder` | PDF -> document param, image file -> image param, otherwise nothing. |
| `AnthropicToolUseBlockEncoder` | Native `ToolUseBlockParam` with the parsed input object. |
| `AnthropicToolResultBlockEncoder` | Native `ToolResultBlockParam` linked by tool-use id. |
| `AnthropicThinkingBlockEncoder` / `AnthropicRedactedThinkingBlockEncoder` | Replay thinking verbatim (signature / opaque payload round-trip). |

Each native encoder subclasses its logical base (`AnthropicImageBlockEncoder extends ImageBlockEncoder`) and builds `ContentBlockParam` directly without the text wrapper.

A `ToolDefinitionBlock` is encoded to nothing inline: `AnthropicSDKClient.buildMessageCreateParams` sends the definitions in the `tools` parameter. For a model whose entry says `supports_conversation_system_messages`, a definition that stands in a turn is sent with `defer_loading`, after the definitions of the objective, and a `role: system` message directly after that turn carries one `tool_addition` naming it; the request then names the beta `AnthropicSDKClient.TOOL_ADDITION_BETA`, and so does the token count. The same name defined twice in such a conversation is refused with `UncorrectableRuntimeLLMException`. For every other model all definitions go into `tools` as they stand, and so they do for a conversation that declared no tool before its first call: the API refuses a request whose tools are all withheld.

A `SkillBlock` in a user turn, a skill admitted after the first call, is sent for such a model as a text of the same `role: system` message, worded by `Skill.renderForSystemPrompt`, and needs no beta. For every other model, and in a turn that holds nothing else, it is text of the turn. The `system` parameter carries the skills of `ConversationContext.getSystemSkills` only.

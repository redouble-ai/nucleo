/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation;

import ai.redouble.nucleo.*;
import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import org.slf4j.*;

import java.io.*;
import java.time.*;
import java.util.*;
import java.util.function.*;

/**
 * Represents the conversation context for tool orchestration.
 * Contains the main objective (if known) and the message history.
 *
 * <p>This class is fully serializable and can be stored in various ways:
 * <ul>
 *   <li>In-memory (e.g., Tomcat session) - ResponseHandlers remain intact</li>
 *   <li>Persistent storage (database, file) - ResponseHandlers become null (dehydrated)</li>
 * </ul>
 *
 * <p>After deserialization from persistent storage, messages will be in a dehydrated state
 * where ResponseHandlers are null. This is transparent for most operations since handlers
 * are only needed for active request/response cycles, not for historical messages.
 *
 * <h2>Tokens</h2>
 * <p>A conversation carries no token number of its own. What it will cost a model is that
 * model's estimate, {@link ModelSpec#estimate(ConversationContext)}, a fresh
 * {@link ai.redouble.nucleo.harness.tokens.TokenLedger} built from {@link #render} on every
 * call; compaction and overflow decisions read it. What a call did cost is the usage ledger on
 * its {@link ai.redouble.nucleo.harness.llm.LLMResponse}.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-09-19)
 */
public class ConversationContext implements Serializable {
    private static final Logger log = LoggerFactory.getLogger(ConversationContext.class);

    /** Objective-map key of the schema-notation legend, placed at render when a turn's handler names a reply format ({@link ResponseHandler#formatName}). */
    public static final String KEY_LEGEND = "legend";
    /**
     * The line that opens a reply format's definition in the system content, naming the
     * format. Every turn that asks for a reply in the format names it the same way
     * ({@link ResponseHandler#replyInstructions}).
     */
    public static final String REPLY_FORMAT_HEADER = "Reply format %s:\n";
    /** Objective-map key of the tool-annotation guidance, put when declared tools first render. */
    public static final String KEY_TOOL_WEIGHTS = "toolWeights";
    /** Objective-map key prefix under which a rendered tool definition lives in the head. */
    public static final String TOOL_KEY_PREFIX = "tool:";

    /**
     * LLM-facing guidance explaining the @-prefixed schema notation that
     * {@code ai.redouble.nucleo.harness.schema.PojoDefinition} renders into response contracts.
     * The legend follows the contract - the notation's only producer, tool schemas are
     * standard JSON Schema - not the conversation: {@link #placeLegend} places it
     * under {@link #KEY_LEGEND} exactly when an outgoing message's handler names a reply
     * format, and a plain-prose conversation never carries it. A
     * reader given the notation without the legend takes the schema literally -
     * returning the descriptor shape instead of an instance of it - and never produces
     * a recognizable final answer.
     */
    public static final String SCHEMA_NOTATION_GUIDANCE =
            "Schema notation. In any schema you are given, keys beginning with @ are there to explain the "
            + "structure to YOU and provide hints on object construction. They are never a part of your reply. "
            + "@type names a value's type, @description its meaning, @required that it must be present, "
            + "@examples sample values, @values the only values an enum accepts, @fields the members of an object.\n"
            + "Answer with an instance of the schema. At every level, a node with @fields becomes an object "
            + "holding those members, the same rule applying inside it; a node without @fields becomes a value "
            + "of its @type. The name in @type (Person, Address) tells you which shape you are building.\n"
            + "schema    {\"@type\":\"Person\",\"@fields\":{\n"
            + "            \"name\":{\"@type\":\"string\",\"@description\":\"full name\"},\n"
            + "            \"tags\":{\"@type\":\"array of string\"},\n"
            + "            \"home\":{\"@type\":\"Address\",\"@fields\":{\"city\":{\"@type\":\"string\"}}}}}\n"
            + "instance  {\"name\":\"Ada Lovelace\",\"tags\":[\"mathematician\"],\"home\":{\"city\":\"London\"}}";

    /**
     * LLM-facing guidance explaining the tool annotation format. Rendered into the head
     * under {@link #KEY_TOOL_WEIGHTS} just before the first tool definitions, so the model
     * understands what [type, weight: N] means and how to use it.
     */
    public static final String TOOL_WEIGHT_GUIDANCE =
            "Each tool is annotated [type, weight: N]. " + "Types: 'in memory' = instant computation, no external calls. "
            + "'api call' = single external API call. " + "'thinker LN' = LLM-driven sub-agent (N = depth of sub-agent hierarchy beneath it). "
            + "Weight is relative computational cost on a 0-100 scale. "
            + "Low weight (1-5) = quick lookups. High weight (30+) = deep multi-step investigations. "
            + "Match tool choice to your depth: at IMMEDIATE/QUICK, avoid thinkers and high-weight tools entirely. "
            + "At STANDARD, use tools freely but prefer lower-weight options when sufficient. "
            + "Only invoke high-weight thinkers (30+) when depth is THOROUGH or above.";

    /**
     * The main objective as an insertion-ordered map of named slots. The values, in
     * insertion order, ARE the system content; keys never reach the wire. A key is a
     * slot: re-putting it replaces the value in place (a {@link LinkedHashMap} re-put
     * keeps the original position, so a refresh never reorders the rendered prefix).
     * A caller that wants append semantics instead generates a fresh key per put.
     */
    private final LinkedHashMap<String, ContentBlock> mainObjective = new LinkedHashMap<>();

    /**
     * Tools declared to this conversation, by name, in declaration order. Add-only:
     * a name already declared is never replaced, whatever the new declaration would
     * produce - definitions are immutable once declared. Conversion to wire definitions
     * happens at the first render or estimate after each declaration, never eagerly
     * ({@link #placeDeclaredTools}).
     */
    private final LinkedHashMap<String, DeclaredTool> declaredTools = new LinkedHashMap<>();

    /**
     * Whether this instance has rendered at least once ({@link #prepareMessagesForLLM}).
     * A frozen head is immutable: divergent objective puts and nukes are refused (loudly
     * logged no-ops), and newly declared tools reach the model through the message stream
     * instead of the head. Instance-lifetime only, never persisted: a restored
     * conversation starts unfrozen, so composition (and the use-time refresh of framework
     * slots) is legal again until its own first render - correctly free, because a fresh
     * instance has no warm provider cache to lose. A compaction that moves what the turns
     * carry of the head into it unfreezes the head for the same reason, until the next
     * render ({@link #moveDeclarationsToHead}).
     *
     * <p>What freezes is the stored head: the authored slots and the framework's stored
     * ones. The system content a request carries is that head plus the definitions of the
     * reply formats asked for by the first call, which are written at every render and
     * stored nowhere ({@link #replyFormatDefinitions}).
     */
    private transient boolean frozen;
    /**
     * The reply format definitions written so far, by what the model required of a reply and
     * then by format name. A definition is the same text for the same name and requirements,
     * so it is written once and read at every later render. In memory only, never persisted:
     * it holds nothing a render cannot write again.
     */
    private transient Map<ResponseRequirements, Map<String, String>> writtenFormatDefinitions;
    private final List<ai.redouble.nucleo.prompt.skill.Skill> loadedSkills = new java.util.concurrent.CopyOnWriteArrayList<>();
    /**
     * The names of the skills the system prompt carried when the head froze: those admitted
     * before the first call. A skill admitted later is none of them and goes into the turn
     * about to be sent ({@link #placeAdmittedSkills}). In memory only, like {@link #frozen}:
     * a restored conversation starts unfrozen, and the skills its turns do not carry are its
     * system prompt's again.
     */
    private transient Set<String> skillsOfTheFrozenHead = Set.of();
    /**
     * The names of the skills held because the model asked for them from its catalog
     * ({@link #addRequestedSkill}). In memory only: a restored conversation knows of none,
     * so a compaction releases none of the skills it was stored with.
     */
    private final transient Set<String> skillsRequested = new LinkedHashSet<>();
    /**
     * The names of the reply formats whose definitions the system content carried when the
     * head froze: those a turn asked for by the first call. A format first asked for later is
     * none of them and its definition goes into the turn that asks for it
     * ({@link #placeReplyFormats}). In memory only, like {@link #skillsOfTheFrozenHead}.
     */
    private transient Set<String> formatsOfTheFrozenHead = Set.of();
    /**
     * The deferred model binding: minted by the job's {@code requireModel} declaration,
     * wired here via {@link #setModelBinding}, resolved by the harness before execution.
     * Transient: a deserialized conversation carries only the declaration fields below
     * plus {@link #priorSpecId}, and gets a fresh binding at the next attempt.
     */
    private transient ModelBinding modelBinding;
    // Declaration fields: what this conversation's seat asks for, readable before any
    // resolution has happened. The binding is the answer; these are the question.
    private Grade grade;
    private ModelRole role;
    private boolean interactive;
    /**
     * Id of the spec that served this conversation last, stamped by
     * {@code ModelBinding.resolve}. Survives persistence and serialization so stickiness
     * (and the compaction accounting fallback) works across restarts.
     */
    private String priorSpecId;
    private boolean cacheMainObjective = true;
    /**
     * Whether the conversation caches its turns: the {@link Cacheability} of a message that
     * states none. On, such a message is {@link Cacheability#AUTO} and the provider's client
     * decides where its stored prefixes end. Off, it is {@link Cacheability#UNLIKELY}: no stored
     * prefix ends on it, and a message that states a value of its own still gets what it asks
     * for. Instance-lifetime: the thinker that runs the conversation sets it each run.
     */
    private transient boolean cacheTurns;
    private final List<Message> messages = new ArrayList<>();
    private final ArtifactRegistry artifactRegistry = new ArtifactRegistry();
    /**
     * The artifacts each object of the objective showed when the objective was first sent, as
     * text, by the object's slot; empty for an object that showed none. A slot that is here
     * is rendered with this text from then on.
     */
    private final Map<String, String> objectiveArtifacts = new LinkedHashMap<>();
    private String title;
    private String userId;
    private boolean temporary = true;
    // The seat's effort and answer-size declarations, stamped by ConversationService from the
    // thinker that obtains this conversation, or set by the job that builds it by hand. Null
    // here means the wired binding declares them; nothing declaring anywhere is a bug.
    private Depth depth;
    private OutputDeclaration outputDeclaration;

    private transient JobContext<?> jobContext;
    // Persistence fields
    private final String conversationId;
    private String workflowId;
    private boolean compactable = true;
    /** The input the conversation was last measured at, by a compaction check or by the compaction that followed it; null before the first check. No snapshot keeps it. */
    private transient Integer measuredInputTokens;
    /** The tokens the conversation gained between measurements, over every round counted in {@link #rounds}. */
    private transient long gainedTokens;
    /** The rounds the conversation has grown by since it began to be measured. */
    private transient int rounds;
    private Instant createdAt;
    private transient Consumer<ConversationContext> saveCallback;

    public ConversationContext() {
        this.conversationId = UUID.randomUUID().toString();
        this.createdAt = Instant.now();
    }

    /** A conversation under a caller-chosen id: the service's create and the snapshot restore. */
    public ConversationContext(String conversationId) {
        this.conversationId = conversationId;
        this.createdAt = Instant.now();
    }

    /**
     * A one-turn conversation for a call that is a task, not a dialogue: the model given, one
     * user message carrying the prompt and answered as text, thinking off, and the answer capped
     * at {@code outputBackstopTokens}. Thinking is off because a reasoning budget on a precise
     * extraction is what sends small models into counting spirals. It is built fresh per call on
     * purpose: a client's truncation escalation raises the cap on the message it sent, and a
     * conversation kept for the next call would carry that raised cap into it.
     */
    public static ConversationContext singleTurn(ModelSpec model, String prompt, int outputBackstopTokens) {
        ConversationContext conversation = new ConversationContext();
        conversation.setModelBinding(ModelBinding.preResolved(model));
        conversation.setDepth(Depth.IMMEDIATE);
        conversation.addText(prompt);
        conversation.setResponseHandler(StringResponseHandler.instance);
        conversation.setRequestedOutputTokens(outputBackstopTokens);
        return conversation;
    }

    /**
     * The user turn about to be sent, which every add below writes into: the last message when
     * it is an outgoing user-role one, else a new one opened here and appended. One method
     * decides where a block goes, so what a caller adds, what a tool returned and what the
     * framework announces all land in the one message the model answers, and that message is
     * the last outgoing one when the render runs: the one {@code LLMResponse} parses the answer
     * with and the request is sized by. After the model answers the last message is incoming,
     * so the next add opens the next turn; after a hand-built assistant turn likewise.
     */
    OutgoingMessage<?> pendingTurn() {
        if (!messages.isEmpty() && messages.getLast() instanceof OutgoingMessage<?> last && "user".equals(last.getRole())) {
            return last;
        }
        OutgoingMessage<?> turn = new OutgoingMessage<>();
        turn.setTimestamp(Instant.now());
        messages.add(turn);
        return turn;
    }

    /** Adds text to the turn about to be sent; see {@link #pendingTurn()}. */
    public void addText(String text) {
        pendingTurn().addText(text);
    }

    /**
     * The mark of a turn that carries what a person said: it stays word for word through
     * every level before MAXIMUM, which summarizes it with the rest of the history, so that a
     * chat of any length can be made to fit.
     */
    public static final CompactFrom OF_AN_UTTERANCE = CompactFrom.MAXIMUM;

    /**
     * Adds a human's words to the turn about to be sent, kept verbatim until the last level of
     * compaction: what a person actually said is summarized only when nothing milder makes the
     * conversation fit, whatever else the turn carries ({@link #OF_AN_UTTERANCE}).
     */
    public void addUtterance(String text) {
        OutgoingMessage<?> turn = pendingTurn();
        turn.addText(text);
        turn.setCompactFrom(OF_AN_UTTERANCE);
    }

    /**
     * Adds one block that comes from outside the conversation to the turn about to be sent, kept
     * verbatim as long as a person's words are ({@link #OF_AN_UTTERANCE}): a note no person typed, an image, a
     * file, text, JSON or an object ({@link #isMessageBlock}). The block keeps its own type in
     * the stored conversation, so a note is never taken for the person's words.
     *
     * @throws IllegalArgumentException for a block only the conversation itself writes; nothing is added
     */
    public void addUtterance(ContentBlock block) {
        if (!isMessageBlock(block)) {
            throw new IllegalArgumentException("A " + block.getClass().getSimpleName()
                                               + " is written by the conversation itself and cannot be a message");
        }
        OutgoingMessage<?> turn = pendingTurn();
        turn.addBlocks(List.of(block));
        turn.setCompactFrom(OF_AN_UTTERANCE);
    }

    /**
     * Whether the block can come from outside the conversation as a message: text, a note, an
     * image, a file, JSON or an object. A tool's use or result, thinking, a tool definition, a
     * skill and a reply format are written by the conversation itself, and a tool result with no
     * use before it would make a provider refuse the whole history.
     */
    public static boolean isMessageBlock(ContentBlock block) {
        return switch (block) {
            case TextBlock ignored -> true;
            case InfoBlock ignored -> true;
            case ImageBlock ignored -> true;
            case FileBlock ignored -> true;
            case JsonBlock ignored -> true;
            case PojoBlock ignored -> true;
            case ToolDefinitionBlock ignored -> false;
            case ToolUseBlock ignored -> false;
            case ToolResultBlock ignored -> false;
            case ThinkingBlock ignored -> false;
            case RedactedThinkingBlock ignored -> false;
            case SkillBlock ignored -> false;
            case ReplyFormatBlock ignored -> false;
        };
    }

    /**
     * Adds a note to the turn about to be sent: text the runtime or the application writes for
     * the model to read, which no person typed ({@link InfoBlock}). The note is stamped with
     * the time of this call. The model is sent it as a JSON object in its place among the
     * turn's blocks; a stored conversation keeps it under its own type, so it is never taken
     * for the person's words.
     *
     * @param text what the model reads
     * @param humanText what a person may be shown in its place; null when a person is shown nothing
     * @param severity how a person's text is to be read
     */
    public void addInfo(String text, String humanText, UserNotificationEvent.Severity severity) {
        addInfo(text, null, humanText, severity);
    }

    /**
     * Adds a note that states part of what it says as structure, an example or a list of
     * names, to the turn about to be sent; see {@link #addInfo(String, String, UserNotificationEvent.Severity)}.
     *
     * @param text what the model reads
     * @param detailsJson what the note states as structure, as the text of a JSON value; null for a note of words alone
     * @param humanText what a person may be shown in its place; null when a person is shown nothing
     * @param severity how a person's text is to be read
     */
    public void addInfo(String text, String detailsJson, String humanText, UserNotificationEvent.Severity severity) {
        pendingTurn().addInfo(new InfoBlock(text, detailsJson, humanText, severity, Instant.now()));
    }

    /** Adds a POJO, rendered by the conversation's serializer, to the turn about to be sent. */
    public void addPojo(Object pojo) {
        pendingTurn().addPojo(pojo);
    }

    /** Adds an image to the turn about to be sent; the stream is read here and not kept. */
    public void addImage(InputStream imageStream, String mimeType, String description) throws IOException {
        pendingTurn().addImage(imageStream, mimeType, description);
    }

    /** Adds a file to the turn about to be sent; the stream is read here and not kept. */
    public void addFile(InputStream fileStream, String mimeType, String filename) throws IOException {
        pendingTurn().addFile(fileStream, mimeType, filename);
    }

    /** Answers one of the model's tool calls in the turn about to be sent. */
    public void addToolResult(String toolUseId, String resultJson, boolean isError) {
        pendingTurn().addToolResult(toolUseId, resultJson, isError);
    }

    /**
     * The ask: the handler the answer to the turn about to be sent is parsed with, and the
     * contract whose instructions the render appends to that turn. The last one set is the one
     * that parses. A turn with none is refused at the send.
     */
    @SuppressWarnings("unchecked") // the turn's type is the handler's: it has no other
    public <T> void setResponseHandler(ResponseHandler<T> handler) {
        ((OutgoingMessage<T>) pendingTurn()).setResponseHandler(handler);
    }

    /** The output budget of the call that sends the turn about to be sent; see {@link OutgoingMessage#setRequestedOutputTokens}. */
    public void setRequestedOutputTokens(Integer tokens) {
        pendingTurn().setRequestedOutputTokens(tokens);
    }

    /** Whether the conversation caches its turns; see {@link #cacheTurns}. */
    public boolean isCacheTurns() {
        return cacheTurns;
    }

    public void setCacheTurns(boolean cacheTurns) {
        this.cacheTurns = cacheTurns;
    }

    /**
     * Sets the JobContext to enable event publishing.
     * This should be set when the conversation is actively being used by a job.
     *
     * @param jobContext the job context for publishing events
     */
    public void setJobContext(JobContext<?> jobContext) {
        this.jobContext = jobContext;
    }

    /**
     * Makes and keeps the summaries of every artifact this conversation shows a model,
     * asking the given summarizer for the ones that need a model. This is the one place a
     * conversation asks a model for a summary: every rendering of the conversation shows
     * the summaries that are kept and cuts, for that rendering alone, the text of a field
     * whose summary is not made yet.
     *
     * <p>The caller is the thinker or doer about to send the conversation, on its own
     * thread, since the summarizer submits jobs and waits for them. Nothing is frozen and
     * no turn is added; the artifacts the prompt holds are registered, as a rendering
     * registers them. An artifact the registry holds and no turn shows gets no summary.
     *
     * @param model asks a model for the summary of one text; it throws when it cannot
     */
    public void summarizeArtifacts(Summarizer model) {
        ContentProcessor processor = new ContentProcessor(this);
        processor.processForLLM(new ArrayList<>(mainObjective.values()));
        for (Message message : new ArrayList<>(messages)) {
            if (message instanceof OutgoingMessage<?> outgoing) {
                processor.processForLLM(outgoing);
            }
        }
        for (Artifact artifact : new ArrayList<>(processor.getShown().values())) {
            NucleoJsonSerializer.makeSummaries(artifact, model);
        }
    }

    /**
     * Every artifact reference the conversation's text names: the head and every message
     * as they are kept, an object block as it is written for a model, a tool call's input,
     * a tool's result, a summary, the model's own words. A reference written as a field and
     * one mentioned inside a text count alike.
     *
     * @return the references, normalized, each once, in the order first named
     */
    public List<String> namedReferences() {
        StringBuilder text = new StringBuilder();
        ContentProcessor processor = new ContentProcessor(this);
        for (ContentBlock block : mainObjective.values()) {
            text.append(ai.redouble.nucleo.harness.tokens.ModelText.render(processor.processForLLM(block))).append('\n');
        }
        for (Message message : messages) {
            List<ContentBlock> blocks = message instanceof OutgoingMessage<?> outgoing ? outgoing.getContentBlocks()
                    : message instanceof IncomingMessage<?> incoming && incoming.hasContentBlocks() ? incoming.getContentBlocks() : List.of();
            for (ContentBlock block : blocks) {
                text.append(ai.redouble.nucleo.harness.tokens.ModelText.render(processor.processForLLM(block))).append('\n');
            }
            text.append(message.getRawContent()).append('\n');
        }
        return ArtifactRegistry.refsMentionedIn(text.toString());
    }

    /**
     * Releases every artifact the conversation's text no longer names: the registry keeps
     * the artifacts of {@link #namedReferences}, with everything they contain, and nothing
     * else. Called after a compaction, the one moment a reference leaves the text, and
     * before a save, so a saved conversation holds what it names.
     */
    public void releaseUnnamedArtifacts() {
        artifactRegistry.retain(namedReferences());
    }

    /**
     * Gets the JobContext associated with this conversation.
     * Returns the coordinator's context (e.g., Thinker) if set, null otherwise.
     *
     * @return the job context, or null if not set
     */
    public JobContext<?> getJobContext() {
        return jobContext;
    }

    /**
     * The spec serving this conversation - delegation to the wired {@link ModelBinding}.
     * Throws before a binding is wired and resolved: pre-resolution model dependence is a
     * bug this contract surfaces loudly instead of returning a stale spec.
     */
    public ModelSpec getModel() {
        if (modelBinding == null) {
            throw new UncorrectableRuntimeLLMException("Conversation " + conversationId
                    + " has no model binding wired. Jobs declare their need via requireModel and wire the"
                    + " returned binding with setModelBinding; the harness resolves it before execution.");
        }
        return modelBinding.getModel();
    }

    /** Whether a binding is wired AND resolved - the non-throwing probe for accounting and persistence. */
    public boolean isModelResolved() {
        return modelBinding != null && modelBinding.isResolved();
    }

    public ModelBinding getModelBinding() {
        return modelBinding;
    }

    /** Wires the binding both ways: the binding onto this context AND this context into the binding. */
    public void setModelBinding(ModelBinding binding) {
        this.modelBinding = binding;
        if (binding != null) {
            binding.attachConversation(this);
        }
    }

    public Grade getGrade() {
        return grade;
    }

    /** Declares the rung this conversation's calls ask for; a role declared before is dropped, the caller having named a rung. */
    public void setGrade(Grade grade) {
        this.grade = grade;
        this.role = null;
    }

    /** The role this conversation's calls declared, or null for a conversation that declared a grade. */
    public ModelRole getRole() {
        return role;
    }

    /** Declares the role this conversation's calls do the work of; the grade becomes the role's. Null drops the role and keeps the grade. */
    public void setRole(ModelRole role) {
        this.role = role;
        if (role != null) {
            this.grade = role.grade();
        }
    }

    public boolean isInteractive() {
        return interactive;
    }

    public void setInteractive(boolean interactive) {
        this.interactive = interactive;
    }

    public String getPriorSpecId() {
        return priorSpecId;
    }

    public void setPriorSpecId(String priorSpecId) {
        this.priorSpecId = priorSpecId;
    }

    /**
     * Gets the conversation title.
     * If no title is set, generates one from the first user message (first 50 characters).
     *
     * @return the conversation title
     */
    public String getTitle() {
        if (title == null || title.isEmpty()) {
            String utterance = firstUserUtterance();
            if (utterance != null) {
                title = utterance.length() <= 50 ? utterance : utterance.substring(0, 50) + "...";
            }
            if (title == null) {
                title = "Untitled Conversation";
            }
        }
        return title;
    }

    /**
     * The first real user utterance of this conversation, or null before one exists.
     * The single source for creation-time enrichment: a stored conversation is titled
     * and embedded from what the user first asked, exactly once. Application-authored
     * context riding the user channel ({@link Message#isAppAuthored()}, e.g. a scoped
     * preamble injected at initialization) is not an utterance and is skipped.
     */
    public String firstUserUtterance() {
        for (Message message : messages) {
            if ("user".equals(message.getRole()) && !message.isAppAuthored()) {
                String content = message.getRawContent();
                if (content != null && !content.isEmpty()) {
                    return content;
                }
            }
        }
        return null;
    }

    /**
     * Sets the conversation title.
     *
     * @param title the conversation title
     */
    public void setTitle(String title) {
        this.title = title;
    }

    /**
     * Gets the user ID who owns this conversation.
     *
     * @return the user ID
     */
    public String getUserId() {
        return userId;
    }

    /**
     * Sets the user ID who owns this conversation.
     *
     * @param userId the user ID
     */
    public void setUserId(String userId) {
        this.userId = userId;
    }

    /**
     * Checks if this conversation is temporary.
     * Temporary conversations are not saved to persistent storage.
     *
     * @return true if temporary
     */
    public boolean isTemporary() {
        return temporary;
    }

    /**
     * Sets whether this conversation is temporary.
     *
     * @param temporary true if temporary
     */
    public void setTemporary(boolean temporary) {
        this.temporary = temporary;
    }

    /**
     * Gets the unique conversation ID.
     *
     * @return the conversation ID
     */
    public String getConversationId() {
        return conversationId;
    }

    /**
     * Gets the workflow ID associated with this conversation.
     *
     * @return the workflow ID
     */
    public String getWorkflowId() {
        return workflowId;
    }

    /**
     * Sets the workflow ID associated with this conversation.
     *
     * @param workflowId the workflow ID
     */
    public void setWorkflowId(String workflowId) {
        this.workflowId = workflowId;
    }

    /**
     * Checks if this conversation can be compacted.
     * Non-compactable conversations preserve full history.
     *
     * @return true if compactable
     */
    public boolean isCompactable() {
        return compactable;
    }

    /**
     * Sets whether this conversation can be compacted.
     *
     * @param compactable true if compactable
     */
    public void setCompactable(boolean compactable) {
        this.compactable = compactable;
    }

    /**
     * Gets the creation timestamp of this conversation.
     *
     * @return the creation timestamp
     */
    public Instant getCreatedAt() {
        return createdAt;
    }

    /**
     * Sets the creation timestamp (used during deserialization).
     *
     * @param createdAt the creation timestamp
     */
    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    /**
     * Declares a tool to this conversation. Add-only and safe from anywhere: a name
     * already declared is a no-op, whatever the new declaration would produce, so
     * per-round refreshes and belt-and-suspenders declarations cost nothing. Tools are
     * never redefined, and removed only by {@link #releaseTools} at a compaction;
     * conversion to a wire definition happens at the first
     * render or estimate after the declaration ({@link #placeDeclaredTools}), so churn
     * before that render is free.
     */
    public void addTool(DeclaredTool tool) {
        declaredTools.putIfAbsent(tool.name(), tool);
    }

    /** Declares every tool in the collection; see {@link #addTool(DeclaredTool)}. */
    public void addTools(Collection<? extends DeclaredTool> tools) {
        for (DeclaredTool tool : tools) {
            addTool(tool);
        }
    }

    /**
     * The framework's voice, written into a head and a stream: the schema-notation legend and
     * the definitions of tools declared since the last render, in the head while the
     * conversation is unfrozen and as blocks of the turn about to be sent once it is frozen.
     * Applied to the live head and stream by {@link #prepareMessagesForLLM}, the render that
     * commits, and to copies of them by a pure {@link #render}, which leaves the live turn as it
     * was and renders a copy carrying the blocks.
     *
     * <p>The blocks go into the same message a caller's adds go into ({@link #pendingTurn()}),
     * after what is already there, so the turn stays one message: the last outgoing one, the
     * one {@code LLMResponse} parses the answer with and the request is sized by, and a tool
     * result the turn carries stays first in it, directly after the call it answers. When no
     * turn is pending, the last message being the model's reply, the blocks open the next turn,
     * which the next ask then fills.
     */
    private void placeFrameworkVoice(Map<String, ContentBlock> head, List<Message> stream, boolean committing) {
        List<ContentBlock> notes = new ArrayList<>();
        // A note of the framework carries the time of the message it follows: the turn it joins,
        // or the reply it opens a turn after. That time is the same for a pure render and for the
        // render that commits, so an estimate renders the very bytes the next request sends.
        int last = stream.size() - 1;
        Instant at = last >= 0 && stream.get(last).getTimestamp() != null ? stream.get(last).getTimestamp() : createdAt;
        placeLegend(head, notes, at);
        placeDeclaredTools(head, notes, at);
        placeAdmittedSkills(stream, notes);
        placeReplyFormats(stream, notes);
        if (notes.isEmpty()) {
            return;
        }
        if (last >= 0 && stream.get(last) instanceof OutgoingMessage<?> turn && "user".equals(turn.getRole())) {
            if (committing) {
                turn.addBlocks(notes);
            }
            else {
                List<ContentBlock> blocks = new ArrayList<>(turn.getContentBlocks());
                blocks.addAll(notes);
                stream.set(last, OutgoingMessage.copyWithBlocks(turn, blocks));
            }
            return;
        }
        OutgoingMessage<?> opened = new OutgoingMessage<>();
        opened.setTimestamp(Instant.now());
        opened.addBlocks(notes);
        stream.add(opened);
    }

    /**
     * Ensures the schema-notation legend accompanies a conversation whose request
     * describes structure in the framework's {@code @}-notation. The trigger is the
     * response contract - an outgoing message whose handler names a reply format
     * ({@link ResponseHandler#formatName}) - never the conversation itself or its tools (tool
     * schemas are standard JSON Schema): a plain-prose conversation carries no legend.
     * Pre-freeze the legend is a head slot, re-put fresh so a restored conversation
     * self-heals to the current text; if the notation first appears after the freeze,
     * the legend is a block added to {@code notes}, which {@link #placeFrameworkVoice} puts
     * into the turn about to be sent, exactly like a late-declared tool; nothing is
     * added when no message asks for the notation or the legend is already in place.
     * Presence is derived from the conversation content, never a side field.
     */
    private void placeLegend(Map<String, ContentBlock> head, List<ContentBlock> notes, Instant at) {
        boolean needed = false;
        for (Message message : messages) {
            if (message instanceof OutgoingMessage<?> outgoing
                && outgoing.getResponseHandler() != null
                && outgoing.getResponseHandler().formatName() != null) {
                needed = true;
                break;
            }
        }
        if (!needed) {
            return;
        }
        if (!frozen) {
            head.put(KEY_LEGEND, new TextBlock(SCHEMA_NOTATION_GUIDANCE));
            return;
        }
        if (head.containsKey(KEY_LEGEND) || legendInStream()) {
            return;
        }
        notes.add(legendNote(at));
    }

    // where the legend's example stands in its text: the schema, then the instance of it
    private static final String LEGEND_SCHEMA_MARK = "\nschema    ";
    private static final String LEGEND_INSTANCE_MARK = "\ninstance  ";
    /** The legend's rules, without its example: what {@link #SCHEMA_NOTATION_GUIDANCE} says before the schema it shows. */
    static final String LEGEND_RULES = SCHEMA_NOTATION_GUIDANCE.substring(0, SCHEMA_NOTATION_GUIDANCE.indexOf(LEGEND_SCHEMA_MARK));

    /**
     * The legend as a note: its rules as the note's text, and its example as the note's
     * details, the schema and the instance each a JSON value of its own. Both are read out of
     * {@link #SCHEMA_NOTATION_GUIDANCE}, so the legend is written in one place.
     */
    static InfoBlock legendNote(Instant at) {
        int schema = SCHEMA_NOTATION_GUIDANCE.indexOf(LEGEND_SCHEMA_MARK);
        int instance = SCHEMA_NOTATION_GUIDANCE.indexOf(LEGEND_INSTANCE_MARK);
        // each part of the example is the text of a JSON value already, so the two make an object as they stand
        String example = "{\"schema\":" + SCHEMA_NOTATION_GUIDANCE.substring(schema + LEGEND_SCHEMA_MARK.length(), instance)
                + ",\"instance\":" + SCHEMA_NOTATION_GUIDANCE.substring(instance + LEGEND_INSTANCE_MARK.length()) + "}";
        return frameworkNote(LEGEND_RULES, example, at);
    }

    /** A note of the framework's own that is the model's business alone: a person is shown nothing of it. */
    private static InfoBlock frameworkNote(String text, String detailsJson, Instant at) {
        return new InfoBlock(text, detailsJson, null, UserNotificationEvent.Severity.INFO, at);
    }

    /** Whether a prior stream message already carries the legend; the text is a fixed constant, so containment is deterministic. */
    private boolean legendInStream() {
        for (Message message : messages) {
            if (message instanceof OutgoingMessage<?> outgoing) {
                for (ContentBlock block : outgoing.getContentBlocks()) {
                    if (block instanceof InfoBlock info && info.text().contains(LEGEND_RULES)) {
                        return true;
                    }
                    // a conversation stored before the legend was a note holds it as plain text
                    if (block instanceof TextBlock(String text) && text.contains(SCHEMA_NOTATION_GUIDANCE)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Brings what the model has been told in line with what has been declared: declared
     * tools the model has not seen convert to wire definitions here, once per tool, never
     * eagerly, at every render.
     *
     * <p>Where they land depends on whether this instance has rendered before. At the
     * first render the palette is stable head content and lives with the instructions
     * (under {@link #TOOL_KEY_PREFIX} keys, preceded by the {@link #KEY_TOOL_WEIGHTS}
     * guidance): it belongs to the cacheable prefix, and opening the conversation with a
     * wall of schemas primes a weak model to answer in schema form. After that the head
     * is frozen, and a newly declared tool is an announcement added to {@code notes}, which
     * {@link #placeFrameworkVoice} puts into the turn about to be sent, so the prefix
     * ahead of it never moves and the transcript shows the tool appearing when it appeared,
     * and never a rewritten history where it always existed.
     *
     * <p>The already-announced set derives from the conversation content itself, never
     * from a side field, so a persisted-and-restored conversation knows exactly what it
     * announced with no extra state to restore. The conversion of a declaration to its
     * definition is written back to {@link #declaredTools} in both cases: a definition is its
     * own DeclaredTool, so the first caller to need it, render or estimate, converts it once
     * and every later one reads it. That write changes nothing the model sees, which is what
     * a pure render promises.
     */
    private void placeDeclaredTools(Map<String, ContentBlock> head, List<ContentBlock> notes, Instant at) {
        Map<String, ToolDefinitionBlock> announced = announcedTools();
        List<ToolDefinitionBlock> pending = declaredTools.values().stream()
            .filter(declared -> !announced.containsKey(declared.name()))
            .map(DeclaredTool::definition)
            .toList();
        if (pending.isEmpty()) {
            return;
        }
        for (ToolDefinitionBlock td : pending) {
            declaredTools.put(td.name(), td);
        }
        if (!frozen) {
            head.putIfAbsent(KEY_TOOL_WEIGHTS, new TextBlock("Available tools:\n" + TOOL_WEIGHT_GUIDANCE));
            for (ToolDefinitionBlock td : pending) {
                head.put(TOOL_KEY_PREFIX + td.name(), td);
            }
        }
        else {
            // the names as a list of the note; the definitions follow it, each a block of its own
            com.fasterxml.jackson.databind.node.ObjectNode named = NucleoJsonSerializer.createObjectNode();
            com.fasterxml.jackson.databind.node.ArrayNode names = named.putArray("tools");
            for (ToolDefinitionBlock td : pending) {
                names.add(td.name());
            }
            notes.add(frameworkNote(TOOLS_ANNOUNCEMENT, named.toString(), at));
            notes.addAll(pending);
        }
    }

    /** The text of the note that precedes the definitions of tools declared after the head froze. */
    static final String TOOLS_ANNOUNCEMENT = "Additional tools are now available. Their definitions follow.";

    /**
     * Moves into the head what the turns carry of it: the definition of every tool declared
     * after the first call with the note that announced it, every skill admitted after it,
     * the definition of every reply format first asked for after it, and the legend when a
     * turn carries it. They are taken out of the turns and the head is unfrozen, so the next
     * call writes them where a first call writes them, in the system content and the tool
     * definitions, and freezes the head again ({@link #prepareMessagesForLLM}).
     *
     * <p>Called as a compaction begins. A compaction rewrites turns the model has read, so
     * the provider's cache past the head is lost then whatever else is done, and a
     * definition is never summarized: left in a turn it is written again, at the end of the
     * conversation, each time a summary replaces that turn. Taking a block out of a turn is
     * itself a rewrite of what the model has read, so the model's thinking is dropped
     * ({@link #dropThinking}). A conversation whose turns carry none of these is left as it
     * is, head, freeze and thinking.
     *
     * @return whether anything was moved
     */
    public boolean moveDeclarationsToHead() {
        boolean moved = takeOutOfTheTurns(ConversationContext::isDeclaration);
        if (moved) {
            unfreezeHead();
        }
        return moved;
    }

    /**
     * Removes from the turns your side sent every block the test names, and a turn that is
     * left with none.
     *
     * @return whether any block was removed
     */
    private boolean takeOutOfTheTurns(java.util.function.Predicate<ContentBlock> leaves) {
        boolean taken = false;
        for (ListIterator<Message> each = messages.listIterator(); each.hasNext(); ) {
            if (!(each.next() instanceof OutgoingMessage<?> outgoing)) {
                continue;
            }
            List<ContentBlock> kept = new ArrayList<>();
            for (ContentBlock block : outgoing.getContentBlocks()) {
                if (!leaves.test(block)) {
                    kept.add(block);
                }
            }
            if (kept.size() == outgoing.getContentBlocks().size()) {
                continue;
            }
            taken = true;
            if (kept.isEmpty()) {
                // a turn that held nothing else was opened for these blocks alone, after a reply of the model
                each.remove();
            }
            else {
                outgoing.replaceContentBlocks(kept);
            }
        }
        return taken;
    }

    /**
     * Lets the next call write the head again, as a first call does, and freeze it. What the
     * model has read is no longer what it will be sent, so its thinking is dropped
     * ({@link #dropThinking}).
     */
    private void unfreezeHead() {
        frozen = false;
        skillsOfTheFrozenHead = Set.of();
        formatsOfTheFrozenHead = Set.of();
        dropThinking();
    }

    /** Whether the block is a piece of the head that a turn carries because it was declared after the head froze. */
    private static boolean isDeclaration(ContentBlock block) {
        return switch (block) {
            case ToolDefinitionBlock ignored -> true;
            case SkillBlock ignored -> true;
            case ReplyFormatBlock ignored -> true;
            case InfoBlock info -> TOOLS_ANNOUNCEMENT.equals(info.text()) || LEGEND_RULES.equals(info.text());
            default -> false;
        };
    }

    /**
     * Takes tools out of this conversation: their declarations, their definitions in the
     * head and in any turn. The one way a declared tool leaves, called by a compaction that
     * replaced the history with one summary, for tools the model can ask for again
     * ({@link ai.redouble.nucleo.harness.conversation.compaction.CatalogReleaser}). The head
     * loses a part, so it is unfrozen as {@link #moveDeclarationsToHead} unfreezes it, and
     * the model's thinking is dropped. A name that is not declared is ignored. The caller
     * leaves alone a tool that {@link #toolsCalled} names: a call whose tool is no longer
     * defined is what a provider may refuse.
     *
     * @param names the names of the tools to take out
     * @return whether any tool was taken out
     */
    public boolean releaseTools(Collection<String> names) {
        boolean released = false;
        for (String name : names) {
            released |= declaredTools.remove(name) != null;
            released |= mainObjective.remove(TOOL_KEY_PREFIX + name) != null;
        }
        released |= takeOutOfTheTurns(block -> block instanceof ToolDefinitionBlock definition && names.contains(definition.name()));
        if (released) {
            unfreezeHead();
        }
        return released;
    }

    /**
     * Takes skills out of this conversation: from the skills it holds, and their text from
     * any turn that carries it. Called, as {@link #releaseTools} is, by a compaction that
     * replaced the history with one summary, for skills the model can ask for again. The
     * head is unfrozen and the model's thinking dropped, as there. A name the conversation
     * does not hold is ignored.
     *
     * @param names the names of the skills to take out
     * @return whether any skill was taken out
     */
    public boolean releaseSkills(Collection<String> names) {
        boolean released = loadedSkills.removeIf(skill -> names.contains(skill.name()));
        skillsRequested.removeAll(names);
        released |= takeOutOfTheTurns(block -> block instanceof SkillBlock carried && names.contains(carried.skill().name()));
        if (released) {
            unfreezeHead();
        }
        return released;
    }

    /** The names of the tools some message of this conversation holds a call to. */
    public Set<String> toolsCalled() {
        Set<String> called = new LinkedHashSet<>();
        for (Message message : messages) {
            List<ContentBlock> blocks = message instanceof OutgoingMessage<?> outgoing ? outgoing.getContentBlocks() : ((IncomingMessage<?>) message).getContentBlocks();
            for (ContentBlock block : blocks) {
                if (block instanceof ToolUseBlock use) {
                    called.add(use.toolName());
                }
            }
        }
        return called;
    }

    /**
     * The tool definitions this conversation has announced so far, by name, later
     * announcements winning: the initial palette in the objective, then anything
     * announced in the message stream. Derived on every call, never held as state.
     */
    public Map<String, ToolDefinitionBlock> announcedTools() {
        Map<String, ToolDefinitionBlock> announced = new LinkedHashMap<>();
        for (ContentBlock block : mainObjective.values()) {
            if (block instanceof ToolDefinitionBlock td) {
                announced.put(td.name(), td);
            }
        }
        for (Message message : messages) {
            if (message instanceof OutgoingMessage<?> outgoing) {
                for (ContentBlock block : outgoing.getContentBlocks()) {
                    if (block instanceof ToolDefinitionBlock td) {
                        announced.put(td.name(), td);
                    }
                }
            }
        }
        return announced;
    }

    /**
     * Puts text into the named objective slot; see {@link #putMainObjective(String, Object)}.
     */
    public void putMainObjective(String key, String text) {
        if (text != null && !text.isEmpty()) {
            putObjectiveBlock(key, new TextBlock(text));
        }
    }

    /**
     * Puts a POJO into the named objective slot. A key is a slot: the latest put wins,
     * in place, so calling this from anywhere - constructor, composer, a doer that is
     * not sure whether someone else already did - is always safe. A caller that wants
     * append semantics instead generates a fresh key per put.
     *
     * <p>Until this instance first renders, puts compose freely. After that the head is
     * frozen: a put whose value renders identically to what the slot holds is a silent
     * no-op (the sprinkle stays free forever), and anything else - a divergent value or
     * a new key - is refused as a loudly logged no-op, because it would silently
     * invalidate the cached prefix. A mid-conversation instruction change belongs in the
     * message stream, where the model consciously receives it.
     *
     * <p>The freeze is of the slots put here. The reply format definitions a request
     * carries in its system content are no slot: each render writes them
     * ({@link #replyFormatDefinitions}).
     */
    public void putMainObjective(String key, Object pojo) {
        if (pojo != null) {
            putObjectiveBlock(key, new PojoBlock(pojo));
        }
    }

    /** True when the named objective slot holds a value. */
    public boolean hasMainObjective(String key) {
        return mainObjective.containsKey(key);
    }

    /**
     * Places a block into the objective map, enforcing the freeze; package-private so
     * the persistence restore path can replay any block type (including tool
     * definitions that lived in the head) under its persisted key.
     */
    void putObjectiveBlock(String key, ContentBlock block) {
        if (!frozen) {
            mainObjective.put(key, block);
            return;
        }
        ContentBlock existing = mainObjective.get(key);
        if (existing != null && renderedForm(existing).equals(renderedForm(block))) {
            return;
        }
        naughtyPervert("putMainObjective(\"" + key + "\")");
    }

    /**
     * Empties the objective map completely - framework slots included. Legal only
     * before the first render (the restore path nukes a fresh instance before
     * replaying persisted state); on a frozen head it is a loudly logged no-op.
     */
    public void nukeMainObjective() {
        if (frozen) {
            naughtyPervert("nukeMainObjective()");
            return;
        }
        mainObjective.clear();
    }

    /**
     * The freeze refusal: the head stays exactly as it is, the log carries the full
     * stack so the caller is identifiable, and the conversation proceeds. Deliberately
     * not an exception - a head-mutation bug must not take down a production flow over
     * content the model was never going to see change anyway.
     */
    private void naughtyPervert(String attempt) {
        log.error("You naughty pervert: {} after the first render. The head is frozen once it has been sent - mutating it would silently invalidate the cached prefix. The call was ignored; compose before the first render, or say it in the conversation flow as a message.",
                attempt);
        IllegalStateException mutation = new IllegalStateException("post-freeze head mutation: " + attempt);
        log.error(mutation.getMessage(), mutation);
    }

    /**
     * The canonical rendered form of an objective block, for freeze-time equality: two
     * blocks are the same value exactly when they render to the same text, because the
     * rendered text is what the provider cache keys on.
     */
    private static String renderedForm(ContentBlock block) {
        return switch (block) {
            case TextBlock tb -> tb.text();
            case PojoBlock pb -> NucleoJsonSerializer.writeSummarized(pb.pojo());
            case ToolDefinitionBlock td -> ai.redouble.nucleo.harness.llm.encode.ToolDefinitionBlockEncoder.renderText(td);
            default -> ContentBlocks.toJsonNode(block).toString();
        };
    }

    /**
     * Gets the main objective as a flat copy of its values, in render order.
     *
     * @return list of content blocks in the main objective
     */
    public List<ContentBlock> getMainObjectiveBlocks() {
        return new ArrayList<>(mainObjective.values());
    }

    /** The objective map itself - named slots in render order - as an ordered copy. */
    public Map<String, ContentBlock> getMainObjective() {
        return new LinkedHashMap<>(mainObjective);
    }

    /**
     * Every declared tool as its wire definition, in declaration order. Already-rendered
     * declarations return their existing definition; a declared-but-never-rendered tool
     * converts here - this is the "right before serialization" conversion point, so a
     * persisted conversation never loses a declaration with the live object it was
     * declared through.
     */
    public List<ToolDefinitionBlock> declaredToolDefinitions() {
        List<ToolDefinitionBlock> definitions = new ArrayList<>();
        for (DeclaredTool declared : declaredTools.values()) {
            definitions.add(declared.definition());
        }
        return definitions;
    }

    public boolean isCacheMainObjective() {
        return cacheMainObjective;
    }

    public void setCacheMainObjective(boolean cacheMainObjective) {
        this.cacheMainObjective = cacheMainObjective;
    }

    /**
     * A skill admitted after the first call goes into the turn about to be sent, as a
     * {@link SkillBlock} added to {@code notes}, exactly like a tool declared late: the
     * system prompt the earlier calls were sent with stays as it was. Before the first call
     * nothing is placed, since every skill admitted by then is the system prompt's
     * ({@link #getSystemSkills}). A skill is placed once: one a turn already carries is not
     * placed again, and one whose turn a compaction replaced by a summary is, in the next
     * turn, so an admitted skill is always in front of the model.
     */
    private void placeAdmittedSkills(List<Message> stream, List<ContentBlock> notes) {
        if (!frozen) {
            return;
        }
        Set<String> inTurns = skillsInTurns(stream);
        for (ai.redouble.nucleo.prompt.skill.Skill skill : loadedSkills) {
            if (!skillsOfTheFrozenHead.contains(skill.name()) && !inTurns.contains(skill.name())) {
                notes.add(new SkillBlock(skill));
            }
        }
    }

    /**
     * A reply format first asked for after the first call goes into the turn about to be sent,
     * as a {@link ReplyFormatBlock} added to {@code notes}, exactly like a tool declared late:
     * the system content the earlier calls were sent with stays as it was. Before the first
     * call nothing is placed, since the definition of every format asked for by then is system
     * content. A format is placed once: one a turn already carries is not placed again.
     */
    private void placeReplyFormats(List<Message> stream, List<ContentBlock> notes) {
        if (!frozen) {
            return;
        }
        Set<String> inTurns = formatsInTurns(stream);
        for (String name : formatsAskedFor(stream)) {
            if (!formatsOfTheFrozenHead.contains(name) && !inTurns.contains(name)) {
                notes.add(new ReplyFormatBlock(name, null));
            }
        }
    }

    /** The names of the reply formats the given turns ask for, in the order the names first appear. */
    private static Set<String> formatsAskedFor(List<Message> stream) {
        Set<String> names = new LinkedHashSet<>();
        for (Message message : stream) {
            if (message instanceof OutgoingMessage<?> outgoing && outgoing.getResponseHandler() != null
                    && outgoing.getResponseHandler().formatName() != null) {
                names.add(outgoing.getResponseHandler().formatName());
            }
        }
        return names;
    }

    /** The names of the reply formats the given turns carry as {@link ReplyFormatBlock}s. */
    private static Set<String> formatsInTurns(List<Message> stream) {
        Set<String> names = new HashSet<>();
        for (Message message : stream) {
            if (message instanceof OutgoingMessage<?> outgoing) {
                for (ContentBlock block : outgoing.getContentBlocks()) {
                    if (block instanceof ReplyFormatBlock carried) {
                        names.add(carried.name());
                    }
                }
            }
        }
        return names;
    }

    /** The names of the skills the given turns carry as {@link SkillBlock}s. */
    private static Set<String> skillsInTurns(List<Message> stream) {
        Set<String> names = new HashSet<>();
        for (Message message : stream) {
            if (message instanceof OutgoingMessage<?> outgoing) {
                for (ContentBlock block : outgoing.getContentBlocks()) {
                    if (block instanceof SkillBlock carried) {
                        names.add(carried.skill().name());
                    }
                }
            }
        }
        return names;
    }

    /**
     * The skills a provider's client writes into the system prompt: those admitted before the
     * first call. A skill admitted later is carried by a turn and is none of them, so the
     * system prompt of a conversation is the same at every call.
     */
    public List<ai.redouble.nucleo.prompt.skill.Skill> getSystemSkills() {
        Set<String> inTurns = skillsInTurns(messages);
        List<ai.redouble.nucleo.prompt.skill.Skill> system = new ArrayList<>();
        for (ai.redouble.nucleo.prompt.skill.Skill skill : loadedSkills) {
            if (frozen ? skillsOfTheFrozenHead.contains(skill.name()) : !inTurns.contains(skill.name())) {
                system.add(skill);
            }
        }
        return system;
    }

    /**
     * Admits a skill into this conversation. One admitted before the first call is written
     * into the system prompt by the provider's client ({@link #getSystemSkills}); one admitted
     * later is carried by the turn about to be sent ({@link #placeAdmittedSkills}). A name
     * already admitted is a no-op.
     */
    public void addSkill(ai.redouble.nucleo.prompt.skill.Skill skill) {
        if (skill == null) {
            return;
        }
        for (ai.redouble.nucleo.prompt.skill.Skill existing : loadedSkills) {
            if (existing.name().equals(skill.name())) {
                return;
            }
        }
        loadedSkills.add(skill);
    }

    /**
     * Admits a skill the model asked for from its catalog, and records that it came that
     * way ({@link #skillsRequested}). Such a skill can be asked for again, so it is what a
     * compaction may release; a skill admitted with {@link #addSkill} is the application's
     * and stays. A name already admitted is a no-op and records nothing.
     */
    public void addRequestedSkill(ai.redouble.nucleo.prompt.skill.Skill skill) {
        int held = loadedSkills.size();
        addSkill(skill);
        if (loadedSkills.size() > held) {
            skillsRequested.add(skill.name());
        }
    }

    /** The names of the skills this conversation holds because the model asked for them. */
    public Set<String> skillsRequested() {
        return Collections.unmodifiableSet(skillsRequested);
    }

    public List<ai.redouble.nucleo.prompt.skill.Skill> getLoadedSkills() {
        return new ArrayList<>(loadedSkills);
    }

    public void clearLoadedSkills() {
        loadedSkills.clear();
    }

    public Depth getDepth() {
        return depth;
    }

    public void setDepth(Depth depth) {
        this.depth = depth;
    }

    public OutputDeclaration getOutputDeclaration() {
        return outputDeclaration;
    }

    public void setOutputDeclaration(OutputDeclaration outputDeclaration) {
        this.outputDeclaration = outputDeclaration;
    }

    /**
     * The depth this conversation declares, through its own declaration or the wired binding's,
     * or null when no seat has declared one yet. The question without the refusal: an estimate of
     * the input reads it, because a conversation with no seat still has an input to count.
     */
    public Depth declaredDepth() {
        if (depth != null) {
            return depth;
        }
        if (modelBinding != null && modelBinding.getDepth() != null) {
            return modelBinding.getDepth();
        }
        return null;
    }

    /**
     * Resolves depth once: the conversation's own declaration, else the wired binding's
     * (a job that attaches its resolved binding declared the depth there). Nothing
     * declaring anywhere is uncorrectable: the seat never said how hard to think.
     * Kill switch and model capability are applied downstream, not here.
     */
    public Depth resolveDepth() {
        Depth declared = declaredDepth();
        if (declared != null) {
            return declared;
        }
        throw new UncorrectableRuntimeLLMException("Conversation " + conversationId + " declares no depth"
                + describeObjective() + ". A thinker's conversation is stamped by ConversationService; a job that"
                + " builds its own conversation sets the depth it declared in its model requirement, or attaches"
                + " that binding with setModelBinding.");
    }

    /**
     * Reasoning tokens booked for the next call on the resolved model at the resolved depth:
     * added to the wire output ceiling and to the local TPM reservation, so both sides of the
     * boundary agree. Zero when {@link ThinkingMode#reasoningReserved} says the call books none.
     */
    public int resolveThinkingBudget() {
        Depth d = resolveDepth();
        ModelSpec m = getModel();
        return ThinkingMode.reasoningReserved(m, d) ? m.getThinkingBudget(d) : 0;
    }

    /**
     * Output plus thinking for the next call, computed against a spec the caller names: the
     * compaction fit checks run before the next binding is resolved and account under the
     * prior spec, so they cannot go through {@link #getModel()}. Same declaration chain as
     * {@link #resolveOutputBudget()}, same clamp as the wire.
     */
    public int outputReserve(ModelSpec spec) {
        return outputReserve(spec, declaredOutputTokens(spec), resolveDepth());
    }

    /**
     * The reserve arithmetic in one place: output plus the spec's thinking budget when the
     * call books reasoning, clamped at the spec's output ceiling exactly as the Anthropic wire
     * clamps {@code max_tokens}. Used by the wired form through {@link #outputReserve(ModelSpec)}
     * and by the prompt and flat binding forms directly.
     */
    public static int outputReserve(ModelSpec spec, int outputTokens, Depth depth) {
        int thinking = ThinkingMode.reasoningReserved(spec, depth) ? spec.getThinkingBudget(depth) : 0;
        return Math.min(outputTokens + thinking, spec.getMaxOutputTokens());
    }

    public List<Message> getMessages() {
        return messages;
    }

    /**
     * Gets the artifact registry for this conversation.
     * The registry stores all artifacts encountered during the conversation
     * and survives message compaction.
     *
     * @return the artifact registry
     */
    public ArtifactRegistry getArtifactRegistry() {
        return artifactRegistry;
    }

    /**
     * Restores the artifact registry from a persisted state.
     * Clears the current registry and re-registers all artifacts.
     *
     * @param restoredRegistry the registry to restore from
     */
    public void setArtifactRegistry(ArtifactRegistry restoredRegistry) {
        artifactRegistry.clear();
        if (restoredRegistry != null) {
            for (Map.Entry<String, Artifact> entry : restoredRegistry.getAllArtifacts().entrySet()) {
                artifactRegistry.register(entry.getValue());
            }
        }
    }

    /**
     * Gets the last message in the conversation.
     *
     * @return the last message or null if no messages
     */
    public Message getLastMessage() {
        if (messages.isEmpty()) {
            return null;
        }
        return messages.get(messages.size() - 1);
    }

    /**
     * Gets the last outgoing message as an OutgoingMessage.
     * This is a convenience method that combines getLastMessage() with type checking.
     *
     * @return the last message as OutgoingMessage, or null if last message is not outgoing
     */
    @SuppressWarnings("unchecked")
    public <T> OutgoingMessage<T> getLastOutgoingMessage() {
        Message lastMessage = getLastMessage();
        if (lastMessage == null) {
            return null;
        }
        if (lastMessage instanceof OutgoingMessage) {
            return (OutgoingMessage<T>)lastMessage;
        }
        return null;
    }

    /**
     * Adds a message to the conversation.
     *
     * @param message the message to add
     */
    public void addMessage(Message message) {
        messages.add(message);
    }

    /**
     * Resolves the output token budget for the next LLM call on this conversation.
     * Single source of truth consumed by both the job reservation and the API payload
     * (the {@code max_tokens} field). Both numbers must stay in lock-step - Anthropic and
     * Bedrock pre-debit max_tokens from their upstream TPM bucket at request time, so a
     * reservation smaller than max_tokens silently overflows the provider.
     *
     * <p>Resolution order, three declaration layers and no default:
     * <ol>
     *   <li>{@code lastOutgoingMessage.getRequestedOutputTokens()} - the per-call override
     *       (a tool sizing one call, or the truncation escalation)</li>
     *   <li>this conversation's {@link #getOutputDeclaration() declaration} - the thinker's
     *       rung or count, stamped by ConversationService</li>
     *   <li>the wired binding's declaration - a job that attached its resolved binding
     *       declared the output in its model requirement</li>
     * </ol>
     * Nothing declaring anywhere is uncorrectable: the seat never said how much it answers.
     * The result is capped at {@link ModelSpec#getMaxOutputTokens()} here rather than in each
     * client, because a budget above what the model can emit is not a budget: the provider
     * rejects the request outright (Bedrock answers a 400 naming the ceiling), and the
     * reservation would meter tokens the call could never produce.
     */
    public int resolveOutputBudget() {
        ModelSpec spec = getModel();
        return Math.min(declaredOutputTokens(spec), spec.getMaxOutputTokens());
    }

    private int declaredOutputTokens(ModelSpec spec) {
        OutgoingMessage<?> last = getLastOutgoingMessage();
        Integer requested = last != null ? last.getRequestedOutputTokens() : null;
        if (requested != null) {
            return requested;
        }
        if (outputDeclaration != null) {
            return outputDeclaration.tokens(spec);
        }
        if (modelBinding != null && modelBinding.getOutput() != null) {
            return modelBinding.getOutput().tokens(spec);
        }
        throw new UncorrectableRuntimeLLMException("Conversation " + conversationId + " declares no output size"
                + describeObjective() + ". A thinker declares setOutputSize (or setOutputBudget for a seat that fits"
                + " no rung) and ConversationService stamps it here; a job that builds its own conversation declares"
                + " the output on it or attaches the binding it declared the output on.");
    }

    private String describeObjective() {
        if (mainObjective.isEmpty()) {
            return "";
        }
        return " (objective keys " + mainObjective.keySet() + ")";
    }

    /**
     * The inputs beyond text the outgoing messages carry, anywhere in the history: an image
     * block is {@link Input#IMAGES}, a file block {@link Input#DOCUMENTS}. The payload fact the
     * resolution gate checks against what the request declared and what the resolved entry
     * accepts; it never chooses the model, the declaration does.
     */
    public Set<Input> carriedInputs() {
        Set<Input> carried = EnumSet.noneOf(Input.class);
        for (Message message : messages) {
            if (message instanceof OutgoingMessage<?> out) {
                for (ContentBlock block : out.getContentBlocks()) {
                    if (block instanceof ImageBlock) {
                        carried.add(Input.IMAGES);
                    }
                    else if (block instanceof FileBlock) {
                        carried.add(Input.DOCUMENTS);
                    }
                }
            }
        }
        return carried;
    }

    /**
     * Prepares all conversation messages for LLM consumption.
     *
     * <p>This method is the mandatory pipeline for processing conversation content
     * before sending to an LLM. It ensures that:
     * <ul>
     *   <li>Artifacts in POJOs are replaced with @ref placeholders</li>
     *   <li>Content is properly formatted</li>
     *   <li>Every reply format a turn asks for is defined once, in the system content</li>
     *   <li>Each turn that asks for a reply ends with its handler's reply instructions</li>
     *   <li>The artifacts a block refers to are shown right after it, a tool result's inside the result</li>
     * </ul>
     *
     * <p>LLM clients MUST use this method instead of directly accessing messages
     * to ensure consistent artifact processing.
     *
     * <p>The main objective is the conversation's system content - its ONLY system
     * content - and comes back as {@link PreparedConversation#systemText()}, rendered
     * through the same pipeline as everything else. It is never a turn, so clients
     * need no convention to tell it apart from the conversation and nothing tempts
     * them to re-derive routing from the raw context. Turns are user or assistant,
     * nothing else; a message carrying any other role is refused here, at the single
     * point where roles become wire roles.
     *
     * <p>This is the render that commits: the framework's voice lands in the conversation
     * (the legend, the definitions of tools declared since the last render), and the head
     * freezes. {@link #render} is the same rendering without the commitment.
     *
     * @param formatter the content formatter for the target LLM dialect
     * @param thinkingActive true if a native thinking block is guaranteed for this call, in which
     *                       case a reply format is defined without the prose reasoning field
     * @return the prepared conversation: system content and turns, ready for LLM encoding
     */
    public PreparedConversation prepareMessagesForLLM(ContentFormatter formatter, boolean thinkingActive) {
        // The framework's voice lands now: the legend if this request renders an @-notation
        // contract, declared-but-unseen tools converting to definitions - in the head if this
        // is the first render, as blocks of the turn being sent if the head is already
        // frozen - then the freeze takes effect: from here on the head is immutable and all
        // change is flow
        placeFrameworkVoice(mainObjective, messages, true);
        if (!frozen) {
            // what the system prompt carries from here on: every skill admitted so far that no turn carries
            Set<String> inTurns = skillsInTurns(messages);
            skillsOfTheFrozenHead = loadedSkills.stream().map(ai.redouble.nucleo.prompt.skill.Skill::name)
                    .filter(name -> !inTurns.contains(name)).collect(java.util.stream.Collectors.toUnmodifiableSet());
            // and every reply format asked for so far that no turn carries
            Set<String> formats = new HashSet<>(formatsAskedFor(messages));
            formats.removeAll(formatsInTurns(messages));
            formatsOfTheFrozenHead = Set.copyOf(formats);
        }
        frozen = true;
        keepShownArtifacts();
        return render(formatter, thinkingActive);
    }

    /**
     * Writes the artifacts every turn and the objective show into the conversation itself,
     * as they are at this moment: what was sent to a model is never rewritten, so a record
     * that is read again with other values is shown with them in the result that read it
     * again, and the earlier result keeps what it showed. A turn whose artifacts are settled,
     * written in by an earlier render or removed by a compaction, is left as it is. A render
     * for a model does this itself; a caller that copies the conversation before that render
     * and needs the copy to read as the conversation will be sent does it first.
     */
    public void keepShownArtifacts() {
        ContentProcessor processor = new ContentProcessor(this);
        for (Map.Entry<String, ContentBlock> slot : mainObjective.entrySet()) {
            if (slot.getValue() instanceof PojoBlock && !objectiveArtifacts.containsKey(slot.getKey())) {
                objectiveArtifacts.put(slot.getKey(), processor.artifactsOf(slot.getValue()));
            }
        }
        for (Message message : messages) {
            if (message instanceof OutgoingMessage<?> outgoing && !outgoing.isArtifactsSettled()) {
                List<ContentBlock> kept = processor.withArtifactsKept(outgoing.getContentBlocks());
                if (!kept.equals(outgoing.getContentBlocks())) {
                    outgoing.replaceContentBlocks(kept);
                }
                outgoing.setArtifactsSettled(true);
            }
        }
    }

    /**
     * Removes from every message the artifacts it shows, and settles every message so that
     * no rendering shows them again: a message that was sent loses the notes its
     * artifacts were written into, and a message not yet sent is sent without any. Called
     * before a compaction summarizes the newest exchange, the one step that needs the
     * results the model has not answered yet without their artifacts. The artifacts stay in
     * the registry, a model reads them by their references, and what the objective shows is
     * untouched. A message that loses its notes is a message the model has read and now
     * reads differently, so the model's thinking leaves with them ({@link #dropThinking}).
     */
    /**
     * Records the input the conversation is measured at before a call to its model. A round is
     * one such call with the results of the tools it asked for; when the conversation has
     * grown since it was last measured, the growth is counted as one round.
     *
     * @param inputTokens the model's estimate of the conversation's input, as it stands
     */
    public void measuredBeforeCall(int inputTokens) {
        if (measuredInputTokens != null && inputTokens > measuredInputTokens) {
            gainedTokens += inputTokens - measuredInputTokens;
            rounds++;
        }
        measuredInputTokens = inputTokens;
    }

    /**
     * Records the input a compaction left the conversation at, so that the next round is
     * counted from there and what the compaction removed is no part of it.
     *
     * @param inputTokens the model's estimate of the conversation's input after the compaction
     */
    public void measuredAfterCompaction(int inputTokens) {
        measuredInputTokens = inputTokens;
    }

    /**
     * The tokens the conversation has gained per round since it began to be measured.
     *
     * @return the average round, or null when no round has been counted yet
     */
    public Integer averageRoundTokens() {
        return rounds == 0 ? null : (int)(gainedTokens / rounds);
    }

    public void removeShownArtifacts() {
        removeShownArtifacts(messages.size());
    }

    /**
     * Removes the artifacts shown by every message before the model's latest turn, as
     * {@link #removeShownArtifacts()} does for all of them, and leaves what follows that
     * turn as it is: the results that answer it are what the model is about to read, so
     * they are sent with the artifacts they returned. Called as a compaction begins. In a
     * conversation the model has not answered yet nothing is removed.
     */
    public void removeShownArtifactsBeforeNewestExchange() {
        int latestTurn = 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof IncomingMessage<?>) {
                latestTurn = i;
                break;
            }
        }
        removeShownArtifacts(latestTurn);
    }

    /** Removes the artifacts shown by the messages before the given place in the list, and settles those messages. */
    private void removeShownArtifacts(int before) {
        boolean changed = false;
        for (Message message : messages.subList(0, before)) {
            if (message instanceof OutgoingMessage<?> outgoing) {
                List<ContentBlock> without = ContentProcessor.withoutShownArtifacts(outgoing.getContentBlocks());
                if (without.size() != outgoing.getContentBlocks().size()) {
                    outgoing.replaceContentBlocks(without);
                    changed = true;
                }
                outgoing.setArtifactsSettled(true);
            }
        }
        if (changed) {
            dropThinking();
        }
    }

    /**
     * Drops the model's thinking from every turn of this conversation
     * ({@link IncomingMessage#withoutThinking}). A model that thinks ties each thinking block
     * to everything that preceded it, and a provider may refuse a block sent back after
     * content that has changed since. Whatever rewrites a message the model has read calls
     * this; the model continues from what its turns say, and the thinking it returns
     * afterwards is kept. A turn of the model is replaced and never changed, so a copy of this
     * conversation taken before ({@link #copy}) still holds every turn whole, and a summary
     * that replaces a turn reads that turn's reasoning from such a copy.
     *
     * <p>The text of the dropped thinking is not written back into the conversation. Claude
     * Sonnet 5.6 answers a request that carries the text of its own thinking as text of a
     * turn with a refusal, category {@code reasoning_extraction}, whatever words introduce it.
     * Nothing is written in its place either: a turn that stays continues from what it says
     * and from what its tools answered.
     */
    public void dropThinking() {
        messages.replaceAll(message -> message instanceof IncomingMessage<?> incoming ? incoming.withoutThinking() : message);
    }

    /** The artifacts each object of the objective showed when it was first sent, by slot; see {@link #keepShownArtifacts}. */
    public Map<String, String> getObjectiveArtifacts() {
        return Collections.unmodifiableMap(objectiveArtifacts);
    }

    /** Restores what {@link #getObjectiveArtifacts} returned before a save. */
    public void setObjectiveArtifacts(Map<String, String> kept) {
        objectiveArtifacts.clear();
        objectiveArtifacts.putAll(kept);
    }

    /**
     * The conversation as a client would send it now, without committing anything: the
     * rendering {@link #prepareMessagesForLLM} produces, with the head left unfrozen and the
     * stream unchanged. What the next real render would add, the legend and the definitions of
     * tools declared but not yet announced, is rendered where that render will place it, in the
     * head of an unfrozen conversation and as blocks of the turn about to be sent in a frozen
     * one, so an estimate of this rendering is an estimate of the payload the next call carries.
     * This is what a {@link ModelSpec#estimate} counts.
     *
     * <p>The system content is the head with the reply format definitions in it, written
     * for the model this rendering is for ({@link #replyFormatDefinitions}). A
     * conversation rendered for another kind of model carries that model's definitions, and
     * neither rendering changes the conversation.
     *
     * @param formatter      the formatter of the client that will send the conversation
     * @param thinkingActive whether a native thinking block is guaranteed for the next call
     */
    public PreparedConversation render(ContentFormatter formatter, boolean thinkingActive) {
        LinkedHashMap<String, ContentBlock> head = new LinkedHashMap<>(mainObjective);
        List<Message> stream = new ArrayList<>(messages);
        placeFrameworkVoice(head, stream, false);
        ContentProcessor processor = new ContentProcessor(this);
        List<ContentBlock> objectiveBlocks = new ArrayList<>(head.values());
        ResponseRequirements requirements = new ResponseRequirements(formatter.supportsNativeToolCalling(), thinkingActive);
        // The definition of a format asked for by the first call is system content; that of a
        // format first asked for later is carried by a turn, where renderTurn writes it
        Map<String, String> definitions = replyFormatDefinitions(stream, requirements);
        Set<String> carriedByTurns = formatsInTurns(stream);
        List<ContentBlock> systemDefinitions = new ArrayList<>();
        for (Map.Entry<String, String> definition : definitions.entrySet()) {
            if (frozen ? formatsOfTheFrozenHead.contains(definition.getKey()) : !carriedByTurns.contains(definition.getKey())) {
                systemDefinitions.add(new TextBlock(definition.getValue()));
            }
        }
        objectiveBlocks.addAll(replyFormatPosition(head, objectiveBlocks), systemDefinitions);
        // An object of the objective is its JSON and the artifacts it shows as text: those it
        // showed when it was sent, or, before then, those it shows now
        Map<ContentBlock, String> keptBySlot = new IdentityHashMap<>();
        for (Map.Entry<String, ContentBlock> slot : head.entrySet()) {
            if (slot.getValue() instanceof PojoBlock) {
                keptBySlot.put(slot.getValue(), objectiveArtifacts.containsKey(slot.getKey())
                        ? objectiveArtifacts.get(slot.getKey())
                        : processor.artifactsOf(slot.getValue()));
            }
        }
        for (int i = objectiveBlocks.size() - 1; i >= 0; i--) {
            String kept = keptBySlot.get(objectiveBlocks.get(i));
            if (kept != null) {
                objectiveBlocks.set(i, processor.processForLLM(objectiveBlocks.get(i)));
                if (!kept.isEmpty()) {
                    objectiveBlocks.add(i + 1, new TextBlock(kept));
                }
            }
        }
        String systemText = objectiveBlocks.isEmpty()
            ? ""
            : processor.buildTextContent(objectiveBlocks, formatter);
        // The initial palette lives in the objective but travels as its own channel, typed:
        // the client alone decides whether it becomes text after the system content or a
        // native tools parameter
        List<ToolDefinitionBlock> palette = objectiveBlocks.stream()
            .filter(ToolDefinitionBlock.class::isInstance)
            .map(ToolDefinitionBlock.class::cast)
            .toList();
        // the handler the conversation is asked with now: the one a restored turn that was
        // answered before the save takes its reply line from
        ResponseHandler<?> currentAsk = null;
        for (Message message : stream) {
            if (message instanceof OutgoingMessage<?> outgoing && outgoing.getResponseHandler() != null) {
                currentAsk = outgoing.getResponseHandler();
            }
        }
        List<ProcessedMessageData> result = new ArrayList<>();
        for (Message message : stream) {
            result.add(renderTurn(message, processor, requirements, currentAsk, definitions));
        }
        return new PreparedConversation(systemText, cacheMainObjective, palette, result);
    }

    /**
     * The definitions of the reply formats this stream's turns ask for, one per format name
     * in the order the names first appear, each written for a model with the given
     * requirements: {@link #REPLY_FORMAT_HEADER} naming the format, then the handler's
     * {@link ResponseHandler#formatDefinition}. A format's name is its identity, so the first
     * handler that carries a name writes its definition and later handlers of that name add
     * nothing, however many turns ask under it.
     *
     * <p>No definition's text is stored in the head or in a message: it exists in a
     * rendering alone, as system content for a format asked for by the first call and in
     * the {@link ReplyFormatBlock} of a turn for a format first asked for later. The text
     * is kept per requirements and name ({@link #writtenFormatDefinitions}), so a
     * conversation answered by one kind of model writes each definition once.
     *
     * @return the definitions by format name, in the order the names first appear
     */
    private Map<String, String> replyFormatDefinitions(List<Message> stream, ResponseRequirements requirements) {
        if (writtenFormatDefinitions == null) {
            writtenFormatDefinitions = new java.util.concurrent.ConcurrentHashMap<>();
        }
        Map<String, String> written = writtenFormatDefinitions.computeIfAbsent(requirements, r -> new java.util.concurrent.ConcurrentHashMap<>());
        Map<String, String> definitions = new LinkedHashMap<>();
        for (Message message : stream) {
            if (message instanceof OutgoingMessage<?> outgoing && outgoing.getResponseHandler() != null) {
                ResponseHandler<?> handler = outgoing.getResponseHandler();
                String name = handler.formatName();
                if (name != null && !definitions.containsKey(name)) {
                    definitions.put(name, written.computeIfAbsent(name,
                            n -> REPLY_FORMAT_HEADER.formatted(n) + handler.formatDefinition(requirements)));
                }
            }
        }
        return definitions;
    }

    /**
     * Where the reply format definitions go among the system content's blocks: after the
     * schema-notation legend, which explains the notation they are written in. When the head
     * holds no legend (the notation first appeared after the first render, so the legend went
     * into a turn), they go before the tool guidance, and with no tools either, at the end.
     */
    private int replyFormatPosition(Map<String, ContentBlock> head, List<ContentBlock> objectiveBlocks) {
        int position = 0;
        for (String key : head.keySet()) {
            if (KEY_LEGEND.equals(key)) {
                return position + 1;
            }
            position++;
        }
        position = 0;
        for (String key : head.keySet()) {
            if (KEY_TOOL_WEIGHTS.equals(key) || key.startsWith(TOOL_KEY_PREFIX)) {
                return position;
            }
            position++;
        }
        return objectiveBlocks.size();
    }

    /**
     * One message as a wire turn: artifacts lowered to refs, the handler's reply instructions
     * after the content of a turn that asks for a reply. A restored turn that was answered
     * before the save asks through {@code currentAsk}, the handler the conversation is asked
     * with now, so it renders as it did while the conversation was live.
     */
    private ProcessedMessageData renderTurn(Message message, ContentProcessor processor, ResponseRequirements requirements, ResponseHandler<?> currentAsk,
            Map<String, String> formatDefinitions) {
        if (message instanceof OutgoingMessage<?> outgoing) {
            List<ContentBlock> blocks = outgoing.getContentBlocks();
            List<ContentBlock> processedBlocks;
            if (!blocks.isEmpty()) {
                processedBlocks = new ArrayList<>();
                for (ContentBlock block : processor.processForLLM(outgoing)) {
                    if (!(block instanceof ReplyFormatBlock format)) {
                        processedBlocks.add(block);
                    }
                    else if (formatDefinitions.containsKey(format.name())) {
                        // the turn carries the format's name; its definition is written here, for the model this rendering is for
                        processedBlocks.add(new ReplyFormatBlock(format.name(), formatDefinitions.get(format.name())));
                    }
                    // a format no turn asks for any more has no definition to write, in a turn as in the system content
                }
            }
            else {
                String rawContent = message.getRawContent();
                processedBlocks = (rawContent != null && !rawContent.isEmpty())
                    ? new ArrayList<>(List.of(new TextBlock(rawContent)))
                    : new ArrayList<>();
            }
            ResponseHandler<?> handler = outgoing.isAnsweredBeforeRestore() ? currentAsk : outgoing.getResponseHandler();
            if (handler != null) {
                processedBlocks.add(new TextBlock(handler.replyInstructions(requirements)));
            }
            return new ProcessedMessageData(TurnRole.of(message.getRole()), processedBlocks, cacheabilityOf(message));
        }
        if (message instanceof IncomingMessage<?> incoming) {
            // the provider's blocks as they came back, so a tool call or a thinking block travels intact.
            // A call parsed out of the turn's text is recorded as a block for whatever walks the
            // conversation; the text beside it already tells the model of the call, so it is not sent
            List<ContentBlock> blocks = (incoming.getContentBlocks() != null && !incoming.getContentBlocks().isEmpty())
                ? incoming.getContentBlocks().stream().filter(block -> !(block instanceof ToolUseBlock call && call.fromText())).toList()
                : List.of(new TextBlock(incoming.getRawContent()));
            return new ProcessedMessageData(TurnRole.of(message.getRole()), blocks, cacheabilityOf(message));
        }
        return ProcessedMessageData.textOnly(TurnRole.of(message.getRole()), message.getRawContent(), cacheabilityOf(message));
    }

    /** What a message states about the prompt cache, or the conversation's default when it states nothing; see {@link #cacheTurns}. */
    private Cacheability cacheabilityOf(Message message) {
        Cacheability stated = message.getCacheability();
        if (stated != null) {
            return stated;
        }
        return cacheTurns ? Cacheability.AUTO : Cacheability.UNLIKELY;
    }

    /**
     * A second conversation that renders now exactly as this one does: the same head, frozen
     * or not as this one is, the same declared tools, the same turns with their response
     * handlers, the same seat declarations (the depth this one declares, its own or its
     * binding's) and cache settings, under an id of its own. What a
     * compaction rewrites is not shared: each outgoing turn is a copy and the registry is a
     * second one holding the same artifacts, so compacting either conversation leaves the
     * other as it was. The model's replies are shared, since nothing edits one in place.
     * Unbound, with no job context and no save callback: the job that sends the copy wires
     * its own binding. Compaction takes one before it shortens anything, so the conversation's
     * own model can be asked about the history at its full length, in the form a provider's
     * cache already holds.
     */
    public ConversationContext copy() {
        ConversationContext copy = new ConversationContext();
        copy.mainObjective.putAll(mainObjective);
        copy.declaredTools.putAll(declaredTools);
        copy.frozen = frozen;
        copy.loadedSkills.addAll(loadedSkills);
        copy.skillsOfTheFrozenHead = skillsOfTheFrozenHead;
        copy.skillsRequested.addAll(skillsRequested);
        copy.formatsOfTheFrozenHead = formatsOfTheFrozenHead;
        copy.grade = grade;
        copy.role = role;
        copy.interactive = interactive;
        copy.priorSpecId = priorSpecId;
        copy.cacheMainObjective = cacheMainObjective;
        copy.cacheTurns = cacheTurns;
        copy.title = title;
        copy.userId = userId;
        copy.temporary = temporary;
        copy.depth = declaredDepth();
        copy.outputDeclaration = outputDeclaration;
        copy.workflowId = workflowId;
        copy.compactable = compactable;
        copy.measuredInputTokens = measuredInputTokens;
        copy.gainedTokens = gainedTokens;
        copy.rounds = rounds;
        copy.createdAt = createdAt;
        for (Message message : messages) {
            copy.messages.add(message instanceof OutgoingMessage<?> outgoing ? copyOf(outgoing) : message);
        }
        copy.setArtifactRegistry(artifactRegistry);
        copy.objectiveArtifacts.putAll(objectiveArtifacts);
        return copy;
    }

    private static <T> OutgoingMessage<T> copyOf(OutgoingMessage<T> turn) {
        OutgoingMessage<T> copy = OutgoingMessage.copyWithBlocks(turn, turn.getContentBlocks());
        copy.setAnsweredBeforeRestore(turn.isAnsweredBeforeRestore());
        return copy;
    }

    /**
     * Creates a persistence snapshot of this conversation.
     *
     * @return a snapshot suitable for persistence
     */
    public ConversationPersistenceSnapshot toSnapshot() {
        return ConversationPersistenceSnapshot.fromConversation(this);
    }

    /**
     * Restores a conversation from a persistence snapshot. The stored serving-spec id
     * comes back as the prior; the restored conversation is unbound until a job wires a
     * fresh binding.
     *
     * @param snapshot        the snapshot to restore from
     * @param responseHandler the response handler for message rehydration
     * @return the restored conversation context
     */
    public static ConversationContext fromSnapshot(ConversationPersistenceSnapshot snapshot, ResponseHandler<?> responseHandler) {
        return snapshot.toConversation(responseHandler);
    }
}
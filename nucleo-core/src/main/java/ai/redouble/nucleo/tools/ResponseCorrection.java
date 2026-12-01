/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.errors.retry.*;
import ai.redouble.nucleo.harness.llm.*;
import org.slf4j.*;
import java.io.*;
import java.util.*;

/**
 * The self-correction of one LLM exchange, shared by every job that sends a conversation
 * and expects a typed answer: a response that fails to parse, or parses but fails the
 * handler's required-field validation, is fed back to the model. The failed assistant
 * message is already in the conversation (clients append it); this appends a user-role
 * correction message carrying the error explanation and the ORIGINAL response handler,
 * then throws {@link ResponseCorrectionRetryException} for the dispatcher to re-run the
 * job transparently on the grown conversation. The budget is {@value #MAX_CORRECTIONS}
 * corrections per job instance, so it survives the dispatcher's re-runs. On exhaustion the
 * failure surfaces, a parse failure as {@link JsonParseException} and a missing required
 * field as {@link ResponseValidationException}: required is required, and no caller
 * receives an answer with a hole in it.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-09-16)
 */
public final class ResponseCorrection {
    private static final Logger log = LoggerFactory.getLogger(ResponseCorrection.class);
    /** Correction budget per job: at most this many parse/validation feedback retries. */
    public static final int MAX_CORRECTIONS = 2;
    private int used;
    private LLMResponse<?> lastResponse;

    /** Corrections consumed so far by the job holding this. */
    public int getUsed() {
        return used;
    }

    /**
     * The response of the latest exchange, for a caller that reads the provider's envelope
     * beside the parsed answer: the served model, the request id, the headers, the usage and
     * the rate limits. Null before the first exchange.
     */
    public LLMResponse<?> lastResponse() {
        return lastResponse;
    }

    /**
     * One exchange: the conversation's last outgoing message sent on the client, the answer
     * parsed or corrected. The outgoing message is taken before the call, since the client
     * appends the answer and the last message is no longer outgoing afterwards. The one place
     * in the runtime that sends a conversation on a client: every model-dependent tool, a
     * thinker's turn included, converses through it.
     */
    public <T> T exchange(LLMClient client, ConversationContext conversation) throws LLMReadableCheckedException {
        OutgoingMessage<T> outgoingMessage = conversation.getLastOutgoingMessage();
        if (outgoingMessage == null) {
            throw new IllegalStateException("An exchange needs a conversation with an outgoing message to send");
        }
        if (outgoingMessage.getResponseHandler() == null) {
            throw new IllegalStateException("The turn about to be sent has no response handler to parse the answer with:"
                    + " set one with ConversationContext.setResponseHandler before the exchange");
        }
        LLMResponse<T> response = client.singleResponse(new LLMRequest<>(conversation));
        lastResponse = response;
        return parseOrCorrect(response, conversation, outgoingMessage);
    }

    /**
     * The parsed answer of a response, or the correction protocol: within budget the
     * failure becomes a correction turn and a retry signal; past it, the failure surfaces,
     * whether the answer did not parse or lacks a required field.
     *
     * @param response        what the client answered
     * @param conversation    the conversation the correction turn is appended to
     * @param outgoingMessage the message the response answered, taken before the call, since the
     *                        client appends the answer after it
     */
    public <T> T parseOrCorrect(LLMResponse<T> response, ConversationContext conversation, OutgoingMessage<T> outgoingMessage)
            throws LLMReadableCheckedException {
        T parsed;
        try {
            parsed = response.getResponseMessage().getResponse();
        }
        catch (IOException e) {
            log.warn("JSON parse error in the model's answer: {}", e.getMessage());
            JsonParseException parseFailure = new JsonParseException(e.getMessage(), e);
            if (used >= MAX_CORRECTIONS) {
                throw parseFailure;
            }
            throw correctionRetry(parseFailure, outgoingMessage, conversation);
        }
        // A model never authors an artifact: every one in the reply is taken from the
        // conversation's registry by its reference, before anything else reads the reply
        List<String> validationErrors = new ArrayList<>();
        parsed = outgoingMessage.getResponseHandler().heldArtifacts(parsed, conversation.getArtifactRegistry(), validationErrors);
        validationErrors.addAll(outgoingMessage.getResponseHandler().getValidationErrors(parsed));
        if (!validationErrors.isEmpty()) {
            ResponseValidationException validationFailure = new ResponseValidationException(validationErrors);
            // gh-13: required is required, so past the budget the failure surfaces
            if (used >= MAX_CORRECTIONS) {
                throw validationFailure;
            }
            throw correctionRetry(validationFailure, outgoingMessage, conversation);
        }
        return parsed;
    }

    /**
     * Adds the correction to the conversation's next turn and builds the retry signal. The
     * correction turn reuses the original outgoing message's response handler so the retried
     * call still parses as {@code T}, and copies its output budget so the reservation math
     * stays consistent.
     */
    private <T> ResponseCorrectionRetryException correctionRetry(LLMReadableException failure, OutgoingMessage<T> original,
                                                                 ConversationContext conversation) {
        used++;
        // a note of the runtime, never the person's words; a person is shown nothing of it
        conversation.addInfo(failure.explainToLLM(), null, UserNotificationEvent.Severity.INFO);
        conversation.setResponseHandler(original.getResponseHandler());
        conversation.setRequestedOutputTokens(original.getRequestedOutputTokens());
        return new ResponseCorrectionRetryException(conversation.getModel().getId(), used, (Throwable) failure);
    }
}

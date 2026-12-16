package org.paulsens.trip.translate;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.config.AuthenticationConfig;
import com.anthropic.config.AuthenticationType;
import com.anthropic.config.IdentityTokenConfig;
import com.anthropic.config.InMemoryProfileConfigProvider;
import com.anthropic.config.ProfileConfig;
import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicException;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlock;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;

/**
 * The production engine: one Messages API call per request, through Anthropic's Java SDK, on the model the
 * {@code translate.model} setting names ({@code claude-haiku-5-5} by default: owner decision 2026-12-15, any larger
 * model is a priced decision). The answer is constrained to a JSON schema (structured output), so it parses as data;
 * effort is low because the work is a faithful rewording, not reasoning. No sampling parameters are sent (the
 * current models refuse them).
 *
 * <p>A refusal, a truncated answer or an answer that does not parse fails the WHOLE call
 * ({@link TranslationException}); the caller keeps the original text for those items. The SDK retries what is worth
 * retrying (a rate limit, an overloaded engine) by itself.
 */
@Slf4j
public final class ClaudeTranslator implements PageTranslator {

    static final Duration TIMEOUT = Duration.ofSeconds(45);
    static final long MAX_TOKENS = 16_000L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String model;
    /** Sends one request and answers the engine's reply: the SDK's client, or a test's stand-in. */
    private final Function<MessageCreateParams, Message> send;

    /** The one shape of the answer the engine may give: every item's key and its translation. */
    record Reply(List<Answer> items) {
    }

    /** One translated item. */
    record Answer(String key, String text) {
    }

    /** One item as the engine reads it. */
    record Piece(String key, String kind, String text) {
    }

    /** The payload of the one user message. */
    record Payload(List<Piece> items) {
    }

    public ClaudeTranslator(final String model, final Function<MessageCreateParams, Message> send) {
        this.model = model;
        this.send = send;
    }

    /**
     * A client that signs in through Workload Identity Federation ({@link Federation}): it exchanges the identity
     * token it reads from {@code tokenFile} for a short-lived access token, and reads the file again at every
     * exchange ({@link IdentityTokenFile} keeps it fresh). Built once per federation and shared (each client owns a
     * connection pool). The builder is not asked to read the environment ({@code fromEnv}): the profile here is
     * the credential it is given.
     */
    public static AnthropicClient federatedClient(final Federation federation, final Path tokenFile) {
        final AuthenticationConfig auth = AuthenticationConfig.builder()
                .type(AuthenticationType.OIDC_FEDERATION)
                .federationRuleId(federation.ruleId())
                .serviceAccountId(Optional.ofNullable(federation.serviceAccountId()))
                .identityToken(IdentityTokenConfig.builder().source("file").path(tokenFile.toString()).build())
                .build();
        final ProfileConfig profile = ProfileConfig.builder()
                .organizationId(federation.organizationId())
                .workspaceId(Optional.ofNullable(federation.workspaceId()))
                .authentication(auth)
                .build();
        return AnthropicOkHttpClient.builder()
                .configurationProvider(InMemoryProfileConfigProvider.of(profile))
                .timeout(TIMEOUT)
                .maxRetries(2)
                .build();
    }

    @Override
    public Map<String, String> translate(final TranslationRequest request) {
        if (request.items().isEmpty()) {
            return Map.of();
        }
        // The engine sees short ordinals, never the caller's keys (which name rows): the answer is mapped back here.
        final List<TranslationItem> numbered = new ArrayList<>();
        for (int i = 0; i < request.items().size(); i++) {
            final TranslationItem item = request.items().get(i);
            numbered.add(new TranslationItem(String.valueOf(i + 1), item.text(), item.kind()));
        }
        final Message reply;
        try {
            reply = send.apply(paramsFor(new TranslationRequest(request.source(), request.target(), numbered)));
        } catch (final AnthropicException ex) {
            throw new TranslationException("The translation engine could not be reached: " + ex.getMessage(), ex);
        }
        final Map<String, String> answers = new LinkedHashMap<>();
        answersOf(reply).forEach((ordinal, text) -> keyOf(request, ordinal)
                .ifPresent(key -> answers.put(key, text)));
        return answers;
    }

    /** The caller's key behind an ordinal the engine answered, when it names one of the items. */
    private static Optional<String> keyOf(final TranslationRequest request, final String ordinal) {
        try {
            final int index = Integer.parseInt(ordinal.trim()) - 1;
            return index >= 0 && index < request.items().size() ? Optional.of(request.items().get(index).key())
                    : Optional.empty();
        } catch (final NumberFormatException ex) {
            return Optional.empty();
        }
    }

    MessageCreateParams paramsFor(final TranslationRequest request) {
        return MessageCreateParams.builder()
                .model(model)
                .maxTokens(MAX_TOKENS)
                .system(TranslationPrompt.system(request.source(), request.target()))
                .outputConfig(OutputConfig.builder()
                        .format(JsonOutputFormat.builder().schema(replySchema()).build())
                        .effort(OutputConfig.Effort.LOW)
                        .build())
                .addUserMessage(payloadOf(request))
                .build();
    }

    static String payloadOf(final TranslationRequest request) {
        final List<Piece> pieces = request.items().stream()
                .map(item -> new Piece(item.key(), item.kind().name(), item.text()))
                .toList();
        try {
            return MAPPER.writeValueAsString(new Payload(pieces));
        } catch (final JsonProcessingException ex) {
            throw new TranslationException("Could not write the request", ex);
        }
    }

    static Map<String, String> answersOf(final Message reply) {
        final StopReason stop = reply.stopReason().orElse(null);
        if (StopReason.REFUSAL.equals(stop)) {
            throw new TranslationException("The translation engine declined this text");
        }
        if (StopReason.MAX_TOKENS.equals(stop)) {
            throw new TranslationException("The translation was cut off before it finished");
        }
        final String json = reply.content().stream()
                .map(ContentBlock::text)
                .flatMap(Optional::stream)
                .map(TextBlock::text)
                .collect(Collectors.joining());
        final Reply parsed;
        try {
            parsed = MAPPER.readValue(json, Reply.class);
        } catch (final JsonProcessingException ex) {
            throw new TranslationException("The translation engine's answer did not parse", ex);
        }
        final Map<String, String> answer = new LinkedHashMap<>();
        if (parsed.items() != null) {
            parsed.items().stream()
                    .filter(item -> item != null && item.key() != null && item.text() != null)
                    .forEach(item -> answer.put(item.key(), item.text()));
        }
        log.debug("Translated {} items ({} input, {} output tokens)", answer.size(),
                reply.usage().inputTokens(), reply.usage().outputTokens());
        return answer;
    }

    /** {@code {"items": [{"key": string, "text": string}]}}, nothing else allowed. */
    static JsonOutputFormat.Schema replySchema() {
        final Map<String, Object> answer = Map.of(
                "type", "object",
                "properties", Map.of("key", Map.of("type", "string"), "text", Map.of("type", "string")),
                "required", List.of("key", "text"),
                "additionalProperties", false);
        return JsonOutputFormat.Schema.builder()
                .putAdditionalProperty("type", JsonValue.from("object"))
                .putAdditionalProperty("properties",
                        JsonValue.from(Map.of("items", Map.of("type", "array", "items", answer))))
                .putAdditionalProperty("required", JsonValue.from(List.of("items")))
                .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                .build();
    }
}

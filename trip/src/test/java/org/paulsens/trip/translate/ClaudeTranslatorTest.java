package org.paulsens.trip.translate;

import com.anthropic.core.ObjectMappers;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.model.Language;
import org.testng.Assert;
import org.testng.annotations.Test;

/** The production engine, against a stand-in for the API: what it sends, and what it makes of each answer. */
public class ClaudeTranslatorTest {

    private static final TranslationRequest REQUEST = new TranslationRequest(Language.English, Language.Croatian,
            List.of(new TranslationItem("r1|title", "Our trips", TextKind.PLAIN),
                    new TranslationItem("r1|value|body", "<p>Join <b>us</b></p>", TextKind.HTML)));

    private static Message reply(final String stopReason, final String text) {
        final String json = "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\","
                + "\"model\":\"claude-haiku-5-5\",\"content\":[{\"type\":\"text\",\"text\":" + quoted(text) + "}],"
                + "\"stop_reason\":\"" + stopReason + "\",\"stop_sequence\":null,"
                + "\"usage\":{\"input_tokens\":120,\"output_tokens\":40}}";
        try {
            return ObjectMappers.jsonMapper().readValue(json, Message.class);
        } catch (final JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String quoted(final String text) {
        try {
            return ObjectMappers.jsonMapper().writeValueAsString(text);
        } catch (final JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    public void sendsTheWordsWithTheGlossaryAndAJsonSchemaAtLowEffort() throws JsonProcessingException {
        final List<MessageCreateParams> sent = new ArrayList<>();
        final ClaudeTranslator engine = new ClaudeTranslator("claude-haiku-5-5", params -> recorded(sent, params));
        final Map<String, String> answer = engine.translate(REQUEST);
        Assert.assertEquals(answer, Map.of("r1|title", "Naša putovanja",
                "r1|value|body", "<p>Pridružite <b>nam</b> se</p>"));
        final JsonNode body = ObjectMappers.jsonMapper().readTree(
                ObjectMappers.jsonMapper().writeValueAsString(sent.get(0)._body()));
        Assert.assertEquals(body.path("model").asText(), "claude-haiku-5-5");
        Assert.assertEquals(body.path("output_config").path("effort").asText(), "low");
        Assert.assertEquals(body.path("output_config").path("format").path("type").asText(), "json_schema");
        Assert.assertEquals(body.path("output_config").path("format").path("schema").path("required").get(0)
                .asText(), "items");
        Assert.assertTrue(body.path("temperature").isMissingNode(), "no sampling parameters");
        final String system = body.path("system").asText();
        Assert.assertTrue(system.contains("putovanje"), "the glossary goes along");
        Assert.assertTrue(system.contains("Translate from English (English, en) into Croatian (Hrvatski, hr)."));
        final String user = body.path("messages").get(0).path("content").asText();
        Assert.assertTrue(user.contains("\"key\":\"2\""), user);
        Assert.assertTrue(user.contains("\"kind\":\"HTML\""), user);
        Assert.assertFalse(user.contains("r1"), "the engine sees ordinals, never the keys that name rows");
    }

    @Test
    public void anUnknownSourceLanguageIsDetected() {
        Assert.assertTrue(TranslationPrompt.system(null, Language.Spanish)
                .endsWith("Detect the source language and translate it into Spanish (Español, es).\n"));
    }

    @Test
    public void aBuildWithoutTheInstructionsFailsLoudly() {
        Assert.assertThrows(IllegalStateException.class, () -> TranslationPrompt.read(null));
        Assert.assertThrows(java.io.UncheckedIOException.class, () -> TranslationPrompt.read(new BrokenStream()));
    }

    /** A resource whose read fails. */
    private static final class BrokenStream extends java.io.InputStream {
        @Override
        public int read() throws java.io.IOException {
            throw new java.io.IOException("disk gone");
        }
    }

    @Test
    public void anEmptyRequestCallsNothing() {
        final ClaudeTranslator engine = new ClaudeTranslator("m", params -> {
            throw new AssertionError("no call for no words");
        });
        Assert.assertEquals(engine.translate(new TranslationRequest(null, Language.Spanish, List.of())), Map.of());
    }

    @Test
    public void aRefusalATruncationOrJunkFailsTheWholeCall() {
        assertFails(reply("refusal", ""), "declined");
        assertFails(reply("max_tokens", "{\"items\":["), "cut off");
        assertFails(reply("end_turn", "not json"), "did not parse");
    }

    @Test
    public void anItemTheEngineLeftOutIsSimplyAbsent() {
        final Map<String, String> answer = ClaudeTranslator.answersOf(reply("end_turn",
                "{\"items\":[{\"key\":\"r1|title\",\"text\":\"Naša putovanja\"},{\"key\":null,\"text\":\"x\"}]}"));
        Assert.assertEquals(answer, Map.of("r1|title", "Naša putovanja"));
        Assert.assertEquals(ClaudeTranslator.answersOf(reply("end_turn", "{\"items\":null}")), Map.of());
    }

    @Test
    public void anUnreachableEngineIsATranslationFailure() {
        final ClaudeTranslator engine = new ClaudeTranslator("m", params -> {
            throw new AnthropicIoException("connection reset", null);
        });
        final TranslationException failure = Assert.expectThrows(TranslationException.class,
                () -> engine.translate(REQUEST));
        Assert.assertTrue(failure.getMessage().contains("connection reset"));
    }

    @Test
    public void aFederatedClientIsBuiltWithoutTouchingTheNetworkOrTheTokenFile() {
        final Path missing = Path.of("target", "no-such-identity-token");
        Assert.assertNotNull(ClaudeTranslator.federatedClient(new Federation("fdrl_test", "org-test",
                "svac_test", "wrkspc_test"), missing));
        Assert.assertNotNull(ClaudeTranslator.federatedClient(new Federation("fdrl_test", "org-test", null, null),
                missing), "the service account and the workspace are optional");
    }

    private static Message recorded(final List<MessageCreateParams> sent, final MessageCreateParams params) {
        sent.add(params);
        return reply("end_turn", "{\"items\":[{\"key\":\"1\",\"text\":\"Naša putovanja\"},"
                + "{\"key\":\" 2\",\"text\":\"<p>Pridružite <b>nam</b> se</p>\"},"
                + "{\"key\":\"3\",\"text\":\"invented\"},{\"key\":\"0\",\"text\":\"invented\"},"
                + "{\"key\":\"r1|title\",\"text\":\"not an ordinal\"}]}");
    }

    private static void assertFails(final Message reply, final String why) {
        final ClaudeTranslator engine = new ClaudeTranslator("m", params -> reply);
        final TranslationException failure = Assert.expectThrows(TranslationException.class,
                () -> engine.translate(REQUEST));
        Assert.assertTrue(failure.getMessage().contains(why), failure.getMessage());
    }
}

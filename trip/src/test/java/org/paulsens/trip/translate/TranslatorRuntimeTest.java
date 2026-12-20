package org.paulsens.trip.translate;

import com.anthropic.models.messages.Message;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.paulsens.trip.model.Language;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.sts.model.StsException;

/** Which engine serves: never a real one in local mode, and in production only through federation. */
public class TranslatorRuntimeTest {

    private static final Federation FEDERATION = new Federation("fdrl_test", "org-test", "svac_test", "wrkspc_test");
    private static final Federation OTHER_FEDERATION =
            new Federation("fdrl_other", "org-test", "svac_test", "wrkspc_test");

    @AfterMethod
    public void restore() {
        TranslatorRuntime.setOverride(null);
        TranslatorRuntime.setFederation(null, null);
    }

    @Test
    public void localModeUsesTheFake() {
        Assert.assertTrue(TranslatorRuntime.current() instanceof FakeTranslator);
    }

    @Test
    public void anOverrideWins() {
        TranslatorRuntime.setOverride(TranslatorRuntime.UNCONFIGURED);
        Assert.assertSame(TranslatorRuntime.current(), TranslatorRuntime.UNCONFIGURED);
    }

    @Test
    public void productionUsesClaudeWhenTheServerHasAFederation() throws Exception {
        final IdentityTokenFile file = new IdentityTokenFile(() -> "jwt",
                Files.createTempDirectory("tr-runtime").resolve("token"));
        TranslatorRuntime.setFederation(() -> Optional.of(FEDERATION), file);
        final PageTranslator engine = TranslatorRuntime.resolve("claude-haiku-5-5");
        Assert.assertTrue(engine instanceof ClaudeTranslator);
        Assert.assertSame(TranslatorRuntime.resolve("claude-haiku-5-5"), engine, "one engine per federation and model");
        Assert.assertNotSame(TranslatorRuntime.resolve("claude-sonnet-5-5"), engine);

        TranslatorRuntime.setFederation(Optional::empty, file);
        Assert.assertSame(TranslatorRuntime.resolve("claude-haiku-5-5"), TranslatorRuntime.UNCONFIGURED,
                "no federation, no engine: there is no key to fall back on");
    }

    @Test
    public void eachFederationGetsItsOwnEngine() throws Exception {
        final IdentityTokenFile file = new IdentityTokenFile(() -> "jwt",
                Files.createTempDirectory("tr-two").resolve("token"));
        TranslatorRuntime.setFederation(() -> Optional.of(FEDERATION), file);
        final PageTranslator first = TranslatorRuntime.resolve("claude-haiku-5-5");
        TranslatorRuntime.setFederation(() -> Optional.of(OTHER_FEDERATION), file);
        Assert.assertNotSame(TranslatorRuntime.resolve("claude-haiku-5-5"), first);
        final Federation same = new Federation("fdrl_test", "org-test", "svac_test", "wrkspc_test");
        Assert.assertEquals(new TranslatorRuntime.EngineKey("m", FEDERATION),
                new TranslatorRuntime.EngineKey("m", same), "keyed by the federation's value");
        Assert.assertNotEquals(new TranslatorRuntime.EngineKey("m", FEDERATION),
                new TranslatorRuntime.EngineKey("m", OTHER_FEDERATION));
    }

    @Test
    public void theServersOwnTokenFileIsMadeOnce() {
        TranslatorRuntime.setFederation(() -> Optional.of(FEDERATION), null);
        final IdentityTokenFile made = TranslatorRuntime.tokenFile();
        Assert.assertSame(TranslatorRuntime.tokenFile(), made);
        Assert.assertTrue(TranslatorRuntime.resolve("claude-haiku-5-5") instanceof ClaudeTranslator);
    }

    @Test
    public void everyCallWritesANewTokenFirst() throws Exception {
        final Path path = Files.createTempDirectory("tr-fresh").resolve("token");
        final int[] minted = {0};
        final IdentityTokenFile file = new IdentityTokenFile(() -> "jwt-" + ++minted[0], path);
        final List<String> seen = new ArrayList<>();
        final TranslatorRuntime.FreshToken send = new TranslatorRuntime.FreshToken(file,
                params -> readToken(path, seen));
        send.apply(null);
        send.apply(null);
        Assert.assertEquals(seen, List.of("jwt-1", "jwt-2"), "the SDK finds a token it has never exchanged");
    }

    @Test
    public void aTokenAwsWillNotGiveFailsTheCall() throws Exception {
        final IdentityTokenFile file = new IdentityTokenFile(() -> {
            throw StsException.builder().message("Outbound web identity federation is disabled").build();
        }, Files.createTempDirectory("tr-refused").resolve("token"));
        final TranslatorRuntime.FreshToken send = new TranslatorRuntime.FreshToken(file, params -> null);
        final TranslationException failure = Assert.expectThrows(TranslationException.class, () -> send.apply(null));
        Assert.assertTrue(failure.getMessage().contains("identity token"), failure.getMessage());
    }

    @Test
    public void anEngineThatCannotBeBuiltIsUnavailableNotAFailure() {
        TranslatorRuntime.setFederation(() -> {
            throw new IllegalStateException("no temp folder");
        }, null);
        Assert.assertSame(TranslatorRuntime.resolve("claude-haiku-5-5"), TranslatorRuntime.UNCONFIGURED);
    }

    @Test
    public void theUnconfiguredEngineHidesTheFeature() {
        Assert.assertFalse(TranslatorRuntime.UNCONFIGURED.isAvailable());
        Assert.assertThrows(TranslationException.class, () -> TranslatorRuntime.UNCONFIGURED.translate(
                new TranslationRequest(null, Language.Spanish, List.of())));
    }

    private static Message readToken(final Path path, final List<String> seen) {
        try {
            seen.add(Files.readString(path));
        } catch (final IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return null;
    }
}

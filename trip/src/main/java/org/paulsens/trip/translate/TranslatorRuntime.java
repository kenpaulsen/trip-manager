package org.paulsens.trip.translate;

import com.anthropic.client.AnthropicClient;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.LocalMode;
import software.amazon.awssdk.core.exception.SdkException;

/**
 * Which {@link PageTranslator} serves this server ({@code PushRuntime}'s pattern): a test's override, then the
 * {@link FakeTranslator} in local mode (no network, no cost, ever), then {@link ClaudeTranslator} when the deployment
 * names a {@link Federation}, else {@link #UNCONFIGURED}, which hides the feature. The server signs in with its own
 * AWS identity (Workload Identity Federation, owner 2026-12-15): there is no key to store, read or rotate. A real
 * engine is cached per federation and model, so a changed {@code translate.model} setting takes effect without a
 * restart.
 */
@Slf4j
public final class TranslatorRuntime {

    /** Production with no federation: not available, so no page offers a button that can only fail. */
    public static final PageTranslator UNCONFIGURED = new PageTranslator() {
        @Override
        public Map<String, String> translate(final TranslationRequest request) {
            throw new TranslationException("Automatic translation is not set up on this server");
        }

        @Override
        public boolean isAvailable() {
            return false;
        }
    };

    private static final PageTranslator FAKE = new FakeTranslator();
    private static final Map<EngineKey, PageTranslator> REAL = new ConcurrentHashMap<>();
    private static final Map<Federation, AnthropicClient> CLIENTS = new ConcurrentHashMap<>();
    private static volatile PageTranslator override;
    private static volatile Supplier<Optional<Federation>> federation = Federation::fromEnv;
    private static volatile IdentityTokenFile tokens;
    /** Guards making the token file (an STS client, a temp folder): a lock, not a monitor, around that I/O. */
    private static final ReentrantLock MAKING_TOKENS = new ReentrantLock();

    private TranslatorRuntime() {
    }

    /** The engine to use now. */
    public static PageTranslator current() {
        final PageTranslator pinned = override;
        if (pinned != null) {
            return pinned;
        }
        return LocalMode.isLocal() ? FAKE : resolve(new ConfigCommands().getString(KnownSettings.TRANSLATE_MODEL));
    }

    /**
     * Production's answer: the engine for this server's federation, on {@code model}; else unconfigured. Pages ask
     * for it while rendering edit mode, so an engine that cannot be built (no temp folder, no STS client) answers
     * unconfigured and says why in the log, rather than failing every content page. Nothing failed is cached: the
     * next page asks again.
     */
    static PageTranslator resolve(final String model) {
        try {
            return federation.get()
                    .map(fed -> engine(model, fed))
                    .orElse(UNCONFIGURED);
        } catch (final RuntimeException ex) {
            log.error("Automatic translation could not be set up; it is unavailable until it can", ex);
            return UNCONFIGURED;
        }
    }

    /** What a real engine is cached by: the record itself, so two federations never share one by a hash. */
    record EngineKey(String model, Federation fed) {
    }

    private static PageTranslator engine(final String model, final Federation fed) {
        // Made before computeIfAbsent, which holds a map bin's monitor while it computes.
        final IdentityTokenFile token = tokenFile();
        return REAL.computeIfAbsent(new EngineKey(model, fed), key -> claude(key, token));
    }

    private static PageTranslator claude(final EngineKey key, final IdentityTokenFile token) {
        final AnthropicClient client = CLIENTS.computeIfAbsent(key.fed(),
                fed -> ClaudeTranslator.federatedClient(fed, token.path()));
        return new ClaudeTranslator(key.model(), new FreshToken(token, client.messages()::create));
    }

    /** The token file, made once; one that could not be made is not kept, so the next page tries again. */
    static IdentityTokenFile tokenFile() {
        final IdentityTokenFile made = tokens;
        if (made != null) {
            return made;
        }
        MAKING_TOKENS.lock();
        try {
            if (tokens == null) {
                tokens = IdentityTokenFile.forThisServer();
            }
            return tokens;
        } finally {
            MAKING_TOKENS.unlock();
        }
    }

    /**
     * Sends one request with a new identity token in the file first ({@link IdentityTokenFile}: a token the SDK has
     * exchanged once may not be exchanged again). A token AWS will not give (outbound federation off for the account,
     * the task role lacking {@code sts:GetWebIdentityToken}) fails that call as any engine failure does.
     */
    record FreshToken(IdentityTokenFile token, Function<MessageCreateParams, Message> send)
            implements Function<MessageCreateParams, Message> {

        @Override
        public Message apply(final MessageCreateParams params) {
            try {
                token.refresh();
            } catch (final SdkException | UncheckedIOException ex) {
                throw new TranslationException("This server could not get its identity token from AWS: "
                        + ex.getMessage(), ex);
            }
            return send.apply(params);
        }
    }

    /** Test seam: pins an engine (null restores the resolved one). */
    public static void setOverride(final PageTranslator engine) {
        override = engine;
    }

    /** Test seam: where the federation comes from, and the token file to use (nulls restore the server's own). */
    static void setFederation(final Supplier<Optional<Federation>> supplier, final IdentityTokenFile file) {
        federation = supplier == null ? Federation::fromEnv : supplier;
        tokens = file;
        REAL.clear();
        CLIENTS.clear();
    }
}

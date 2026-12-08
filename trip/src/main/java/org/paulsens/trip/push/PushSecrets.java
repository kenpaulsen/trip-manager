package org.paulsens.trip.push;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.RSAPrivateKey;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.security.SecretsManagerReader;
import org.paulsens.trip.util.Env;
import org.paulsens.trip.util.TripThreads;
import org.paulsens.trip.util.Util;

/**
 * The push credentials: ONE Secrets Manager secret ({@code trip/push}) holding the APNs signing key, the
 * VAPID key pair and the Firebase service account, shaped
 * {@code {"apns":{"keyId","teamId","key":"<PEM>"},"vapid":{"publicKey","privateKey","subject"},
 * "fcm":{"project_id","client_email","private_key":"<PEM>","token_uri"}}} (the {@code fcm} half is the
 * service-account JSON Firebase issues, stored verbatim).
 *
 * <p>Resolution follows {@code ProcessorSecrets}: sysprop {@value #SECRET_PROP} / env {@value #SECRET_ENV}
 * names the secret; local mode uses none (no AWS from tests or laptops, ever) unless the sysprop-only dev
 * opt-in {@value #FILE_PROP} points at a file with the same JSON, for exercising real APNs sandbox / Safari
 * pushes from a laptop. Reads are cached {@value #CACHE_TTL_MILLIS}ms so a VAPID rotation needs no restart.
 * Stale-while-revalidate, as {@code ProcessorSecrets}: an older cache is served while ONE background read
 * (single-flight by a compare-and-set on the stamp, which also paces a failing store to one attempt per TTL)
 * replaces it, so no push waits on Secrets Manager; the first read after a quiet spell still sees the old keys.
 * Only a secret never read successfully is read INLINE, since no keys is not an old answer but no answer.
 * Read-only: the secret is written by {@code medjugorje/scripts/push-secret.sh}, never from the app.
 */
@Slf4j
public final class PushSecrets {
    static final String SECRET_PROP = "trip.push.secret";
    static final String SECRET_ENV = "TRIP_PUSH_SECRET";
    static final String FILE_PROP = "trip.push.secretFile";
    static final long CACHE_TTL_MILLIS = 60_000L;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AtomicReference<PushSecrets> INSTANCE = new AtomicReference<>();

    /** The APNs token-auth key: {@code kid}, {@code iss}, and the ES256 signer. */
    public record ApnsKey(String keyId, String teamId, ECPrivateKey key) {
    }

    /** The VAPID pair: the public key browsers subscribe with (base64url point) and the ES256 signer. */
    public record VapidKey(String publicKey, String privateKey, String subject, ECPrivateKey key) {
    }

    /** The Firebase service account: the project FCM sends for, the signing account, and the token endpoint. */
    public record FcmKey(String projectId, String clientEmail, String tokenUri, RSAPrivateKey key) {
    }

    /** What the secret held; any part may be absent (an APNs-only, web-only or Android-only deployment). */
    record Loaded(ApnsKey apns, VapidKey vapid, FcmKey fcm) {
        static final Loaded NONE = new Loaded(null, null, null);
    }

    private final Store store;
    private final VapidKey ephemeral;
    private final Supplier<Long> clock;
    private final Consumer<Runnable> spawner;
    /** When the store was last read (or attempted): the TTL and the single-flight stamp. */
    private final AtomicLong loadedAt = new AtomicLong();
    /** Whether a read of the store has ever succeeded: until then, a read goes to the store inline. */
    private volatile boolean everLoaded;
    private volatile Loaded loaded = Loaded.NONE;

    public static PushSecrets getInstance() {
        return INSTANCE.updateAndGet(
                existing -> (existing != null) ? existing
                        : create(LocalMode.isLocal(), Env.setting(SECRET_PROP, SECRET_ENV), fileProp()));
    }

    /** Package-private so the resolution ladder is testable (LocalMode is fixed for a test JVM). */
    static PushSecrets create(final boolean local, final String secretId, final String secretFile) {
        if (secretFile != null) {
            log.warn("Push secrets come from the file {} ({}): real keys on this machine", secretFile, FILE_PROP);
            return new PushSecrets(new FileStore(Path.of(secretFile)));
        }
        if (local) {
            // A throwaway VAPID pair, minted once per JVM: the profile page's "This browser" flow needs a
            // real key to call subscribe() with, and the browser tests run against the local container.
            // Every SEND still lands in the LoggingPushGateway (PushRuntime checks isEphemeral), so a
            // browser that subscribes locally never receives anything through a real push service.
            return new PushSecrets(null, ephemeralVapid());
        }
        if (secretId == null) {
            log.warn("No push secret configured ({} / {} unset); push notifications cannot be sent until "
                    + "it is set.", SECRET_PROP, SECRET_ENV);
            return new PushSecrets(null);
        }
        return new PushSecrets(storeOf(new SecretsManagerReader(secretId, null)));
    }

    /** Test seam: hand in a fake {@link Store} (or null for "nothing configured"). */
    PushSecrets(final Store store) {
        this(store, System::currentTimeMillis, PushSecrets::spawn);
    }

    /** Test seam: a clock, and a spawner a test can hold a background read back with. */
    PushSecrets(final Store store, final Supplier<Long> clock, final Consumer<Runnable> spawner) {
        this(store, null, clock, spawner);
    }

    private PushSecrets(final Store store, final VapidKey ephemeral) {
        this(store, ephemeral, System::currentTimeMillis, PushSecrets::spawn);
    }

    private PushSecrets(final Store store, final VapidKey ephemeral, final Supplier<Long> clock,
            final Consumer<Runnable> spawner) {
        this.store = store;
        this.ephemeral = ephemeral;
        this.clock = clock;
        this.spawner = spawner;
        if (ephemeral != null) {
            loaded = new Loaded(null, ephemeral, null);
        }
    }

    /** Whether the VAPID pair was minted in this JVM rather than read from a secret (local mode). */
    public boolean isEphemeral() {
        return ephemeral != null;
    }

    /** A fresh P-256 pair in VAPID's wire shapes. Package-private so tests can mint subscriptions too. */
    static VapidKey ephemeralVapid() {
        final java.security.KeyPair pair = EcKeys.generate();
        final ECPrivateKey key = (ECPrivateKey) pair.getPrivate();
        final byte[] scalar = new byte[32];
        final byte[] raw = key.getS().toByteArray();
        final int start = Math.max(0, raw.length - scalar.length);
        System.arraycopy(raw, start, scalar, scalar.length - (raw.length - start), raw.length - start);
        return new VapidKey(EcKeys.encodeUrl(EcKeys.pointOf((java.security.interfaces.ECPublicKey) pair.getPublic())),
                EcKeys.encodeUrl(scalar), "mailto:local@unitetrip.test", key);
    }

    public Optional<ApnsKey> apns() {
        refreshIfStale();
        return Optional.ofNullable(loaded.apns());
    }

    public Optional<VapidKey> vapid() {
        refreshIfStale();
        return Optional.ofNullable(loaded.vapid());
    }

    public Optional<FcmKey> fcm() {
        refreshIfStale();
        return Optional.ofNullable(loaded.fcm());
    }

    /** Whether any transport has a key. */
    public boolean isConfigured() {
        return apns().isPresent() || vapid().isPresent() || fcm().isPresent();
    }

    private void refreshIfStale() {
        if (store == null) {
            return;
        }
        final long last = loadedAt.get();
        final long now = clock.get();
        if (now - last < CACHE_TTL_MILLIS) {
            return;
        }
        if (!everLoaded) {
            loadInline();
        } else if (loadedAt.compareAndSet(last, now)) {
            startRefresh();
        }
    }

    /**
     * The cold read, on the caller's thread: concurrent callers wait for it rather than answering with no keys,
     * and a failed one is not retried before the TTL, so a store that is down is not read once per caller.
     */
    private synchronized void loadInline() {
        final long now = clock.get();
        if (everLoaded || now - loadedAt.get() < CACHE_TTL_MILLIS) {
            return;
        }
        loadedAt.set(now);
        reload();
    }

    private void startRefresh() {
        try {
            spawner.accept(this::reload);
        } catch (final RuntimeException ex) {
            // The stamp already moved, so the next attempt comes a TTL later: the same pace as a failed read.
            log.error("Unable to start a push secrets refresh; serving cached values", ex);
        }
    }

    /** One read of the store, synchronized like the cold read: two reads never interleave, the later one lands last. */
    private synchronized void reload() {
        try {
            loaded = parse(store.read());
            everLoaded = true;
        } catch (final RuntimeException ex) {
            // Keep serving the last-known keys: a transient Secrets Manager blip must not fail a push that
            // yesterday's keys would have served.
            log.error("Unable to refresh push secrets; serving cached values", ex);
        }
    }

    /** The production spawner: a background thread, under the system's identity (nobody asked for it). */
    private static void spawn(final Runnable task) {
        TripThreads.startAs(AuditActor.system(), task);
    }

    /**
     * Parses the secret JSON. A half that is missing or malformed is logged and left absent rather than
     * failing the other half: a bad VAPID entry must not take APNs down with it.
     */
    static Loaded parse(final String json) {
        if (json == null || json.isBlank()) {
            return Loaded.NONE;
        }
        final JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (final IOException ex) {
            throw new IllegalStateException("Push secret is not JSON", ex);
        }
        return new Loaded(apnsOf(root.path("apns")), vapidOf(root.path("vapid")), fcmOf(root.path("fcm")));
    }

    static final String DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token";

    private static FcmKey fcmOf(final JsonNode node) {
        final String projectId = text(node, "project_id");
        final String clientEmail = text(node, "client_email");
        final String pem = text(node, "private_key");
        if (projectId == null || clientEmail == null || pem == null) {
            return null;
        }
        final String tokenUri = text(node, "token_uri");
        try {
            return new FcmKey(projectId, clientEmail, tokenUri == null ? DEFAULT_TOKEN_URI : tokenUri,
                    EcKeys.rsaPrivateKeyFromPem(pem));
        } catch (final GeneralSecurityException | IllegalArgumentException ex) {
            log.error("The FCM service account in the push secret has no readable RSA private key", ex);
            return null;
        }
    }

    private static ApnsKey apnsOf(final JsonNode node) {
        final String keyId = text(node, "keyId");
        final String teamId = text(node, "teamId");
        final String pem = text(node, "key");
        if (keyId == null || teamId == null || pem == null) {
            return null;
        }
        try {
            return new ApnsKey(keyId, teamId, EcKeys.privateKeyFromPem(pem));
        } catch (final GeneralSecurityException | IllegalArgumentException ex) {
            log.error("The APNs key in the push secret is not a PKCS#8 EC private key", ex);
            return null;
        }
    }

    private static VapidKey vapidOf(final JsonNode node) {
        final String publicKey = text(node, "publicKey");
        final String privateKey = text(node, "privateKey");
        final String subject = text(node, "subject");
        if (publicKey == null || privateKey == null || subject == null) {
            return null;
        }
        try {
            final byte[] point = EcKeys.decodeUrl(publicKey);
            if (point.length != EcKeys.POINT_LENGTH) {
                throw new GeneralSecurityException("VAPID public key must be a 65-byte uncompressed point");
            }
            return new VapidKey(publicKey.trim(), privateKey.trim(), subject.trim(),
                    EcKeys.privateKeyFromScalar(EcKeys.decodeUrl(privateKey)));
        } catch (final GeneralSecurityException | IllegalArgumentException ex) {
            log.error("The VAPID keys in the push secret are not a base64url P-256 pair", ex);
            return null;
        }
    }

    private static String text(final JsonNode node, final String field) {
        final JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    /** Not {@code reader::read} inline: one named place says the push secret is only ever read, never written. */
    private static Store storeOf(final SecretsManagerReader reader) {
        return reader::read;
    }

    /** Sysprop only, like {@code trip.cache.local.useConfigured}: an env var is too easy to leave set. */
    private static String fileProp() {
        return Util.trimToNull(System.getProperty(FILE_PROP));
    }

    /** Where the JSON comes from: Secrets Manager in AWS, a file on a developer laptop, a fake in tests. */
    interface Store {
        String read();
    }

    static final class FileStore implements Store {
        private final Path path;

        FileStore(final Path path) {
            this.path = path;
        }

        @Override
        public String read() {
            try {
                return Files.readString(path, StandardCharsets.UTF_8);
            } catch (final IOException ex) {
                throw new IllegalStateException("Cannot read the push secret file " + path, ex);
            }
        }
    }
}

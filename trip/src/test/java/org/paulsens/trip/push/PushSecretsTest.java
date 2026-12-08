package org.paulsens.trip.push;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.mockito.Mockito;
import org.paulsens.trip.security.SecretsManagerReader;
import org.testng.Assert;
import org.testng.annotations.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;

/** The {@code trip/push} secret: its JSON shape, the resolution ladder, the read cache and the local pair. */
public class PushSecretsTest {

    private static final KeyPair APNS = EcKeys.generate();
    private static final KeyPair VAPID = EcKeys.generate();

    static String json(final boolean apns, final boolean vapid) {
        return json(apns, vapid, false);
    }

    static String json(final boolean apns, final boolean vapid, final boolean fcm) {
        final StringBuilder out = new StringBuilder("{");
        if (apns) {
            out.append("\"apns\":{\"keyId\":\"ABC123\",\"teamId\":\"TEAM1\",\"key\":")
                    .append('"').append(EcKeysTest.pemOf((ECPrivateKey) APNS.getPrivate()).replace("\n", "\\n"))
                    .append("\"}");
        }
        if (apns && vapid) {
            out.append(',');
        }
        if (vapid) {
            final byte[] scalar = new byte[32];
            final byte[] raw = ((ECPrivateKey) VAPID.getPrivate()).getS().toByteArray();
            final int start = Math.max(0, raw.length - 32);
            System.arraycopy(raw, start, scalar, 32 - (raw.length - start), raw.length - start);
            out.append("\"vapid\":{\"publicKey\":\"")
                    .append(EcKeys.encodeUrl(EcKeys.pointOf((ECPublicKey) VAPID.getPublic())))
                    .append("\",\"privateKey\":\"").append(EcKeys.encodeUrl(scalar))
                    .append("\",\"subject\":\"mailto:ken@example.org\"}");
        }
        if (fcm) {
            if (apns || vapid) {
                out.append(',');
            }
            out.append("\"fcm\":{\"type\":\"service_account\",\"project_id\":\"unitetrip\",\"client_email\":"
                    + "\"fcm@unitetrip.iam.gserviceaccount.com\",\"token_uri\":\"https://oauth2.googleapis.com/token\","
                    + "\"private_key\":\"").append(FcmClientTest.pemOf(FcmClientTest.testKey()).replace("\n", "\\n"))
                    .append("\"}");
        }
        return out.append('}').toString();
    }

    @Test
    public void theFcmHalfIsTheServiceAccountVerbatim() {
        final PushSecrets.Loaded loaded = PushSecrets.parse(json(true, true, true));
        Assert.assertEquals(loaded.fcm().projectId(), "unitetrip");
        Assert.assertEquals(loaded.fcm().clientEmail(), "fcm@unitetrip.iam.gserviceaccount.com");
        Assert.assertEquals(loaded.fcm().tokenUri(), "https://oauth2.googleapis.com/token");
        Assert.assertEquals(loaded.fcm().key().getModulus(), FcmClientTest.testKey().getModulus());
        Assert.assertNotNull(loaded.apns(), "the other halves still parse beside it");
        Assert.assertNull(PushSecrets.parse(json(true, true, false)).fcm());
        final PushSecrets.Loaded noUri = PushSecrets.parse("{\"fcm\":{\"project_id\":\"p\",\"client_email\":\"e\","
                + "\"private_key\":\"" + FcmClientTest.pemOf(FcmClientTest.testKey()).replace("\n", "\\n") + "\"}}");
        Assert.assertEquals(noUri.fcm().tokenUri(), PushSecrets.DEFAULT_TOKEN_URI);
        Assert.assertNull(PushSecrets.parse("{\"fcm\":{\"project_id\":\"p\",\"client_email\":\"e\","
                + "\"private_key\":\"junk\"}}").fcm(), "a bad key is logged and absent, never fatal");
        Assert.assertNull(PushSecrets.parse("{\"fcm\":{\"project_id\":\"p\"}}").fcm());
        final PushSecrets configured = new PushSecrets(() -> json(false, false, true));
        Assert.assertTrue(configured.fcm().isPresent());
        Assert.assertTrue(configured.isConfigured(), "FCM alone configures push");
        Assert.assertTrue(configured.apns().isEmpty());
    }

    @Test
    public void bothHalvesParseFromTheDocumentedShape() {
        final PushSecrets.Loaded loaded = PushSecrets.parse(json(true, true));
        Assert.assertEquals(loaded.apns().keyId(), "ABC123");
        Assert.assertEquals(loaded.apns().teamId(), "TEAM1");
        Assert.assertEquals(loaded.apns().key().getS(), ((ECPrivateKey) APNS.getPrivate()).getS());
        Assert.assertEquals(loaded.vapid().subject(), "mailto:ken@example.org");
        Assert.assertEquals(loaded.vapid().key().getS(), ((ECPrivateKey) VAPID.getPrivate()).getS());
        Assert.assertEquals(loaded.vapid().publicKey(),
                EcKeys.encodeUrl(EcKeys.pointOf((ECPublicKey) VAPID.getPublic())));
    }

    @Test
    public void aMissingOrBrokenHalfLeavesTheOtherAlone() {
        Assert.assertNull(PushSecrets.parse(json(true, false)).vapid());
        Assert.assertNotNull(PushSecrets.parse(json(true, false)).apns());
        Assert.assertNull(PushSecrets.parse(json(false, true)).apns());
        Assert.assertEquals(PushSecrets.parse(""), PushSecrets.Loaded.NONE);
        Assert.assertEquals(PushSecrets.parse(null), PushSecrets.Loaded.NONE);
        Assert.assertEquals(PushSecrets.parse("{}"), PushSecrets.Loaded.NONE);

        final PushSecrets.Loaded badPem = PushSecrets.parse(
                "{\"apns\":{\"keyId\":\"k\",\"teamId\":\"t\",\"key\":\"not a key\"}}");
        Assert.assertNull(badPem.apns(), "a malformed key is logged and absent, never fatal");
        final PushSecrets.Loaded shortPoint = PushSecrets.parse(
                "{\"vapid\":{\"publicKey\":\"AAAA\",\"privateKey\":\"AAAA\",\"subject\":\"mailto:x\"}}");
        Assert.assertNull(shortPoint.vapid());
        final PushSecrets.Loaded blankField = PushSecrets.parse(
                "{\"apns\":{\"keyId\":\" \",\"teamId\":\"t\",\"key\":\"x\"}}");
        Assert.assertNull(blankField.apns());
        Assert.assertThrows(IllegalStateException.class, () -> PushSecrets.parse("not json"));
    }

    @Test
    public void theLadderPrefersTheFileThenLocalThenTheNamedSecret() throws Exception {
        final Path file = Files.createTempFile("push-secret", ".json");
        Files.writeString(file, json(true, true), StandardCharsets.UTF_8);
        try {
            final PushSecrets fromFile = PushSecrets.create(true, null, file.toString());
            Assert.assertTrue(fromFile.apns().isPresent());
            Assert.assertTrue(fromFile.vapid().isPresent());
            Assert.assertFalse(fromFile.isEphemeral());
            Assert.assertTrue(fromFile.isConfigured());
        } finally {
            Files.deleteIfExists(file);
        }
        final PushSecrets local = PushSecrets.create(true, "ignored", null);
        Assert.assertTrue(local.isEphemeral(), "local mode mints a throwaway VAPID pair");
        Assert.assertTrue(local.apns().isEmpty());
        Assert.assertTrue(local.vapid().isPresent());
        Assert.assertEquals(EcKeys.decodeUrl(local.vapid().get().publicKey()).length, EcKeys.POINT_LENGTH);
        Assert.assertEquals(EcKeys.decodeUrl(local.vapid().get().privateKey()).length, 32);
        Assert.assertEquals(EcKeys.privateKeyFromScalar(EcKeys.decodeUrl(local.vapid().get().privateKey())).getS(),
                local.vapid().get().key().getS(), "the wire scalar IS the signing key");

        final PushSecrets none = PushSecrets.create(false, null, null);
        Assert.assertFalse(none.isConfigured());
        Assert.assertFalse(none.isEphemeral());

        final PushSecrets named = PushSecrets.create(false, "trip/push", null);
        Assert.assertNotNull(named, "a store is wired; nothing is read until asked");

        final PushSecrets.FileStore missing = new PushSecrets.FileStore(Path.of("/nowhere/push.json"));
        Assert.assertThrows(IllegalStateException.class, missing::read);
    }

    private final AtomicInteger reads = new AtomicInteger();

    private String countedRead() {
        reads.incrementAndGet();
        return json(true, false);
    }

    private static String down() {
        throw new IllegalStateException("secrets manager down");
    }

    @Test
    public void readsAreCachedAndAFailedRefreshKeepsTheLastKeys() {
        final PushSecrets secrets = new PushSecrets(this::countedRead);
        Assert.assertTrue(secrets.apns().isPresent());
        Assert.assertTrue(secrets.apns().isPresent());
        Assert.assertEquals(reads.get(), 1, "the second read within the TTL is served from cache");

        final PushSecrets failing = new PushSecrets(PushSecretsTest::down);
        Assert.assertTrue(failing.apns().isEmpty(), "nothing cached yet, nothing served");
        Assert.assertFalse(failing.isConfigured());
        Assert.assertTrue(new PushSecrets(null).apns().isEmpty());
    }

    /** Background reads handed to the spawner and not yet run: a test decides when one runs. */
    private final List<Runnable> spawned = new ArrayList<>();
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final AtomicReference<String> secret = new AtomicReference<>();
    /** This section's own count: {@code reads} belongs to the older test above, which expects it untouched. */
    private final AtomicInteger storeReads = new AtomicInteger();
    private boolean storeDown;

    private String fakeStore() {
        storeReads.incrementAndGet();
        if (storeDown) {
            throw new IllegalStateException("secrets manager down");
        }
        return secret.get();
    }

    private PushSecrets heldBack(final String json) {
        spawned.clear();
        storeReads.set(0);
        storeDown = false;
        secret.set(json);
        return new PushSecrets(this::fakeStore, now::get, spawned::add);
    }

    private void runSpawned() {
        final List<Runnable> due = List.copyOf(spawned);
        spawned.clear();
        due.forEach(Runnable::run);
    }

    private void age() {
        now.addAndGet(PushSecrets.CACHE_TTL_MILLIS);
    }

    /** Stale-while-revalidate: the stale read does not wait, and a read after the refresh sees the new keys. */
    @Test
    public void aStaleReadServesTheOldKeysAndALaterReadSeesTheRefresh() {
        final PushSecrets secrets = heldBack(json(true, false));
        Assert.assertTrue(secrets.apns().isPresent(), "the cold read is inline");
        Assert.assertEquals(storeReads.get(), 1);
        Assert.assertTrue(spawned.isEmpty());

        secret.set(json(true, true));
        age();
        Assert.assertTrue(secrets.vapid().isEmpty(), "answered from the cache at once");
        Assert.assertTrue(secrets.vapid().isEmpty());
        Assert.assertEquals(storeReads.get(), 1, "the requests did not read the store");
        Assert.assertEquals(spawned.size(), 1, "single-flight: one background read");
        runSpawned();
        Assert.assertTrue(secrets.vapid().isPresent(), "the rotation is seen after the refresh");
    }

    @Test
    public void aFailedBackgroundRefreshKeepsTheKeysAndALaterStaleReadRetries() {
        final PushSecrets secrets = heldBack(json(true, false));
        secrets.apns();
        storeDown = true;
        age();
        secrets.apns();
        runSpawned();
        Assert.assertEquals(storeReads.get(), 2, "the background read ran, into the outage");
        Assert.assertTrue(secrets.apns().isPresent(), "the last keys are kept");
        Assert.assertTrue(spawned.isEmpty(), "quiet until the TTL passes again");

        storeDown = false;
        secret.set(json(true, true));
        age();
        Assert.assertTrue(secrets.vapid().isEmpty());
        Assert.assertEquals(spawned.size(), 1, "retried in the background");
        runSpawned();
        Assert.assertTrue(secrets.vapid().isPresent());
    }

    /** Never read successfully: the retry is inline too (no keys is no answer), at the TTL's pace. */
    @Test
    public void aFailedColdReadRetriesInlineAtTheTtl() {
        final PushSecrets secrets = heldBack(json(true, false));
        storeDown = true;
        Assert.assertFalse(secrets.isConfigured());
        Assert.assertEquals(storeReads.get(), 1, "three lookups, one read: a down store is not read once per caller");
        storeDown = false;
        age();
        Assert.assertTrue(secrets.apns().isPresent(), "the retry ran inline");
        Assert.assertTrue(spawned.isEmpty());
    }

    @Test
    public void aSpawnThatFailsIsRetriedAtTheTtl() {
        final AtomicInteger attempts = new AtomicInteger();
        storeReads.set(0);
        secret.set(json(true, false));
        storeDown = false;
        final PushSecrets secrets = new PushSecrets(this::fakeStore, now::get, task -> refuse(attempts));
        secrets.apns();
        age();
        Assert.assertTrue(secrets.apns().isPresent(), "served on");
        secrets.apns();
        Assert.assertEquals(attempts.get(), 1, "the stamp moved, so it is not retried on every read");
        age();
        secrets.apns();
        Assert.assertEquals(attempts.get(), 2);
    }

    private static void refuse(final AtomicInteger attempts) {
        attempts.incrementAndGet();
        throw new IllegalStateException("no thread for you");
    }

    @Test
    public void theSecretsManagerStoreReadsTheSecretString() {
        final SecretsManagerClient client = Mockito.mock(SecretsManagerClient.class);
        Mockito.when(client.getSecretValue(Mockito.any(GetSecretValueRequest.class)))
                .thenReturn(GetSecretValueResponse.builder().secretString("{}").build());
        final SecretsManagerReader store = new SecretsManagerReader("trip/push", () -> client);
        Assert.assertEquals(store.read(), "{}");
        Mockito.verify(client).close();

        // The no-seam construction path: builds a real client without touching the network.
        final SecretsManagerReader real = new SecretsManagerReader("trip/push", null);
        try (SecretsManagerClient built = real.client()) {
            Assert.assertNotNull(built);
        }
        Assert.assertEquals(SecretsManagerReader.resolveRegion(), Region.US_WEST_2);
    }

    @Test
    public void theSharedInstanceIsLocalModesEphemeralPair() {
        Assert.assertTrue(PushSecrets.getInstance().isEphemeral(), "the suite runs in local mode");
        Assert.assertSame(PushSecrets.getInstance(), PushSecrets.getInstance());
    }
}

package org.paulsens.trip.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.logging.log4j.Level;
import org.mockito.Mockito;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.LogCapture;
import org.paulsens.trip.util.TestPeople;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * Full WebAuthn ceremonies against {@link PasskeyService}, with {@link WebAuthnTestFixture} playing the
 * authenticator -- real P-256 keys, real signatures, so the Yubico verification actually runs. This is also
 * the round-trip proof for the options JSON that travels through the cache (where a Jackson version skew
 * would first show).
 */
public class PasskeyServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String HOST = "localhost";
    private static final String ORIGIN = "http://localhost";
    /**
     * Above the longest refusal line: its own words, plus the site, the credential id and the library's reason
     * at 200 characters each and their "cut" notes.
     */
    private static final int MAX_REFUSAL_LINE = 800;

    private InMemoryCacheClient cache;
    private PasskeyService service;

    @BeforeMethod
    public void fresh() {
        cache = new InMemoryCacheClient();
        final ConfigCommands config = Mockito.mock(ConfigCommands.class);
        Mockito.when(config.getBoolean(KnownSettings.LOGIN_PASSKEY_ENABLED)).thenReturn(true);
        service = new PasskeyService(cache, config);
    }

    /**
     * A person of this test's own making, with a real id and an address whose {@code pass} row resolves back
     * to that same id (local mode answers for any "user"-prefixed address). Sign-in cross-checks the two -- a
     * key proves an id; the pass table is keyed by a mutable email -- so a test that invents an id unrelated
     * to its address is testing a shape production never has. Owning the fixture rather than borrowing a
     * seeded persona also keeps it independent of what the rest of the suite has done to the caches.
     */
    private static Person newUser(final String tag) {
        final Person person = new Person();
        person.setFirst(tag);
        person.setLast("Passkey");
        person.setEmail("user-" + tag.toLowerCase(java.util.Locale.ROOT) + "-" + System.nanoTime()
                + "@example.org");
        TestPeople.save(person);
        // These flows resolve the person BY email.
        TestPeople.awaitEmailIndex(person.getEmail());
        return person;
    }

    private PasskeyCredential register(final WebAuthnTestFixture authenticator, final Person.Id userId,
            final String email, final String sessionKey) throws Exception {
        final String options = service.startRegistration(userId, email, HOST, false, sessionKey);
        final String challenge = MAPPER.readTree(options).path("publicKey").path("challenge").asText();
        Assert.assertFalse(challenge.isEmpty(), "the create() options must carry the challenge");
        return service.finishRegistration(userId, email, HOST, false, sessionKey,
                authenticator.registrationResponseJson(challenge, ORIGIN, HOST), "Test device");
    }

    @Test
    public void registerThenSignInRoundTrip() throws Exception {
        final WebAuthnTestFixture authenticator = WebAuthnTestFixture.create();
        final Person person = newUser("Round");
        final Person.Id userId = person.getId();

        final PasskeyCredential registered =
                register(authenticator, userId, person.getEmail(), "sess-round-trip");
        Assert.assertNotNull(registered, "registration should verify and store the credential");
        Assert.assertEquals(registered.getRpId(), "localhost");
        Assert.assertEquals(registered.getLabel(), "Test device");

        final PasskeyService.StartedAssertion started = service.startAssertion(HOST, false);
        final String challenge = MAPPER.readTree(started.publicKeyOptionsJson())
                .path("publicKey").path("challenge").asText();
        final Creds creds = service.finishAssertion(HOST, false, started.challengeToken(),
                authenticator.assertionResponseJson(challenge, ORIGIN, HOST, 1,
                        userId.getValue().getBytes(StandardCharsets.UTF_8)));

        Assert.assertNotNull(creds, "a valid assertion should answer the account's creds");
        Assert.assertEquals(creds.getEmail(), person.getEmail());
        Assert.assertEquals(creds.getUserId(), userId, "the key's owner, not whoever holds its address");
        // The stored row advanced its counter and lastUsed.
        final PasskeyCredential used = DAO.getInstance().getPasskey(registered.getCredentialId(),
                Cached.NO).orElseThrow();
        Assert.assertEquals(used.getSignCount(), 1L);
    }

    @Test
    public void aChallengeIsSingleUse() throws Exception {
        final WebAuthnTestFixture authenticator = WebAuthnTestFixture.create();
        final Person person = newUser("Single");
        final Person.Id userId = person.getId();
        Assert.assertNotNull(register(authenticator, userId, person.getEmail(), "sess-single-use"));

        final PasskeyService.StartedAssertion started = service.startAssertion(HOST, false);
        final String challenge = MAPPER.readTree(started.publicKeyOptionsJson())
                .path("publicKey").path("challenge").asText();
        final String response = authenticator.assertionResponseJson(challenge, ORIGIN, HOST, 1,
                userId.getValue().getBytes(StandardCharsets.UTF_8));

        Assert.assertNotNull(service.finishAssertion(HOST, false, started.challengeToken(), response));
        Assert.assertNull(service.finishAssertion(HOST, false, started.challengeToken(), response),
                "replaying the same challenge token must be refused");
    }

    @Test
    public void aRegistrationChallengeIsSingleUseToo() throws Exception {
        final WebAuthnTestFixture authenticator = WebAuthnTestFixture.create();
        final Person.Id userId = Person.Id.from("user4");
        final String options = service.startRegistration(userId, "user4", HOST, false, "sess-reg-once");
        final String challenge = MAPPER.readTree(options).path("publicKey").path("challenge").asText();
        final String response = authenticator.registrationResponseJson(challenge, ORIGIN, HOST);

        Assert.assertNotNull(service.finishRegistration(userId, "user4", HOST, false, "sess-reg-once",
                response, null));
        Assert.assertNull(service.finishRegistration(userId, "user4", HOST, false, "sess-reg-once",
                response, null), "the stored ceremony state must be consumed by the first finish");
    }

    @Test
    public void theWrongKeySignatureIsRefused() throws Exception {
        final WebAuthnTestFixture registeredKey = WebAuthnTestFixture.create();
        final WebAuthnTestFixture wrongKey = WebAuthnTestFixture.create();
        final Person.Id userId = Person.Id.from("user5");
        Assert.assertNotNull(register(registeredKey, userId, "user5", "sess-wrong-key"));

        final PasskeyService.StartedAssertion started = service.startAssertion(HOST, false);
        final String challenge = MAPPER.readTree(started.publicKeyOptionsJson())
                .path("publicKey").path("challenge").asText();
        // The response claims the registered credential's id but is signed by a DIFFERENT key: what a forged
        // login attempt looks like. (wrongKey has registeredKey's id spoofed via unknown-credential path --
        // its own id was never registered, so lookup fails; either way, refused.)
        Assert.assertNull(service.finishAssertion(HOST, false, started.challengeToken(),
                wrongKey.assertionResponseJson(challenge, ORIGIN, HOST, 1,
                        userId.getValue().getBytes(StandardCharsets.UTF_8))),
                "an assertion from an unregistered key must be refused");
    }

    @Test
    public void aWrongOriginIsRefused() throws Exception {
        final WebAuthnTestFixture authenticator = WebAuthnTestFixture.create();
        final Person.Id userId = Person.Id.from("user6");
        final String options = service.startRegistration(userId, "user6", HOST, false, "sess-origin");
        final String challenge = MAPPER.readTree(options).path("publicKey").path("challenge").asText();

        Assert.assertNull(service.finishRegistration(userId, "user6", HOST, false, "sess-origin",
                authenticator.registrationResponseJson(challenge, "https://evil.example.com", HOST), null),
                "a phishing origin must be refused -- this is the property passkeys exist for");
    }

    @Test
    public void disabledMeansAssertionsFail() throws Exception {
        final WebAuthnTestFixture authenticator = WebAuthnTestFixture.create();
        final Person.Id userId = Person.Id.from("user2");
        Assert.assertNotNull(register(authenticator, userId, "user2", "sess-disable"));
        final PasskeyService.StartedAssertion started = service.startAssertion(HOST, false);
        final String challenge = MAPPER.readTree(started.publicKeyOptionsJson())
                .path("publicKey").path("challenge").asText();

        final ConfigCommands off = Mockito.mock(ConfigCommands.class);
        Mockito.when(off.getBoolean(KnownSettings.LOGIN_PASSKEY_ENABLED)).thenReturn(false);
        final PasskeyService disabled = new PasskeyService(cache, off);

        Assert.assertNull(disabled.finishAssertion(HOST, false, started.challengeToken(),
                authenticator.assertionResponseJson(challenge, ORIGIN, HOST, 1,
                        userId.getValue().getBytes(StandardCharsets.UTF_8))),
                "the setting is the kill switch for signing in, whatever is registered");
    }

    /** A synced passkey reporting a LOWER counter must still sign in (logged, not locked). */
    @Test
    public void aCounterRegressionIsLoggedNotLockedOut() throws Exception {
        final WebAuthnTestFixture authenticator = WebAuthnTestFixture.create();
        final Person person = newUser("Counter");
        final Person.Id userId = person.getId();
        Assert.assertNotNull(register(authenticator, userId, person.getEmail(), "sess-counter"));

        PasskeyService.StartedAssertion started = service.startAssertion(HOST, false);
        String challenge = MAPPER.readTree(started.publicKeyOptionsJson())
                .path("publicKey").path("challenge").asText();
        Assert.assertNotNull(service.finishAssertion(HOST, false, started.challengeToken(),
                authenticator.assertionResponseJson(challenge, ORIGIN, HOST, 5,
                        userId.getValue().getBytes(StandardCharsets.UTF_8))));

        // Another device of the synced passkey reports a lower counter.
        started = service.startAssertion(HOST, false);
        challenge = MAPPER.readTree(started.publicKeyOptionsJson())
                .path("publicKey").path("challenge").asText();
        Assert.assertNotNull(service.finishAssertion(HOST, false, started.challengeToken(),
                authenticator.assertionResponseJson(challenge, ORIGIN, HOST, 2,
                        userId.getValue().getBytes(StandardCharsets.UTF_8))),
                "a counter regression must not lock out a cloud-synced passkey");
    }

    @Test
    public void theRepositoryAnswersHandlesAndRefusesCorruptRows() throws Exception {
        final WebAuthnTestFixture authenticator = WebAuthnTestFixture.create();
        final Person.Id userId = Person.Id.from("repo-user-" + System.nanoTime());
        final String email = "repo-" + System.nanoTime() + "@example.org";
        final String options = service.startRegistration(userId, email, HOST, false, "sess-repo");
        final String challenge = MAPPER.readTree(options).path("publicKey").path("challenge").asText();
        Assert.assertNotNull(service.finishRegistration(userId, email, HOST, false, "sess-repo",
                authenticator.registrationResponseJson(challenge, ORIGIN, HOST), null));

        final PasskeyService.DynamoCredentialRepository repository =
                new PasskeyService.DynamoCredentialRepository("localhost");
        Assert.assertTrue(repository.getUserHandleForUsername(email).isPresent());
        Assert.assertTrue(repository.getUserHandleForUsername("nobody-here@example.org").isEmpty());
        Assert.assertEquals(repository.getCredentialIdsForUsername(email).size(), 1);

        // A row whose stored userHandle is not base64url is corrupt: loudly refused, never limped past.
        final String corruptEmail = "corrupt-" + System.nanoTime() + "@example.org";
        DAO.getInstance().savePasskey(new PasskeyCredential("corrupt-id-" + System.nanoTime(),
                Person.Id.from("corrupt"), corruptEmail, "not!!valid@@base64", "cose", 0, null, "x",
                "localhost", 1L, 1L));
        Assert.assertThrows(IllegalStateException.class,
                () -> repository.getUserHandleForUsername(corruptEmail));
    }

    @Test
    public void rpIdDerivationCoversTheEstate() {
        Assert.assertEquals(PasskeyService.rpIdFor("localhost"), "localhost");
        Assert.assertEquals(PasskeyService.rpIdFor("127.0.0.1"), "localhost");
        Assert.assertEquals(PasskeyService.rpIdFor(null), "localhost");
        Assert.assertEquals(PasskeyService.rpIdFor("visitqueenofpeace.com"), "visitqueenofpeace.com");
        Assert.assertEquals(PasskeyService.rpIdFor("www.visitqueenofpeace.com"), "visitqueenofpeace.com");
        Assert.assertEquals(PasskeyService.rpIdFor("my.centermirmedjugorje.com"), "centermirmedjugorje.com");
        Assert.assertEquals(PasskeyService.rpIdFor("unitetrip.com"), "unitetrip.com");
        Assert.assertEquals(PasskeyService.rpIdFor("WWW.UniteTrip.COM"), "unitetrip.com");
    }

    /**
     * The org sites share ONE relying party: a passkey registered on acme.unitetrip.com is offered on
     * beta.unitetrip.com because both collapse to the registrable domain. The shared hosts stay separate
     * relying parties (a vqop passkey is a different credential), and {@code *.localhost} does NOT collapse:
     * two labels are already the "registrable domain" to this heuristic, so acme.localhost is its own RP --
     * which is why the browser-level proof (PasskeyPwIT) runs on the real {@code *.unitetrip.com} hosts.
     */
    @Test
    public void everyOrgSiteIsTheSameRelyingParty() {
        final String orgSites = PasskeyService.rpIdFor("acme.unitetrip.com");
        Assert.assertEquals(orgSites, "unitetrip.com");
        Assert.assertEquals(PasskeyService.rpIdFor("beta.unitetrip.com"), orgSites);
        Assert.assertEquals(PasskeyService.rpIdFor("www.unitetrip.com"), orgSites);
        Assert.assertNotEquals(PasskeyService.rpIdFor("www.visitqueenofpeace.com"), orgSites,
                "a passkey registered on a shared host must not be a unitetrip.com credential");
        Assert.assertEquals(PasskeyService.rpIdFor("acme.localhost"), "acme.localhost");
        Assert.assertNotEquals(PasskeyService.rpIdFor("beta.localhost"), PasskeyService.rpIdFor("acme.localhost"));
    }

    /** The JSON in the DB row is what a later assertion verifies against -- pin the whole persisted shape. */
    @Test
    public void theStoredCredentialCarriesEverythingVerificationNeeds() throws Exception {
        final WebAuthnTestFixture authenticator = WebAuthnTestFixture.create();
        final Person.Id userId = Person.Id.from("user3");
        final PasskeyCredential stored = register(authenticator, userId, "user3", "sess-shape");

        Assert.assertNotNull(stored);
        Assert.assertEquals(stored.getCredentialId(), authenticator.credentialIdBase64Url());
        Assert.assertEquals(stored.getUserId(), userId);
        Assert.assertEquals(stored.getEmail(), "user3");
        Assert.assertEquals(stored.getTransports(), "internal");
        Assert.assertNotNull(stored.getPublicKeyCose());
        Assert.assertNotNull(stored.getCreated());
    }

    /**
     * The bug this cross-check exists for (production, 2026-09-02). A key registered while its owner used one
     * address kept that address on its row; the owner's login later moved to a new one, leaving the old row
     * behind; a second account then claimed the abandoned address. Resolving the account by the address the
     * key remembers handed an admin's passkey to the stranger who now holds it -- so the id on the row that
     * comes back must be the id the key proved, and here it is not.
     */
    @Test
    public void aKeyWhoseAddressNowBelongsToSomebodyElseIsRefused() throws Exception {
        final WebAuthnTestFixture authenticator = WebAuthnTestFixture.create();
        // The key's owner has no person row of their own -- so the lookup can only fall back to the address
        // the key remembers, which resolves to a DIFFERENT account. That is the takeover, exactly.
        final Person.Id ghost = Person.Id.from("ghost-" + System.nanoTime());
        final String strangersAddress = newUser("Stranger").getEmail();
        Assert.assertNotNull(register(authenticator, ghost, strangersAddress, "sess-stolen"));

        final PasskeyService.StartedAssertion started = service.startAssertion(HOST, false);
        final String challenge = MAPPER.readTree(started.publicKeyOptionsJson())
                .path("publicKey").path("challenge").asText();
        Assert.assertNull(service.finishAssertion(HOST, false, started.challengeToken(),
                authenticator.assertionResponseJson(challenge, ORIGIN, HOST, 1,
                        ghost.getValue().getBytes(StandardCharsets.UTF_8))),
                "a key must never sign into an account it does not name, whoever holds its old address");
    }

    /**
     * The other half of the same rule: a row whose address is merely STALE -- the owner is still the owner,
     * they just changed their email -- keeps working, and the row heals on the way through. Failing closed
     * here would mean an admin fixing a typo silently killed that person's passkeys.
     */
    @Test
    public void aStaleAddressStillSignsInAndTheRowHeals() throws Exception {
        final WebAuthnTestFixture authenticator = WebAuthnTestFixture.create();
        final Person person = newUser("Stale");
        // Registered under an address that is no longer this person's: what an email change leaves behind.
        final String oldAddress = "old-" + System.nanoTime() + "@example.org";
        final PasskeyCredential registered = register(authenticator, person.getId(), oldAddress, "sess-stale");
        Assert.assertNotNull(registered);

        final PasskeyService.StartedAssertion started = service.startAssertion(HOST, false);
        final String challenge = MAPPER.readTree(started.publicKeyOptionsJson())
                .path("publicKey").path("challenge").asText();
        final Creds creds = service.finishAssertion(HOST, false, started.challengeToken(),
                authenticator.assertionResponseJson(challenge, ORIGIN, HOST, 1,
                        person.getId().getValue().getBytes(StandardCharsets.UTF_8)));

        Assert.assertNotNull(creds, "the owner is still the owner; only their address moved");
        Assert.assertEquals(creds.getUserId(), person.getId());
        Assert.assertEquals(DAO.getInstance().getPasskey(registered.getCredentialId(), Cached.NO)
                .orElseThrow().getEmail(), person.getEmail(), "the stale row should heal on first use");
    }

    /** A challenge for a sign-in on {@code host}: its token, and the challenge the response must sign. */
    private Started start(final String host) throws Exception {
        final PasskeyService.StartedAssertion started = service.startAssertion(host, false);
        return new Started(started.challengeToken(), MAPPER.readTree(started.publicKeyOptionsJson())
                .path("publicKey").path("challenge").asText());
    }

    private record Started(String token, String challenge) {
    }

    /** A person of this test's own with one key made on {@link #HOST}, and the authenticator that holds it. */
    private Enrolled enrolled(final String tag) throws Exception {
        final WebAuthnTestFixture authenticator = WebAuthnTestFixture.create();
        final Person person = newUser(tag);
        final PasskeyCredential key = register(authenticator, person.getId(), person.getEmail(), "sess-" + tag);
        Assert.assertNotNull(key);
        return new Enrolled(person, authenticator, key);
    }

    private record Enrolled(Person person, WebAuthnTestFixture authenticator, PasskeyCredential key) {

        /** What the browser at {@code origin} sends back for {@code started}, signed by this person's key. */
        String signed(final Started started, final String origin, final String rpId) {
            return authenticator.assertionResponseJson(started.challenge(), origin, rpId, 1,
                    person.getId().getValue().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** What {@code call} made {@link PasskeyService} log. */
    private static List<LogCapture.Line> logged(final Runnable call) {
        try (LogCapture capture = LogCapture.of(PasskeyService.class)) {
            call.run();
            return capture.lines();
        }
    }

    /**
     * Sends {@code response} to {@code target}, which must refuse it, and answers the ONE line it logged, after
     * checking what every refusal line guarantees: INFO, no stack trace, a single bounded line, and neither
     * the challenge token nor any of {@code addresses} in it. It does NOT promise the response stays out: the
     * library's reason may quote part of it, which is what the bound is for.
     */
    private static String refusalLine(final PasskeyService target, final String host, final Started started,
            final String response, final String... addresses) {
        final List<LogCapture.Line> lines = logged(() -> Assert.assertNull(
                target.finishAssertion(host, false, started.token(), response)));
        Assert.assertEquals(lines.size(), 1, "one line per refusal: " + lines);
        Assert.assertEquals(lines.get(0).level(), Level.INFO);
        Assert.assertNull(lines.get(0).thrown(), "no stack trace for a refused sign-in");
        final String line = lines.get(0).message();
        Assert.assertFalse(line.matches("(?s).*[\\p{Cc}\\u2028\\u2029].*"), "one line: no break in it");
        Assert.assertTrue(line.length() < MAX_REFUSAL_LINE, "bounded, whatever was sent: " + line.length());
        Assert.assertFalse(line.contains(started.token()), "the challenge token stays out of the log");
        for (final String address : addresses) {
            Assert.assertFalse(line.contains(address), "the line must not carry " + address);
        }
        return line;
    }

    /**
     * A refused sign-in tells the caller nothing, so the log line is all anybody has to go on. Each refusal a
     * person can really meet says which it was, with the site and the credential as the table stores it, and
     * never the address or the challenge token.
     */
    @Test
    public void aUsedChallengeLogsWhyWithoutTheTokenOrTheAddress() throws Exception {
        final Enrolled who = enrolled("LogUsed");
        final Started started = start(HOST);
        final String response = who.signed(started, ORIGIN, HOST);
        Assert.assertNotNull(service.finishAssertion(HOST, false, started.token(), response));

        final String line = refusalLine(service, HOST, started, response, who.person().getEmail());
        Assert.assertTrue(line.startsWith("Passkey sign-in refused on localhost:"), line);
        Assert.assertTrue(line.contains("already used"), line);
    }

    @Test
    public void theSwitchBeingOffIsLoggedAsTheReason() throws Exception {
        final Enrolled who = enrolled("LogOff");
        final Started started = start(HOST);
        final String response = who.signed(started, ORIGIN, HOST);
        final ConfigCommands off = Mockito.mock(ConfigCommands.class);
        Mockito.when(off.getBoolean(KnownSettings.LOGIN_PASSKEY_ENABLED)).thenReturn(false);

        final String line = refusalLine(new PasskeyService(cache, off), HOST, started, response,
                who.person().getEmail());
        Assert.assertTrue(line.contains("switched off (login.passkey.enabled)"), line);
    }

    /**
     * The case a person really meets: their password manager still offers a key whose row is gone. The library
     * refuses it, as its own exception with the ids in hex; the stored row is read after that refusal, so the
     * line says it is gone and names the credential as the table keys it.
     */
    @Test
    public void aRemovedKeyIsLoggedByItsStoredId() throws Exception {
        final Enrolled who = enrolled("LogGone");
        Assert.assertEquals(DAO.getInstance().deletePasskey(who.key().getCredentialId(), who.person().getId()),
                Boolean.TRUE);
        final Started started = start(HOST);
        final String response = who.signed(started, ORIGIN, HOST);

        final String line = refusalLine(service, HOST, started, response, who.person().getEmail());
        Assert.assertTrue(line.startsWith("Passkey sign-in refused on localhost: no stored passkey has the id "
                + who.authenticator().credentialIdBase64Url()), line);
    }

    /** A key made on one of the app's domains, presented on another: refused, and the line names both. */
    @Test
    public void aKeyOfAnotherDomainIsLoggedWithTheDomainItBelongsTo() throws Exception {
        final String otherHost = "other.localhost";
        final Enrolled who = enrolled("LogElsewhere");
        final Started started = start(otherHost);
        final String response = who.signed(started, "http://" + otherHost, otherHost);

        final String line = refusalLine(service, otherHost, started, response, who.person().getEmail());
        Assert.assertEquals(line, "Passkey sign-in refused on other.localhost: passkey "
                + who.authenticator().credentialIdBase64Url() + " was made on another domain (localhost).");
    }

    /** A stored key that does not verify (here: signed for another origin) says so, with the library's reason. */
    @Test
    public void aResponseThatDoesNotVerifyIsLoggedWithTheLibrarysReason() throws Exception {
        final Enrolled who = enrolled("LogOrigin");
        final Started started = start(HOST);
        final String response = who.signed(started, "https://evil.example.com", HOST);

        final String line = refusalLine(service, HOST, started, response, who.person().getEmail());
        Assert.assertTrue(line.startsWith("Passkey sign-in refused on localhost: passkey "
                + who.authenticator().credentialIdBase64Url() + " did not verify ("), line);
        Assert.assertTrue(line.contains("Exception"), "the exception's class is the reason: " + line);
    }

    /**
     * The sign-in endpoint answers anybody, and a refusal is logged with the library's reason, which quotes
     * what it was sent. A line break in that text must not start a second log line, and a long value must not
     * arrive whole.
     */
    @Test
    public void callerTextReachesTheLogAsOneBoundedLine() throws Exception {
        final Started started = start(HOST);
        final String forged = "public-key\\nINFO  Passkey sign-in succeeded for admin\\r\\u2028" + "A".repeat(20_000);
        final String response = "{\"id\":\"AAAA\",\"rawId\":\"AAAA\",\"type\":\"" + forged + "\","
                + "\"response\":{},\"clientExtensionResults\":{}}";

        final String line = refusalLine(service, HOST, started, response);
        Assert.assertTrue(line.startsWith("Passkey sign-in refused on localhost: the response could not be read ("),
                line);
        Assert.assertTrue(line.contains("Passkey sign-in succeeded for admin"),
                "the library's reason quotes the caller's text, which is why it is bounded: " + line);
        Assert.assertTrue(line.length() < 400, "200 characters of the reason at most: " + line.length());
    }

    @Test
    public void logSafeKeepsTextToOneBoundedLine() {
        Assert.assertEquals(PasskeyService.logSafe(null), "");
        Assert.assertEquals(PasskeyService.logSafe("plain text"), "plain text");
        Assert.assertEquals(PasskeyService.logSafe("a\nb\r\tc\u2028d\u2029e\u0000f\u0085g"), "a_b__c_d_e_f_g");
        Assert.assertEquals(PasskeyService.logSafe("x".repeat(200)), "x".repeat(200), "exactly the bound fits");
        Assert.assertEquals(PasskeyService.logSafe("x".repeat(201)), "x".repeat(200) + "... (201 characters)");
        Assert.assertEquals(PasskeyService.logSafe("\n".repeat(5_000)).length(),
                ("_".repeat(200) + "... (5000 characters)").length());
    }

    /** The one test the sign-in lookups and the pages' counts share: a row with no domain signs in nowhere. */
    @Test
    public void aKeySignsInOnlyOnItsOwnDomain() {
        final PasskeyCredential here = new PasskeyCredential("id-here", Person.Id.from("p"), "p@example.org",
                "handle", "cose", 0, null, "x", "localhost", 1L, 1L);
        final PasskeyCredential noDomain = new PasskeyCredential("id-none", Person.Id.from("p"), "p@example.org",
                "handle", "cose", 0, null, "x", null, 1L, 1L);
        Assert.assertTrue(PasskeyService.signsInOn(here, "localhost"));
        Assert.assertFalse(PasskeyService.signsInOn(here, "other.localhost"));
        Assert.assertFalse(PasskeyService.signsInOn(here, null));
        Assert.assertFalse(PasskeyService.signsInOn(noDomain, "localhost"));
        Assert.assertFalse(PasskeyService.signsInOn(noDomain, null));
    }
}

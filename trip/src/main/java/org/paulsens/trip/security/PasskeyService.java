package org.paulsens.trip.security;

import com.yubico.webauthn.AssertionRequest;
import com.yubico.webauthn.AssertionResult;
import com.yubico.webauthn.CredentialRepository;
import com.yubico.webauthn.FinishAssertionOptions;
import com.yubico.webauthn.FinishRegistrationOptions;
import com.yubico.webauthn.RegisteredCredential;
import com.yubico.webauthn.RegistrationResult;
import com.yubico.webauthn.RelyingParty;
import com.yubico.webauthn.StartAssertionOptions;
import com.yubico.webauthn.StartRegistrationOptions;
import com.yubico.webauthn.data.AttestationConveyancePreference;
import com.yubico.webauthn.data.AuthenticatorAssertionResponse;
import com.yubico.webauthn.data.AuthenticatorSelectionCriteria;
import com.yubico.webauthn.data.ByteArray;
import com.yubico.webauthn.data.ClientAssertionExtensionOutputs;
import com.yubico.webauthn.data.PublicKeyCredential;
import com.yubico.webauthn.data.PublicKeyCredentialCreationOptions;
import com.yubico.webauthn.data.PublicKeyCredentialDescriptor;
import com.yubico.webauthn.data.RelyingPartyIdentity;
import com.yubico.webauthn.data.ResidentKeyRequirement;
import com.yubico.webauthn.data.UserIdentity;
import com.yubico.webauthn.data.UserVerificationRequirement;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.RandomData;
import org.paulsens.trip.util.Util;

/**
 * WebAuthn (passkey) ceremonies over the Yubico library: registration binds a new keypair to the signed-in
 * person; assertion signs a challenge with a registered key and answers the {@link Creds} to establish a
 * session with. Challenges live in the shared cache for five minutes, single-use, deleted BEFORE verification
 * so nothing can be replayed.
 *
 * <p>The relying-party id is derived per request from the host, because this app serves several domains and
 * passkeys are domain-scoped by the browser. A key registered on one domain never appears on another --
 * that's WebAuthn, not a bug; the person uses their password or an email code there, and is offered a passkey
 * for that domain ({@code PasskeyResource.status}'s {@code hereCount}).
 *
 * <p>No attestation ({@code NONE}): this site has no allowlist of authenticator models and wants none --
 * attestation buys enterprise device policy at the price of metadata plumbing.
 */
@Slf4j
public class PasskeyService {

    private static final Duration CHALLENGE_TTL = Duration.ofMinutes(5);
    private static final String RP_NAME = "Visit Queen of Peace";
    /** The most of a caller's text one log line carries. */
    private static final int MAX_LOGGED_CHARS = 200;
    /**
     * What would end or bend a log line: every control character, and the two Unicode line breaks outside them.
     * {@code \p{Cc}}, not {@code \p{Cntrl}}: the latter is ASCII only here, and lets U+0085 (next line) through.
     */
    private static final Pattern LINE_BREAKING = Pattern.compile("[\\p{Cc}\\u2028\\u2029]");
    private static final PasskeyService INSTANCE = new PasskeyService();

    private final CacheClient cacheClient;
    private final ConfigCommands config;

    public static PasskeyService getInstance() {
        return INSTANCE;
    }

    PasskeyService() {
        this(DAO.getInstance().getCacheClient(), new ConfigCommands());
    }

    /** Public so tests (also outside this package) can wire their own cache and config. */
    public PasskeyService(final CacheClient cacheClient, final ConfigCommands config) {
        this.cacheClient = cacheClient;
        this.config = config;
    }

    public boolean enabled() {
        return config.getBoolean(KnownSettings.LOGIN_PASSKEY_ENABLED);
    }

    /**
     * Starts a registration ceremony for the signed-in person and answers the browser-ready
     * {@code navigator.credentials.create} options JSON. Existing credentials become excludeCredentials
     * automatically (the library asks the repository), so the same authenticator cannot register twice.
     */
    public String startRegistration(final Person.Id userId, final String email, final String host,
            final boolean secure, final String sessionKey) throws Exception {
        final String lowEmail = email.toLowerCase(Locale.ROOT);
        final RelyingParty rp = relyingParty(host, secure);
        final PublicKeyCredentialCreationOptions options = rp.startRegistration(StartRegistrationOptions.builder()
                .user(UserIdentity.builder()
                        .name(lowEmail)
                        .displayName(lowEmail)
                        .id(userHandle(userId))
                        .build())
                .authenticatorSelection(AuthenticatorSelectionCriteria.builder()
                        // PREFERRED, not REQUIRED: discoverable keys make the autofill login work, but an old
                        // security key that cannot store one may still register (it just won't autofill).
                        .residentKey(ResidentKeyRequirement.PREFERRED)
                        .userVerification(UserVerificationRequirement.PREFERRED)
                        .build())
                .build());
        cacheClient.putValue(CacheKeys.webauthnRegKey(hashedKey(sessionKey)), options.toJson(), CHALLENGE_TTL);
        return options.toCredentialsCreateJson();
    }

    /** Verifies the browser's registration response and stores the credential. Null on any failure. */
    public PasskeyCredential finishRegistration(final Person.Id userId, final String email, final String host,
            final boolean secure, final String sessionKey, final String credentialJson, final String label) {
        final String regKey = CacheKeys.webauthnRegKey(hashedKey(sessionKey));
        final String optionsJson = cacheClient.getValue(regKey).orElse(null);
        cacheClient.removeKey(regKey);      // single-use, gone BEFORE verification
        if (optionsJson == null) {
            log.info("Passkey registration refused on {}: this session has no pending challenge (never started, "
                    + "already used, or older than {} minutes).", logSafe(rpIdFor(host)), CHALLENGE_TTL.toMinutes());
            return null;
        }
        try {
            final PublicKeyCredentialCreationOptions options =
                    PublicKeyCredentialCreationOptions.fromJson(optionsJson);
            final RegistrationResult result = relyingParty(host, secure).finishRegistration(
                    FinishRegistrationOptions.builder()
                            .request(options)
                            .response(PublicKeyCredential.parseRegistrationResponseJson(credentialJson))
                            .build());
            final long now = Instant.now().getEpochSecond();
            final PasskeyCredential passkey = new PasskeyCredential(
                    result.getKeyId().getId().getBase64Url(),
                    userId,
                    email.toLowerCase(Locale.ROOT),
                    userHandle(userId).getBase64Url(),
                    result.getPublicKeyCose().getBase64Url(),
                    result.getSignatureCount(),
                    result.getKeyId().getTransports()
                            .map(PasskeyService::joinTransports)
                            .orElse(null),
                    label == null || label.isBlank() ? "Passkey" : label.trim(),
                    rpIdFor(host),
                    now,
                    now);
            if (!Boolean.TRUE.equals(DAO.getInstance().savePasskey(passkey))) {
                log.info("Passkey registration refused on {}: the new key could not be saved.",
                        logSafe(passkey.getRpId()));
                return null;
            }
            return passkey;
        } catch (final Exception ex) {
            // One generic failure for the page; the reason (bad origin, malformed response, replay) only
            // matters here.
            log.info("Passkey registration refused on {}: the response did not verify ({}).",
                    logSafe(rpIdFor(host)), why(ex));
            return null;
        }
    }

    /**
     * Starts a username-less assertion (the autofill flow: nobody has typed anything yet). Answers the
     * challenge token plus the {@code navigator.credentials.get} options JSON.
     */
    public StartedAssertion startAssertion(final String host, final boolean secure) throws Exception {
        final AssertionRequest request = relyingParty(host, secure).startAssertion(
                StartAssertionOptions.builder()
                        .userVerification(UserVerificationRequirement.PREFERRED)
                        .build());
        final String challengeToken = RandomData.genSecureToken(16);
        cacheClient.putValue(CacheKeys.webauthnAssertKey(challengeToken), request.toJson(), CHALLENGE_TTL);
        return new StartedAssertion(challengeToken, request.toCredentialsGetJson());
    }

    /**
     * Verifies an assertion and answers the {@link Creds} to sign in with -- the caller establishes the
     * session. Null on any failure, and the CALLER is told nothing more: at the login page, "why" is
     * information for a guesser. Every refusal does say why in the log, since the page fails without a word
     * by design and leaves nothing else to go on. A line names the site, the credential and the person by id.
     * It never carries an address or the challenge token. It may carry up to {@value #MAX_LOGGED_CHARS}
     * characters of the library's reason, which can quote part of the response it was sent.
     */
    public Creds finishAssertion(final String host, final boolean secure, final String challengeToken,
            final String credentialJson) {
        final String assertKey = CacheKeys.webauthnAssertKey(challengeToken);
        final String requestJson = cacheClient.getValue(assertKey).orElse(null);
        cacheClient.removeKey(assertKey);   // single-use, gone BEFORE verification
        final String site = rpIdFor(host);
        if (requestJson == null) {
            log.info("Passkey sign-in refused on {}: the challenge is unknown, already used or older than {} "
                    + "minutes.", logSafe(site), CHALLENGE_TTL.toMinutes());
            return null;
        }
        if (!enabled()) {
            log.info("Passkey sign-in refused on {}: passkeys are switched off (login.passkey.enabled).",
                    logSafe(site));
            return null;
        }
        final PublicKeyCredential<AuthenticatorAssertionResponse, ClientAssertionExtensionOutputs> response =
                parsedAssertion(credentialJson, site);
        if (response == null) {
            return null;
        }
        // Base64url, as the table keys it. Until the signature verifies this is the caller's own text.
        final String credentialId = response.getId().getBase64Url();
        final AssertionResult result = verified(host, secure, requestJson, response, credentialId);
        if (result == null) {
            return null;
        }
        try {
            final PasskeyCredential passkey = DAO.getInstance().getPasskey(credentialId, Cached.NO).orElse(null);
            if (passkey == null) {
                // The library found the row a moment ago, so this is one removed in between.
                log.info("Passkey sign-in refused on {}: {}", logSafe(site), noStoredPasskey(credentialId));
                return null;
            }
            // Sign-count regression would normally mean a cloned authenticator, but cloud-synced passkeys
            // report 0 forever, so it is a log line, not a lockout.
            if (result.getSignatureCount() < passkey.getSignCount()) {
                log.warn("Passkey {} signature counter went backwards ({} < {})", credentialId,
                        result.getSignatureCount(), passkey.getSignCount());
            }
            final Creds creds = credsFor(passkey, site);
            if (creds == null) {
                return null;
            }
            passkey.setSignCount(result.getSignatureCount());
            passkey.setLastUsed(Instant.now().getEpochSecond());
            // Re-stamp the address so a row left stale by an older email change heals on first use.
            passkey.setEmail(creds.getEmail());
            DAO.getInstance().savePasskey(passkey);
            return creds;
        } catch (final Exception ex) {
            log.info("Passkey sign-in refused on {}: passkey {} verified, but the sign-in could not be finished "
                    + "({}).", logSafe(site), logSafe(credentialId), why(ex));
            return null;
        }
    }

    /**
     * The library's verdict on {@code response}, or null (logged) when it refuses. Verification comes FIRST,
     * with nothing of this class's own in front of it: a lookup ahead of it would answer an unknown id sooner
     * than a stored one, and so tell anybody holding an id whether it is still registered. The stored key is
     * read only AFTER a refusal, to say which refusal it was.
     */
    private AssertionResult verified(final String host, final boolean secure, final String requestJson,
            final PublicKeyCredential<AuthenticatorAssertionResponse, ClientAssertionExtensionOutputs> response,
            final String credentialId) {
        try {
            // Throws on anything that does not verify: the result's own success flag is never false.
            return relyingParty(host, secure).finishAssertion(FinishAssertionOptions.builder()
                    .request(AssertionRequest.fromJson(requestJson))
                    .response(response)
                    .build());
        } catch (final Exception ex) {
            final String site = rpIdFor(host);
            log.info("Passkey sign-in refused on {}: {}", logSafe(site), refusalReason(site, credentialId, ex));
            return null;
        }
    }

    /**
     * Why the library refused, for the log. Its own lookup throws for a key it cannot find on this site, so
     * the two refusals a person can actually meet (a key whose row was removed while their password manager
     * still offers it, and a key made on another of the app's domains) arrive as one exception with the ids in
     * hex. Reading the stored row here tells them apart, with the id as the table stores it. A read that fails
     * leaves the library's own reason.
     */
    private static String refusalReason(final String site, final String credentialId, final Exception ex) {
        final String didNotVerify = "passkey " + logSafe(credentialId) + " did not verify (" + why(ex) + ").";
        final PasskeyCredential stored;
        try {
            stored = DAO.getInstance().getPasskey(credentialId, Cached.NO).orElse(null);
        } catch (final RuntimeException unreadable) {
            return didNotVerify;
        }
        if (stored == null) {
            return noStoredPasskey(credentialId);
        }
        return signsInOn(stored, site) ? didNotVerify : "passkey " + logSafe(credentialId)
                + " was made on another domain (" + logSafe(stored.getRpId()) + ").";
    }

    private static String noStoredPasskey(final String credentialId) {
        return "no stored passkey has the id " + logSafe(credentialId) + " (removed, or never made here).";
    }

    /** The browser's assertion response, or null (logged) when it is not one. */
    private static PublicKeyCredential<AuthenticatorAssertionResponse, ClientAssertionExtensionOutputs> parsedAssertion(
            final String credentialJson, final String site) {
        try {
            return PublicKeyCredential.parseAssertionResponseJson(credentialJson);
        } catch (final Exception ex) {
            log.info("Passkey sign-in refused on {}: the response could not be read ({}).", logSafe(site),
                    why(ex));
            return null;
        }
    }

    /**
     * Whether {@code passkey} signs in on the site whose passkey domain is {@code rpId}. The ONE test: the
     * sign-in lookups below ask it and so does what the pages are told ({@code PasskeyResource}), so the
     * setup offer and the sign-in cannot come to disagree. A row with no domain signs in nowhere.
     */
    public static boolean signsInOn(final PasskeyCredential passkey, final String rpId) {
        return rpId != null && rpId.equals(passkey.getRpId());
    }

    /**
     * Text a caller chose, on its way into a log line: one line, and bounded. A refused ceremony is logged
     * with the library's reason, which quotes the response it was sent, and the sign-in endpoints answer
     * anybody. Line breaks and other control characters become an underscore, and anything past
     * {@value #MAX_LOGGED_CHARS} characters is cut, with the full length noted. So a line can still repeat
     * that much of what the caller sent: this bounds it, it does not keep it out.
     */
    static String logSafe(final String text) {
        if (text == null) {
            return "";
        }
        final String oneLine = LINE_BREAKING.matcher(text).replaceAll("_");
        return oneLine.length() <= MAX_LOGGED_CHARS ? oneLine
                : oneLine.substring(0, MAX_LOGGED_CHARS) + "... (" + oneLine.length() + " characters)";
    }

    /** Why a ceremony threw, for the log: the exception's class, then its message as {@link #logSafe} text. */
    private static String why(final Throwable ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName()
                : ex.getClass().getSimpleName() + ": " + logSafe(ex.getMessage());
    }

    /**
     * The credentials a verified passkey signs in as. Role and account state come from the {@code pass} table
     * NOW -- the key only proves who is holding it -- but WHICH row is not a question an email can answer.
     * That table is keyed by a mutable address, so resolving the one recorded at registration hands the
     * account to whoever holds that address today: an email change leaves the old row behind, the next
     * account created under it takes the row over, and the key follows the address to a stranger.
     *
     * <p>So the owner's CURRENT email does the lookup -- an admin fixing a typo must not silently kill that
     * person's passkeys -- and the id on the row that comes back must be the id the key proved, or nobody
     * signs in.
     */
    private static Creds credsFor(final PasskeyCredential passkey, final String site) {
        final Creds creds = DAO.getInstance().getCredsForCodeLogin(currentEmail(passkey), Cached.NO);
        if (creds == null) {
            log.info("Passkey sign-in refused on {}: passkey {} belongs to person {}, who has no sign-in row "
                    + "under their current email.", logSafe(site), passkey.getCredentialId(),
                    passkey.getUserId().getValue());
            return null;
        }
        if (!passkey.getUserId().equals(creds.getUserId())) {
            log.info("Passkey sign-in refused on {}: passkey {} belongs to person {}, and the sign-in row under "
                    + "their current email is somebody else's.", logSafe(site), passkey.getCredentialId(),
                    passkey.getUserId().getValue());
            return null;
        }
        return creds;
    }

    /** The owner's address as it stands now, falling back to the key's copy when there is no person row. */
    private static String currentEmail(final PasskeyCredential passkey) {
        return DAO.getInstance().getPerson(passkey.getUserId(), Cached.NO)
                .map(Person::getEmail)
                .filter(email -> !Util.isBlank(email))
                .orElseGet(passkey::getEmail);
    }

    /**
     * The registrable domain for this request's host: {@code localhost} stays itself (the embedded harness
     * and local containers), anything else keeps its last two labels ({@code www.visitqueenofpeace.com} ->
     * {@code visitqueenofpeace.com}). Fine for this all-.com estate; a future .co.uk domain breaks the
     * heuristic and gets to fix it.
     *
     * <p>Public for {@code PasskeyResource}, which tells the pages which of a person's keys work on the site
     * they are looking at.
     */
    public static String rpIdFor(final String host) {
        if (host == null || host.isEmpty() || "localhost".equalsIgnoreCase(host) || host.matches("[0-9.:]+")) {
            return "localhost";
        }
        final String[] labels = host.toLowerCase(Locale.ROOT).split("\\.");
        return labels.length <= 2 ? host.toLowerCase(Locale.ROOT)
                : labels[labels.length - 2] + "." + labels[labels.length - 1];
    }

    private RelyingParty relyingParty(final String host, final boolean secure) {
        final String rpId = rpIdFor(host);
        return RelyingParty.builder()
                .identity(RelyingPartyIdentity.builder().id(rpId).name(RP_NAME).build())
                .credentialRepository(new DynamoCredentialRepository(rpId))
                // The exact request origin; allowOriginPort covers the embedded harness's random port.
                .origins(Set.of((secure ? "https://" : "http://") + host))
                .allowOriginPort(true)
                .attestationConveyancePreference(AttestationConveyancePreference.NONE)
                // Counter regression is logged in finishAssertion, not enforced: cloud-synced passkeys
                // (iCloud, Google) legitimately share one credential across devices, and the library's strict
                // check would lock exactly those people out.
                .validateSignatureCounter(false)
                .build();
    }

    private static String joinTransports(final Set<com.yubico.webauthn.data.AuthenticatorTransport> transports) {
        return transports.stream()
                .map(com.yubico.webauthn.data.AuthenticatorTransport::getId)
                .collect(Collectors.joining(","));
    }

    private static ByteArray userHandle(final Person.Id userId) {
        return new ByteArray(userId.getValue().getBytes(StandardCharsets.UTF_8));
    }

    /** Session ids are secrets; they become cache keys only in hashed form. */
    private static String hashedKey(final String sessionKey) {
        return Digests.sha256Base64(sessionKey == null ? "" : sessionKey);
    }

    /** The two halves the login page needs to run {@code navigator.credentials.get}. */
    public record StartedAssertion(String challengeToken, String publicKeyOptionsJson) {
    }

    /** {@link CredentialRepository} over the passkeys table, scoped (like the browser) to one rp id. */
    // Package-private (not private) so its lookups are testable directly; the library calls them by contract.
    record DynamoCredentialRepository(String rpId) implements CredentialRepository {

        @Override
        public Set<PublicKeyCredentialDescriptor> getCredentialIdsForUsername(final String username) {
            return DAO.getInstance().getPasskeysForEmailAndRp(username, rpId, Cached.NO).stream()
                    .map(DynamoCredentialRepository::descriptorOf)
                    .collect(Collectors.toSet());
        }

        @Override
        public Optional<ByteArray> getUserHandleForUsername(final String username) {
            return DAO.getInstance().getPasskeysForEmailAndRp(username, rpId, Cached.NO).stream()
                    .findFirst()
                    .map(passkey -> b64(passkey.getUserHandle()));
        }

        @Override
        public Optional<String> getUsernameForUserHandle(final ByteArray userHandle) {
            final Person.Id userId = Person.Id.from(new String(userHandle.getBytes(), StandardCharsets.UTF_8));
            return DAO.getInstance().getPasskeysForUser(userId, Cached.NO).stream()
                    .filter(passkey -> signsInOn(passkey, rpId))
                    .findFirst()
                    .map(PasskeyCredential::getEmail);
        }

        @Override
        public Optional<RegisteredCredential> lookup(final ByteArray credentialId, final ByteArray userHandle) {
            return DAO.getInstance().getPasskey(credentialId.getBase64Url(), Cached.NO)
                    .filter(passkey -> signsInOn(passkey, rpId))
                    .map(DynamoCredentialRepository::registeredOf);
        }

        @Override
        public Set<RegisteredCredential> lookupAll(final ByteArray credentialId) {
            return DAO.getInstance().getPasskey(credentialId.getBase64Url(), Cached.NO).stream()
                    .map(DynamoCredentialRepository::registeredOf)
                    .collect(Collectors.toSet());
        }

        /** Stored fields are values this class wrote; one that no longer parses is a corrupt row. */
        private static ByteArray b64(final String base64Url) {
            try {
                return ByteArray.fromBase64Url(base64Url);
            } catch (final com.yubico.webauthn.data.exception.Base64UrlException ex) {
                throw new IllegalStateException("Stored passkey field is not base64url", ex);
            }
        }

        private static PublicKeyCredentialDescriptor descriptorOf(final PasskeyCredential passkey) {
            return PublicKeyCredentialDescriptor.builder()
                    .id(b64(passkey.getCredentialId()))
                    .build();
        }

        private static RegisteredCredential registeredOf(final PasskeyCredential passkey) {
            return RegisteredCredential.builder()
                    .credentialId(b64(passkey.getCredentialId()))
                    .userHandle(b64(passkey.getUserHandle()))
                    .publicKeyCose(b64(passkey.getPublicKeyCose()))
                    .signatureCount(passkey.getSignCount())
                    .build();
        }
    }
}

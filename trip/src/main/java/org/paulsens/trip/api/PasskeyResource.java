package org.paulsens.trip.api;

import jakarta.servlet.http.HttpSession;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.security.PasskeyService;
import org.paulsens.trip.security.RememberMeService;
import org.paulsens.trip.web.Sessions;

/**
 * The passkey (WebAuthn) ceremonies' HTTP edge. Registration and management require the signed-in session
 * (plus the CSRF header on writes); the two login endpoints are sessionless like {@code auth/login} -- they
 * ARE a way in. Every endpoint is inert while the feature setting is off.
 *
 * <p>The JS half lives in {@code passkey.js} (medjugorje); the JSON bodies here are the browser's own
 * WebAuthn structures passed through the Yubico library, not hand-built DTOs.
 */
@Slf4j
@Path("auth/passkey")
public class PasskeyResource extends BaseResource {

    private static final String V1 = ApiMediaTypes.AUTH_V1;

    private final PasskeyService passkeys;

    public PasskeyResource() {
        this(PasskeyService.getInstance());
    }

    // Package-private: tests hand in a service wired to their own cache/config.
    PasskeyResource(final PasskeyService passkeys) {
        this.passkeys = passkeys;
    }

    @Override
    protected String versionedType() {
        return V1;
    }

    /**
     * Whether to offer anything passkey-shaped, and how many keys the caller has -- drives all the UI.
     * {@code count} is every key the person holds; {@code hereCount} is the ones that sign in on THIS site.
     * A passkey is bound to the registrable domain it was made on ({@link PasskeyService#rpIdFor}) and the app
     * serves several, so the setup offer asks about {@code hereCount}: counting all of them hid the offer, for
     * good, from everybody whose only key belonged to another of the app's domains.
     */
    @GET
    @Path("status")
    @TripApi
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response status() {
        final String here = siteDomain();
        final List<PasskeyCredential> keys = passkeys.enabled()
                ? DAO.getInstance().getPasskeysForUser(personId(), Cached.NO) : List.of();
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", passkeys.enabled());
        result.put("count", keys.size());
        result.put("hereCount",
                (int) keys.stream().filter(passkey -> PasskeyService.signsInOn(passkey, here)).count());
        result.put("domain", here);
        return ok(result);
    }

    @GET
    @Path("mine")
    @TripApi
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response mine() {
        if (!passkeys.enabled()) {
            return ok(List.of());
        }
        final String here = siteDomain();
        final List<Map<String, Object>> keys = DAO.getInstance().getPasskeysForUser(personId(), Cached.NO).stream()
                .map(passkey -> describe(passkey, here))
                .toList();
        return ok(keys);
    }

    @POST
    @Path("register/start")
    @TripApi
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response registerStart(@HeaderParam(CSRF_HEADER) final String csrf) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        if (viewingAs()) {
            return viewAsRefused();
        }
        if (!passkeys.enabled()) {
            return error(404, ApiErrors.NOT_FOUND, Text.get("api.passkeys.disabled"));
        }
        final String email = sessionEmail();
        if (email == null) {
            return error(401, ApiErrors.NOT_AUTHENTICATED, Text.get("api.passkeys.notSignedIn"));
        }
        try {
            final String options = passkeys.startRegistration(personId(), email,
                    request.getServerName(), request.isSecure(), request.getSession().getId());
            return ok(Map.of("publicKey", options));
        } catch (final Exception ex) {
            log.warn("Passkey registration could not start.", ex);
            return error(500, ApiErrors.INTERNAL, Text.get("api.passkeys.registrationNotStarted"));
        }
    }

    @POST
    @Path("register/finish")
    @TripApi
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response registerFinish(@HeaderParam(CSRF_HEADER) final String csrf, final Map<String, Object> body) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        if (viewingAs()) {
            return viewAsRefused();
        }
        if (!passkeys.enabled()) {
            return error(404, ApiErrors.NOT_FOUND, Text.get("api.passkeys.disabled"));
        }
        final String email = sessionEmail();
        final String credential = JsonBody.str(body, "credential");
        if (email == null || credential == null || credential.isBlank()) {
            return error(400, ApiErrors.BAD_REQUEST, Text.get("api.passkeys.credentialMissing"));
        }
        final String label = JsonBody.str(body, "label");
        final PasskeyCredential passkey = passkeys.finishRegistration(personId(), email,
                request.getServerName(), request.isSecure(), request.getSession().getId(), credential, label);
        if (passkey == null) {
            return error(400, ApiErrors.BAD_REQUEST, Text.get("api.passkeys.registrationFailed"));
        }
        Audit.builder(AuditAction.PASSKEY_REGISTER, AuditOutcome.SUCCESS)
                .actor(email, personId().getValue())
                .message("Registered passkey '" + passkey.getLabel() + "' for " + passkey.getRpId())
                .log();
        return ok(describe(passkey, siteDomain()));
    }

    /** Sessionless, like {@code auth/login}: this is the login page asking before anyone is signed in. */
    @POST
    @Path("login/start")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response loginStart() {
        if (!passkeys.enabled()) {
            return error(404, ApiErrors.NOT_FOUND, Text.get("api.passkeys.disabled"));
        }
        try {
            final PasskeyService.StartedAssertion started = passkeys
                    .startAssertion(request.getServerName(), request.isSecure());
            final Map<String, Object> result = new LinkedHashMap<>();
            result.put("challengeToken", started.challengeToken());
            result.put("publicKey", started.publicKeyOptionsJson());
            return ok(result);
        } catch (final Exception ex) {
            log.warn("Passkey assertion could not start.", ex);
            return error(500, ApiErrors.INTERNAL, Text.get("api.passkeys.signInNotStarted"));
        }
    }

    /** Sessionless; success establishes the session and answers the same identity payload as login. */
    @POST
    @Path("login/finish")
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response loginFinish(final Map<String, Object> body) {
        final String challengeToken = JsonBody.str(body, "challengeToken");
        final String credential = JsonBody.str(body, "credential");
        if (challengeToken == null || challengeToken.isBlank() || credential == null || credential.isBlank()) {
            return error(400, ApiErrors.BAD_REQUEST, Text.get("api.passkeys.challengeOrCredentialMissing"));
        }
        final Creds creds = passkeys.finishAssertion(request.getServerName(),
                request.isSecure(), challengeToken, credential);
        if (creds == null) {
            // One message for every failure mode -- see auth/login's enumeration note.
            return error(401, ApiErrors.NOT_AUTHENTICATED, Text.get("api.passkeys.signInFailed"));
        }
        Sessions.establish(request, creds.getEmail(), creds);
        RememberMeService.getInstance().issue(request, response, creds);
        DAO.getInstance().updateLastLogin(creds);
        Audit.builder(AuditAction.LOGIN, AuditOutcome.SUCCESS)
                .actor(creds.getEmail(), creds.getUserId() == null ? null : creds.getUserId().getValue())
                .message("Logged in via passkey")
                .log();
        return ok(AuthResource.identity(creds));
    }

    @DELETE
    @Path("{credentialId}")
    @TripApi
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response delete(@HeaderParam(CSRF_HEADER) final String csrf,
            @PathParam("credentialId") final String credentialId) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        if (viewingAs()) {
            return viewAsRefused();
        }
        final Person.Id owner = personId();
        if (!Boolean.TRUE.equals(DAO.getInstance().deletePasskey(credentialId, owner))) {
            // Owner mismatch and not-found read the same: whether someone ELSE has this key is not an
            // answerable question.
            return error(404, ApiErrors.NOT_FOUND, Text.get("api.passkeys.noSuchPasskey"));
        }
        Audit.builder(AuditAction.PASSKEY_DELETE, AuditOutcome.SUCCESS)
                .actor(sessionEmail(), owner.getValue())
                .message("Removed a passkey")
                .log();
        return ok(Map.of("deleted", true));
    }

    /**
     * During View As {@code personId()} is the VIEWED person while the session's email is still the
     * administrator's, so a key registered then is the administrator's authenticator, filed under their own
     * address, signing in as somebody else -- for good, with no trace of View As on the sign-in. Removing a
     * key is refused for the same reason: it would be the administrator editing that person's sign-in.
     */
    private Response viewAsRefused() {
        return error(403, ApiErrors.FORBIDDEN, viewAsRefusedMessage());
    }

    private String sessionEmail() {
        final HttpSession session = request.getSession(false);
        final Object email = session == null ? null : session.getAttribute(Sessions.LOGIN_EMAIL);
        return email == null ? null : email.toString();
    }

    /** The passkey domain of the site this request came in on: the one a key must carry to sign in here. */
    private String siteDomain() {
        return PasskeyService.rpIdFor(request.getServerName());
    }

    private static Map<String, Object> describe(final PasskeyCredential passkey, final String siteDomain) {
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("credentialId", passkey.getCredentialId());
        result.put("label", passkey.getLabel());
        result.put("domain", passkey.getRpId());
        // False for a key made on another of the app's domains, which the browser never offers on this site,
        // and for a row with no domain at all (its "domain" is then null), which signs in nowhere.
        result.put("here", PasskeyService.signsInOn(passkey, siteDomain));
        result.put("created", passkey.getCreated());
        result.put("lastUsed", passkey.getLastUsed());
        return result;
    }
}

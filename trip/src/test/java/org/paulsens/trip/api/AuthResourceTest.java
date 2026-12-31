package org.paulsens.trip.api;

import jakarta.servlet.http.HttpSession;
import jakarta.ws.rs.core.Response;
import java.util.HashMap;
import java.util.Map;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.PassCommands;
import org.paulsens.trip.action.PersonCommands;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.Person;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * {@link AuthResource}: the way in for a client with no JSF login page.
 *
 * <p>Two properties here are security rather than behaviour, and both are invisible to a test that only checks
 * status codes: a failed login must not reveal WHICH half was wrong, and a successful one must not keep the
 * session id the caller arrived with.
 */
public class AuthResourceTest extends ResourceTestSupport {

    private static final Person.Id ME = Person.Id.from("auth-me");

    private static final String TOKEN_SWITCH = KnownSettings.API_TOKEN_ENABLED.getName();

    private String storedTokenSwitch;
    private PassCommands passes;
    private AuthResource resource;
    private HttpSession freshSession;
    private Map<String, Object> freshAttributes;

    /**
     * The bare {@code new AuthResource()} these tests build reads the REAL token switch, which local mode seeds
     * ON ({@code FakeData.seedLocalSiteSettings}). The feature-off tests passed only when an earlier class had
     * blanked the row; the class now turns it off itself and puts back exactly what was stored.
     */
    @BeforeClass
    public void turnTheTokenFeatureOff() {
        final ConfigCommands config = new ConfigCommands();
        storedTokenSwitch = config.getKnownValues().get(TOKEN_SWITCH);
        Assert.assertTrue(config.saveKnown(Map.of(TOKEN_SWITCH, "false"), "test"));
    }

    @AfterClass(alwaysRun = true)
    public void restoreTheTokenFeature() {
        Assert.assertTrue(new ConfigCommands().saveKnown(Map.of(TOKEN_SWITCH, storedTokenSwitch), "test"));
    }

    @BeforeMethod
    public void bindBeans() {
        passes = bindMock(PassCommands.class);
        bindMock(PersonCommands.class);
        // Real: the new-account notice's send is what registerCreatesThePersonTheCredentialsAndAGrant checks.
        bind(org.paulsens.trip.action.AccountNotices.class, new org.paulsens.trip.action.AccountNotices());
        freshAttributes = new HashMap<>();
        freshSession = Mockito.mock(HttpSession.class);
        Mockito.doAnswer(call -> freshAttributes.put(call.getArgument(0), call.getArgument(1)))
                .when(freshSession).setAttribute(ArgumentMatchers.anyString(), ArgumentMatchers.any());
        Mockito.when(request.getSession(true)).thenReturn(freshSession);
        resource = resource(new AuthResource());
    }

    private static Creds creds(final String role) {
        final Creds creds = new Creds("me@example.com", ME, "hashed");
        creds.setPriv(role);
        return creds;
    }

    @Test
    public void loginNeedsBothAnEmailAndAPassword() {
        assertError(resource.login(null), 400, ApiErrors.BAD_REQUEST);
        assertError(resource.login(Map.of("email", "me@example.com")), 400, ApiErrors.BAD_REQUEST);
        assertError(resource.login(Map.of("password", "secret")), 400, ApiErrors.BAD_REQUEST);
        assertError(resource.login(Map.of("email", "  ", "password", "secret")), 400, ApiErrors.BAD_REQUEST);
    }

    /**
     * One message for "no such account" and for "wrong password".
     *
     * <p>Distinguishing them turns this into an account-enumeration oracle, which is worse over an API than
     * over a form because it is cheap to script.
     */
    @Test
    public void aBadLoginDoesNotSayWhichHalfWasWrong() {
        Mockito.when(passes.login(ArgumentMatchers.anyString(), ArgumentMatchers.anyString())).thenReturn(null);

        final Response unknownAccount = resource.login(Map.of("email", "nobody@example.com", "password", "x"));
        final Response wrongPassword = resource.login(Map.of("email", "me@example.com", "password", "wrong"));

        assertError(unknownAccount, 401, ApiErrors.NOT_AUTHENTICATED);
        assertError(wrongPassword, 401, ApiErrors.NOT_AUTHENTICATED);
        Assert.assertEquals(message(unknownAccount), message(wrongPassword),
                "The two failures must be indistinguishable to the caller");
    }

    @Test
    public void aSuccessfulLoginReturnsWhatAClientNeedsToProceed() {
        Mockito.when(passes.login("me@example.com", "secret")).thenReturn(creds("user"));

        final Response response = resource.login(Map.of("email", " me@example.com ", "password", "secret"));

        assertOk(response);
        @SuppressWarnings("unchecked")
        final Map<String, Object> body = (Map<String, Object>) response.getEntity();
        Assert.assertEquals(body.get("userId"), ME.getValue());
        Assert.assertEquals(body.get("role"), "user");
        // The client is told which header to send back, rather than having to hard-code it.
        Assert.assertEquals(body.get("csrfHeader"), BaseResource.CSRF_HEADER);
    }

    /**
     * Session fixation. An attacker who can plant a cookie fixes the victim's session id before they sign in and
     * rides the authenticated session afterwards; invalidating first means the planted id is not the one that
     * ends up authenticated.
     */
    @Test
    public void loginAbandonsTheSessionTheCallerArrivedWith() {
        Mockito.when(passes.login(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
                .thenReturn(creds("user"));

        assertOk(resource.login(Map.of("email", "me@example.com", "password", "secret")));

        Mockito.verify(session).invalidate();
        Mockito.verify(request).getSession(true);
    }

    /**
     * All four attributes, because all four are read somewhere. A session missing loginEmail costs every audited
     * API write its actor email while still recording an id, which reads as a populated record until someone
     * tries to use it.
     */
    @Test
    public void loginPopulatesEverythingTheRestOfTheAppExpects() {
        Mockito.when(passes.login(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
                .thenReturn(creds("user"));

        assertOk(resource.login(Map.of("email", "me@example.com", "password", "secret")));

        Assert.assertEquals(freshAttributes.get(PersonCommands.ACTIVE_USER_ID), ME);
        Assert.assertEquals(freshAttributes.get(PersonCommands.ACTIVE_USER_ROLE), "user");
        Assert.assertEquals(freshAttributes.get("loginEmail"), "me@example.com");
        Assert.assertNull(freshAttributes.get("aUser"), "An ordinary user is not an acting admin");
    }

    @Test
    public void anAdminLoginRetainsTheAdminsOwnId() {
        Mockito.when(passes.login(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
                .thenReturn(creds("admin"));

        assertOk(resource.login(Map.of("email", "me@example.com", "password", "secret")));

        Assert.assertEquals(freshAttributes.get("aUser"), ME, "The admin pages need to know who is really here");
    }

    @Test
    public void requestCodeNeedsAnEmailAndAlwaysSaysSent() {
        final org.paulsens.trip.action.LoginCodeCommands codes =
                bindMock(org.paulsens.trip.action.LoginCodeCommands.class);

        assertError(resource.requestCode(null), 400, ApiErrors.BAD_REQUEST);
        assertError(resource.requestCode(Map.of("email", " ")), 400, ApiErrors.BAD_REQUEST);

        final Response known = resource.requestCode(Map.of("email", "me@example.com"));
        final Response unknown = resource.requestCode(Map.of("email", "nobody@example.com"));
        assertOk(known);
        assertOk(unknown);
        // The bodies must be identical whatever happened server-side: this endpoint is free to call, so any
        // difference is a scriptable account-enumeration oracle.
        Assert.assertEquals(entity(known), entity(unknown));
        Mockito.verify(codes).requestCode("me@example.com");
    }

    @Test
    public void verifyCodeFailuresAreIndistinguishable() {
        final org.paulsens.trip.action.LoginCodeCommands codes =
                bindMock(org.paulsens.trip.action.LoginCodeCommands.class);
        Mockito.when(codes.verifyAndLogin(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(null);

        assertError(resource.verifyCode(Map.of("email", "me@example.com")), 400, ApiErrors.BAD_REQUEST);
        final Response wrong = resource.verifyCode(Map.of("email", "me@example.com", "code", "000000"));
        final Response unknown = resource.verifyCode(Map.of("email", "nobody@example.com", "code", "123456"));
        assertError(wrong, 401, ApiErrors.NOT_AUTHENTICATED);
        assertError(unknown, 401, ApiErrors.NOT_AUTHENTICATED);
        Assert.assertEquals(message(wrong), message(unknown),
                "wrong code and unknown account must read the same");
    }

    @Test
    public void verifyCodeSuccessLooksExactlyLikeALoginSuccess() {
        final org.paulsens.trip.action.LoginCodeCommands codes =
                bindMock(org.paulsens.trip.action.LoginCodeCommands.class);
        Mockito.when(codes.verifyAndLogin(ArgumentMatchers.eq("me@example.com"), ArgumentMatchers.eq("123456"),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(creds("user"));

        final Response response = resource.verifyCode(Map.of("email", "me@example.com", "code", "123456"));

        assertOk(response);
        @SuppressWarnings("unchecked")
        final Map<String, Object> body = (Map<String, Object>) response.getEntity();
        Assert.assertEquals(body.get("userId"), ME.getValue());
        Assert.assertEquals(body.get("role"), "user");
        Assert.assertEquals(body.get("csrfHeader"), BaseResource.CSRF_HEADER);
    }

    private static Object entity(final Response response) {
        return response.getEntity();
    }

    @Test
    public void logoutRequiresTheCsrfHeader() {
        assertError(resource.logout(null), 403, ApiErrors.CSRF);
        Mockito.verify(session, Mockito.never()).invalidate();
    }

    @Test
    public void logoutEndsTheSession() {
        assertOk(resource.logout(CSRF_OK));

        Mockito.verify(session).invalidate();
    }

    /** Signing out when already signed out is a success, not a 401. */
    @Test
    public void logoutIsIdempotent() {
        anonymous();

        assertOk(resource.logout(CSRF_OK));
    }

    /**
     * A deleted account with a live token: 401, never 404. The native client reads 404 as "tokens switched
     * off" and parks there with no sign-out; a 401 plus revoked tokens sends it back to the sign-in screen.
     */
    @Test
    public void meAnswers401AndRevokesTheTokensWhenTheSessionNamesSomebodyWhoIsGone() {
        signedInAs(ME);
        // getPerson answers a blank Person with a fresh id, so only the findPerson id comparison catches it.
        Mockito.when(bean(PersonCommands.class).getPerson(ArgumentMatchers.any())).thenReturn(new Person());
        final org.paulsens.trip.security.TokenService tokens =
                Mockito.mock(org.paulsens.trip.security.TokenService.class);

        assertError(resource(new AuthResource(tokens)).me(), 401, ApiErrors.NOT_AUTHENTICATED);

        Mockito.verify(tokens).revokeAllFor(ME);
    }

    /**
     * The ambiguous miss: the bean answers a blank person for a FAILED read exactly as it does for a missing
     * one. When the store cannot confirm the account is gone, nothing is revoked -- one throttled read used to
     * sign a healthy person out of every device and drop their push registrations -- and the answer is 503.
     */
    @Test
    public void meAnswers503AndKeepsTheTokensWhenTheStoreCannotSayWhetherThePersonExists() {
        signedInAs(ME);
        Mockito.when(bean(PersonCommands.class).getPerson(ArgumentMatchers.any())).thenReturn(new Person());
        final org.paulsens.trip.security.TokenService tokens =
                Mockito.mock(org.paulsens.trip.security.TokenService.class);

        final AuthResource failingStore = resource(new AuthResource(tokens, AuthResourceTest::storeIsDown));
        assertError(failingStore.me(), 503, ApiErrors.STORE_FAILED);

        Mockito.verify(tokens, Mockito.never()).revokeAllFor(ArgumentMatchers.any());
    }

    /** The row is there after all (only the cached path missed it): still nobody is signed out. */
    @Test
    public void meKeepsTheTokensWhenTheStoreStillHoldsThePerson() {
        signedInAs(ME);
        Mockito.when(bean(PersonCommands.class).getPerson(ArgumentMatchers.any())).thenReturn(new Person());
        final org.paulsens.trip.security.TokenService tokens =
                Mockito.mock(org.paulsens.trip.security.TokenService.class);

        final AuthResource stillThere = resource(new AuthResource(tokens, AuthResourceTest::storeHasThem));
        assertError(stillThere.me(), 503, ApiErrors.STORE_FAILED);

        Mockito.verify(tokens, Mockito.never()).revokeAllFor(ArgumentMatchers.any());
    }

    private static java.util.Optional<Person> storeIsDown(final Person.Id id) {
        throw new IllegalStateException("ProvisionedThroughputExceededException for " + id);
    }

    private static java.util.Optional<Person> storeHasThem(final Person.Id id) {
        final Person person = new Person();
        person.setId(id);
        return java.util.Optional.of(person);
    }

    @Test
    public void meReturnsTheCallersOwnUnredactedRecordAndTheirFlags() {
        signedInAs(ME);
        final Person me = new Person();
        me.setId(ME);
        me.setFirst("Ken");
        me.setCell("555-0100");
        Mockito.when(bean(PersonCommands.class).getPerson(ME)).thenReturn(me);

        final Response response = resource.me();

        assertOk(response);
        @SuppressWarnings("unchecked")
        final Map<String, Object> body = (Map<String, Object>) response.getEntity();
        Assert.assertEquals(body.get("siteAdmin"), false);
        @SuppressWarnings("unchecked")
        final Map<String, Boolean> flags = (Map<String, Boolean>) body.get("privileges");
        // peopleAdmin/emailAdmin/addTrip are org-scoped now (org migration, 2026-08): their global flags
        // are gone, and old clients correctly read an absent flag as false.
        Assert.assertFalse(flags.containsKey(ApiPrivileges.PEOPLE_ADMIN));
        Assert.assertFalse(flags.containsKey(ApiPrivileges.EMAIL_ADMIN));
        Assert.assertTrue(flags.containsKey(ApiPrivileges.SITE_DEPLOYER));
        // No privilege administers privileges: the apps read the absent flag as false.
        Assert.assertEquals(flags.keySet(), java.util.Set.of(ApiPrivileges.CONFIG_ADMIN, ApiPrivileges.AUDIT_ADMIN,
                ApiPrivileges.SITE_DEPLOYER));
        Assert.assertFalse(flags.containsKey("privilegeAdmin"));
        // The site library is a site administrator's (siteAdmin says so): no flag stands for it.
        Assert.assertFalse(flags.containsKey(ApiPrivileges.MEDIA_ADMIN));
    }

    @Test
    public void anAdminSeesEveryFlagSet() {
        signedInAsSiteAdmin(ME);
        final Person me = new Person();
        me.setId(ME);
        Mockito.when(bean(PersonCommands.class).getPerson(ME)).thenReturn(me);

        final Response response = resource.me();

        assertOk(response);
        @SuppressWarnings("unchecked")
        final Map<String, Object> body = (Map<String, Object>) response.getEntity();
        Assert.assertEquals(body.get("siteAdmin"), true);
        @SuppressWarnings("unchecked")
        final Map<String, Boolean> flags = (Map<String, Boolean>) body.get("privileges");
        // A site admin short-circuits every named privilege, so none of these needs a row to exist.
        flags.forEach((name, granted) -> Assert.assertTrue(granted, name + " should be implied by site admin"));
    }

    @Test
    public void theProducedTypeIsTheAuthMediaType() {
        Assert.assertEquals(new AuthResource().versionedType(), ApiMediaTypes.AUTH_V1);
    }

    private static String message(final Response response) {
        @SuppressWarnings("unchecked")
        final Map<String, Object> body = (Map<String, Object>) response.getEntity();
        return String.valueOf(body.get("message"));
    }

    // ---- Bearer-token endpoints (docs/api-tokens.md) ----

    /** A feature-ON token config, for services and resources alike. */
    private static org.paulsens.trip.action.ConfigCommands tokenConfig() {
        final org.paulsens.trip.action.ConfigCommands config =
                Mockito.mock(org.paulsens.trip.action.ConfigCommands.class);
        Mockito.when(config.getBoolean(org.paulsens.trip.config.KnownSettings.API_TOKEN_ENABLED))
                .thenReturn(true);
        Mockito.when(config.getInt(org.paulsens.trip.config.KnownSettings.API_TOKEN_ACCESS_MINUTES, 5, 240))
                .thenReturn(30);
        Mockito.when(config.getInt(org.paulsens.trip.config.KnownSettings.API_TOKEN_REFRESH_DAYS, 1, 365))
                .thenReturn(60);
        Mockito.when(config.getInt(org.paulsens.trip.config.KnownSettings.API_TOKEN_REFRESH_ADMIN_DAYS, 1, 30))
                .thenReturn(7);
        return config;
    }

    /** A resource whose token feature is ON, wired to its own config; the DAO underneath is the real fake. */
    private AuthResource tokenResource() {
        return resource(new AuthResource(new org.paulsens.trip.security.TokenService(tokenConfig())));
    }

    /** The kill switch covers all three endpoints; off is the declared default, set here by the class itself. */
    @Test
    public void tokenEndpointsAreRefusedWhileTheFeatureIsOff() {
        assertError(resource.token(Map.of("email", "me@example.com", "password", "x")),
                404, ApiErrors.NOT_FOUND);
        assertError(resource.refreshToken(Map.of("refreshToken", "a:b")), 404, ApiErrors.NOT_FOUND);
        assertError(resource.revokeToken(Map.of("refreshToken", "a:b")), 404, ApiErrors.NOT_FOUND);
    }

    @Test
    public void tokenNeedsAnEmailAndExactlyOneCredential() {
        final AuthResource live = tokenResource();
        assertError(live.token(null), 400, ApiErrors.BAD_REQUEST);
        assertError(live.token(Map.of("email", "me@example.com")), 400, ApiErrors.BAD_REQUEST);
        assertError(live.token(Map.of("password", "secret")), 400, ApiErrors.BAD_REQUEST);
        assertError(live.token(Map.of("email", "me@example.com", "password", "secret", "code", "123456")),
                400, ApiErrors.BAD_REQUEST);
        assertError(live.token(Map.of("email", " ", "password", "secret")), 400, ApiErrors.BAD_REQUEST);
    }

    @Test
    public void aBadTokenLoginDoesNotSayWhichHalfWasWrong() {
        Mockito.when(passes.login(ArgumentMatchers.anyString(), ArgumentMatchers.anyString())).thenReturn(null);
        final AuthResource live = tokenResource();

        final Response unknown = live.token(Map.of("email", "nobody@example.com", "password", "x"));
        final Response wrong = live.token(Map.of("email", "me@example.com", "password", "wrong"));

        assertError(unknown, 401, ApiErrors.NOT_AUTHENTICATED);
        assertError(wrong, 401, ApiErrors.NOT_AUTHENTICATED);
        Assert.assertEquals(message(unknown), message(wrong),
                "The two failures must be indistinguishable to the caller");
    }

    @Test
    public void anUnknownScopeIsRefusedNotSilentlyDowngraded() {
        assertError(tokenResource().token(Map.of("email", "me@example.com", "password", "x", "scope", "root")),
                400, ApiErrors.BAD_REQUEST);
    }

    /**
     * Asking for admin with member credentials gets a MEMBER grant, not a 403.
     *
     * <p>The native client asks for admin first and used to retry with member on the 403. A password survives
     * that retry; an emailed code does not, because verifying it on the first request burned it, so every
     * non-admin code sign-in failed with "invalid or expired" (production, 2026-09-16). The scope in the body
     * is the contract: it says what was granted.
     */
    @Test
    public void adminScopeAskedForByMemberCredentialsIsGrantedAsMember() {
        Mockito.when(passes.login(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
                .thenReturn(creds("user"));

        final Response response = tokenResource().token(
                Map.of("email", "me@example.com", "password", "secret", "scope", "admin"));

        assertOk(response);
        Assert.assertEquals(scopeOf(response), "member");
    }

    /** The case that broke in the field: the code is single-use, so the FIRST request must be the grant. */
    @Test
    public void aCodeLoginAskingForAdminIsGrantedAsMemberOnItsOnlyTry() {
        final org.paulsens.trip.action.LoginCodeCommands codes =
                bindMock(org.paulsens.trip.action.LoginCodeCommands.class);
        Mockito.when(codes.verifyForToken("me@example.com", "123456")).thenReturn(creds("user"));

        final Response response = tokenResource().token(
                Map.of("email", "me@example.com", "code", "123456", "scope", "admin"));

        assertOk(response);
        Assert.assertEquals(scopeOf(response), "member");
        Mockito.verify(codes, Mockito.times(1)).verifyForToken("me@example.com", "123456");
    }

    @Test
    public void adminCredentialsStillGetTheAdminScopeTheyAskFor() {
        Mockito.when(passes.login(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
                .thenReturn(creds("admin"));

        final Response response = tokenResource().token(
                Map.of("email", "me@example.com", "password", "secret", "scope", "admin"));

        assertOk(response);
        Assert.assertEquals(scopeOf(response), "admin");
    }

    @SuppressWarnings("unchecked")
    private static String scopeOf(final Response response) {
        return (String) ((Map<String, Object>) response.getEntity()).get("scope");
    }

    @Test
    public void lookupAndRegisterRideTheTokenSwitch() {
        assertError(resource.lookup(Map.of("email", "me@example.com")), 404, ApiErrors.NOT_FOUND);
        assertError(resource.register(registration("new@example.com")), 404, ApiErrors.NOT_FOUND);
    }

    @Test
    public void lookupSaysWhetherTheAddressHasAnAccount() {
        Mockito.when(passes.userExistsWithEmail("me@example.com")).thenReturn(true);
        final AuthResource live = tokenResource();
        assertError(live.lookup(null), 400, ApiErrors.BAD_REQUEST);
        assertError(live.lookup(Map.of("email", " ")), 400, ApiErrors.BAD_REQUEST);

        final Response known = live.lookup(Map.of("email", " me@example.com "));
        final Response unknown = live.lookup(Map.of("email", "nobody@example.com"));

        assertOk(known);
        Assert.assertEquals(((Map<?, ?>) known.getEntity()).get("known"), true);
        Assert.assertEquals(((Map<?, ?>) known.getEntity()).get("email"), "me@example.com");
        Assert.assertEquals(((Map<?, ?>) unknown.getEntity()).get("known"), false);
        Mockito.verify(request, Mockito.never()).getSession(true);
    }

    @Test
    public void registerValidatesTheFormBeforeWritingAnything() {
        final AuthResource live = tokenResource();
        assertError(live.register(null), 400, ApiErrors.VALIDATION_FAILED);
        assertError(live.register(new org.paulsens.trip.api.dto.RegisterAccountRequest("not-an-address", null,
                "Ken", null, "Paulsen", "Male", null, null, "pw", null, null)), 400, ApiErrors.VALIDATION_FAILED);
        assertError(live.register(new org.paulsens.trip.api.dto.RegisterAccountRequest("new@example.com", null,
                " ", null, "Paulsen", "Male", null, null, "pw", null, null)), 400, ApiErrors.VALIDATION_FAILED);
        assertError(live.register(new org.paulsens.trip.api.dto.RegisterAccountRequest("new@example.com", null,
                "Ken", null, "Paulsen", "Other", null, null, "pw", null, null)), 400, ApiErrors.VALIDATION_FAILED);
        assertError(live.register(new org.paulsens.trip.api.dto.RegisterAccountRequest("new@example.com", null,
                "Ken", null, "Paulsen", "Male", null, null, " ", null, null)), 400, ApiErrors.VALIDATION_FAILED);
        // The password policy (8+ characters, a letter and a digit) is the same one the website applies.
        assertError(live.register(new org.paulsens.trip.api.dto.RegisterAccountRequest("new@example.com", null,
                "Ken", null, "Paulsen", "Male", null, null, "pw", null, null)), 400, ApiErrors.VALIDATION_FAILED);
        assertError(live.register(new org.paulsens.trip.api.dto.RegisterAccountRequest("new@example.com", null,
                "Ken", null, "Paulsen", "Male", null, null, "onlyletters", null, null)), 400,
                ApiErrors.VALIDATION_FAILED);
        assertError(live.register(new org.paulsens.trip.api.dto.RegisterAccountRequest("new@example.com", null,
                "Ken", null, "Paulsen", "Male", null, null, "s3cret-pw", "root", null)), 400, ApiErrors.BAD_REQUEST);
        Mockito.verify(bean(PersonCommands.class), Mockito.never()).savePerson(ArgumentMatchers.any());
    }

    @Test
    public void registerRefusesAnAddressThatAlreadyHasAnAccount() {
        Mockito.when(passes.userExistsWithEmail("me@example.com")).thenReturn(true);
        assertError(tokenResource().register(registration("me@example.com")), 409, ApiErrors.CONFLICT);
        Mockito.verify(bean(PersonCommands.class), Mockito.never()).savePerson(ArgumentMatchers.any());
    }

    @Test
    public void registerCreatesThePersonTheCredentialsAndAGrant() {
        final PersonCommands people = bean(PersonCommands.class);
        final Person created = new Person();
        created.setId(Person.Id.from("brand-new"));
        Mockito.when(people.createPerson()).thenReturn(created);
        Mockito.when(people.savePerson(created)).thenReturn(true);
        final org.paulsens.trip.action.AuditCommands audit = bindMock(org.paulsens.trip.action.AuditCommands.class);
        final org.paulsens.trip.action.MailAddressCommands addresses =
                bindMock(org.paulsens.trip.action.MailAddressCommands.class);
        final org.paulsens.trip.action.MailCommands mail = bindMock(org.paulsens.trip.action.MailCommands.class);
        Mockito.when(addresses.recipientFor("account.notify.email", null)).thenReturn("office@example.com");
        Mockito.when(addresses.fromFor("account.notify.from")).thenReturn("site@example.com");
        final Creds creds = new Creds("new@example.com", created.getId(), "hashed");
        creds.setPriv("user");
        Mockito.when(passes.createCreds("new@example.com", "s3cret-pw")).thenReturn(creds);

        final Response response = tokenResource().register(registration(" new@example.com "));

        assertOk(response);
        @SuppressWarnings("unchecked")
        final Map<String, Object> body = (Map<String, Object>) response.getEntity();
        Assert.assertNotNull(body.get("accessToken"));
        Assert.assertNotNull(body.get("refreshToken"));
        Assert.assertEquals(body.get("scope"), "member");
        Assert.assertEquals(created.getEmail(), "new@example.com");
        Assert.assertEquals(created.getFirst(), "Ken");
        Assert.assertEquals(created.getLast(), "Paulsen");
        Assert.assertEquals(created.getSex(), Person.Sex.Male);
        Assert.assertEquals(created.getNickname(), "Kenny");
        Assert.assertNull(created.getMiddle(), "a blank optional field stays null");
        Mockito.verify(audit).person(ArgumentMatchers.eq(created), ArgumentMatchers.eq("CREATED"),
                ArgumentMatchers.any());
        // In the background: the new person waits on nothing the office reads.
        Mockito.verify(mail).sendLater(ArgumentMatchers.eq("site@example.com"),
                ArgumentMatchers.eq("office@example.com"), ArgumentMatchers.isNull(), ArgumentMatchers.isNull(),
                ArgumentMatchers.eq("New Account Created"), ArgumentMatchers.contains("new@example.com"),
                ArgumentMatchers.any());
        Mockito.verify(request, Mockito.never()).getSession(true);
    }

    @Test
    public void registerRollsThePersonBackWhenTheCredentialsCannotBeSaved() {
        final PersonCommands people = bean(PersonCommands.class);
        final Person created = new Person();
        created.setId(Person.Id.from("brand-new-2"));
        Mockito.when(people.createPerson()).thenReturn(created);
        Mockito.when(people.savePerson(created)).thenReturn(true);
        bindMock(org.paulsens.trip.action.AuditCommands.class);
        Mockito.when(passes.createCreds(ArgumentMatchers.anyString(), ArgumentMatchers.anyString())).thenReturn(null);

        assertError(tokenResource().register(registration("new2@example.com")), 500, ApiErrors.STORE_FAILED);

        // No orphan owning the address: the row is soft-deleted and its email released, so a retry works.
        Assert.assertNotNull(created.getDeleted(), "the half-made person is soft-deleted");
        Assert.assertNull(created.getEmail(), "the address is released");
        Mockito.verify(people, Mockito.times(2)).savePerson(created);
    }

    /** The row an incompletely deleted account leaves behind: a login with no person. Sign-up must refuse it. */
    @Test
    public void registerRefusesAnAddressWhoseLoginRowStillExists() throws java.io.IOException {
        Mockito.when(passes.userExistsWithEmail("ghost@example.com")).thenReturn(false);
        final org.paulsens.trip.dynamo.DAO dao = org.paulsens.trip.dynamo.DAO.getInstance();
        final Person ghost = new Person();
        ghost.setEmail("ghost@example.com");
        ghost.setFirst("Ghost");
        ghost.setLast("Login");
        Assert.assertTrue(dao.savePerson(ghost));
        Assert.assertTrue(dao.createCreds("ghost@example.com").isPresent());

        assertError(tokenResource().register(registration("ghost@example.com")), 409, ApiErrors.CONFLICT);
        Mockito.verify(bean(PersonCommands.class), Mockito.never()).createPerson();
    }

    private static org.paulsens.trip.api.dto.RegisterAccountRequest registration(final String email) {
        return new org.paulsens.trip.api.dto.RegisterAccountRequest(email, "Kenny", "Ken", " ", "Paulsen", "male",
                null, java.time.LocalDate.of(1980, 1, 2), "s3cret-pw", null, "Ken's phone");
    }

    /** The property the whole design hangs on: a token grant must never create or touch a session. */
    @Test
    public void aTokenGrantIsCompleteAndStrictlySessionless() {
        Mockito.when(passes.login("me@example.com", "secret")).thenReturn(creds("user"));

        final Response response = tokenResource().token(
                Map.of("email", " me@example.com ", "password", "secret", "label", "Ken's phone"));

        assertOk(response);
        @SuppressWarnings("unchecked")
        final Map<String, Object> body = (Map<String, Object>) response.getEntity();
        Assert.assertNotNull(body.get("accessToken"));
        Assert.assertNotNull(body.get("refreshToken"));
        Assert.assertEquals(body.get("accessExpiresIn"), 30 * 60L);
        Assert.assertEquals(body.get("scope"), "member");
        Mockito.verify(request, Mockito.never()).getSession(true);
        Mockito.verify(session, Mockito.never()).invalidate();
        Assert.assertTrue(freshAttributes.isEmpty(), "nothing may be stashed on any session");
    }

    @Test
    public void theCodePathVerifiesWithoutASessionToo() {
        final org.paulsens.trip.action.LoginCodeCommands codes =
                bindMock(org.paulsens.trip.action.LoginCodeCommands.class);
        Mockito.when(codes.verifyForToken("me@example.com", "123456")).thenReturn(creds("user"));

        assertOk(tokenResource().token(Map.of("email", "me@example.com", "code", "123456")));

        Mockito.verify(codes).verifyForToken("me@example.com", "123456");
        Mockito.verify(codes, Mockito.never()).verifyAndLogin(ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(request, Mockito.never()).getSession(true);
    }

    @Test
    public void refreshRoundTripsThroughTheEndpointAndRefusesGarbage() {
        // A REAL local-mode account, not the mocked creds: refresh re-reads credentials from the store, so a
        // grant issued to an account that does not exist there is (correctly) revoked at its first refresh.
        Mockito.when(passes.login("user2", "user")).thenReturn(new PassCommands().login("user2", "user"));
        final AuthResource live = tokenResource();
        @SuppressWarnings("unchecked")
        final Map<String, Object> grant = (Map<String, Object>)
                live.token(Map.of("email", "user2", "password", "user")).getEntity();

        final Response refreshed = live.refreshToken(Map.of("refreshToken", grant.get("refreshToken")));
        assertOk(refreshed);
        @SuppressWarnings("unchecked")
        final Map<String, Object> body = (Map<String, Object>) refreshed.getEntity();
        Assert.assertNotNull(body.get("accessToken"));
        Assert.assertNotNull(body.get("refreshToken"), "a CURRENT refresh answers the rotated token");

        assertError(live.refreshToken(null), 400, ApiErrors.BAD_REQUEST);
        assertError(live.refreshToken(Map.of("refreshToken", "unknown:validator")),
                401, ApiErrors.NOT_AUTHENTICATED);
        assertOk(live.revokeToken(Map.of("refreshToken", body.get("refreshToken"))));
    }

    @Test
    public void revokeIsIdempotentAndQuiet() {
        final AuthResource live = tokenResource();
        assertOk(live.revokeToken(null));
        assertOk(live.revokeToken(Map.of("refreshToken", "unknown:validator")));
        assertOk(live.revokeToken(Map.of("refreshToken", "garbage")));
    }

    // ---- Signed-in devices (docs/api-tokens.md) ----

    private static org.paulsens.trip.model.AuthToken deviceRow(final String selector, final Person.Id who,
            final org.paulsens.trip.model.AuthToken.Kind kind) {
        final long now = java.time.Instant.now().getEpochSecond();
        return org.paulsens.trip.model.AuthToken.builder()
                .selector(selector).validatorHash("hash").userId(who).email("who@example.org")
                .created(now).lastUsed(now).expires(now + 3600).kind(kind)
                .build();
    }

    @Test
    public void sessionsListShowsOnlyRevocableKindsAndOnlyMine() {
        final Person.Id mine = Person.Id.from("dev-mine-" + System.nanoTime());
        final Person.Id theirs = Person.Id.from("dev-theirs-" + System.nanoTime());
        final org.paulsens.trip.dynamo.DAO dao = org.paulsens.trip.dynamo.DAO.getInstance();
        dao.saveAuthToken(deviceRow("dev-r1", mine, org.paulsens.trip.model.AuthToken.Kind.REMEMBER));
        dao.saveAuthToken(deviceRow("dev-r2", mine, org.paulsens.trip.model.AuthToken.Kind.REFRESH));
        dao.saveAuthToken(deviceRow("dev-r3", mine, org.paulsens.trip.model.AuthToken.Kind.ACCESS));
        dao.saveAuthToken(deviceRow("dev-r4", theirs, org.paulsens.trip.model.AuthToken.Kind.REFRESH));

        signedInAs(mine);
        final Response response = tokenResource().sessions();
        assertOk(response);
        @SuppressWarnings("unchecked")
        final java.util.List<Map<String, Object>> sessions = (java.util.List<Map<String, Object>>)
                ((Map<String, Object>) response.getEntity()).get("sessions");
        final java.util.Set<Object> selectors = sessions.stream()
                .map(row -> row.get("selector"))
                .collect(java.util.stream.Collectors.toSet());
        Assert.assertEquals(selectors, java.util.Set.of("dev-r1", "dev-r2"),
                "ACCESS rows are an implementation detail and other people's rows are not mine to see");
        dao.deleteAuthToken("dev-r1");
        dao.deleteAuthToken("dev-r2");
        dao.deleteAuthToken("dev-r3");
        dao.deleteAuthToken("dev-r4");
    }

    @Test
    public void revokeSessionIsCsrfCheckedOwnerCheckedAndCascades() {
        final AuthResource live = tokenResource();
        Mockito.when(passes.login("user2", "user")).thenReturn(new PassCommands().login("user2", "user"));
        @SuppressWarnings("unchecked")
        final Map<String, Object> grant = (Map<String, Object>)
                live.token(Map.of("email", "user2", "password", "user")).getEntity();
        final String refreshSelector = String.valueOf(grant.get("refreshToken")).split(":")[0];
        final Person.Id owner = new PassCommands().login("user2", "user").getUserId();

        signedInAs(owner);
        assertError(live.revokeSession(refreshSelector, null), 403, ApiErrors.CSRF);

        signedInAs(Person.Id.from("somebody-else"));
        assertError(live.revokeSession(refreshSelector, CSRF_OK), 404, ApiErrors.NOT_FOUND);

        signedInAs(owner);
        assertError(live.revokeSession("never-issued", CSRF_OK), 404, ApiErrors.NOT_FOUND);
        assertOk(live.revokeSession(refreshSelector, CSRF_OK));
        assertError(live.revokeSession(refreshSelector, CSRF_OK), 404, ApiErrors.NOT_FOUND);

        final org.paulsens.trip.security.TokenService validator =
                new org.paulsens.trip.security.TokenService(tokenConfig());
        Assert.assertNull(validator.validateAccess(String.valueOf(grant.get("accessToken"))),
                "revoking the device must kill its access tokens immediately");
    }

    /** A phone manages itself: bearer-authenticated, so no CSRF header -- and only its own rows. */
    @Test
    public void aBearerCallerManagesItsOwnSessionsWithoutCsrf() {
        final Person.Id mine = Person.Id.from("dev-bearer-" + System.nanoTime());
        final org.paulsens.trip.dynamo.DAO dao = org.paulsens.trip.dynamo.DAO.getInstance();
        dao.saveAuthToken(deviceRow("dev-b1", mine, org.paulsens.trip.model.AuthToken.Kind.REFRESH));

        bearer(new org.paulsens.trip.security.TokenPrincipal(mine, "who@example.org", "user",
                org.paulsens.trip.model.AuthToken.Scope.MEMBER, "dev-b1-access"));
        final AuthResource live = tokenResource();
        assertOk(live.sessions());
        assertOk(live.revokeSession("dev-b1", null));
        assertError(live.revokeSession("dev-b1", null), 404, ApiErrors.NOT_FOUND);
    }
}

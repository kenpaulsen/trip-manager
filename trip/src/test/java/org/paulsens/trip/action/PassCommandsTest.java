package org.paulsens.trip.action;

import jakarta.faces.component.UIViewRoot;
import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.CredentialsDAO;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.TestPeople;
import org.paulsens.trip.util.TestWaits;
import org.paulsens.trip.web.FakeSessions;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * {@link PassCommands} against local-mode fake data, where any email starting {@code admin}/{@code user} signs in
 * with that word as the password.
 *
 * <p>The behaviours worth pinning are the refusals: the view-map admin check failing CLOSED off a Faces thread,
 * a password change refused when the credentials belong to somebody else, and an email change refused when the
 * new address is already someone else's login.
 */
public class PassCommandsTest {

    private final PassCommands commands = new PassCommands(TenancyFixtures::asSiteAdmin);

    @Test
    public void aValidLoginAnswersCredsAndABadOneAnswersNull() {
        final Creds good = commands.login("admin", "admin");
        Assert.assertNotNull(good);
        Assert.assertEquals(good.getPriv(), "admin");

        Assert.assertNull(commands.login("admin", "wrong-password"));
        Assert.assertNull(commands.login("stranger@nowhere", "whatever"));
    }

    @Test
    public void blankCredentialsAreAnErrorNotAFailedLogin() {
        Assert.assertThrows(IllegalArgumentException.class, () -> commands.login(" ", "pass"));
        Assert.assertThrows(IllegalArgumentException.class, () -> commands.login("a@b", " "));
        Assert.assertThrows(IllegalArgumentException.class, () -> commands.getCreds(null, "x"));
        Assert.assertThrows(IllegalArgumentException.class, () -> commands.adminGetCreds(" "));
        Assert.assertThrows(IllegalArgumentException.class, () -> commands.getCredsByAdmin(" ", null));
    }

    @Test
    public void userExistsChecksTheEmail() {
        Assert.assertTrue(commands.userExistsWithEmail("admin"));
        Assert.assertFalse(commands.userExistsWithEmail("nobody@nowhere.example"));
    }

    /** The display-safe replacement for handing Creds to a page: type only, never the stored secret. */
    @Test
    public void userTypeOfAnswersTheAccountTypeOrNull() {
        // Off a Faces thread the underlying credential read fails CLOSED, so the type is unknowable.
        Assert.assertNull(commands.userTypeOf("admin"));
        Assert.assertNull(commands.userTypeOf(" "));
        try (MockedStatic<FacesContext> faces = Mockito.mockStatic(FacesContext.class)) {
            final FacesContext ctx = Mockito.mock(FacesContext.class);
            final UIViewRoot viewRoot = Mockito.mock(UIViewRoot.class);
            faces.when(FacesContext::getCurrentInstance).thenReturn(ctx);
            Mockito.when(ctx.getViewRoot()).thenReturn(viewRoot);

            // A site-admin view (the template-set flag) reads the type.
            Mockito.when(viewRoot.getViewMap(false)).thenReturn(Map.of(CredentialsDAO.IS_ADMIN, "true"));
            Assert.assertEquals(commands.userTypeOf("admin"), "admin");
            Assert.assertNull(commands.userTypeOf("nobody@nowhere.example"));

            // A people-admin page's own flag (org-scoped viewers never get showAll) works the same way.
            Mockito.when(viewRoot.getViewMap(false))
                    .thenReturn(Map.of(CredentialsDAO.CREDS_ADMIN_VIEW, "true"));
            Assert.assertEquals(commands.userTypeOf("admin"), "admin");

            // No flag at all: fail closed.
            Mockito.when(viewRoot.getViewMap(false)).thenReturn(Map.of());
            Assert.assertNull(commands.userTypeOf("admin"));
        }
    }

    @Test
    public void changingYourOwnPasswordNeedsMatchingConfirmationAndYourOwnCreds() {
        Assert.assertFalse(commands.setPass("user2", "user", "newpass01", "different"),
                "Mismatched confirmation must refuse");
        Assert.assertFalse(commands.setPass("user2", "wrong-current", "newpass01", "newpass01"),
                "A wrong current password must refuse");
        Assert.assertFalse(commands.setPass("user2", "user", "new", "new"),
                "A password below the policy must refuse before the current one is even checked");
        Assert.assertTrue(commands.setPass("user2", "user", "newpass01", "newpass01"));
    }

    /**
     * The fake store hands the ADMIN person's id back for creds the email cannot resolve, so a mismatched
     * person/creds pair refuses. This is the "not your credentials" branch.
     */
    @Test
    public void aCredsPersonMismatchRefusesThePasswordChange() {
        // "admin2" resolves creds (starts with admin) whose userId falls back to the email, but no Person named
        // admin2 exists -- person null -> refused.
        Assert.assertFalse(commands.setPass("admin2", "admin", "newpass01", "newpass01"));
    }

    @Test
    public void deleteCredsReportsTheStoreAnswer() {
        // Local mode: removeCreds succeeds for non-admin, refuses admin creds.
        Assert.assertNotNull(commands.deleteCreds("user2"));
    }

    /**
     * The 2026-10-16 audit trail: an admin moved a login to a new address and the page then asked to remove the
     * old address's login too. setEmail had already removed that row, so the second removal found nothing and
     * logged a FAILURE reading "Removed credentials for ...". Nothing to remove is not a failed lockout.
     */
    @Test
    public void removingALoginAlreadyMovedOffAnAddressRecordsNothing() {
        final Person person = TestPeople.savedPerson("moved");
        TenancyFixtures.giveLogin(person, Creds.USER_PRIV);
        final String oldEmail = person.getEmail();
        final String newEmail = TestPeople.address("moved");
        warmUpAudit();
        try (MockedStatic<FacesContext> ignored = SignInChangeRuleTest.peopleAdminView()) {
            Assert.assertTrue(commands.setEmail(person, oldEmail, newEmail));
            Assert.assertNull(DAO.getInstance().getCredsForCodeLogin(oldEmail, Cached.NO),
                    "setEmail itself removes the row it moved off");
            final String out = TestWaits.captureStdout(
                    () -> Assert.assertFalse(commands.deleteCreds(oldEmail), "nothing left to remove"));
            Assert.assertFalse(out.contains("DELETE_CREDS"), "no record for a removal with nothing to remove: " + out);
            Assert.assertNotNull(DAO.getInstance().getCredsForCodeLogin(newEmail, Cached.NO),
                    "the moved login is untouched");
        }
    }

    @Test
    public void removingALoginRecordsWhatHappened() {
        final Person person = TestPeople.savedPerson("removed");
        TenancyFixtures.giveLogin(person, Creds.USER_PRIV);
        warmUpAudit();
        try (MockedStatic<FacesContext> ignored = SignInChangeRuleTest.peopleAdminView()) {
            final String out = TestWaits.captureStdout(
                    () -> Assert.assertTrue(commands.deleteCreds(person.getEmail())));
            Assert.assertTrue(out.contains("DELETE_CREDS") && out.contains("Removed credentials for "
                    + person.getEmail()), out);
        }
    }

    @Test
    public void aFailedRemovalSaysItFailedAndWhy() {
        final Creds user = new Creds("u@example.org", Person.Id.from("u"), Creds.USER_PRIV, "x", null);
        final Creds admin = new Creds("a@example.org", Person.Id.from("a"), "admin", "x", null);
        Assert.assertEquals(PassCommands.credsRemovalMessage(true, "u@example.org", user),
                "Removed credentials for u@example.org");
        Assert.assertTrue(PassCommands.credsRemovalMessage(false, "u@example.org", user)
                .startsWith("Could not remove credentials for u@example.org: the login could not be"));
        Assert.assertTrue(PassCommands.credsRemovalMessage(false, "a@example.org", admin)
                .contains("administrator's login"));
    }

    /** Audit's class initializer prints which sink it chose; keep that banner out of the captures. */
    private static void warmUpAudit() {
        Audit.builder(AuditAction.UNKNOWN, AuditOutcome.UNKNOWN).message("warm-up").build();
    }

    /**
     * The in-use branch needs credentials the local-mode fake cannot answer (adminGetCredsByEmail bypasses the
     * fake's test-creds table), so the credential lookups are stubbed on a spy while setEmail's own logic runs.
     */
    @Test
    public void anEmailAlreadyInUseByAnotherAccountIsRevertedAndRefused() {
        final PassCommands spied = Mockito.spy(new PassCommands(TenancyFixtures::asSiteAdmin));
        final Creds taken = new Creds("admin", Person.Id.from("the-real-admin"), "x");
        Mockito.doReturn(taken).when(spied).adminGetCreds("admin");

        final Person person = new Person();
        person.setId(Person.Id.from("someone-new"));
        person.setEmail("admin"); // the address they want, which belongs to the admin account

        Assert.assertFalse(spied.setEmail(person, "old@example.org", "admin"));
        Assert.assertEquals(person.getEmail(), "old@example.org", "The in-memory object must be reverted");
    }

    @Test
    public void aLegitimateEmailChangeRewritesTheOldCreds() {
        final PassCommands spied = Mockito.spy(new PassCommands(TenancyFixtures::asSiteAdmin));
        final Person person = new Person();
        person.setId(Person.Id.from("p-legit"));
        final Creds mine = new Creds("old@example.org", person.getId(), "x");
        Mockito.doReturn(null).when(spied).adminGetCreds("new@example.org");
        Mockito.doReturn(mine).when(spied).adminGetCreds("old@example.org");

        Assert.assertTrue(spied.setEmail(person, "old@example.org", "new@example.org"));
        Assert.assertEquals(mine.getEmail(), "new@example.org");
    }

    @Test
    public void anUnchangedOrNullEmailIsANoop() {
        final Person person = new Person();
        Assert.assertFalse(commands.setEmail(person, "same@example.org", "same@example.org"));
        Assert.assertFalse(commands.setEmail(person, "same@example.org", null));
    }

    @Test
    public void anEmailChangeForAnUnknownOldAddressRefuses() {
        final Person person = new Person();
        person.setId(Person.Id.from("p-x"));
        Assert.assertFalse(commands.setEmail(person, "nobody@nowhere.example", "brand-new@nowhere.example"));
    }

    /**
     * The family-member transition: a person who never had an email (so never had creds) is given one. Before
     * the blank guard, {@code adminGetCreds(null)} threw AFTER the person row was already saved -- the classic
     * half-committed failure. There are no creds to re-key, so this must simply answer false, quietly.
     */
    @Test
    public void givingAnEmailToAPersonWhoNeverHadOneDoesNotThrow() {
        final PassCommands spied = Mockito.spy(new PassCommands(TenancyFixtures::asSiteAdmin));
        Mockito.doReturn(null).when(spied).adminGetCreds("first-ever@example.org");
        final Person person = new Person();
        person.setId(Person.Id.from("family-member"));

        Assert.assertFalse(spied.setEmail(person, null, "first-ever@example.org"),
                "No creds existed, so nothing was re-keyed -- but no exception either");
        Assert.assertFalse(spied.setEmail(person, "  ", "first-ever@example.org"),
                "Blank behaves like null");
    }

    /**
     * The one-shot code-login flag is the ONLY thing that authorizes a password set without the current
     * password, it names no account (the email rides the session), and it dies on use.
     */
    @Test
    public void setPassAfterCodeLoginHonoursOnlyTheOneShotFlag() {
        final java.util.Map<String, Object> attrs = new java.util.HashMap<>();
        final jakarta.servlet.http.HttpSession session = FakeSessions.over(attrs);
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getSession(false)).thenReturn(session);

        try (MockedStatic<FacesContext> ignored = facesWithRequest(request)) {
            // Mismatched retype: refused, and the flag (not yet set) is not consumed either way.
            Assert.assertFalse(commands.setPassAfterCodeLogin("newpass01", "different"));

            // No flag: refused.
            attrs.put(org.paulsens.trip.web.Sessions.LOGIN_EMAIL, "user2");
            Assert.assertFalse(commands.setPassAfterCodeLogin("newpass01", "newpass01"));

            // Flag present but the password is below the policy: refused WITHOUT consuming the flag, so the
            // person can try again with a better one.
            attrs.put(org.paulsens.trip.web.Sessions.CODE_LOGIN, Boolean.TRUE);
            Assert.assertFalse(commands.setPassAfterCodeLogin("newpass", "newpass"));
            Assert.assertEquals(attrs.get(org.paulsens.trip.web.Sessions.CODE_LOGIN), Boolean.TRUE);

            // Flag present: allowed, flag consumed, and a second try is refused.
            Assert.assertTrue(commands.setPassAfterCodeLogin("newpass01", "newpass01"));
            Assert.assertNull(attrs.get(org.paulsens.trip.web.Sessions.CODE_LOGIN));
            Assert.assertFalse(commands.setPassAfterCodeLogin("again001", "again001"));
        }
    }

    /** After the throttle's budget is spent, even the CORRECT password is refused for the window. */
    @Test
    public void repeatedWrongPasswordsThrottleTheAddress() {
        final int maxFails = new ConfigCommands()
                .getInt(org.paulsens.trip.config.KnownSettings.LOGIN_PASSWORD_MAX_FAILS, 0, 1000);
        // The throttled address is unique to this test: the counters live in the shared local cache, and
        // throttling "admin" here would break every other login test in the JVM.
        final String email = "user-throttle-" + System.nanoTime();
        for (int fail = 0; fail < maxFails; fail++) {
            Assert.assertNull(commands.login(email, "wrong-password"));
        }
        Assert.assertNull(commands.login(email, "user"),
                "the correct password must be refused while the address is throttled");
    }

    @Test
    public void createCredsPersistsAndAnswersTheNewCredentials() {
        final Creds creds = commands.createCreds("user3", "fresh-password-1");

        Assert.assertNotNull(creds);
        Assert.assertEquals(creds.getPass(), "fresh-password-1");
    }

    /** The policy gates account creation too, before any row is written. */
    @Test
    public void createCredsRefusesAPasswordBelowThePolicy() {
        Assert.assertNull(commands.createCreds("user3", "fresh-password"), "no digit");
        Assert.assertNull(commands.createCreds("user3", "12345678"), "no letter");
        Assert.assertNull(commands.createCreds("user3", "short1"), "too short");
        Assert.assertEquals(commands.passwordProblem("short1"), org.paulsens.trip.security.PasswordPolicy.RULE);
        Assert.assertNull(commands.passwordProblem("long-enough-1"));
    }

    @Test
    public void getCredsByAdminAnswersNullOnAMiss() {
        Assert.assertNull(commands.getCredsByAdmin("nobody@nowhere.example", Person.Id.from("x")));
    }

    @Test
    public void wrongCredentialLookupsAnswerNullRatherThanThrowing() {
        Assert.assertNull(commands.getCreds("nobody@nowhere.example", "x"));
        Assert.assertNull(commands.adminGetCreds("nobody@nowhere.example"));
    }

    @Test
    public void loginSessionRotatesTheSessionAndSetsTheAttributes() {
        final jakarta.servlet.http.HttpSession oldSession = Mockito.mock(jakarta.servlet.http.HttpSession.class);
        final java.util.Map<String, Object> attrs = new java.util.HashMap<>();
        final jakarta.servlet.http.HttpSession newSession = FakeSessions.over(attrs);
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getSession(false)).thenReturn(oldSession);
        Mockito.when(request.getSession(true)).thenReturn(newSession);

        final Creds creds;
        try (MockedStatic<FacesContext> ignored = facesWithRequest(request)) {
            creds = commands.loginSession("admin", "admin");
        }
        Assert.assertNotNull(creds);
        Mockito.verify(oldSession).invalidate();
        Assert.assertEquals(attrs.get(PersonCommands.ACTIVE_USER_ID), creds.getUserId());
        Assert.assertEquals(attrs.get(PersonCommands.ACTIVE_USER_ROLE), "admin");
        Assert.assertEquals(attrs.get(org.paulsens.trip.web.Sessions.LOGIN_EMAIL), "admin");
    }

    @Test
    public void aFailedLoginSessionTouchesNoSession() {
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        try (MockedStatic<FacesContext> ignored = facesWithRequest(request)) {
            Assert.assertNull(commands.loginSession("admin", "wrong-password"));
        }
        Mockito.verify(request, Mockito.never()).getSession(ArgumentMatchers.anyBoolean());
    }

    @Test
    public void logoutInvalidatesTheSessionForReal() {
        final jakarta.servlet.http.HttpSession session = FakeSessions.over(new java.util.HashMap<>());
        Mockito.when(session.getAttribute(org.paulsens.trip.web.Sessions.LOGIN_EMAIL)).thenReturn("admin");
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getSession(false)).thenReturn(session);

        try (MockedStatic<FacesContext> ignored = facesWithRequest(request)) {
            commands.logout();
        }
        Mockito.verify(session).invalidate();
    }

    @Test
    public void logoutWithoutASessionIsANoOp() {
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getSession(false)).thenReturn(null);
        try (MockedStatic<FacesContext> ignored = facesWithRequest(request)) {
            commands.logout();
        }
    }

    private static MockedStatic<FacesContext> facesWithRequest(final HttpServletRequest request) {
        final FacesContext ctx = Mockito.mock(FacesContext.class);
        final ExternalContext ext = Mockito.mock(ExternalContext.class);
        final MockedStatic<FacesContext> faces = Mockito.mockStatic(FacesContext.class);
        faces.when(FacesContext::getCurrentInstance).thenReturn(ctx);
        Mockito.when(ctx.getExternalContext()).thenReturn(ext);
        Mockito.when(ext.getRequest()).thenReturn(request);
        return faces;
    }
}

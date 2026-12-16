package org.paulsens.trip.api;

import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Properties of the API surface as a whole, checked by reflection because no single file can express them.
 *
 * <p>These are cheap and they close two gaps that unit tests of individual resources cannot see: a resource
 * that exists but was never registered, and a resource that quietly grew a write method it should never have.
 */
public class ApiSurfaceTest {

    private static final List<Class<?>> RESOURCES = List.of(
            AccountResource.class, AuditResource.class, AuthResource.class, BlocksResource.class, BudgetResource.class,
            ChatAdminResource.class, ChatInviteResource.class, ChatResource.class,
            ConfigResource.class, DeployResource.class, DiscoverResource.class, ExpenseReportResource.class,
            FamilyResource.class,
            LodgingResource.class, MailResource.class,
            MediaResource.class, OrgWaiversResource.class,
            PasskeyResource.class, PaymentsResource.class, PeopleResource.class, PrivilegesResource.class,
            PushResource.class,
            RegistrationsResource.class, StorefrontResource.class, StoreResource.class,
            SesWebhookResource.class, StripeWebhookResource.class, TodosResource.class,
            TransactionsResource.class, TripsResource.class, TripWaiversResource.class);

    @Test
    public void theAuditTrailIsReadOnlyAndMustStayThatWay() {
        // The point of the trail is that it cannot be rewritten. AuditCommands -- the WRITER -- is deliberately
        // not exposed anywhere, and records are append-only in IAM as well as in code. A POST/PUT/DELETE here
        // would let a client assert history, which is precisely the thing being defended against.
        final List<String> writes = Arrays.stream(AuditResource.class.getDeclaredMethods())
                .filter(ApiSurfaceTest::isWrite)
                .map(Method::getName)
                .toList();

        Assert.assertEquals(writes, List.of(),
                "AuditResource must expose no write methods; found: " + writes);
    }

    @Test
    public void everyResourceIsRegisteredWithTheApplication() {
        // TripApiApplication.getClasses() is an explicit set with no package scanning, so an unregistered
        // resource does not fail loudly -- it 404s, with nothing in the log to explain why.
        final Set<Class<?>> registered = new TripApiApplication().getClasses();

        for (final Class<?> resource : RESOURCES) {
            Assert.assertTrue(registered.contains(resource),
                    resource.getSimpleName() + " is missing from TripApiApplication.getClasses(); it will 404.");
        }
    }

    @Test
    public void everyResourceRequiresASessionUnlessItIsTheOneThatCannot() {
        // A resource with no @TripApi is not a broken resource, it is an OPEN one -- the auth filter is
        // name-bound, so forgetting the annotation silently serves everybody. The two auth resources are the
        // deliberate exceptions, because ways IN have to work without a session; they bind per-method instead.
        for (final Class<?> resource : RESOURCES) {
            if (resource == AuthResource.class || resource == PasskeyResource.class
                    || resource == StripeWebhookResource.class || resource == DiscoverResource.class
                    || resource == StorefrontResource.class || resource == SesWebhookResource.class) {
                // The webhook's caller is Stripe's server: no session exists; its authority is the HMAC
                // signature over the body, verified against the config's stored secret (see the class).
                // Discover is open ON PURPOSE (medjugorje#155): it answers callers with no account, with a
                // public shape only; theDiscoverResourceIsOpenAndReadOnly pins what "open" may mean there.
                // The storefront is open on purpose too (docs/store.md): one organization's public catalog,
                // GET only, in allow-list shapes (docs/discover-tenancy-review.md, "Storefront").
                // The SES webhook's caller is SNS: its authority is SNS's signature and the pinned topic
                // (docs/mail-problems.md), and all it may do is record that an address cannot take mail.
                continue;
            }
            Assert.assertNotNull(resource.getAnnotation(TripApi.class),
                    resource.getSimpleName() + " is not @TripApi, so it serves unauthenticated callers.");
        }
    }

    @Test
    public void theWebhookResourceHasExactlyOneOpenPostAndNothingElse() {
        final List<String> endpoints = Arrays.stream(StripeWebhookResource.class.getDeclaredMethods())
                .filter(method -> method.getAnnotation(Path.class) != null)
                .map(Method::getName)
                .sorted()
                .toList();
        Assert.assertEquals(endpoints, List.of("receive"), "the webhook resource must stay a single POST");
        Assert.assertNotNull(StripeWebhookResource.class.getDeclaredMethods()[0]);
        Assert.assertNull(StripeWebhookResource.class.getAnnotation(TripApi.class));
    }

    /** The SES webhook is one POST at its class path, and nothing on it is bound to the auth filter. */
    @Test
    public void theSesWebhookIsOneOpenPost() {
        final List<Method> endpoints = Arrays.stream(SesWebhookResource.class.getDeclaredMethods())
                .filter(method -> method.getAnnotation(POST.class) != null
                        || method.getAnnotation(GET.class) != null
                        || method.getAnnotation(Path.class) != null)
                .toList();
        Assert.assertEquals(endpoints.size(), 1, "the SES webhook must stay a single POST");
        Assert.assertNotNull(endpoints.getFirst().getAnnotation(POST.class));
        Assert.assertNull(SesWebhookResource.class.getAnnotation(TripApi.class));
        Assert.assertEquals(SesWebhookResource.class.getAnnotation(Path.class).value(), "webhooks/ses");
    }

    /**
     * The one resource that answers anyone across organizations may only ever READ: every endpoint is a GET, no
     * method anywhere on it is bound to the auth filter (a half-open resource would be a puzzle), and its root is
     * the path the session filters stand aside for ({@code web/SessionlessPaths}).
     */
    @Test
    public void theDiscoverResourceIsOpenAndReadOnly() {
        Assert.assertNull(DiscoverResource.class.getAnnotation(TripApi.class));
        Assert.assertEquals(DiscoverResource.class.getAnnotation(Path.class).value(), "discover/trips");
        final List<Method> endpoints = Arrays.stream(DiscoverResource.class.getDeclaredMethods())
                .filter(method -> method.getAnnotation(GET.class) != null || isWrite(method)
                        || method.getAnnotation(Path.class) != null)
                .toList();
        Assert.assertEquals(endpoints.stream().map(Method::getName).sorted().toList(),
                List.of("get", "list", "photos"));
        for (final Method endpoint : endpoints) {
            Assert.assertNotNull(endpoint.getAnnotation(GET.class),
                    endpoint.getName() + " must be a GET");
            Assert.assertFalse(isWrite(endpoint), endpoint.getName() + " must not write");
            Assert.assertNull(endpoint.getAnnotation(TripApi.class), endpoint.getName() + " must stay open");
        }
    }

    @Test
    public void authResourceBindsAuthPerMethodSoOnlyLoginIsOpen() {
        final List<String> unbound = Arrays.stream(AuthResource.class.getDeclaredMethods())
                .filter(method -> method.getAnnotation(Path.class) != null)
                .filter(method -> method.getAnnotation(TripApi.class) == null)
                .map(Method::getName)
                .sorted()
                .toList();

        // logout is intentionally open: signing out when already signed out is a success, not a 401. The two
        // code endpoints are the email-code login -- like login, they only make sense WITHOUT a session. The
        // three token endpoints are the bearer flows (docs/api-tokens.md): ways in, and deliberately
        // SESSIONLESS -- their authority is credentials or the token in the body, never a session. lookup and
        // register are the native app's sign-in-or-sign-up step, open for the same reason the website's
        // "Login or Signup" page is.
        Assert.assertEquals(unbound,
                List.of("login", "logout", "lookup", "refreshToken", "register", "requestCode", "revokeToken",
                        "token", "verifyCode"),
                "Unexpected open endpoints on AuthResource.");
    }

    @Test
    public void passkeyResourceBindsAuthPerMethodSoOnlyItsLoginIsOpen() {
        final List<String> unbound = Arrays.stream(PasskeyResource.class.getDeclaredMethods())
                .filter(method -> method.getAnnotation(Path.class) != null)
                .filter(method -> method.getAnnotation(TripApi.class) == null)
                .map(Method::getName)
                .sorted()
                .toList();

        // The assertion ceremony IS a login: it must work sessionless, exactly like auth/login. Everything
        // else (registration, listing, deletion) requires the session.
        Assert.assertEquals(unbound, List.of("loginFinish", "loginStart"),
                "Unexpected open endpoints on PasskeyResource.");
    }

    @Test
    public void theChatsAlbumSourcesAreReadsOnTheChannelPath() {
        // They live on ChatResource, not in a resource of their own: a root at chat/channels/{channelId}/... would
        // overlap ChatResource's own template. And they only read: a pick is attached by the send, which checks it
        // again (AlbumPhotoSource.offered), so nothing here may ever write.
        // Every method under the path, whatever its verb, so an added write reaches the assertion.
        final List<String> albumRoutes = Arrays.stream(ChatResource.class.getDeclaredMethods())
                .filter(method -> method.getAnnotation(Path.class) != null)
                .filter(method -> method.getAnnotation(Path.class).value().startsWith("album-sources"))
                .map(method -> (method.getAnnotation(GET.class) != null && !isWrite(method) ? "GET " : "other ")
                        + method.getAnnotation(Path.class).value())
                .sorted()
                .toList();
        Assert.assertEquals(albumRoutes, List.of("GET album-sources", "GET album-sources/{albumTripId}/photos"));
    }

    @Test
    public void noTwoResourcesClaimTheSamePath() {
        // ChatAdminResource sits at the literal chat/my-channels precisely so it cannot overlap ChatResource's
        // chat/channels/{channelId}. An exact duplicate would make which one answers a matter of precedence.
        final List<String> paths = RESOURCES.stream()
                .map(resource -> resource.getAnnotation(Path.class).value())
                .toList();

        Assert.assertEquals(paths.size(), Set.copyOf(paths).size(),
                "Two resources declare the same @Path: " + paths);
    }

    private static boolean isWrite(final Method method) {
        return method.getAnnotation(POST.class) != null
                || method.getAnnotation(PUT.class) != null
                || method.getAnnotation(PATCH.class) != null
                || method.getAnnotation(DELETE.class) != null;
    }
}

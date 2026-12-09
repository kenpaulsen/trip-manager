package org.paulsens.trip.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.mockito.Mockito;
import org.paulsens.trip.web.SessionlessPaths;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The store's two resources pinned BY DECLARATION, as {@code ApiSurfaceTest} pins Discover: what "open" may mean
 * on the anonymous storefront, and that the signed-in store API is not open at all. Reflection, because no call to
 * an endpoint can show that a verb or a route does not exist.
 *
 * <p>The storefront answers anyone on the internet, so every line here is a way it could quietly become more than
 * a read of one organization's public catalog: a second verb, a route with no organization in it (a list of
 * stores), an auth binding on one method (a half-open resource), a parameter that reads a cookie.
 */
public class StorefrontSurfaceTest {

    /** Every JAX-RS verb annotation on a method: anything meta-annotated {@code @HttpMethod}, future ones too. */
    private static List<String> verbsOf(final Method method) {
        return Arrays.stream(method.getAnnotations())
                .map(Annotation::annotationType)
                .filter(type -> type.getAnnotation(HttpMethod.class) != null)
                .map(type -> type.getAnnotation(HttpMethod.class).value())
                .sorted()
                .toList();
    }

    /** Everything on the class that is routed: it carries a verb or a path. */
    private static List<Method> endpointsOf(final Class<?> resource) {
        return Arrays.stream(resource.getDeclaredMethods())
                .filter(method -> !verbsOf(method).isEmpty() || method.getAnnotation(Path.class) != null)
                .toList();
    }

    @Test
    public void theStorefrontIsOpenOnPurposeAndEveryEndpointIsAGetOfOneOrganization() {
        Assert.assertNull(StorefrontResource.class.getAnnotation(TripApi.class),
                "it must answer callers with no account");
        Assert.assertEquals(StorefrontResource.class.getAnnotation(Path.class).value(), "storefront");
        final List<Method> endpoints = endpointsOf(StorefrontResource.class);

        Assert.assertEquals(endpoints.stream().map(Method::getName).sorted().toList(),
                List.of("product", "quote", "storefront"), "a new endpoint needs the tenancy review first");
        for (final Method endpoint : endpoints) {
            Assert.assertEquals(verbsOf(endpoint), List.of("GET"), endpoint.getName() + " must be a GET and no more");
            Assert.assertNull(endpoint.getAnnotation(TripApi.class), endpoint.getName() + ": never half-open");
            Assert.assertNull(endpoint.getAnnotation(Consumes.class), endpoint.getName() + " takes no body");
            final String path = endpoint.getAnnotation(Path.class).value();
            Assert.assertTrue(path.equals("{orgId}") || path.startsWith("{orgId}/"),
                    endpoint.getName() + " must name ONE organization first; nothing here lists stores: " + path);
            Assert.assertEquals(List.of(endpoint.getAnnotation(Produces.class).value()),
                    List.of(ApiMediaTypes.STORE_V1, MediaType.APPLICATION_JSON));
            for (final Annotation[] parameter : endpoint.getParameterAnnotations()) {
                Assert.assertTrue(Arrays.stream(parameter).noneMatch(note -> note instanceof CookieParam
                        || note instanceof HeaderParam), endpoint.getName() + " reads no cookie and no header");
            }
            Assert.assertTrue(Arrays.stream(endpoint.getParameterTypes()).allMatch(String.class::equals),
                    endpoint.getName() + " takes text only: no session, no request, no body");
        }
    }

    @Test
    public void theStorefrontHasNoOtherPublicMethodThatCouldBeRouted() {
        final List<String> open = Arrays.stream(StorefrontResource.class.getDeclaredMethods())
                .filter(method -> Modifier.isPublic(method.getModifiers()))
                .map(Method::getName)
                .sorted()
                .toList();

        Assert.assertEquals(open, List.of("product", "quote", "storefront"));
    }

    /**
     * The source itself: the class may never ask who is calling. A read that starts to depend on the caller
     * would make the answer personal while it is stamped {@code Cache-Control: public}.
     */
    @Test
    public void theStorefrontSourceNeverAsksForTheCallerOrASession() throws IOException {
        final String source = Files.readString(Paths.get("src", "main", "java", "org", "paulsens", "trip",
                "api", "StorefrontResource.java"), StandardCharsets.UTF_8);
        final String code = source.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");

        for (final String forbidden : List.of("personId()", "caller()", "privileges()", "actor()", "isSiteAdmin()",
                "getSession", "getCookies", "Cookie", "principal()", "Caller.of", "Caller.bound", "Caller.current",
                "access.viewer(", "canManage", "quoteOf(", "getStoreOrder", "queryStoreOrders",
                "getStoreOrdersOfBuyer", "getOrganizations(")) {
            Assert.assertFalse(code.contains(forbidden), "StorefrontResource must not use " + forbidden);
        }
        Assert.assertTrue(code.contains("Viewer.anonymous()"), "every read is as the anonymous viewer");
        Assert.assertTrue(code.contains("SessionlessPaths.matches(request)"));
    }

    @Test
    public void theStorefrontPathIsSessionlessAndTheSignedInStorePathIsNot() {
        Assert.assertTrue(SessionlessPaths.matches(requestFor("/api/storefront")));
        Assert.assertTrue(SessionlessPaths.matches(requestFor("/api/storefront/some-org/quote")));
        Assert.assertTrue(SessionlessPaths.matches(requestFor("/api/storefront;jsessionid=x/some-org")));
        Assert.assertFalse(SessionlessPaths.matches(requestFor("/api/store")), "the signed-in API keeps its session");
        Assert.assertFalse(SessionlessPaths.matches(requestFor("/api/store/some-org/checkout")));
        Assert.assertFalse(SessionlessPaths.matches(requestFor("/api/store/orders")));
        Assert.assertFalse(SessionlessPaths.matches(requestFor("/api/storefronts/some-org")));
        Assert.assertFalse(SessionlessPaths.matches(requestFor("/store/index.jsf")));
    }

    private static HttpServletRequest requestFor(final String uri) {
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getRequestURI()).thenReturn(uri);
        Mockito.when(request.getContextPath()).thenReturn("");
        return request;
    }

    @Test
    public void bothStoreResourcesAreRegisteredAndAnswerTheStoreMediaType() {
        final Set<Class<?>> registered = new TripApiApplication().getClasses();

        Assert.assertTrue(registered.contains(StorefrontResource.class));
        Assert.assertTrue(registered.contains(StoreResource.class));
        Assert.assertTrue(registered.contains(ContentLanguageFilter.class), "every answer says its language");
        Assert.assertEquals(new StorefrontResource().versionedType(), ApiMediaTypes.STORE_V1);
        Assert.assertEquals(new StoreResource().versionedType(), ApiMediaTypes.STORE_V1);
        Assert.assertEquals(ApiMediaTypes.STORE_V1, "application/vnd.trip.store.v1+json");
    }

    /**
     * The signed-in store API is bound to the auth filter as a WHOLE (the class), so a method added to it cannot
     * be left open by forgetting an annotation; and its one write, the checkout that starts a payment, takes the
     * same-origin header every mutation of this API requires.
     */
    @Test
    public void theSignedInStoreResourceIsBoundToTheAuthFilterAndItsWriteTakesTheSameOriginHeader() {
        Assert.assertNotNull(StoreResource.class.getAnnotation(TripApi.class));
        Assert.assertEquals(StoreResource.class.getAnnotation(Path.class).value(), "store");
        final List<Method> endpoints = endpointsOf(StoreResource.class);

        Assert.assertEquals(endpoints.stream().map(endpoint -> verbsOf(endpoint) + " "
                + endpoint.getAnnotation(Path.class).value()).sorted().toList(),
                List.of("[GET] orders", "[GET] orders/{orgId}/{orderId}", "[POST] {orgId}/checkout",
                        "[POST] {orgId}/quote"));
        for (final Method endpoint : endpoints) {
            final boolean takesTheHeader = Arrays.stream(endpoint.getParameterAnnotations())
                    .flatMap(Arrays::stream)
                    .anyMatch(note -> note instanceof HeaderParam header
                            && BaseResource.CSRF_HEADER.equals(header.value()));
            // The quote is a POST that only READS (a cart in a body), like the payments API's quote.
            Assert.assertEquals(takesTheHeader, "checkout".equals(endpoint.getName()), endpoint.getName());
            Assert.assertTrue(Arrays.stream(endpoint.getParameterTypes()).noneMatch(type -> type == HttpSession.class
                    || type == HttpServletRequest.class), endpoint.getName());
        }
    }
}

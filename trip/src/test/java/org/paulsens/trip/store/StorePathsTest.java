package org.paulsens.trip.store;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The store pages' addresses: every one names its organization, every value is URL-encoded, and nothing a caller
 * hands in can change the page an address leads to.
 */
public class StorePathsTest {

    private static final String ORG = "5f0c2a4e-9d31-4a8e-8f34-6d2f19c7b0a1";
    private static final String PRODUCT = "PRDHDY0001";
    private static final String VARIANT = "VHDY000002";
    /** Values that would leave the site, add a parameter, start a fragment or split a header if written raw. */
    private static final List<String> HOSTILE = List.of("//evil.example/x", "https://evil.example", "a&org=other",
            "a?b=c", "a#frag", "a b+c", "\r\nSet-Cookie: x=1", "\\\\evil.example", "../../admin/x.jsf", "%2F%2Fevil",
            "\"><script>", "café", "a=b;c", "@evil.example");

    @Test
    public void everyStorePageNamesItsOrganization() {
        assertEquals(StorePaths.index(ORG), "/store/index.jsf?org=" + ORG);
        assertEquals(StorePaths.category(ORG, "Trip gear"), "/store/index.jsf?org=" + ORG + "&cat=Trip+gear");
        assertEquals(StorePaths.category(ORG, null), StorePaths.index(ORG));
        assertEquals(StorePaths.category(ORG, "  "), StorePaths.index(ORG), "a blank category is the whole store");
        assertEquals(StorePaths.product(ORG, PRODUCT), "/store/product.jsf?org=" + ORG + "&id=" + PRODUCT);
        assertEquals(StorePaths.variant(ORG, PRODUCT, VARIANT),
                "/store/product.jsf?org=" + ORG + "&id=" + PRODUCT + "&v=" + VARIANT);
        assertEquals(StorePaths.sheet(ORG, PRODUCT), "/store/product.jsf?org=" + ORG + "&id=" + PRODUCT + "&sheet=1");
        assertEquals(StorePaths.cart(ORG), "/store/cart.jsf?org=" + ORG);
        assertEquals(StorePaths.checkout(ORG), "/store/checkout.jsf?org=" + ORG);
        assertEquals(StorePaths.orders(ORG), "/store/orders.jsf?org=" + ORG);
        assertEquals(StorePaths.order(ORG, "20261209033007-pay-123"),
                "/store/order.jsf?org=" + ORG + "&order=20261209033007-pay-123");
        assertEquals(StorePaths.policy(ORG), "/store/policy.jsf?org=" + ORG);
    }

    /** The staff pages are the organization hub's, which reads {@code orgId}. */
    @Test
    public void theStaffPagesNameTheirOrganizationAsTheHubDoes() {
        assertEquals(StorePaths.admin(ORG, "orders"), "/admin/orgStore.jsf?orgId=" + ORG + "&tab=orders");
        assertEquals(StorePaths.admin(ORG, null), "/admin/orgStore.jsf?orgId=" + ORG);
        assertEquals(StorePaths.admin(ORG, " "), "/admin/orgStore.jsf?orgId=" + ORG);
        assertEquals(StorePaths.adminProduct(ORG, PRODUCT),
                "/admin/orgStoreProduct.jsf?orgId=" + ORG + "&id=" + PRODUCT);
        assertEquals(StorePaths.adminProduct(ORG, null), "/admin/orgStoreProduct.jsf?orgId=" + ORG);
        assertEquals(StorePaths.adminProduct(ORG, ""), "/admin/orgStoreProduct.jsf?orgId=" + ORG,
                "a blank product id opens a new product");
    }

    @Test
    public void aMissingOrganizationIsAnEmptyValueNeverTheWordNull() {
        for (final String path : everyPath(null, null)) {
            assertFalse(path.contains("null"), path);
            assertTrue(path.matches("/(store|admin)/[A-Za-z]+\\.jsf\\?org(Id)?=(&.*)?"), path);
        }
    }

    /**
     * Whatever is handed in as an organization or an id comes back out as one parameter's VALUE: the path stays
     * one of the store's own pages, no parameter is added or renamed, and no raw character is left that could end
     * the query, start a fragment or break out of an attribute or a header.
     */
    @Test
    public void noValueCanSteerAnAddressOffItsPage() {
        for (final String hostile : HOSTILE) {
            assertSteered(StorePaths.index(hostile), StorePaths.INDEX, Map.of("org", hostile));
            assertSteered(StorePaths.category(ORG, hostile), StorePaths.INDEX, params("org", ORG, "cat", hostile));
            assertSteered(StorePaths.product(hostile, hostile), StorePaths.PRODUCT,
                    params("org", hostile, "id", hostile));
            assertSteered(StorePaths.variant(ORG, hostile, hostile), StorePaths.PRODUCT,
                    params("org", ORG, "id", hostile, "v", hostile));
            assertSteered(StorePaths.sheet(hostile, hostile), StorePaths.PRODUCT,
                    params("org", hostile, "id", hostile, "sheet", "1"));
            assertSteered(StorePaths.cart(hostile), StorePaths.CART, Map.of("org", hostile));
            assertSteered(StorePaths.checkout(hostile), StorePaths.CHECKOUT, Map.of("org", hostile));
            assertSteered(StorePaths.orders(hostile), StorePaths.ORDERS, Map.of("org", hostile));
            assertSteered(StorePaths.order(hostile, hostile), StorePaths.ORDER,
                    params("org", hostile, "order", hostile));
            assertSteered(StorePaths.policy(hostile), StorePaths.POLICY, Map.of("org", hostile));
            assertSteered(StorePaths.admin(hostile, hostile), StorePaths.ADMIN,
                    params("orgId", hostile, "tab", hostile));
            assertSteered(StorePaths.adminProduct(hostile, hostile), StorePaths.ADMIN_PRODUCT,
                    params("orgId", hostile, "id", hostile));
        }
    }

    private static List<String> everyPath(final String orgId, final String id) {
        return List.of(StorePaths.index(orgId), StorePaths.category(orgId, id), StorePaths.product(orgId, id),
                StorePaths.variant(orgId, id, id), StorePaths.sheet(orgId, id), StorePaths.cart(orgId),
                StorePaths.checkout(orgId), StorePaths.orders(orgId), StorePaths.order(orgId, id),
                StorePaths.policy(orgId), StorePaths.admin(orgId, id), StorePaths.adminProduct(orgId, id));
    }

    private static void assertSteered(final String address, final String page, final Map<String, String> expected) {
        assertTrue(address.startsWith(page + "?"), address);
        assertTrue(address.matches("[A-Za-z0-9/.?=&%+*_-]+"), "only characters safe in a link: " + address);
        final URI uri = URI.create(address);
        assertNull(uri.getScheme(), address);
        assertNull(uri.getHost(), address);
        assertNull(uri.getFragment(), address);
        assertEquals(uri.getPath(), page, address);
        assertEquals(queryOf(address.substring(page.length() + 1)), expected, address);
    }

    /** The query's parameters in order, decoded as a servlet container decodes them. */
    private static Map<String, String> queryOf(final String query) {
        final Map<String, String> params = new LinkedHashMap<>();
        for (final String pair : query.split("&")) {
            final int equals = pair.indexOf('=');
            assertNull(params.put(pair.substring(0, equals),
                    URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8)), "named twice: " + query);
        }
        return params;
    }

    private static Map<String, String> params(final String... namesAndValues) {
        final Map<String, String> params = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            params.put(namesAndValues[i], namesAndValues[i + 1]);
        }
        return params;
    }
}

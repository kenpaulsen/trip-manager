package org.paulsens.trip.store;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * The addresses of the store's pages, context-relative, in one place: the menu row, the page links, the ledger's
 * order link and the confirmation mail all build them here, so a renamed page is one edit.
 *
 * <p>Every address names its organization ({@code org=}), on every host. A store page is ONE organization's:
 * on an organization's own site the parameter is ignored (the site decides, {@code StoreAccess.orgIdFor}); on
 * any other host it is what says whose store this is. Naming it always means a link never has to know which
 * kind of host it is drawn on.
 */
public final class StorePaths {

    public static final String INDEX = "/store/index.jsf";
    public static final String PRODUCT = "/store/product.jsf";
    public static final String CART = "/store/cart.jsf";
    public static final String CHECKOUT = "/store/checkout.jsf";
    public static final String ORDERS = "/store/orders.jsf";
    public static final String ORDER = "/store/order.jsf";
    public static final String POLICY = "/store/policy.jsf";
    public static final String ADMIN = "/admin/orgStore.jsf";
    public static final String ADMIN_PRODUCT = "/admin/orgStoreProduct.jsf";

    private StorePaths() {
    }

    public static String index(final String orgId) {
        return INDEX + "?org=" + enc(orgId);
    }

    /** The storefront narrowed to one category; a blank category is the whole storefront. */
    public static String category(final String orgId, final String category) {
        return category == null || category.isBlank() ? index(orgId) : index(orgId) + "&cat=" + enc(category);
    }

    public static String product(final String orgId, final String productId) {
        return PRODUCT + "?org=" + enc(orgId) + "&id=" + enc(productId);
    }

    /** A product's page with one variant chosen. */
    public static String variant(final String orgId, final String productId, final String variantId) {
        return product(orgId, productId) + "&v=" + enc(variantId);
    }

    /** A product's page opened on its order sheet: the grid of quantities by size and color for a group order. */
    public static String sheet(final String orgId, final String productId) {
        return product(orgId, productId) + "&sheet=1";
    }

    public static String cart(final String orgId) {
        return CART + "?org=" + enc(orgId);
    }

    public static String checkout(final String orgId) {
        return CHECKOUT + "?org=" + enc(orgId);
    }

    public static String orders(final String orgId) {
        return ORDERS + "?org=" + enc(orgId);
    }

    public static String order(final String orgId, final String orderId) {
        return ORDER + "?org=" + enc(orgId) + "&order=" + enc(orderId);
    }

    public static String policy(final String orgId) {
        return POLICY + "?org=" + enc(orgId);
    }

    /** The staff area on one of its tabs ({@code products}, {@code orders}, {@code reports}, {@code settings}). */
    public static String admin(final String orgId, final String tab) {
        return ADMIN + "?orgId=" + enc(orgId) + (tab == null || tab.isBlank() ? "" : "&tab=" + enc(tab));
    }

    /** The product editor; a blank product id opens a new product. */
    public static String adminProduct(final String orgId, final String productId) {
        return ADMIN_PRODUCT + "?orgId=" + enc(orgId)
                + (productId == null || productId.isBlank() ? "" : "&id=" + enc(productId));
    }

    private static String enc(final String value) {
        return value == null ? "" : URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}

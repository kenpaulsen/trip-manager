package org.paulsens.trip.site;

import org.paulsens.trip.model.Organization;
import org.paulsens.trip.util.Util;

/**
 * The one organization whose own site answers on a host the shared sites answer on: named by its subdomain in the
 * deployment's data ({@code WEB-INF/legacy-pages.json}, read once at start by {@code web.LegacyPageFilter}), never
 * by a setting an administrator of settings could change. A deployment that names none has none, and nothing here
 * ever answers yes.
 *
 * <p>Four rules ask it, and nothing else may: that organization alone may take a shared sending domain as its
 * custom domain ({@link CustomDomains#closedTo}); its custom domain owns none of that domain's mailboxes
 * ({@code action.OrgSendingAddress.isContactSendable}); its host renders the hand-written addresses the data
 * lists for it, one by one ({@code web.LegacyPages}); and its host sends a link to a trip partner's trip on to
 * that partner's own site ({@code web.OldTripLinks}). Everything else about it is an ordinary organization's. The
 * mailbox rule is asked of the domain as well (a custom domain on the shared list owns no mailbox, whoever holds
 * it), so it holds with no organization named here, and asked of this class so that it holds with the shared list
 * emptied.
 *
 * <p>Only a site administrator assigns a subdomain, so the name in the data designates nobody until a site
 * administrator gives an organization that subdomain. The product's own organization can never be the one.
 */
public final class SharedSiteOrg {

    private static volatile String slug;

    private SharedSiteOrg() {
    }

    /**
     * Makes {@code named} the subdomain of that organization; null or blank for none.
     *
     * @throws IllegalArgumentException for the product's own subdomain
     */
    public static void install(final String named) {
        final String wanted = Util.trimToNull(named);
        if (Organization.PLATFORM_SLUG.equals(wanted)) {
            throw new IllegalArgumentException("the product's own organization cannot be the shared site's");
        }
        slug = wanted;
    }

    /** The subdomain named, or null for none. */
    public static String slug() {
        return slug;
    }

    /** Whether {@code org} is that organization: it holds the subdomain named. */
    public static boolean is(final Organization org) {
        final String named = slug;
        return named != null && org != null && named.equals(org.getSlug());
    }

    /** Whether {@code site} is that organization's own site, on its subdomain or its custom domain. */
    public static boolean isSiteOf(final SiteContext site) {
        final String named = slug;
        return named != null && site != null && site.isOrg() && named.equals(site.slug());
    }
}

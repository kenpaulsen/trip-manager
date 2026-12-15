package org.paulsens.trip.site;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.SettingDef;
import org.paulsens.trip.model.Trip;

/**
 * The public base URL that links ABOUT an organization should carry -- in registration and chat email, in
 * an org invite -- derived, never stored: an org with a subdomain site is addressed at
 * {@code https://{slug}.{org-site base domain}}, and every other org at the site-wide setting the caller
 * names ({@code reg.mail.baseUrl}, {@code chat.mail.baseUrl}). An org with a tier-2 custom domain is addressed
 * there instead ({@code https://{customDomain}}): it is the site's canonical name, and the subdomain keeps
 * serving the same site for links already sent. The stored setting is thus the shared-site rung only. The one
 * exception is a link the native apps must open ({@link #appLinkBaseUrl}), which stays on the subdomain.
 *
 * <p>Every entry point takes the organization (or the entity it hangs off) EXPLICITLY. The senders that need
 * these run under the system request context -- the digest scheduler, notification fan-out -- where no host
 * is bound, and a mail link must name the site the recipient uses, not the site the sender happened to be
 * on. The production shape is answered even on a laptop: mail is not sent in local mode, and an admin-page
 * link is a different concern ({@code SiteCommands.orgSiteUrl} answers {@code *.localhost} there).
 */
@Slf4j
public final class SiteUrls {

    private SiteUrls() {
    }

    /**
     * The base URL (no trailing slash) for links about {@code org}: its own site when it has one (its custom
     * domain, else its subdomain), else the value of {@code siteSetting}. A null org is the site rung.
     */
    public static String baseUrl(final Organization org, final SettingDef siteSetting, final ConfigCommands config) {
        final String slug = (org == null) ? null : org.getSlug();
        if (slug != null && !slug.isBlank()) {
            return orgSiteUrl(org, config);
        }
        return withoutTrailingSlash(config.getString(siteSetting));
    }

    /** {@link #baseUrl} for an org id (blank = site rung); an unreadable org row degrades to the site rung. */
    public static String baseUrlForOrgId(final String orgId, final SettingDef siteSetting,
            final ConfigCommands config) {
        return baseUrlForOrgId(orgId, siteSetting, config, id -> DAO.getInstance().getOrganization(id, Cached.YES));
    }

    /** {@link #baseUrlForOrgId(String, SettingDef, ConfigCommands)} against an explicit lookup (the testable half). */
    static String baseUrlForOrgId(final String orgId, final SettingDef siteSetting, final ConfigCommands config,
            final Function<Organization.Id, Optional<Organization>> lookup) {
        return baseUrl(orgOf(orgId, lookup), siteSetting, config);
    }

    /** {@link #baseUrl} for the organization owning {@code trip} (null or org-less trip = site rung). */
    public static String baseUrlForTrip(final Trip trip, final SettingDef siteSetting, final ConfigCommands config) {
        return baseUrlForOrgId(trip == null ? null : trip.getOrgId(), siteSetting, config);
    }

    /**
     * The base URL for a link the native apps must open rather than the browser (a chat invite,
     * {@code docs/chat-invites.md}): {@link #baseUrl}, except that an org with a subdomain is addressed THERE even
     * when it has a custom domain. The apps claim {@code *.unitetrip.com} and the shared hosts, and a customer's
     * own domain is added online with no app release, so a link on it would open the browser.
     */
    public static String appLinkBaseUrl(final Organization org, final SettingDef siteSetting,
            final ConfigCommands config) {
        final String slug = (org == null) ? null : org.getSlug();
        if (slug != null && !slug.isBlank()) {
            return orgSiteUrl(slug, config);
        }
        return withoutTrailingSlash(config.getString(siteSetting));
    }

    /** {@link #appLinkBaseUrl} for the organization owning {@code trip} (null or org-less trip = site rung). */
    public static String appLinkBaseUrlForTrip(final Trip trip, final SettingDef siteSetting,
            final ConfigCommands config) {
        final String orgId = (trip == null) ? null : trip.getOrgId();
        return appLinkBaseUrl(orgOf(orgId, id -> DAO.getInstance().getOrganization(id, Cached.YES)), siteSetting,
                config);
    }

    /** A trip's embedded page, site-relative and followed by the trip's id (docs/conference.md "The embed"). */
    public static final String TRIP_PAGE_PATH = "/trip/tripPage.jsf?trip=";

    /**
     * The address of a trip's embedded page as an API response carries it ({@code TripDto.detailsUrl}, Discover's
     * {@code detailsUrl}): on the site of the ORGANIZATION that owns the trip ({@link #baseUrlForTrip} over the
     * link-base setting), never on the host the API was called on, where the page may not be served at all
     * (2026-11-08). In local mode the link-base setting names the production site, so the path is handed to
     * {@code onRequestHost} instead: a resource makes it absolute on its request, a caller with no request passes
     * the identity and finishes it later. The ONE spelling of the rule, so the signed-in trip and its Discover
     * card can never open different pages.
     */
    public static String tripPageUrl(final Trip trip, final boolean local, final UnaryOperator<String> onRequestHost,
            final ConfigCommands config) {
        return pageUrlForTrip(trip, TRIP_PAGE_PATH + trip.getId(), local, onRequestHost, config);
    }

    /**
     * Any page about {@code trip} (a context-relative {@code path}) as an absolute URL a native client can open: on
     * the trip's owning organization's site ({@link #baseUrlForTrip} with the registration-mail base), or on the
     * request's own host in local mode, where that setting names the production site. {@link #tripPageUrl}'s rule
     * for every other page the API hands out (the How to pay page).
     */
    public static String pageUrlForTrip(final Trip trip, final String path, final boolean local,
            final UnaryOperator<String> onRequestHost, final ConfigCommands config) {
        return pageUrlForOrgId(trip == null ? null : trip.getOrgId(), path, local, onRequestHost, config);
    }

    /**
     * {@link #pageUrlForTrip} for a page about an organization's thing with no trip of its own (a payment's staff
     * lookup, which a store order's payment also has): on that organization's site, or on the request's host locally.
     */
    public static String pageUrlForOrgId(final String orgId, final String path, final boolean local,
            final UnaryOperator<String> onRequestHost, final ConfigCommands config) {
        return local ? onRequestHost.apply(path)
                : baseUrlForOrgId(orgId, KnownSettings.REG_MAIL_BASE_URL, config) + path;
    }

    /**
     * A ticket's page (docs/checkin.md): what its QR encodes and every email links. On the trip's org's own site
     * when it has a subdomain, else the registration-mail base URL. Blank without a trip or a code.
     */
    public static String ticketUrl(final Trip trip, final String code, final ConfigCommands config) {
        if (trip == null || code == null || code.isBlank()) {
            return "";
        }
        return baseUrlForTrip(trip, KnownSettings.REG_MAIL_BASE_URL, config) + "/trip/ticket.jsf?trip=" + trip.getId()
                + "&t=" + code;
    }

    /**
     * The PNG of a ticket's QR ({@code web/TicketQrServlet}), on the same base as {@link #ticketUrl}: the image the
     * confirmation and approval emails embed, since mail clients render no inline SVG. Blank without a trip or a
     * code.
     */
    public static String ticketQrUrl(final Trip trip, final String code, final ConfigCommands config) {
        if (trip == null || code == null || code.isBlank()) {
            return "";
        }
        return baseUrlForTrip(trip, KnownSettings.REG_MAIL_BASE_URL, config) + "/ticket-qr?trip=" + trip.getId()
                + "&t=" + code;
    }

    /**
     * {@code https://{slug}.{base}} -- the production address of an org's site. The base domain falls back
     * to its compiled default when the setting cannot be read (a mocked config in a sender's test, an
     * outage): a mail link with a null host is worse than one on the shipped domain.
     */
    public static String orgSiteUrl(final String slug, final ConfigCommands config) {
        String base = config.getString(KnownSettings.SITE_ORGSITES_BASE_DOMAIN);
        if (base == null || base.isBlank()) {
            base = KnownSettings.SITE_ORGSITES_BASE_DOMAIN.getDefaultValue();
        }
        return "https://" + slug.trim().toLowerCase(Locale.ROOT) + "." + base.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * The production address of an org's site: {@code https://{customDomain}} when it has one (a custom domain
     * is served only alongside a slug), else {@link #orgSiteUrl(String, ConfigCommands) its subdomain}.
     */
    public static String orgSiteUrl(final Organization org, final ConfigCommands config) {
        final String domain = CustomDomains.normalize(org.getCustomDomain());
        return domain != null ? "https://" + domain : orgSiteUrl(org.getSlug(), config);
    }

    /** The host of a base URL ({@code acme.unitetrip.com} from {@code https://acme.unitetrip.com}), for mail copy. */
    public static String hostOf(final String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "";
        }
        try {
            final String host = new URI(baseUrl.trim()).getHost();
            return host == null ? baseUrl.trim() : host;
        } catch (final URISyntaxException ex) {
            return baseUrl.trim();
        }
    }

    private static String withoutTrailingSlash(final String url) {
        if (url == null) {
            return "";
        }
        final String trimmed = url.trim();
        return trimmed.endsWith("/") ? trimmed.replaceAll("/+$", "") : trimmed;
    }

    private static Organization orgOf(final String orgId,
            final Function<Organization.Id, Optional<Organization>> lookup) {
        if (orgId == null || orgId.isBlank()) {
            return null;
        }
        try {
            return lookup.apply(Organization.Id.from(orgId.trim())).orElse(null);
        } catch (final RuntimeException ex) {
            log.warn("Unable to read organization {} for a site URL; using the site-wide address", orgId, ex);
            return null;
        }
    }
}

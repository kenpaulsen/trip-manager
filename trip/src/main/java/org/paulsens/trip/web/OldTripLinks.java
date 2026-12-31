package org.paulsens.trip.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.SiteCommands;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.ListingScope;
import org.paulsens.trip.site.SharedSiteOrg;
import org.paulsens.trip.site.SiteContext;

/**
 * Where a link to another organization's trip goes when it arrives on the host of the organization whose own site
 * answers on a shared host ({@link SharedSiteOrg}): links to trips were handed out on the shared hosts, and an
 * organization's own site serves no page about another organization's trip ({@code ListingScope.reaches}).
 *
 * <p>The answer is a redirect to the same page on the OWNER's site, and only when all of this holds: the request
 * is a GET for a page ({@code .jsf}) on that one organization's host; its {@code trip} parameter names a stored
 * trip of another organization; and that organization grants this one its trips as a trip partner
 * ({@link ListingScope#partnerShares}), which is its consent to being named on this site and requires a site of
 * its own to send anybody to. Everything else is left to the page, which answers as for a trip that does not
 * exist. So no other organization's host ever says whether an id is a trip, and this one says it only of an
 * organization that asked to be listed here.
 *
 * <p>The address carries the request's own path, the trip id, and the few parameters {@link #CARRIED} lists for
 * that page (a ticket's code, an invitation's token, a payment's return, a photo, whose itinerary, who joins),
 * each only when its value has the shape of what the application mints, and each exactly as sent. Nothing else of the
 * query goes along: never a sign-in return target ({@code to}), never a parameter the page is not listed with,
 * never a value of another shape. The patterns admit no character that could end a parameter or start another,
 * so a carried value cannot add one. Reads only the cached trip and organization rows; never touches the
 * session.
 */
@Slf4j
final class OldTripLinks {

    static final String TRIP_PARAM = "trip";
    private static final String PAGE_SUFFIX = ".jsf";
    /** An id as a link carries it (a trip, a person, a payment): letters, digits and hyphens. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9-]{1,64}");
    /** A ticket's code as printed or typed: base32 letters and digits, perhaps grouped by hyphens. */
    private static final Pattern TICKET = Pattern.compile("[A-Za-z0-9-]{1,40}");
    /** An invitation's selector and validator, or a processor's order reference: URL-safe characters only. */
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{1,64}(\\.[A-Za-z0-9_-]{1,64})?");
    /** The processor's "the payer canceled" mark. */
    private static final Pattern FLAG = Pattern.compile("true");
    /** An album photo's key: {@code chat/<trip>/<name>.<type>}, with no room for a dot segment. */
    private static final Pattern PHOTO =
            Pattern.compile("chat/[A-Za-z0-9-]{1,64}/[A-Za-z0-9_-]{1,80}\\.[A-Za-z0-9]{1,5}");

    private static final Map<String, Pattern> PAYMENT_RETURN =
            Map.of("payment", ID, "token", TOKEN, "cancelled", FLAG);
    /** The join page is also opened for somebody else ({@code id}: the person being registered, by their id). */
    private static final Map<String, Pattern> JOIN =
            Map.of("payment", ID, "token", TOKEN, "cancelled", FLAG, "id", ID);

    /**
     * What goes along besides the trip id, per page ({@code LegacyPages.canonical} address): the parameter and the
     * shape its value must have. A page not listed carries the trip id alone. The pay pages' {@code org} is left
     * out on purpose: it names the organization to pay, and on the owner's site that is the owner.
     */
    static final Map<String, Map<String, Pattern>> CARRIED = Map.of(
            "/trip/ticket", Map.of("t", TICKET),
            "/trip/chatInvite", Map.of("token", TOKEN),
            "/trip/payment", PAYMENT_RETURN,
            "/trip/joinTrip", JOIN,
            "/trip/tripMedia", Map.of("photo", PHOTO),
            "/trip/chat", Map.of("photo", PHOTO),
            "/trip/itinerary", Map.of("id", ID),
            "/trip/itinerary-print", Map.of("id", ID),
            "/trip/sharedItinerary", Map.of("id", ID));

    private OldTripLinks() {
    }

    /** The owner's address for this request, or null when the request is to be served here as usual. */
    static String ownerAddress(final HttpServletRequest request, final SiteContext site) {
        if (!SharedSiteOrg.isSiteOf(site) || !"GET".equals(request.getMethod())) {
            return null;
        }
        return ownerAddress(request.getRequestURI(),
                LegacyPages.canonical(request.getServletPath(), request.getPathInfo()), request::getParameter, site,
                OldTripLinks::trip, OldTripLinks::org, owner -> SiteCommands.orgSiteRoot(owner, request));
    }

    /**
     * {@link #ownerAddress(HttpServletRequest, SiteContext)} on explicit facts (the testable half), for a GET on
     * the shared-host organization's own site.
     *
     * @param path     the request's path, context path included
     * @param page     the page's {@code LegacyPages.canonical} address, which {@link #CARRIED} is keyed by
     * @param params   the request's parameters by name, as sent; null for one it does not carry
     * @param siteRoot an organization's site address without a trailing slash
     */
    static String ownerAddress(final String path, final String page, final UnaryOperator<String> params,
            final SiteContext site, final Function<String, Trip> trips, final Function<String, Organization> orgs,
            final Function<Organization, String> siteRoot) {
        final String tripId = params.apply(TRIP_PARAM);
        if (path == null || !path.endsWith(PAGE_SUFFIX) || tripId == null || !ID.matcher(tripId).matches()) {
            return null;
        }
        final Trip trip = trips.apply(tripId);
        final String ownerId = trip == null ? null : trip.getOrgId();
        if (ownerId == null || ownerId.isBlank() || site.isSiteOf(ownerId)) {
            return null;
        }
        final Organization owner = orgs.apply(ownerId);
        if (!ListingScope.partnerShares(owner, site.orgId().getValue())) {
            return null;
        }
        return siteRoot.apply(owner) + path + "?" + TRIP_PARAM + "=" + tripId + carried(page, params);
    }

    /** The listed parameters of {@code page} whose values have their shape, as {@code &name=value}, by name. */
    private static String carried(final String page, final UnaryOperator<String> params) {
        return CARRIED.getOrDefault(page == null ? "" : page, Map.of()).entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(listed -> pair(listed.getKey(), listed.getValue(), params.apply(listed.getKey())))
                .collect(Collectors.joining());
    }

    /** {@code &name=value} for a value of the listed shape, else nothing: a value that fails it is dropped. */
    private static String pair(final String name, final Pattern shape, final String value) {
        return value != null && shape.matcher(value).matches() ? "&" + name + "=" + value : "";
    }

    private static Trip trip(final String id) {
        return read(() -> DAO.getInstance().getTrip(id, Cached.YES));
    }

    private static Organization org(final String id) {
        return read(() -> DAO.getInstance().getOrganization(Organization.Id.from(id), Cached.YES));
    }

    /** A cached row, or null when there is none or it cannot be read: a public path never errors on a lookup. */
    static <T> T read(final Supplier<Optional<T>> row) {
        try {
            return row.get().orElse(null);
        } catch (final RuntimeException ex) {
            log.warn("Unable to read a row for an old trip link", ex);
            return null;
        }
    }
}

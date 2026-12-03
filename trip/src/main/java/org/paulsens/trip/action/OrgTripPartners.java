package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.site.SiteIndex;

/**
 * Trip partners, the GRANTING half ({@code docs/org-admin.md}, "Trip partners"): an organization's admins name
 * another organization's site, and that organization's own site may then list this one's public trips in its
 * Trip Listings section -- the ones its editors pick there ({@code ListingScope.forTripListing}, the RECEIVING
 * half). Stored as {@link Organization#getTripPartnerIds()} on the granting org's row.
 *
 * <p>A partner is named by its site ADDRESS, never picked from a list (owner decision 2026-12-03): the grant screen
 * must not tell one tenant which other tenants exist. Every address that cannot be granted -- unknown, this org's
 * own, the product's own site, a site that is not an organization's -- gets the same one refusal, so typing
 * addresses reveals nothing a browser visit to that address would not.
 *
 * <p>Writes are the org's admins' alone ({@link OrgCommands#canManageOrg}, site admins included), like "Shared
 * sites": a grant is the org's consent to its content leaving its site. Reads are for whoever sees the
 * organization's settings ({@code OrgSaveScope.SITE_CONFIG}, its Org Web Devs included). A class of its own
 * because {@code OrgCommands} is at the file-length cap.
 */
@Slf4j
@Named("tripPartners")
@ApplicationScoped
public class OrgTripPartners {

    /** One partner as the Profile tab lists it: its id (the Remove button's parameter), name and site address. */
    public record Partner(String id, String name, String siteUrl) {
    }

    @Inject
    private OrgCommands orgs;

    @Inject
    private SiteCommands site;

    private Function<String, SiteContext> resolver = host -> SiteIndex.getInstance().resolve(host);
    private Supplier<List<Organization>> registry = () -> DAO.getInstance().getOrganizations(Cached.YES);
    private Function<Organization.Id, Optional<Organization>> lookup =
            id -> DAO.getInstance().getOrganization(id, Cached.YES);

    /** Whether the caller sees this organization's partner lists (its settings page's audience). */
    public boolean canView(final String orgId) {
        return OrgSaveScope.SITE_CONFIG.allows(orgs, orgId);
    }

    /** Whether the caller may add or remove this organization's partners: its admins and site admins. */
    public boolean canEdit(final String orgId) {
        return orgs.canManageOrg(orgId);
    }

    /**
     * Whether this organization has a site of its own, which granting needs: a partner's card links to the trip's
     * page on THIS org's site, and an org without one has nowhere to send the visitor.
     */
    public boolean hasOwnSite(final String orgId) {
        return orgOf(orgId).map(OrgTripPartners::ownSite).orElse(false);
    }

    /** The organizations this one shares its trips with, by name; empty for a caller who may not see them. */
    public List<Partner> partnersOf(final String orgId) {
        if (!canView(orgId)) {
            return List.of();
        }
        final List<Partner> out = new ArrayList<>();
        for (final String partnerId : orgOf(orgId).map(Organization::tripPartners).orElse(List.of())) {
            orgOf(partnerId).ifPresent(partner -> out.add(partnerOf(partner)));
        }
        out.sort(Comparator.comparing(Partner::name, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    /**
     * The organizations that share THEIR trips with this one: the choices its own Trip Listings sections offer. The
     * grant itself consented to this org learning of it. Empty for a caller who may not see the org's settings.
     */
    public List<Partner> sharingWith(final String orgId) {
        if (!canView(orgId)) {
            return List.of();
        }
        return grantorsOf(orgId, registry.get()).stream()
                .map(this::partnerOf)
                .sorted(Comparator.comparing(Partner::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /**
     * Every organization that grants {@code orgId} its trips and has a site of its own (the card's link target),
     * the platform excluded: the one list both the Profile tab and the Trip Listings prompt read.
     */
    public static List<Organization> grantorsOf(final String orgId, final List<Organization> all) {
        if (orgId == null || orgId.isBlank() || all == null) {
            return List.of();
        }
        return all.stream()
                .filter(org -> org.getId() != null && !orgId.equals(org.getId().getValue()))
                .filter(org -> !org.isPlatform() && ownSite(org) && org.sharesTripsWith(orgId))
                .toList();
    }

    /**
     * Shares this organization's trips with the organization whose site is at {@code address}. Refuses (with a
     * page message) a caller who is not the org's admin, an org without a site of its own, and every address
     * that is not another organization's own site -- the last with ONE message whatever the reason.
     */
    public boolean add(final String orgId, final String address) {
        if (!canEdit(orgId)) {
            return PageFeedback.refuse(Text.get("feedback.shared.notAllowed"),
                    Text.get("feedback.orgCommands.editNeedsAdmin"));
        }
        final Organization fresh = orgs.freshOrg(orgId);
        if (fresh == null) {
            return PageFeedback.refuse(Text.get("feedback.orgCommands.unknownOrg"));
        }
        if (!ownSite(fresh)) {
            return PageFeedback.refuse(Text.get("feedback.orgTripPartners.needsOwnSite"));
        }
        final Organization partner = partnerAt(address, orgId).orElse(null);
        if (partner == null) {
            return PageFeedback.refuse(Text.get("feedback.orgTripPartners.noSuchSite"));
        }
        final String partnerId = partner.getId().getValue();
        if (fresh.sharesTripsWith(partnerId)) {
            PageFeedback.info(Text.get("feedback.orgTripPartners.alreadyShared", partner.getName()));
            return true;
        }
        final List<String> ids = new ArrayList<>(fresh.tripPartners());
        ids.add(partnerId);
        fresh.setTripPartnerIds(ids);
        if (!orgs.saveOrganization(fresh)) {
            return false;
        }
        PageFeedback.info(Text.get("feedback.orgTripPartners.added", partner.getName()));
        return true;
    }

    /** Stops sharing this organization's trips with {@code partnerId}: the partner's site drops them at once. */
    public boolean remove(final String orgId, final String partnerId) {
        if (!canEdit(orgId)) {
            return PageFeedback.refuse(Text.get("feedback.shared.notAllowed"),
                    Text.get("feedback.orgCommands.editNeedsAdmin"));
        }
        final Organization fresh = orgs.freshOrg(orgId);
        if (fresh == null) {
            return PageFeedback.refuse(Text.get("feedback.orgCommands.unknownOrg"));
        }
        if (partnerId == null || !fresh.sharesTripsWith(partnerId)) {
            return true;    // already gone: a second click, or another admin got there first
        }
        final List<String> ids = new ArrayList<>(fresh.tripPartners());
        ids.remove(partnerId);
        fresh.setTripPartnerIds(ids.isEmpty() ? null : ids);
        if (!orgs.saveOrganization(fresh)) {
            return false;
        }
        PageFeedback.info(Text.get("feedback.orgTripPartners.removed",
                orgOf(partnerId).map(Organization::getName).orElse(partnerId)));
        return true;
    }

    /**
     * The organization whose own site is at {@code address}, when it may be named as {@code orgId}'s partner: an
     * ORG site (a subdomain or a custom domain), not the product's own, not {@code orgId}'s. Empty otherwise.
     */
    Optional<Organization> partnerAt(final String address, final String orgId) {
        final String host = hostOf(address);
        if (host == null) {
            return Optional.empty();
        }
        final SiteContext target = resolver.apply(host);
        if (target == null || !target.isOrg() || target.isPlatformOrg() || target.isSiteOf(orgId)) {
            return Optional.empty();
        }
        return orgOf(target.orgId().getValue()).filter(org -> !org.isPlatform() && ownSite(org));
    }

    /**
     * The host name in what an admin typed: a bare host, or a whole address with a scheme, port, path, query or
     * a trailing dot -- all ignored. Null when nothing host-shaped is left.
     */
    static String hostOf(final String address) {
        if (address == null) {
            return null;
        }
        String host = address.trim().toLowerCase(Locale.ROOT);
        final int scheme = host.indexOf("://");
        if (scheme >= 0) {
            host = host.substring(scheme + 3);
        }
        host = cutAt(host, "/?#");
        host = host.substring(host.lastIndexOf('@') + 1);
        host = cutAt(host, ":");
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return host.isEmpty() || !host.matches("[a-z0-9.-]+") ? null : host;
    }

    private static String cutAt(final String text, final String stops) {
        for (int i = 0; i < text.length(); i++) {
            if (stops.indexOf(text.charAt(i)) >= 0) {
                return text.substring(0, i);
            }
        }
        return text;
    }

    private Partner partnerOf(final Organization org) {
        return new Partner(org.getId().getValue(), org.getName(), site.orgSiteUrlOf(org));
    }

    private Optional<Organization> orgOf(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return Optional.empty();
        }
        try {
            return lookup.apply(Organization.Id.from(orgId));
        } catch (final RuntimeException ex) {
            log.error("Unable to read organization " + orgId, ex);
            return Optional.empty();
        }
    }

    private static boolean ownSite(final Organization org) {
        return org.getSlug() != null && !org.getSlug().isBlank();
    }

    /** Seams for tests. */
    void setSources(final OrgCommands orgCommands, final SiteCommands siteCommands,
            final Function<String, SiteContext> hostResolver, final Supplier<List<Organization>> all,
            final Function<Organization.Id, Optional<Organization>> byId) {
        this.orgs = orgCommands;
        this.site = siteCommands;
        this.resolver = hostResolver;
        this.registry = all;
        this.lookup = byId;
    }
}

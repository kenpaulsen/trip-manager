package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.site.ListingScope;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.store.Viewer;
import org.paulsens.trip.util.Util;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * Who has a store, whether it is open, and who may run it ({@code docs/store.md}, "Access"): the ONE place
 * every store page, bean and resource asks. Four facts, kept apart on purpose:
 *
 * <ul>
 *   <li><b>Available</b>: a SITE administrator turned the store on for the organization
 *       ({@code Organization.optInFeatures}, {@link #setStoreAvailable}). A fact about the organization with no
 *       site-admin bypass: a store that is not available does not exist for anyone, a site administrator's
 *       own visit included. Off by default for every organization.</li>
 *   <li><b>Open</b>: available, the store's own admin switched it on ({@code StoreSettings.enabled}) and a
 *       payment processor resolves for it. What the menu row, the storefront and checkout ask, re-checked at
 *       use, so turning either switch off closes the store at once.</li>
 *   <li><b>Manage the store</b> ({@code storeAdmin@org}) and <b>manage its items</b> ({@code storeItems@org},
 *       which Store Admin implies). The organization's own admins are NOT implied: they grant themselves one.
 *       A grant on an organization whose store is not available is inert.</li>
 * </ul>
 *
 * <p>Every answer for a null, blank or unknown organization is "no", a site administrator's included. The reads
 * are the DAO caches' ({@code Cached.YES}) and {@link #isOpen} is kept for the request: the menu asks it on
 * every page view.
 */
@Slf4j
@Named("storeAccess")
@ApplicationScoped
public class StoreAccess {

    /** The request memo of {@link #isOpen}, before the org id. */
    private static final String OPEN_MEMO = "storeAccess.open:";
    /** The request memo of {@link #soleOpenOrgId}. */
    private static final String SOLE_MEMO = "storeAccess.soleOpen";
    /** The request memo of {@link #viewer}, before the org id. */
    private static final String VIEWER_MEMO = "storeAccess.viewer:";

    private final Supplier<Caller> callerSource;

    public StoreAccess() {
        this(Caller::bound);
    }

    /** Test and seed seam: the caller every question is asked for. */
    public StoreAccess(final Supplier<Caller> callerSource) {
        this.callerSource = callerSource;
    }

    // ------------------------------------------------------------------ the store's two switches

    /** Whether a site administrator turned the store on for this organization. No bypass for anyone. */
    public boolean isAvailable(final String orgId) {
        final Organization org = orgOf(orgId);
        return org != null && org.hasFeature(Organization.FEATURE_STORE);
    }

    /**
     * Whether the organization's store is selling right now: available, enabled by its own admin, and payable
     * (a processor config resolves and is enabled). Cheap by design: three cached reads, once per request.
     */
    public boolean isOpen(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return false;
        }
        return RequestMemo.get(OPEN_MEMO + orgId, () -> computeOpen(orgId));
    }

    private boolean computeOpen(final String orgId) {
        return isAvailable(orgId) && settingsOf(orgId).isEnabled() && processorConfig(orgId) != null;
    }

    /**
     * The organization's store settings as the cache holds them, or the blank settings of an organization that
     * has saved none: never null. For display and for the quote; an EDIT seeds from an uncached read instead.
     */
    public StoreSettings settingsOf(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return StoreSettings.blank(orgId);
        }
        return DAO.getInstance().getStoreSettings(orgId, Cached.YES).orElseGet(() -> StoreSettings.blank(orgId));
    }

    /**
     * The processor config a store order of this organization would be paid through, or null when it can take
     * none: the store's own override, else the organization's payment default, and only while that config is
     * enabled. Checkout reads the config again uncached when a payment starts; this is the cached answer the
     * open test and the pages use.
     */
    public PaymentProcessorConfig processorConfig(final String orgId) {
        final Organization org = orgOf(orgId);
        if (org == null) {
            return null;
        }
        final String override = settingsOf(orgId).getProcessorConfigId();
        final String configId = (override != null) ? override : org.getPaymentDefaults().getProcessorConfigId();
        if (configId == null || configId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getPaymentProcessorConfig(org.getId(), PaymentProcessorConfig.Id.from(configId),
                Cached.YES).filter(PaymentProcessorConfig::isEnabled).orElse(null);
    }

    // ------------------------------------------------------------------ who may run it

    /**
     * Settings, tax, policies, orders and reports of an AVAILABLE store: a site administrator, or the
     * organization's Store Admin. Nobody manages a store that is not available, a site administrator included:
     * turning it on ({@link #setStoreAvailable}) comes first.
     */
    public boolean canManageStore(final String orgId) {
        final Organization org = orgOf(orgId);
        if (org == null || !org.hasFeature(Organization.FEATURE_STORE)) {
            return false;
        }
        final Caller caller = callerSource.get();
        // Signed in first: a site-admin flag with nobody behind it holds every privilege by Caller.has.
        return caller.isAuthenticated() && caller.has(PrivilegeCommands.STORE_ADMIN, org.getId().getValue());
    }

    /** Products and their pictures: whoever manages the store, or a Store Items holder of an available store. */
    public boolean canManageItems(final String orgId) {
        if (canManageStore(orgId)) {
            return true;
        }
        final Organization org = orgOf(orgId);
        return org != null && org.hasFeature(Organization.FEATURE_STORE) && callerSource.get().isAuthenticated()
                && callerSource.get().has(PrivilegeCommands.STORE_ITEMS, org.getId().getValue());
    }

    /**
     * Turns the store on or off for an organization: SITE administrators only. Writes that ONE field on a fresh
     * read of the organization's row (the {@code OrgCommands.setGrantablePrivileges} shape), so it cannot carry a
     * stale copy of anything else, and audits it in the organization's trail. Off closes the store at once
     * ({@link #isOpen} is asked at use); orders, ledger rows and grants stay as they are, the grants inert.
     */
    public boolean setStoreAvailable(final String orgId, final boolean on) {
        final Caller caller = callerSource.get();
        if (!caller.isSignedInSiteAdmin()) {
            return PageFeedback.refuse(Text.get("feedback.shared.notAllowed"),
                    Text.get("feedback.storeAccess.siteAdminOnly"));
        }
        final Organization fresh = (orgId == null || orgId.isBlank()) ? null
                : DAO.getInstance().getOrganization(Organization.Id.from(orgId.trim()), Cached.NO).orElse(null);
        if (fresh == null) {
            return PageFeedback.refuse(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.orgCommands.unknownOrg"));
        }
        if (fresh.hasFeature(Organization.FEATURE_STORE) == on) {
            return true;
        }
        final Set<String> features = new LinkedHashSet<>(fresh.getOptInFeatures());
        if (on) {
            features.add(Organization.FEATURE_STORE);
        } else {
            features.remove(Organization.FEATURE_STORE);
        }
        fresh.setOptInFeatures(features);
        if (!saveOrWarn(fresh)) {
            return false;
        }
        settingsChanged(fresh.getId().getValue());
        Audit.builder(AuditAction.ORGANIZATION, AuditOutcome.SUCCESS)
                .actor(caller.auditActor())
                .target(AuditEventBuilder.TARGET_ORGANIZATION, fresh.getId().getValue())
                .org(fresh.getId().getValue())
                .message("Store turned " + (on ? "ON" : "OFF") + " for organization '" + fresh.getName() + "'")
                .log();
        return true;
    }

    /**
     * Forgets what this request worked out about {@code orgId}'s store being open: for the writer of anything
     * {@link #isOpen} reads (the store's settings, its switch, its processor), so the page drawn after the save
     * shows the save. Other requests need nothing: the answer is never kept past one.
     */
    public void settingsChanged(final String orgId) {
        RequestMemo.forget(RequestMemo.facesRequestMap(), OPEN_MEMO + orgId);
        RequestMemo.forget(RequestMemo.facesRequestMap(), SOLE_MEMO);
    }

    private static boolean saveOrWarn(final Organization org) {
        try {
            return Boolean.TRUE.equals(DAO.getInstance().saveOrganization(org));
        } catch (final ConditionalCheckFailedException ex) {
            return PageFeedback.refuse(Text.get("feedback.orgCommands.orgChanged"),
                    Text.get("feedback.orgCommands.orgConflict"));
        } catch (final RuntimeException | IOException ex) {
            log.error("Unable to save the store switch of organization {}", org.getId(), ex);
            return PageFeedback.refuse(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.storeAccess.notSaved"));
        }
    }

    // ------------------------------------------------------------------ which store a request is for

    /**
     * The ONE organization a store page of this request is about, or null for none (the page answers 404).
     * Every store page is one organization's, on every host: there is no catalog, chooser, cart or count across
     * organizations.
     *
     * <ul>
     *   <li>On an organization's own site: that organization, whatever {@code paramOrg} says.</li>
     *   <li>On any other host with {@code paramOrg}: that organization, when the host reaches it.</li>
     *   <li>On any other host with none: the organization with an OPEN store, when exactly one the host reaches
     *       has one ({@link #soleOpenOrgId}).</li>
     * </ul>
     *
     * An explicit or own-site organization must have the store AVAILABLE to be answered; whether it is open is
     * the page's next question (a closed store shows its "closed" panel, it is not a 404).
     */
    public String orgIdFor(final String paramOrg) {
        final SiteContext site = SiteContext.current();
        if (site.isOrg()) {
            final String own = site.orgId().getValue();
            return isAvailable(own) ? own : null;
        }
        final String asked = Util.trimToNull(paramOrg);
        if (asked == null) {
            return soleOpenOrgId();
        }
        return isAvailable(asked) && ListingScope.reachable(asked) ? asked : null;
    }

    /**
     * The organization whose store is open, when exactly ONE organization this host reaches has an open store;
     * null for none and for several. What a store address with no organization answers, and the condition the
     * fixed menu's Store item and the top bar's cart show on (several open stores never share a link or a
     * count). Kept for the request.
     */
    public String soleOpenOrgId() {
        return RequestMemo.get(SOLE_MEMO, this::computeSoleOpen);
    }

    private String computeSoleOpen() {
        final ListingScope scope = ListingScope.forSite();
        final List<String> open = DAO.getInstance().getOrganizations(Cached.YES).stream()
                .filter(org -> org.hasFeature(Organization.FEATURE_STORE))
                .map(org -> org.getId().getValue())
                .filter(scope::reaches)
                .filter(this::isOpen)
                .limit(2)
                .toList();
        return open.size() == 1 ? open.get(0) : null;
    }

    /**
     * The request's caller as the organization's products see them: anonymous, or the person and the trips of
     * THIS organization whose roster holds them (one read of the organization's own person index). Kept for the
     * request. The visibility rule itself is {@link Viewer#maySee}.
     */
    public Viewer viewer(final String orgId) {
        final Person.Id personId = callerSource.get().personId();
        if (personId == null || orgId == null || orgId.isBlank()) {
            return Viewer.anonymous();
        }
        return RequestMemo.get(VIEWER_MEMO + orgId + ":" + personId.getValue(), () -> computeViewer(orgId, personId));
    }

    private Viewer computeViewer(final String orgId, final Person.Id personId) {
        // The person's own organizations, narrowed to this one: a roster holds members only, so it is complete.
        final OrgSet own = OrgSet.ofPerson(personId, callerSource.get()).filter(orgId::equals);
        final Set<String> tripIds = DAO.getInstance().listTripsForPerson(own, personId, Cached.YES).stream()
                .map(Trip::getId)
                .collect(Collectors.toSet());
        return new Viewer(personId, tripIds);
    }

    private static Organization orgOf(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getOrganization(Organization.Id.from(orgId.trim()), Cached.YES).orElse(null);
    }
}

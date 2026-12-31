package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Organization;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * The Conferences add-on ({@code docs/conference.md}, "Access"): whether a SITE administrator has turned
 * conferences on for an organization. Off for every organization until then, like the Store, and for the same
 * reason: "offered by a site admin" was not true while the allow-list decided it, because an organization that
 * was never restricted already had it (owner, 2026-12-30).
 *
 * <p>The switch is {@code Organization.optInFeatures}; Conference Creator ({@code addConference}) is its one
 * base, so {@code Organization.mayGrant} answers it by the feature alone, a grant made while it was on is inert
 * while it is off ({@link PrivilegeRules}), and conferences already created stay what they are.
 */
@Slf4j
@Named("orgFeatures")
@ApplicationScoped
public class OrgFeatures {

    private final Supplier<Caller> callerSource;

    public OrgFeatures() {
        this(Caller::bound);
    }

    /** Test and seed seam: the caller the switch is flipped for. */
    public OrgFeatures(final Supplier<Caller> callerSource) {
        this.callerSource = callerSource;
    }

    /** Whether a site administrator turned conferences on for this organization. */
    public boolean conferencesOn(final String orgId) {
        final Organization org = (orgId == null || orgId.isBlank()) ? null
                : DAO.getInstance().getOrganization(Organization.Id.from(orgId.trim()), Cached.YES).orElse(null);
        return org != null && org.hasFeature(Organization.FEATURE_CONFERENCES);
    }

    /**
     * Turns conferences on or off for an organization: SITE administrators only. Writes that ONE field on a fresh
     * read of the organization's row, so it cannot carry a stale copy of anything else, and audits it in the
     * organization's trail.
     */
    public boolean setConferences(final String orgId, final boolean on) {
        final Caller caller = callerSource.get();
        if (!caller.isSignedInSiteAdmin()) {
            return PageFeedback.refuse(Text.get("feedback.shared.notAllowed"),
                    Text.get("feedback.orgFeatures.siteAdminOnly"));
        }
        return write(caller, orgId, Organization.FEATURE_CONFERENCES, on, "Conferences",
                "feedback.orgFeatures.notSaved");
    }

    /**
     * Turns one add-on on or off: that ONE field, written on a fresh read of the organization's row so it cannot
     * carry a stale copy of anything else, and audited in the organization's trail. The caller has ALREADY been
     * found to be a signed-in site administrator: each add-on refuses in its own words ({@code StoreAccess}).
     * True when the row now says {@code on}, a row that already did included.
     */
    static boolean write(final Caller caller, final String orgId, final String feature, final boolean on,
            final String label, final String notSavedKey) {
        final Organization fresh = (orgId == null || orgId.isBlank()) ? null
                : DAO.getInstance().getOrganization(Organization.Id.from(orgId.trim()), Cached.NO).orElse(null);
        if (fresh == null) {
            return PageFeedback.refuse(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.orgCommands.unknownOrg"));
        }
        if (fresh.hasFeature(feature) == on) {
            return true;
        }
        final Set<String> features = new LinkedHashSet<>(fresh.getOptInFeatures());
        if (on) {
            features.add(feature);
        } else {
            features.remove(feature);
        }
        fresh.setOptInFeatures(features);
        if (!saved(fresh, label, notSavedKey)) {
            return false;
        }
        Audit.builder(AuditAction.ORGANIZATION, AuditOutcome.SUCCESS)
                .actor(caller.auditActor())
                .target(AuditEventBuilder.TARGET_ORGANIZATION, fresh.getId().getValue())
                .org(fresh.getId().getValue())
                .message(label + " turned " + (on ? "ON" : "OFF") + " for organization '" + fresh.getName() + "'")
                .log();
        return true;
    }

    private static boolean saved(final Organization org, final String label, final String notSavedKey) {
        try {
            return Boolean.TRUE.equals(DAO.getInstance().saveOrganization(org));
        } catch (final ConditionalCheckFailedException ex) {
            return PageFeedback.refuse(Text.get("feedback.orgCommands.orgChanged"),
                    Text.get("feedback.orgCommands.orgConflict"));
        } catch (final RuntimeException | IOException ex) {
            log.error("Unable to save the {} switch of organization {}", label, org.getId(), ex);
            return PageFeedback.refuse(Text.get("feedback.shared.unableToSave"), Text.get(notSavedKey));
        }
    }
}

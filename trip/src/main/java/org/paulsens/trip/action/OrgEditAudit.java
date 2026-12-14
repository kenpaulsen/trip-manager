package org.paulsens.trip.action;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;

/**
 * The audit message for an organization edit, with the one change that must be readable from the trail on its own
 * named in it: "Shared sites". Since medjugorje#155 that checkbox is the organization's consent to having its
 * public trips listed across organizations (on the shared sites and in the apps' Discover), and it has two
 * writers, the profile page and {@code PUT /api/orgs/{orgId}/profile}. A row that only said "edited" could not
 * answer "who published our trips, and when": a rename, a new contact address and both directions of this switch
 * would all read the same.
 *
 * <p>The default processor (the organization rung of the payment ladder) is named too: it decides which account
 * every inheriting trip's payments reach.
 *
 * <p>Trip partners ({@code OrgTripPartners}) are named the same way, each organization by name: a grant lets
 * another organization's site list this one's trips, and the trail must say who opened or closed that door.
 *
 * <p>A class of its own because {@code OrgCommands}, the only caller, is at the file-length cap.
 */
final class OrgEditAudit {

    private OrgEditAudit() {
    }

    /**
     * "Organization 'X' edited", followed by which way Shared sites went when this save changed it, and which trip
     * partners it added or removed. {@code stored} is the row as it was before the save (null when it could not be
     * read, which names no change).
     */
    static String message(final Organization stored, final Organization saved) {
        return message(stored, saved, OrgEditAudit::cachedOrg);
    }

    /** {@link #message(Organization, Organization)} against an explicit organization lookup (the test seam). */
    static String message(final Organization stored, final Organization saved,
            final Function<Organization.Id, Optional<Organization>> orgs) {
        final StringBuilder out = new StringBuilder("Organization '" + saved.getName() + "' edited");
        if (stored == null) {
            return out.toString();
        }
        if (stored.allowsSharedSites() != saved.allowsSharedSites()) {
            out.append(saved.allowsSharedSites()
                    ? "; Shared sites turned on (its public trips may be listed on shared sites and in Discover)"
                    : "; Shared sites turned off (its public trips leave the shared sites and Discover)");
        }
        defaultChange(out, stored, saved);
        partnerChanges(out, saved.tripPartners(), stored.tripPartners(), "; trips shared with ", orgs);
        partnerChanges(out, stored.tripPartners(), saved.tripPartners(), "; stopped sharing trips with ", orgs);
        return out.toString();
    }

    /** Appends the default processor's change ({@code ProcessorSetupCommands.setDefault}), by label and id. */
    private static void defaultChange(final StringBuilder out, final Organization stored, final Organization saved) {
        final String before = stored.getPaymentDefaults().getProcessorConfigId();
        final String after = saved.getPaymentDefaults().getProcessorConfigId();
        if (Objects.equals(before, after)) {
            return;
        }
        out.append(after == null ? "; default processor cleared"
                : "; default processor set to '" + configLabel(saved.getId(), after) + "' (" + after + ")");
    }

    private static String configLabel(final Organization.Id orgId, final String configId) {
        return DAO.getInstance().getPaymentProcessorConfig(orgId, PaymentProcessorConfig.Id.from(configId), Cached.YES)
                .map(PaymentProcessorConfig::getLabel).orElse(configId);
    }

    /**
     * A processor config's prices as the audit names them: its card estimate and each method override it stores
     * (0 and an absent part mean the default). {@link #priceChange} compares two of these.
     */
    static String prices(final PaymentProcessorConfig config) {
        final StringBuilder out = new StringBuilder("card ").append(config.getFeeBps()).append(" bps + ")
                .append(config.getFeeFixedCents()).append('c');
        new TreeMap<>(config.getMethods()).forEach((type, setting) -> out.append(", ").append(type).append(' ')
                .append(methodPrice(setting)));
        return out.toString();
    }

    /** An override's parts; an unset one is the method's default, and a cap is named only when set. */
    private static String methodPrice(final PaymentProcessorConfig.MethodSetting setting) {
        return part(setting.feeBps(), " bps") + " + " + part(setting.feeFixedCents(), "c")
                + (setting.feeCapCents() == null ? "" : ", cap " + setting.feeCapCents() + "c");
    }

    private static String part(final Integer value, final String unit) {
        return (value == null) ? "default" : value + unit;
    }

    /** "; prices <before> -> <after>" when a save changed them (the review of 2026-12-14), else nothing. */
    static String priceChange(final String before, final String after) {
        return before.equals(after) ? "" : "; prices " + before + " -> " + after;
    }

    /** Appends {@code label} and each org in {@code now} but not {@code before}, by name (its id if unreadable). */
    private static void partnerChanges(final StringBuilder out, final List<String> now, final List<String> before,
            final String label, final Function<Organization.Id, Optional<Organization>> orgs) {
        for (final String orgId : now) {
            if (!before.contains(orgId)) {
                out.append(label).append('\'').append(nameOf(orgId, orgs)).append('\'');
            }
        }
    }

    private static String nameOf(final String orgId, final Function<Organization.Id, Optional<Organization>> orgs) {
        try {
            return orgs.apply(Organization.Id.from(orgId)).map(Organization::getName).orElse(orgId);
        } catch (final RuntimeException ex) {
            return orgId;
        }
    }

    private static Optional<Organization> cachedOrg(final Organization.Id id) {
        return DAO.getInstance().getOrganization(id, Cached.YES);
    }
}

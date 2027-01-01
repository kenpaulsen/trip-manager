package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.paulsens.trip.action.OrgTripPartners;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.ListingScope;
import org.paulsens.trip.site.PartnerPicks;
import org.paulsens.trip.site.SiteContext;

/**
 * The trip-partner picks ({@link PartnerPicks}, {@code docs/org-admin.md} "Trip partners") as a property and its
 * choices, shared by the two types that may show a trip partner's content on an organization's own site: Trip
 * Listings (a partner's public trips) and Photo Albums (those trips' public albums). One declaration and one
 * provider, as {@link SharedSiteOrgChoices} is for the shared sites' list, so the two sections can never offer
 * different partners or store a pick in different forms.
 *
 * <p>What differs between the two is only WHICH of a partner's trips are offered one by one, so each type passes
 * that in: the trips still listed for the one, the trips whose albums could show for the other.
 */
final class PartnerPickChoices {

    static final String PROPERTY = PartnerPicks.PROPERTY;

    private PartnerPickChoices() {
    }

    /** The picks prompt under a type's own label and hint: the same property, stored the same way. */
    static Placeholder property(final String labelKey, final String hintKey) {
        return new Placeholder(PROPERTY, Placeholder.Type.MULTI_CHOICE, Text.get(labelKey), Text.get(hintKey), false);
    }

    /**
     * Whether the prompt shows on {@code site}: an organization's own site that some trip partner grants its
     * trips. Nowhere else is there anything to pick.
     */
    static boolean offeredOn(final SiteContext site) {
        final String receiver = ListingScope.partnerReceiver(site);
        return receiver != null && !OrgTripPartners.grantorsOf(receiver, organizations()).isEmpty();
    }

    /**
     * The picks offered on {@code receiver}'s own site: per granting organization (by name), "All trips from X"
     * first, then each of its trips {@code tripsOf} answers for the granting organizations' ids, in the order it
     * answers them. Each such trip is one the section could show, and its title is already public on its own
     * organization's site. Empty off an organization's own site.
     */
    static List<ProgrammaticContentTemplate.Choice> choices(final String receiver,
            final Function<Set<String>, List<Trip>> tripsOf) {
        if (receiver == null) {
            return List.of();
        }
        final List<Organization> grantors = OrgTripPartners.grantorsOf(receiver, organizations()).stream()
                .sorted(Comparator.comparing(Organization::getName, String.CASE_INSENSITIVE_ORDER))
                .toList();
        if (grantors.isEmpty()) {
            return List.of();
        }
        final Set<String> grantorIds = grantors.stream().map(org -> org.getId().getValue())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        final Map<String, List<Trip>> tripsByOrg = tripsOf.apply(grantorIds).stream()
                .collect(Collectors.groupingBy(Trip::getOrgId));
        final List<ProgrammaticContentTemplate.Choice> choices = new ArrayList<>();
        for (final Organization org : grantors) {
            final String orgId = org.getId().getValue();
            choices.add(new ProgrammaticContentTemplate.Choice(PartnerPicks.orgChoice(orgId),
                    Text.get("server.types.pilgrimages.allPartnerTrips", org.getName())));
            for (final Trip trip : tripsByOrg.getOrDefault(orgId, List.of())) {
                choices.add(new ProgrammaticContentTemplate.Choice(PartnerPicks.tripChoice(trip.getId()), Text.get(
                        "server.types.pilgrimages.partnerTrip", org.getName(), trip.getTitle(),
                        trip.getTripDateRange())));
            }
        }
        return choices;
    }

    /**
     * {@code offered}, then each pick {@code instance} holds that is no longer offered (a grant withdrawn, a trip
     * taken off its homepage), under a neutral label: it posts back unchanged, shows nothing while the grant is
     * gone ({@link ListingScope#listsInTripListing} asks at every render), and shows again once it is back.
     */
    static List<ProgrammaticContentTemplate.Choice> keepingPicksOf(final ContentInstance instance,
            final List<ProgrammaticContentTemplate.Choice> offered) {
        return keepingPicksOf(instance, offered, pick -> null);
    }

    /**
     * {@link #keepingPicksOf(ContentInstance, List)} for a type that does not offer every pick that is still
     * shared: {@code heldLabel} answers its own label for such a pick, or null for the neutral one. A Photo Albums
     * section offers a trip only while it has an album to show, and "no longer shared" would send its editor to
     * ask the partner for a grant that is still there.
     */
    static List<ProgrammaticContentTemplate.Choice> keepingPicksOf(final ContentInstance instance,
            final List<ProgrammaticContentTemplate.Choice> offered, final UnaryOperator<String> heldLabel) {
        return instance == null ? offered
                : withHeldPicks(offered, ContentInstance.splitList(instance.getValues().get(PROPERTY)), heldLabel);
    }

    /** {@code offered}, then each of {@code held} it does not offer, labeled as no longer shared. */
    static List<ProgrammaticContentTemplate.Choice> withHeldPicks(
            final List<ProgrammaticContentTemplate.Choice> offered, final List<String> held) {
        return withHeldPicks(offered, held, pick -> null);
    }

    private static List<ProgrammaticContentTemplate.Choice> withHeldPicks(
            final List<ProgrammaticContentTemplate.Choice> offered, final List<String> held,
            final UnaryOperator<String> heldLabel) {
        final Set<String> values = offered.stream().map(ProgrammaticContentTemplate.Choice::value)
                .collect(Collectors.toSet());
        final List<ProgrammaticContentTemplate.Choice> choices = new ArrayList<>(offered);
        held.stream()
                .filter(pick -> !values.contains(pick))
                .forEach(pick -> choices.add(
                        new ProgrammaticContentTemplate.Choice(pick, heldLabelOf(pick, heldLabel))));
        return choices;
    }

    private static String heldLabelOf(final String pick, final UnaryOperator<String> heldLabel) {
        final String own = heldLabel.apply(pick);
        return own != null ? own : Text.get("server.types.pilgrimages.heldPartnerPick");
    }

    /** Every organization, from the cache; none when the read fails, so a prompt hides and the page still draws. */
    static List<Organization> organizations() {
        try {
            return DAO.getInstance().getOrganizations(Cached.YES);
        } catch (final RuntimeException ex) {
            return List.of();
        }
    }
}

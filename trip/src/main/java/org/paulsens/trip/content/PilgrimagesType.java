package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.paulsens.trip.action.OrgTripPartners;
import org.paulsens.trip.action.TripCardCommands;
import org.paulsens.trip.action.TripCommands;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.ListingScope;
import org.paulsens.trip.site.PartnerPicks;
import org.paulsens.trip.site.SiteContext;

/**
 * The public trip listing for one language, or for every language ({@code TripCommands.ANY_LANGUAGE}), as a
 * programmatic content type: what v1 hardcoded as a
 * per-language block on the landing page, drawn since issue 154 as picture cards. The instance's title is the
 * section heading ("English Medjugorje Pilgrimages"); the fragment drives the same cached {@code TripCommands}
 * listing the v1 page used, filtered by these properties.
 */
final class PilgrimagesType implements ProgrammaticContentTemplate {

    static final String TYPE_ID = "pilgrimages";
    static final String PROP_LANGUAGE = "language";
    static final String PROP_CFPW_ONLY = "cfpwOnly";
    static final String PROP_MAX_COUNT = "maxCount";
    /** How the section draws its trips, and what By organization lists: {@link TripCardCommands} acts on both. */
    static final String PROP_LAYOUT = TripCardCommands.PROP_LAYOUT;
    static final String PROP_PER_ORG = TripCardCommands.PROP_PER_ORG;
    /** By organization: what orders the blocks, and the author's own order of them ({@link TripCardCommands}). */
    static final String PROP_ORG_ORDER = TripCardCommands.PROP_ORG_ORDER;
    static final String PROP_ORG_ORDER_LIST = TripCardCommands.PROP_ORG_ORDER_LIST;
    /** Whether public conferences are listed too ({@code TripCommands.LISTING_CONFERENCES}); blank = no. */
    static final String PROP_CONFERENCES = TripCommands.LISTING_CONFERENCES;
    /** Where a trip opens on a shared site ({@link TripCardCommands#PROP_TRIP_LINKS}). */
    static final String PROP_TRIP_LINKS = TripCardCommands.PROP_TRIP_LINKS;
    /** The trip-partner picks ({@link PartnerPicks}), an organization's own site only. */
    static final String PROP_INCLUDE_PARTNERS = PartnerPicks.PROPERTY;

    @Override
    public String getTypeId() {
        return TYPE_ID;
    }

    @Override
    public String getDisplayName() {
        return Text.get("server.types.pilgrimages.name");
    }

    @Override
    public String getIcon() {
        return "pi-map";
    }

    @Override
    public String getDescription() {
        return Text.get("server.types.pilgrimages.description");
    }

    @Override
    public List<Placeholder> getProperties() {
        return List.of(
                new Placeholder(PROP_LANGUAGE, Placeholder.Type.CHOICE,
                        Text.get("common.language"),
                        Text.get("server.types.pilgrimages.languageHint"), true),
                new Placeholder(PROP_CFPW_ONLY, Placeholder.Type.CHOICE,
                        Text.get("server.types.pilgrimages.providersLabel"),
                        Text.get("server.types.pilgrimages.providersHint"), false),
                new Placeholder(PROP_MAX_COUNT, Placeholder.Type.TEXT,
                        Text.get("server.types.pilgrimages.maxCountLabel"),
                        Text.get("server.types.pilgrimages.maxCountHint"), false).notTranslated(),
                new Placeholder(PROP_LAYOUT, Placeholder.Type.CHOICE,
                        Text.get("server.types.pilgrimages.layoutLabel"),
                        Text.get("server.types.pilgrimages.layoutHint"), false),
                new Placeholder(PROP_PER_ORG, Placeholder.Type.TEXT,
                        Text.get("server.types.pilgrimages.perOrgLabel"),
                        Text.get("server.types.pilgrimages.perOrgHint"), false).notTranslated(),
                new Placeholder(PROP_ORG_ORDER, Placeholder.Type.CHOICE,
                        Text.get("server.types.pilgrimages.orgOrderLabel"),
                        Text.get("server.types.pilgrimages.orgOrderHint"), false),
                new Placeholder(PROP_ORG_ORDER_LIST, Placeholder.Type.ORDER,
                        Text.get("server.types.pilgrimages.orgOrderListLabel"),
                        Text.get("server.types.pilgrimages.orgOrderListHint"), false),
                new Placeholder(PROP_CONFERENCES, Placeholder.Type.CHOICE,
                        Text.get("server.types.pilgrimages.conferencesLabel"),
                        Text.get("server.types.pilgrimages.conferencesHint"), false),
                new Placeholder(PROP_TRIP_LINKS, Placeholder.Type.CHOICE,
                        Text.get("server.types.pilgrimages.tripLinksLabel"),
                        Text.get("server.types.pilgrimages.tripLinksHint"), false),
                SharedSiteOrgChoices.property(),
                new Placeholder(PROP_INCLUDE_PARTNERS, Placeholder.Type.MULTI_CHOICE,
                        Text.get("server.types.pilgrimages.partnersLabel"),
                        Text.get("server.types.pilgrimages.partnersHint"), false));
    }

    /** Lists other trips, so a single trip's page never offers it. */
    @Override
    public boolean fitsTripPage() {
        return false;
    }

    @Override
    public String getFragmentPath() {
        return "/WEB-INF/ptypes/pilgrimages.xhtml";
    }

    /** Where the sample's pictures go: {@link StarterTemplates#SAMPLE_PICTURE}. */
    private static final String PICTURE_SLOT = "@picture@";

    /**
     * The picture cards the fragment draws (pilgrimages.xhtml, tripCard.xhtml), in their own classes: the next
     * departure large, then the grid, one card with a picture and one with the generated cover a trip without one
     * gets. Each card is a div, not a link: a sample goes nowhere.
     */
    @Override
    public String getSampleHtml() {
        return """
                <div class="tripCardsSection">
                    <h3>Upcoming trips</h3>
                    <div class="tripCards">
                        <div class="tripCard tripCardFeature">
                            <span class="tripCardMedia"><img class="tripCardImg" src="@picture@" alt=""
                                width="1600" height="1067" /></span>
                            <span class="tripCardTop"><span class="tripChip tripChip-register">Register</span></span>
                            <span class="tripCardText">
                                <span class="tripCardEyebrow"><i class="pi pi-send" aria-hidden="true"></i>
                                    <span>Next departure</span></span>
                                <span class="tripCardTitle">Rome and Assisi</span>
                                <span class="tripCardMeta">May 3 - 12, 2027 · Rome, Italy</span>
                            </span>
                        </div>
                        <div class="tripCardGrid">
                            <div class="tripCard">
                                <span class="tripCardMedia"><img class="tripCardImg" src="@picture@" alt=""
                                    width="1600" height="1067" /></span>
                                <span class="tripCardTop"><span class="tripChip tripChip-full">Full</span></span>
                                <span class="tripCardText">
                                    <span class="tripCardTitle">Holy Land</span>
                                    <span class="tripCardMeta">October 8 - 18, 2027 · Jerusalem, Israel</span>
                                </span>
                            </div>
                            <div class="tripCard tripCardNoPhoto">
                                <span class="tripCardMedia"><span class="tripCardGenerated" aria-hidden="true"><i
                                    class="pi pi-compass"></i></span></span>
                                <span class="tripCardTop"><span class="tripChip tripChip-register">Register</span>
                                    </span>
                                <span class="tripCardText">
                                    <span class="tripCardTitle">Lourdes and Fatima</span>
                                    <span class="tripCardMeta">June 1 - 10, 2028</span>
                                </span>
                            </div>
                        </div>
                    </div>
                </div>
                """.replace(PICTURE_SLOT, StarterTemplates.SAMPLE_PICTURE);
    }

    /** The first language this site lists a trip in; a site with no public trip shows the sample. */
    @Override
    public Map<String, String> previewValues(final PreviewContext context) {
        final TripCommands trips = new TripCommands();
        for (final Language language : Language.values()) {
            final Map<String, String> values = Map.of(PROP_LANGUAGE, language.name());
            if (!trips.getPublicTripsFor(listing(values)).isEmpty()) {
                return values;
            }
        }
        return null;
    }

    private static ContentInstance listing(final Map<String, String> values) {
        return new ContentInstance("preview", null, "", TYPE_ID, 0, new HashMap<>(values), null, 0, 0, null, null);
    }

    /**
     * Provider and org curation are shared-site questions; an org's site is implicitly its own provider. So is
     * where a trip opens: on an organization's own site the organization's Shared-site Register target plays no
     * part, so there is nothing to choose.
     */
    @Override
    public Set<String> sharedSiteOnlyProperties() {
        return Set.of(PROP_CFPW_ONLY, SharedSiteOrgChoices.PROP_INCLUDE_ORGS, PROP_TRIP_LINKS);
    }

    /**
     * The trip-partner picks show only on an organization's own site that some trip partner grants its trips
     * ({@code docs/org-admin.md}, "Trip partners"): nowhere else is there anything to pick.
     */
    @Override
    public boolean showsOn(final SiteContext site, final String propertyName) {
        if (PROP_INCLUDE_PARTNERS.equals(propertyName)) {
            final String receiver = ListingScope.partnerReceiver(site);
            return receiver != null && !OrgTripPartners.grantorsOf(receiver, organizations()).isEmpty();
        }
        // An order takes two: a site that can only ever list one organization has nothing to put in order.
        if (PROP_ORG_ORDER.equals(propertyName) || PROP_ORG_ORDER_LIST.equals(propertyName)) {
            return orderChoices(site).size() > 1;
        }
        return ProgrammaticContentTemplate.super.showsOn(site, propertyName);
    }

    @Override
    public List<Choice> choicesFor(final String propertyName) {
        if (PROP_LANGUAGE.equals(propertyName)) {
            // "Any language" LAST: an existing section's stored value is untouched, and a new section's menu
            // still opens on the first language, as it always has.
            return Stream.concat(Arrays.stream(Language.values()).map(PilgrimagesType::languageChoice),
                    Stream.of(new Choice(TripCommands.ANY_LANGUAGE,
                            Text.get("server.types.pilgrimages.anyLanguage")))).toList();
        }
        if (PROP_CFPW_ONLY.equals(propertyName)) {
            return List.of(new Choice("false", Text.get("server.types.pilgrimages.allProviders")),
                    new Choice("true", Text.get("server.types.pilgrimages.cfpwOnly")));
        }
        if (SharedSiteOrgChoices.PROP_INCLUDE_ORGS.equals(propertyName)) {
            return SharedSiteOrgChoices.choices();
        }
        if (PROP_INCLUDE_PARTNERS.equals(propertyName)) {
            return partnerChoices(ListingScope.partnerReceiver(SiteContext.current()));
        }
        // Each MENU below leaves its first choice as what a blank value already means, so the menu's own "Choose"
        // row and that choice draw the same page: a section saved before the property existed is unchanged. (The
        // order LIST at the end is no menu: it has no blank row, and is read only when its menu says so.)
        if (PROP_LAYOUT.equals(propertyName)) {
            return List.of(
                    new Choice(TripCardCommands.LAYOUT_CARDS, Text.get("server.types.pilgrimages.layoutCards")),
                    new Choice(TripCardCommands.LAYOUT_ORGANIZATIONS,
                            Text.get("server.types.pilgrimages.layoutOrganizations")));
        }
        if (PROP_ORG_ORDER.equals(propertyName)) {
            return List.of(
                    new Choice(TripCardCommands.ORDER_DEPARTURE,
                            Text.get("server.types.pilgrimages.orgOrderDeparture")),
                    new Choice(TripCardCommands.ORDER_CHOSEN, Text.get("server.types.pilgrimages.orgOrderChosen")));
        }
        if (PROP_ORG_ORDER_LIST.equals(propertyName)) {
            return orderChoices(SiteContext.current());
        }
        if (PROP_CONFERENCES.equals(propertyName)) {
            return List.of(new Choice("false", Text.get("server.types.pilgrimages.conferencesOut")),
                    new Choice("true", Text.get("server.types.pilgrimages.conferencesIn")));
        }
        if (PROP_TRIP_LINKS.equals(propertyName)) {
            return List.of(
                    new Choice(TripCardCommands.LINKS_ORG_CHOICE,
                            Text.get("server.types.pilgrimages.tripLinksOrgChoice")),
                    new Choice(TripCardCommands.LINKS_OWN_SITE, Text.get("server.types.pilgrimages.tripLinksOwnSite")));
        }
        return List.of();
    }

    /**
     * The section's own trip-partner picks are kept even when no longer offered (a grant withdrawn, a trip taken
     * off its homepage), under a neutral label: they post back unchanged, list nothing while the grant is gone
     * ({@link ListingScope#listsInTripListing} asks at every render), and list again once it is back.
     */
    @Override
    public List<Choice> choicesFor(final String propertyName, final ContentInstance instance) {
        final List<Choice> offered = choicesFor(propertyName);
        if (!PROP_INCLUDE_PARTNERS.equals(propertyName) || instance == null) {
            return offered;
        }
        return withHeldPicks(offered, ContentInstance.splitList(instance.getValues().get(propertyName)));
    }

    /** {@code offered}, then each of {@code held} it does not offer, labeled as no longer shared. */
    static List<Choice> withHeldPicks(final List<Choice> offered, final List<String> held) {
        final Set<String> values = offered.stream().map(Choice::value).collect(Collectors.toSet());
        final List<Choice> choices = new ArrayList<>(offered);
        held.stream()
                .filter(pick -> !values.contains(pick))
                .forEach(pick -> choices.add(new Choice(pick, Text.get("server.types.pilgrimages.heldPartnerPick"))));
        return choices;
    }

    /**
     * The organizations a section on {@code site} could list, which is what its author may put in order: on an
     * organization's own site, that organization and then every trip partner that shares with it, by name (whether
     * or not the section picked it yet, so an order can be set before the first pick); on a shared site, the
     * organizations its sections choose among. Each choice's value is the organization's id. Nothing elsewhere.
     */
    static List<Choice> orderChoices(final SiteContext site) {
        final String receiver = ListingScope.partnerReceiver(site);
        if (receiver == null) {
            return site != null && site.isShared() ? SharedSiteOrgChoices.choices() : List.of();
        }
        final List<Organization> all = organizations();
        final Stream<Organization> own = all.stream().filter(org -> receiver.equals(org.getId().getValue()));
        final Stream<Organization> partners = OrgTripPartners.grantorsOf(receiver, all).stream()
                .sorted(Comparator.comparing(Organization::getName, String.CASE_INSENSITIVE_ORDER));
        return Stream.concat(own, partners)
                .map(org -> new Choice(org.getId().getValue(), org.getName()))
                .toList();
    }

    /**
     * The trip-partner picks offered on {@code receiver}'s own site: per granting organization (by name), "All of
     * X's trips" first, then each of its public trips, soonest first. Each trip is one this site may list
     * (public, active, not a conference, as the section's own trips); its title is already public on its own
     * organization's site. Empty off an organization's own site.
     */
    static List<Choice> partnerChoices(final String receiver) {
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
        final Map<String, List<Trip>> tripsByOrg = new TripCommands()
                .partnerTrips(new PartnerPicks(grantorIds, Set.of())).stream()
                .filter(trip -> !trip.isConference())
                .collect(Collectors.groupingBy(Trip::getOrgId));
        final List<Choice> choices = new ArrayList<>();
        for (final Organization org : grantors) {
            final String orgId = org.getId().getValue();
            choices.add(new Choice(PartnerPicks.orgChoice(orgId),
                    Text.get("server.types.pilgrimages.allPartnerTrips", org.getName())));
            for (final Trip trip : tripsByOrg.getOrDefault(orgId, List.of())) {
                choices.add(new Choice(PartnerPicks.tripChoice(trip.getId()), Text.get(
                        "server.types.pilgrimages.partnerTrip", org.getName(), trip.getTitle(),
                        trip.getTripDateRange())));
            }
        }
        return choices;
    }

    private static List<Organization> organizations() {
        try {
            return DAO.getInstance().getOrganizations(Cached.YES);
        } catch (final RuntimeException ex) {
            return List.of();
        }
    }

    private static Choice languageChoice(final Language language) {
        return new Choice(language.name(), language.getDisplayName());
    }
}

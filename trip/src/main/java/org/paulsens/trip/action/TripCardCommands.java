package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.Value;
import org.paulsens.trip.api.Beans;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.site.SiteContext;

/**
 * The cards a Trip Listings section draws (issue 154, Phase 2), exposed as {@code #{tripCards}}: one {@link Card}
 * per listed trip, carrying everything the page needs so the page holds no rules of its own.
 *
 * <p>WHICH trips is still {@link TripCommands#getPublicTripsFor}, so the section's language, max count, includeOrgs
 * and the org-site isolation rule are untouched. This adds, per trip: where the card links
 * ({@link TripCommands#publicTripUrl}), its ONE registration state, its cover (or what stands in for one), and
 * whether it is the section's featured next departure.
 *
 * <p><b>The state</b> is the trip page's own ({@link TripPageCommands#registrationInfo}): a card and the page it
 * opens can never disagree about Full or Closed. A viewer with a registration of their own reads its status instead:
 * Registered once it is confirmed, Pending while it waits for approval (as the old listing's chip said; a check mark
 * there would read as accepted).
 *
 * <p><b>No picture</b> falls back to the owning organization's link-preview image, then its background image, each
 * only when it is one the organization uploaded here (never a typed URL on another host), then nothing, which the
 * page draws as a generated cover in the site's own colors. Never a stock photo the organization
 * did not choose, and never another organization's picture: the fallback is read from the TRIP's organization.
 *
 * <p><b>By organization</b> (the section's Layout property, owner 2026-12-26: a shared site that sends visitors on to
 * each organization's own site) draws the SAME cards grouped by the organization that offers them
 * ({@link #organizations}): no second listing, so a trip's state, cover and fallback are one rule in both layouts.
 *
 * <p>Anonymous-safe and render-only: a null viewer looks up no registration, nothing here touches a session or a
 * view, and the list is memoized for the request because a page asks for it several times.
 */
@Named("tripCards")
@ApplicationScoped
public class TripCardCommands {

    /**
     * The widest rendition a card ever offers (the middle one), whatever the screen's density: performance before
     * sharpness on a listing (owner, 2026-11-17). The trip's own page still offers the full-size picture.
     */
    public static final int CARD_MAX_WIDTH = TripPicture.WIDTHS.get(1);

    /** The section property naming how its trips are drawn: blank or {@link #LAYOUT_CARDS}, the picture cards. */
    public static final String PROP_LAYOUT = "layout";
    public static final String LAYOUT_CARDS = "cards";
    /** One block per organization: its picture, logo and site link beside its next few trips. */
    public static final String LAYOUT_ORGANIZATIONS = "organizations";
    /** By organization only: how many of each organization's trips its block lists. */
    public static final String PROP_PER_ORG = "perOrg";
    /** {@link #PROP_PER_ORG} left blank: enough to choose from, short enough that six organizations fit a page. */
    public static final int DEFAULT_PER_ORG = 3;
    /**
     * By organization only: what decides which organization's block comes first. Blank or
     * {@link #ORDER_DEPARTURE}, the organization whose next departure is soonest; {@link #ORDER_CHOSEN}, the
     * order the section's author set in {@link #PROP_ORG_ORDER_LIST}.
     */
    public static final String PROP_ORG_ORDER = "orgOrder";
    public static final String ORDER_DEPARTURE = "departure";
    public static final String ORDER_CHOSEN = "chosen";
    /**
     * The organizations in the order {@link #ORDER_CHOSEN} draws their blocks: organization ids, comma-separated.
     * Kept whatever {@link #PROP_ORG_ORDER} says (the editor posts it with every save), and read only when that
     * says {@link #ORDER_CHOSEN}, so saving a section for another reason never changes the order it draws in.
     */
    public static final String PROP_ORG_ORDER_LIST = "orgOrderList";
    /** The start of an owner key that names an organization ({@link #ownerKeyOf}). */
    private static final String ORG_OWNER = "org:";
    /**
     * The section property naming where a trip opens: blank or {@link #LINKS_ORG_CHOICE} what its organization
     * chose for shared sites, {@link #LINKS_OWN_SITE} always its page on that organization's own site.
     */
    public static final String PROP_TRIP_LINKS = "tripLinks";
    public static final String LINKS_ORG_CHOICE = "org-choice";
    public static final String LINKS_OWN_SITE = "own-site";

    /** The one registration state a card shows. */
    public enum State {
        /** Open, and the viewer is not on it. */
        REGISTER,
        /** The viewer's own registration here is confirmed. */
        REGISTERED,
        /** The viewer's own registration here waits for approval. */
        PENDING,
        /** Every place is taken. */
        FULL,
        /** Under way or over, or priced checkout's registration window has closed (as {@code Phase.CLOSED}). */
        CLOSED,
        /**
         * Priced checkout's registration window has not opened yet: the chip reads "Opens Dec 1"
         * ({@link Card#getStateLabel}), a sentence of its own; this state's label is "Opens" alone.
         */
        NOT_OPEN;

        /** The chip's word in the reader's language. */
        public String getLabel() {
            return switch (this) {
                case REGISTER -> Text.get("feedback.tripCardCommands.state.register");
                case REGISTERED -> Text.get("common.registered");
                case PENDING -> Text.get("labels.enum.Registration.Status.PENDING");
                case FULL -> Text.get("feedback.tripCardCommands.state.full");
                case CLOSED -> Text.get("feedback.tripCardCommands.state.closed");
                case NOT_OPEN -> Text.get("feedback.tripCardCommands.state.notOpen");
            };
        }

        /** The lower-case name without its underscore, for the chip's style class ({@code tripChip-notopen}). */
        public String getStyle() {
            return name().replace("_", "").toLowerCase(Locale.ROOT);
        }

        /**
         * The chip's icon classes, "" for none: a check only once a registration is confirmed, a clock while one
         * waits for approval (a check reads as accepted). Here, beside the label and the style, so a new state
         * gets its icon where it gets its words.
         */
        public String getIcon() {
            return switch (this) {
                case REGISTERED -> "pi pi-check";
                case PENDING -> "pi pi-clock";
                case NOT_OPEN -> "pi pi-calendar";
                case REGISTER, FULL, CLOSED -> "";
            };
        }
    }

    /** One trip as a listing card. Request-scoped by use: never stored in a view or a session. */
    @Value
    public static class Card {
        /** The trip itself, for its title, dates, destination and price. */
        Trip trip;
        /** Where the whole card links. */
        String url;
        State state;
        /** What the state chip says: the state's label, or "Opens Dec 1" for a window not open yet. */
        String stateLabel;
        /** The cover picture, or null when the trip has none. */
        TripPicture cover;
        /** The cover's default {@code src} (the middle rendition); null without a cover. */
        String coverUrl;
        /** The cover's {@code srcset}, up to {@link #CARD_MAX_WIDTH}; null without a cover. */
        String coverSrcset;
        /** The organization's own image standing in for a missing cover; null when it has none either. */
        String fallbackUrl;
        /**
         * The offering organization's name on a shared site, and a trip partner's name on an organization's own
         * site; null for the site's own trips there.
         */
        String orgName;
        /** Whether this is the section's next departure, drawn large. */
        boolean featured;
        /**
         * Whether this is a trip partner's trip on an organization's own site ({@code docs/org-admin.md}, "Trip
         * partners"): the card says "Hosted by" its organization, links to its organization's site, and shows no
         * staff-only chip (another organization's registrations are not this site's to count).
         */
        boolean partner;

        /** What a screen reader says for the picture: its description, else the trip's title. */
        public String getAlt() {
            return TripPictureCommands.altText(cover, trip);
        }
    }

    /** One organization's block of a By organization listing. Request-scoped by use, like a {@link Card}. */
    @Value
    public static class OrgGroup {
        /** The organization's name; for trips with no organization, the provider they name (possibly ""). */
        String name;
        /**
         * The organization's own site, trailing slash included; null when it has none, when the trips have no
         * organization, or when the request is already ON that site.
         */
        String siteUrl;
        /** {@link #siteUrl} as a reader would say it ("centerforpeacewest.com"); null with it. */
        String siteHost;
        /** The organization's logo, only when it is one it uploaded here ({@link #brandLogoOf}); else null. */
        String logoUrl;
        /**
         * Its next departure, else its first listed trip ({@link #upcomingFirst}): the trip whose picture leads
         * the block. Never null (a group has at least one trip).
         */
        Card lead;
        /**
         * The trips the block lists, the ones still to start in front ({@link #upcomingFirst}): the section's
         * count of them, or all with no site to go to.
         */
        List<Card> cards;
        /** How many more of its listed trips the block leaves to the organization's own site; 0 with no site. */
        int more;
    }

    private final Supplier<TripCommands> trips;
    private final Supplier<RegistrationCommands> registrations;
    private final Supplier<TripPageCommands> pages;
    private final Supplier<TripPictureCommands> pictures;
    private final Function<Organization, String> orgImage;
    private final Supplier<SiteContext> site;
    private final Supplier<LocalDateTime> clock;
    private final Supplier<Map<String, Object>> requestMap;
    private final Function<Organization, String> orgLogo;
    private final Function<Organization, String> orgSite;

    public TripCardCommands() {
        this(() -> Beans.get(TripCommands.class), () -> Beans.get(RegistrationCommands.class),
                () -> Beans.get(TripPageCommands.class), () -> Beans.get(TripPictureCommands.class),
                TripCardCommands::brandImageOf, SiteContext::current, LocalDateTime::now,
                RequestMemo::facesRequestMap);
    }

    /** The cards' collaborators explicit: the test seam. Eight, each one a bean a unit test cannot look up. */
    TripCardCommands(final Supplier<TripCommands> trips, final Supplier<RegistrationCommands> registrations,
            final Supplier<TripPageCommands> pages, final Supplier<TripPictureCommands> pictures,
            final Function<Organization, String> orgImage, final Supplier<SiteContext> site,
            final Supplier<LocalDateTime> clock, final Supplier<Map<String, Object>> requestMap) {
        this(trips, registrations, pages, pictures, orgImage, site, clock, requestMap,
                TripCardCommands::brandLogoOf, TripCardCommands::siteOf);
    }

    /** {@link #TripCardCommands(Supplier, Supplier, Supplier, Supplier, Function, Supplier, Supplier, Supplier)}
     *  plus the two facts only a By organization listing reads: an organization's logo and its site's address. */
    TripCardCommands(final Supplier<TripCommands> trips, final Supplier<RegistrationCommands> registrations,
            final Supplier<TripPageCommands> pages, final Supplier<TripPictureCommands> pictures,
            final Function<Organization, String> orgImage, final Supplier<SiteContext> site,
            final Supplier<LocalDateTime> clock, final Supplier<Map<String, Object>> requestMap,
            final Function<Organization, String> orgLogo, final Function<Organization, String> orgSite) {
        this.trips = trips;
        this.registrations = registrations;
        this.pages = pages;
        this.pictures = pictures;
        this.orgImage = orgImage;
        this.site = site;
        this.clock = clock;
        this.requestMap = requestMap;
        this.orgLogo = orgLogo;
        this.orgSite = orgSite;
    }

    /** Every card of the section, in listing order, the featured one included. */
    public List<Card> cards(final ContentInstance instance, final Person.Id viewer) {
        if (instance == null) {
            return List.of();
        }
        final String key = "tripCards:" + instance.getId() + ":" + (viewer == null ? "" : viewer.getValue());
        return RequestMemo.get(requestMap.get(), key, () -> build(instance, viewer));
    }

    /** The section's featured card (its next departure), or null when no listed trip is still to start. */
    public Card featured(final ContentInstance instance, final Person.Id viewer) {
        return cards(instance, viewer).stream().filter(Card::isFeatured).findFirst().orElse(null);
    }

    /** The section's other cards, in listing order. */
    public List<Card> rest(final ContentInstance instance, final Person.Id viewer) {
        return cards(instance, viewer).stream().filter(card -> !card.isFeatured()).toList();
    }

    private List<Card> build(final ContentInstance instance, final Person.Id viewer) {
        final List<Trip> listed = trips.get().getPublicTripsFor(instance);
        final Trip next = nextDeparture(listed);
        final boolean ownSite = LINKS_OWN_SITE.equals(valueOf(instance, PROP_TRIP_LINKS));
        final List<Card> cards = new ArrayList<>();
        for (final Trip trip : listed) {
            cards.add(cardOf(trip, viewer, trip == next, ownSite));
        }
        return cards;
    }

    /** One of the section's own values, trimmed; "" when it has none. */
    private static String valueOf(final ContentInstance instance, final String property) {
        final String value = instance.getValues().get(property);
        return value == null ? "" : value.trim();
    }

    /** Whether the section draws one block per organization ({@link #organizations}) rather than its cards. */
    public boolean byOrganization(final ContentInstance instance) {
        return instance != null && LAYOUT_ORGANIZATIONS.equals(valueOf(instance, PROP_LAYOUT));
    }

    /**
     * The section's cards grouped by the organization that offers them, the trips still to start in front
     * ({@link #upcomingFirst}): the organization whose next departure is soonest leads, each block leads with its
     * own next departure, and a trip that has left or ended is listed after them. Every listed trip is in exactly
     * one group; trips with no organization (legacy rows) share one group per provider name, which has no site to
     * link. An organization with nothing listed has no group: the section says who is going, not who exists.
     *
     * <p>A section whose author chose the order ({@link #ORDER_CHOSEN}) draws the organizations it names first, in
     * that order; any it does not name (one that joined since, a provider with no organization) follow, soonest
     * departure first as before.
     */
    public List<OrgGroup> organizations(final ContentInstance instance, final Person.Id viewer) {
        if (instance == null) {
            return List.of();
        }
        final String key = "tripCards.orgs:" + instance.getId() + ":" + (viewer == null ? "" : viewer.getValue());
        return RequestMemo.get(requestMap.get(), key, () -> group(instance, viewer));
    }

    private List<OrgGroup> group(final ContentInstance instance, final Person.Id viewer) {
        final int shown = TripCommands.parsePositive(valueOf(instance, PROP_PER_ORG), DEFAULT_PER_ORG);
        final Map<String, List<Card>> byOwner = new LinkedHashMap<>();
        for (final Card card : upcomingFirst(cards(instance, viewer), clock.get().toLocalDate())) {
            byOwner.computeIfAbsent(ownerKeyOf(card.getTrip()), owner -> new ArrayList<>()).add(card);
        }
        final List<String> chosen = chosenOrder(instance);
        // A stable sort: owners the chosen order does not name keep the order they came in, soonest first.
        return byOwner.entrySet().stream()
                .sorted(Comparator.comparingInt(owned -> placeOf(owned.getKey(), chosen)))
                .map(owned -> groupOf(owned.getValue(), shown)).toList();
    }

    /** The owner keys of the organizations the author put in order; none unless the section says to use it. */
    private static List<String> chosenOrder(final ContentInstance instance) {
        if (!ORDER_CHOSEN.equals(valueOf(instance, PROP_ORG_ORDER))) {
            return List.of();
        }
        return ContentInstance.splitList(valueOf(instance, PROP_ORG_ORDER_LIST)).stream()
                .map(orgId -> ORG_OWNER + orgId).toList();
    }

    /** An owner's place in the chosen order; one it does not name goes after every one it does. */
    private static int placeOf(final String ownerKey, final List<String> chosen) {
        final int place = chosen.indexOf(ownerKey);
        return place < 0 ? chosen.size() : place;
    }

    /**
     * The listing with the trips still to start in front ({@link TripCommands#notStartedBy}, the picture cards'
     * own rule for the next departure), each half in the order it came. A public trip stays listed until a week
     * after it ENDS, oldest start first, so without this a trip already under way led its organization's block
     * and took a row of its cap from a trip a reader can still join.
     */
    private static List<Card> upcomingFirst(final List<Card> cards, final LocalDate today) {
        return cards.stream()
                .sorted(Comparator.comparing(card -> !TripCommands.notStartedBy(card.getTrip(), today))).toList();
    }

    /** What two trips share when one block lists them both: their organization, else their provider's name. */
    private static String ownerKeyOf(final Trip trip) {
        final String orgId = trip.getOrgId();
        return orgId == null || orgId.isBlank() ? "provider:" + providerOf(trip) : ORG_OWNER + orgId;
    }

    private static String providerOf(final Trip trip) {
        return trip.getProvider() == null ? "" : trip.getProvider().trim();
    }

    private OrgGroup groupOf(final List<Card> cards, final int shown) {
        final Trip first = cards.getFirst().getTrip();
        final Optional<Organization> owner = TripCommands.ownerOf(first.getOrgId());
        final String name = owner.map(Organization::getName).orElseGet(() -> providerOf(first));
        final String siteUrl = owner.filter(this::linksToSiteOf).map(orgSite).orElse(null);
        // With no site to send a reader on to, the block is the only place its trips are listed: all of them.
        final int cap = siteUrl == null ? cards.size() : shown;
        final List<Card> listed = List.copyOf(cards.subList(0, Math.min(cap, cards.size())));
        return new OrgGroup(name, siteUrl, hostOf(siteUrl), owner.map(orgLogo).orElse(null), cards.getFirst(),
                listed, cards.size() - listed.size());
    }

    /** An organization with a site of its own that is not the site this request is already on. */
    private boolean linksToSiteOf(final Organization org) {
        return org.hasOwnSite() && !site.get().isSiteOf(org.getId().getValue());
    }

    /** A site address as a reader says it: no scheme, no path ("https://a.example/" is "a.example"); null for null. */
    static String hostOf(final String siteUrl) {
        if (siteUrl == null) {
            return null;
        }
        final int scheme = siteUrl.indexOf("://");
        final String rest = scheme < 0 ? siteUrl : siteUrl.substring(scheme + 3);
        final int path = rest.indexOf('/');
        return path < 0 ? rest : rest.substring(0, path);
    }

    /**
     * The trip's language in its own words ("Español") when it is not the language the reader is reading in, else
     * null: a listing of every language marks the trips a reader may not follow, and only those.
     */
    public String otherLanguage(final Trip trip) {
        final Language language = trip == null ? null : trip.getLanguageOrDefault();
        return language == null || language == RequestContext.currentLanguage() ? null : language.getDisplayName();
    }

    /**
     * The first listed trip that has not started by the server's CALENDAR ({@link TripCommands#notStartedBy}, the
     * sidebar countdown's rule); the listing is already soonest first. Null when none. Never an instant cut: the
     * server's clock is UTC, and that would drop a trip the afternoon before it starts for a viewer in the Americas.
     */
    private Trip nextDeparture(final List<Trip> listed) {
        final LocalDate today = clock.get().toLocalDate();
        return listed.stream().filter(trip -> TripCommands.notStartedBy(trip, today)).findFirst().orElse(null);
    }

    private Card cardOf(final Trip trip, final Person.Id viewer, final boolean featured, final boolean ownSite) {
        final TripPicture cover = trip.getCover();
        final TripPictureCommands pics = (cover == null) ? null : pictures.get();
        final boolean partner = TripCommands.isPartnerTrip(trip, site.get());
        final String orgName = partner ? TripCommands.ownerOf(trip.getOrgId()).map(Organization::getName).orElse(null)
                : site.get().isOrg() || trip.getProvider() == null || trip.getProvider().isBlank()
                ? null : trip.getProvider();
        // ONE registration lookup per card (an uncached read): the link and the state both turn on it.
        final Registration.Status status = viewer == null ? Registration.Status.NOT_REGISTERED
                : RegistrationCommands.statusOf(registrations.get().getRegistration(trip.getId(), viewer));
        final boolean registered = status != Registration.Status.NOT_REGISTERED;
        final State state = stateOf(trip, status);
        final String url = ownSite ? trips.get().ownSiteTripUrlFor(trip, registered)
                : trips.get().publicTripUrlFor(trip, registered);
        return new Card(trip, url, state, labelOf(state, trip), cover,
                cover == null ? null : pics.url(cover, CARD_MAX_WIDTH),
                cover == null ? null : pics.srcsetUpTo(cover, CARD_MAX_WIDTH),
                cover == null ? fallbackOf(trip) : null, orgName, featured, partner);
    }

    private State stateOf(final Trip trip, final Registration.Status status) {
        if (status == Registration.Status.PENDING) {
            return State.PENDING;
        }
        if (status != Registration.Status.NOT_REGISTERED) {
            return State.REGISTERED;
        }
        final TripPageCommands.RegistrationInfo info = pages.get().registrationInfo(trip);
        return stateOf(info == null ? TripPageCommands.Phase.OPEN : info.phase());
    }

    /** The card's state IS the trip page's phase (an external trip's typed count is part of that rule). */
    static State stateOf(final TripPageCommands.Phase phase) {
        return switch (phase) {
            case CLOSED -> State.CLOSED;
            case NOT_OPEN -> State.NOT_OPEN;
            case FULL -> State.FULL;
            case OPEN -> State.REGISTER;
        };
    }

    /** The chip's words: the state's label, or for a window not open yet its day, "Opens Dec 1". */
    private String labelOf(final State state, final Trip trip) {
        return state == State.NOT_OPEN
                ? Text.get("feedback.tripCardCommands.opensOn", pages.get().registrationInfo(trip).opensDate())
                : state.getLabel();
    }

    /**
     * How many registrations on a trip wait for approval: the staff-only chip. Memoized for the request, because
     * the page asks twice per card (whether to draw the chip, then what it says) and each ask is an uncached read.
     */
    public int pending(final Trip trip) {
        return RequestMemo.get(requestMap.get(), "tripCards.pending:" + trip.getId(),
                () -> registrations.get().getNumPending(trip.getId()));
    }

    /** The owning organization's own image for a trip with no picture, or null. */
    private String fallbackOf(final Trip trip) {
        return TripCommands.ownerOf(trip.getOrgId()).map(orgImage).orElse(null);
    }

    /**
     * An organization's link-preview image, else its background image, each only when it is an image the
     * organization UPLOADED here ({@link BrandingPhotos#isUploadOf}); else null. Both settings also take a typed
     * URL, and a card is drawn on listings other organizations' visitors see: a typed one would make every such
     * visitor's browser call a host only that organization chose.
     */
    private static String brandImageOf(final Organization org) {
        return brandImageOf(org, Beans.get(BrandCommands.class), Beans.get(BrandingPhotos.class));
    }

    /**
     * The picture an organization's trip with none of its own falls back to, by the cards' rule
     * ({@link #brandImageOf(Organization)}), for a client that draws the cover itself (the apps, through
     * {@code TripDto.fallbackPicture}); null for none, no organization or an unknown one.
     */
    public static String orgPictureOf(final String orgId) {
        return TripCommands.ownerOf(orgId).map(TripCardCommands::brandImageOf).orElse(null);
    }

    /**
     * An organization's logo for its block of a By organization listing, by the cards' own rule: only an image it
     * UPLOADED here, never a typed address on a host only that organization chose (a shared listing is read by
     * every organization's visitors). Null for none; the block then shows the organization's name alone.
     */
    private static String brandLogoOf(final Organization org) {
        return brandLogoOf(org, Beans.get(BrandCommands.class), Beans.get(BrandingPhotos.class));
    }

    /** {@link #brandLogoOf(Organization)} with its two beans explicit: the half a unit test can run. */
    static String brandLogoOf(final Organization org, final BrandCommands brand, final BrandingPhotos photos) {
        return photos.firstUploadOf(org.getId().getValue(), brand.lookOf(org).logoUrl());
    }

    /** An organization's own site, trailing slash included, as the admin pages link it. */
    private static String siteOf(final Organization org) {
        return new SiteCommands().orgSiteUrlOf(org);
    }

    /** {@link #brandImageOf(Organization)} with its two beans explicit: the half a unit test can run. */
    static String brandImageOf(final Organization org, final BrandCommands brand, final BrandingPhotos photos) {
        final BrandCommands.OrgLook look = brand.lookOf(org);
        return photos.firstUploadOf(org.getId().getValue(), look.ogImageUrl(), look.backgroundUrl());
    }
}

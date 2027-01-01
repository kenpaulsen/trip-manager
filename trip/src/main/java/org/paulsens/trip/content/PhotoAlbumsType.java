package org.paulsens.trip.content;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.paulsens.trip.action.MediaCommands;
import org.paulsens.trip.action.TripPageCommands;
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
 * The trip picture galleries as a programmatic content type: one galleria per qualifying trip from
 * the chat-photo albums, exactly the v1 Pictures section. Blank properties fall back to the KnownSettings
 * defaults ({@code home.photos.windowDays} / {@code home.photos.minCount}) so an empty instance behaves
 * like v1 did.
 */
final class PhotoAlbumsType implements ProgrammaticContentTemplate {

    static final String TYPE_ID = "photo-albums";
    static final String PROP_WINDOW_DAYS = "windowDays";
    static final String PROP_MIN_PHOTOS = "minPhotos";
    /**
     * One event's album instead of the recent trips' (docs/conference.md): the conference types' "Event" property,
     * blank meaning the page's own event on a conference page (and the recent trips anywhere else). What lets a
     * conference page show its own photos, which is why the type no longer refuses trip pages.
     */
    private static final String PROP_EVENT = TripPageCommands.PROP_TRIP_ID;

    @Override
    public String getTypeId() {
        return TYPE_ID;
    }

    @Override
    public String getDisplayName() {
        return Text.get("server.types.photoAlbums.name");
    }

    @Override
    public String getIcon() {
        return "pi-images";
    }

    @Override
    public String getDescription() {
        return Text.get("server.types.photoAlbums.description");
    }

    @Override
    public List<Placeholder> getProperties() {
        return List.of(
                new Placeholder(PROP_WINDOW_DAYS, Placeholder.Type.TEXT,
                        Text.get("server.types.photoAlbums.windowDaysLabel"),
                        Text.get("server.types.photoAlbums.windowDaysHint"), false).notTranslated(),
                new Placeholder(PROP_MIN_PHOTOS, Placeholder.Type.TEXT,
                        Text.get("server.types.photoAlbums.minPhotosLabel"),
                        Text.get("server.types.photoAlbums.minPhotosHint"), false).notTranslated(),
                new Placeholder(PROP_EVENT, Placeholder.Type.CHOICE, Text.get("common.event"),
                        Text.get("server.types.photoAlbums.eventHint"), false),
                SharedSiteOrgChoices.property(),
                PartnerPickChoices.property("server.types.photoAlbums.partnersLabel",
                        "server.types.photoAlbums.partnersHint"));
    }

    @Override
    public String getFragmentPath() {
        return "/WEB-INF/ptypes/photoAlbums.xhtml";
    }

    /** Where the sample's pictures go; the text block cannot name the constant itself. */
    private static final String PICTURE_SLOT = "@picture@";

    @Override
    public String getSampleHtml() {
        return """
                <h3>Trip pictures</h3>
                <div class="homeAlbums">
                    <div class="homeAlbum"><h4>Rome and Assisi (May 3 - 12, 2027)</h4>
                        <img src="@picture@" alt="" style="width:100%;display:block;" loading="lazy" /></div>
                    <div class="homeAlbum"><h4>Holy Land (October 8 - 18, 2027)</h4>
                        <img src="@picture@" alt="" style="width:100%;display:block;" loading="lazy" /></div>
                </div>
                """.replace(PICTURE_SLOT, StarterTemplates.SAMPLE_PICTURE);
    }

    /**
     * The type's defaults (on an event's page, that event's album) when they show at least one album; a site
     * with no qualifying album shows the sample.
     */
    @Override
    public Map<String, String> previewValues(final PreviewContext context) {
        final Map<String, String> values = context.tripId() == null ? Map.of()
                : Map.of(TripPageCommands.PROP_TRIP_ID, context.tripId());
        final ContentInstance probe = new ContentInstance("preview", null, "", TYPE_ID, 0, new HashMap<>(values),
                null, 0, 0, null, null);
        return new MediaCommands().getHomeAlbumsFor(probe).isEmpty() ? null : values;
    }

    @Override
    public List<Choice> choicesFor(final String propertyName) {
        return choicesFor(propertyName, null);
    }

    /**
     * The trip-partner picks ({@link PartnerPickChoices}, the prompt a Trip Listings section has): per granting
     * organization, all of its trips, then each trip whose album the section could show, which is one that has
     * started and is inside the section's own window. A pick no longer offered is kept, as there; one whose trip
     * is still shared and public, but has no album to show now, says that and not "no longer shared"
     * ({@link #stillSharedLabel}).
     */
    @Override
    public List<Choice> choicesFor(final String propertyName, final ContentInstance instance) {
        if (PROP_EVENT.equals(propertyName)) {
            return EventTripChoices.choices(Text.get("server.types.photoAlbums.recentTrips"));
        }
        if (PartnerPickChoices.PROPERTY.equals(propertyName)) {
            final MediaCommands media = new MediaCommands();
            final int window = media.albumWindowDays(instance);
            return PartnerPickChoices.keepingPicksOf(instance, PartnerPickChoices.choices(
                    ListingScope.partnerReceiver(SiteContext.current()),
                    grantorIds -> media.partnerAlbumTrips(new PartnerPicks(grantorIds, Set.of()), window)),
                    PhotoAlbumsType::stillSharedLabel);
        }
        return SharedSiteOrgChoices.PROP_INCLUDE_ORGS.equals(propertyName)
                ? SharedSiteOrgChoices.choices() : List.of();
    }

    /**
     * The label of a held single-trip pick whose trip is still public and still shared with this site, so the only
     * thing missing is an album to show (the trip has not started, is past the days the section or its own
     * organization keeps albums, or is a conference): its name and that fact. Null for every other pick, which
     * keeps the neutral label. The title is one the trip's own site shows anyone.
     */
    private static String stillSharedLabel(final String pick) {
        final String receiver = ListingScope.partnerReceiver(SiteContext.current());
        final Set<String> trips = PartnerPicks.parse(pick).trips();
        if (receiver == null || trips.size() != 1) {
            return null;
        }
        final Trip trip = tripOf(trips.iterator().next());
        if (trip == null || !Boolean.TRUE.equals(trip.getOpenToPublic())
                || !ListingScope.partnerSharesNow(trip.getOrgId(), receiver)) {
            return null;
        }
        final String owner = PartnerPickChoices.organizations().stream()
                .filter(org -> org.getId().getValue().equals(trip.getOrgId()))
                .map(Organization::getName).findFirst().orElse("");
        return Text.get("server.types.photoAlbums.partnerTripNoAlbum", owner, trip.getTitle(),
                trip.getTripDateRange());
    }

    /** A picked trip, from the cache; null for one that is gone, cannot be read, or a pick that names no trip. */
    private static Trip tripOf(final String tripId) {
        try {
            return DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
        } catch (final RuntimeException ex) {
            return null;
        }
    }

    /** The trip-partner picks show only where there is a partner to pick: {@link PartnerPickChoices#offeredOn}. */
    @Override
    public boolean showsOn(final SiteContext site, final String propertyName) {
        return PartnerPickChoices.PROPERTY.equals(propertyName) ? PartnerPickChoices.offeredOn(site)
                : ProgrammaticContentTemplate.super.showsOn(site, propertyName);
    }

    @Override
    public Set<String> sharedSiteOnlyProperties() {
        return Set.of(SharedSiteOrgChoices.PROP_INCLUDE_ORGS);
    }
}

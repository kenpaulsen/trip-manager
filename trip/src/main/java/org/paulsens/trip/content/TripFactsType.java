package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.action.TripPageCommands;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.Trip;

/**
 * The trip page's facts block as a section (docs/trip-pictures.md, "On the trip page"): the dates, the destination,
 * the spiritual director, the guide, the coordinators, the estimated price with its note and the flyer, each only
 * when the trip has one, with the page's Register call to action. Read from the trip at render time, so the trip
 * editor stays where they are typed; the section only chooses WHICH of them show ({@link TripPageCommands#FACTS};
 * blank shows every fact). Offered on a trip's own page only.
 */
final class TripFactsType implements ProgrammaticContentTemplate {

    static final String TYPE_ID = "trip-details";

    @Override
    public String getTypeId() {
        return TYPE_ID;
    }

    @Override
    public String getDisplayName() {
        return Text.get("server.types.tripFacts.name");
    }

    @Override
    public String getIcon() {
        return "pi-info-circle";
    }

    @Override
    public String getDescription() {
        return Text.get("server.types.tripFacts.description");
    }

    /**
     * The value tokens a layout may use: the facts, the flyer's link, the labels in the reader's language, and two
     * whole elements the server builds ({@code TripLayoutCommands}): the "days to go" chip and this viewer's
     * Register link. Elements and not values, because neither is something an author may type: the chip's
     * {@code data-} attributes are the countdown script's own, and a placeholder may not start an address
     * ({@link TemplateScript}).
     */
    static final List<String> VALUES = List.of("dates", "destination", "director", "guide", "coordinators", "price",
            "flyerUrl", "directorLabel", "guideLabel", "coordinatorsLabel", "priceLabel", "priceTerms", "flyerLabel",
            "countdown", "registerLink");

    @Override
    public List<Placeholder> getProperties() {
        return List.of(new Placeholder(TripPageCommands.PROP_FACTS_SHOWN, Placeholder.Type.MULTI_CHOICE,
                        Text.get("server.types.tripFacts.shown"), Text.get("server.types.tripFacts.shownHint"), false),
                new Placeholder(TripLayout.PROP_TONE, Placeholder.Type.CHOICE, Text.get("server.types.tone"),
                        Text.get("server.types.toneHint"), false));
    }

    /**
     * A block per fact (kept when the trip has it and the section shows it) and the {@link TripLayout#REGISTER}
     * block, values, and the Tone property.
     */
    @Override
    public TripLayout.Vocabulary layoutVocabulary() {
        final List<String> blocks = new ArrayList<>();
        TripPageCommands.FACTS.forEach(fact -> blocks.add(fact.value()));
        blocks.add(TripLayout.REGISTER);
        return new TripLayout.Vocabulary(VALUES, List.copyOf(blocks), List.of(TripLayout.PROP_TONE));
    }

    @Override
    public String getFragmentPath() {
        return "/WEB-INF/ptypes/tripFacts.xhtml";
    }

    @Override
    public boolean onlyTripPage() {
        return true;
    }

    @Override
    public String getSampleHtml() {
        return "<div class=\"tripTop tripTopFacts\"><div class=\"tripFacts tripFactsPanel\">"
                + "<div class=\"tripFactsZone tripFactsZone-trip\"><p class=\"tripFact tripFactPlace\">"
                + "<i class=\"pi pi-map-marker\" aria-hidden=\"true\"></i><span>Rome, Italy</span></p></div>"
                + "<div class=\"tripFactsZone tripFactsZone-staff\"><p class=\"tripFact tripFactStaff\">"
                + "<b>Guide</b><span>Maria Sample</span></p></div>"
                + "<div class=\"tripFactsZone tripFactsZone-cost\"><p class=\"tripFact tripFactPrice\">"
                + "<b>Estimated price</b><span class=\"tripFactAmount\">$2,400</span></p></div>"
                + "</div></div>";
    }

    /** The page's own trip when it has a fact to show; anywhere else the sample. */
    @Override
    public Map<String, String> previewValues(final PreviewContext context) {
        if (context.tripId() == null) {
            return null;
        }
        final TripPageCommands pages = new TripPageCommands();
        final Trip trip = pages.tripFor(null, context.tripId());
        return trip != null && pages.hasFacts(trip, null) ? Map.of() : null;
    }

    @Override
    public List<Choice> choicesFor(final String propertyName) {
        if (TripLayout.PROP_TONE.equals(propertyName)) {
            return TripLayout.toneChoices();
        }
        if (!TripPageCommands.PROP_FACTS_SHOWN.equals(propertyName)) {
            return List.of();
        }
        final List<Choice> choices = new ArrayList<>();
        for (final TripPageCommands.Fact fact : TripPageCommands.FACTS) {
            choices.add(new Choice(fact.value(), Text.get(fact.labelKey())));
        }
        return choices;
    }
}

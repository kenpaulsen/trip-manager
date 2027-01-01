package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.TemplateKind;

/**
 * The built-in content templates, shared by the "Install starter templates" bootstrap action and the
 * local-mode fake data. Each call returns fresh instances (templates are mutable) at version 0 -- the DAO
 * assigns the real version on save. The programmatic starters carry their type's property list themselves
 * (not only via {@code TemplateCommands}' copy-on-create) because FakeData saves them straight through the
 * DAO, and the content dialog builds its form from the stored placeholders.
 */
public final class StarterTemplates {

    public static final String YOUTUBE_VIDEO_ID = "youtube-video";
    public static final String IMAGE_ID = "image";
    public static final String TEXT_ONLY_ID = "text-only";
    public static final String CONTAINER_ID = "container";
    public static final String PILGRIMAGES_ID = "pilgrimages";
    public static final String PHOTO_ALBUMS_ID = "photo-albums";
    public static final String FILE_ID = "file";
    /** A heading over File items, one cross-bullet row each: the Documents group (2026-11-26). */
    public static final String DOCUMENT_LIST_ID = "document-list";
    public static final String PERSON_ID = "person";
    public static final String PEOPLE_LIST_ID = "people-list";
    /** A conference's public schedule and its registration block (docs/conference.md). */
    public static final String TRIP_SCHEDULE_ID = "trip-schedule";
    public static final String TRIP_REGISTRATION_ID = "trip-registration";
    /** A trip page's pictures (cover, gallery): the trip's own, offered on trip pages only. */
    public static final String TRIP_PICTURES_ID = TripPicturesType.TYPE_ID;
    /** A trip page's facts block (dates, destination, staff, price, flyer), offered on trip pages only. */
    public static final String TRIP_DETAILS_ID = TripFactsType.TYPE_ID;
    /** One graph of the app's own metrics (docs/metrics.md); the metrics dashboard is built from these. */
    public static final String METRIC_GRAPH_ID = MetricGraphType.TYPE_ID;
    /** The grid metric graphs compose on: four columns, each graph spanning its own width and height. */
    public static final String GRAPH_GRID_ID = "graph-grid";

    public static final String REGISTRATION_RECEIVED_ID = "registration-received";
    public static final String REGISTRATION_APPROVED_ID = "registration-approved";
    public static final String SUPPORT_REQUEST_ID = "support-request";
    public static final String PAYMENT_CONFIRMATION_ID = "payment-confirmation";
    public static final String PAYMENT_FAILED_ID = "payment-failed";
    /** "Please confirm your bank account": a bank payment waits on the processor's small deposit (docs/payments.md). */
    public static final String BANK_VERIFY_ID = "bank-verify";
    /** A priced checkout's confirmation: who is registered as what, for how much (docs/checkout.md). */
    public static final String CHECKOUT_CONFIRMATION_ID = "checkout-confirmation";
    /** A paid store order's confirmation: number, seller, items, tax, total, pickup, policies (docs/store.md). */
    public static final String STORE_ORDER_CONFIRMATION_ID = "store-order-confirmation";
    public static final String ORG_INVITE_ID = "org-invite";

    // The BAND family (2026-09): full-bleed page sections for a marketing-style home page. STANDARD bands
    // take a `tone` (plain | tint | dark) rendered as a class; the container bands fix their own tone and
    // place their heading with {{container:title}}. Leaf templates come before the containers that admit
    // them: the installer puts rows in this order, and a container's allow-list must name installed ids.
    public static final String BAND_HERO_ID = "band-hero";
    /** Empty room between sections (2026-11-25): a height, an optional width and how it lays out. */
    public static final String SPACER_ID = "spacer";
    public static final String BAND_SPLIT_ID = "band-split";
    public static final String BAND_CTA_ID = "band-cta";
    public static final String BAND_TESTIMONIAL_ID = "band-testimonial";
    public static final String BAND_TEXT_ID = "band-text";
    public static final String FEATURE_CARD_ID = "feature-card";
    public static final String STAT_ITEM_ID = "stat-item";
    public static final String BAND_FEATURES_ID = "band-features";
    public static final String BAND_STATS_ID = "band-stats";
    public static final String BAND_FAQ_ID = "band-faq";
    public static final String BAND_LOGOS_ID = "band-logos";

    /** The most stat items a {@link #BAND_STATS_ID} band lays out: four across is the widest row that reads. */
    public static final int STATS_MAX = 4;

    /**
     * The neutral picture a template's SAMPLE render shows where a picture prompt has no sample (the Add dialog's
     * thumbnails and previews): a static resource of the pages repo ({@code webapp/resources/images}), named by
     * its site-relative resource URL, never fetched from anywhere else. Only sample renders use it; a stored
     * picture value is still an absolute http(s) URL ({@link ContentRenderer#requireHttpUrl}).
     */
    public static final String SAMPLE_PICTURE = "/jakarta.faces.resource/images/samplePicture.svg.jsf";

    /**
     * The values the band templates' {@code tone} prompt offers, each a stylesheet class suffix ({@code site.css},
     * {@code .band-*}); transparent (2026-11-25) lets the page's own ground or background picture show through.
     */
    public static final List<String> TONES = List.of("plain", "tint", "dark", "transparent");

    /** The sides a {@link #BAND_SPLIT_ID} band's picture may take. */
    public static final List<String> SIDES = List.of("left", "right");

    /** The picture sizes the {@link #BAND_HERO_ID} banner offers ({@code site.css}, {@code .hero-art-*}). */
    public static final List<String> HERO_PICTURE_SIZES = List.of("small", "medium", "large", "half");

    /** How a {@link #SPACER_ID} lays out: the CSS {@code display} values it offers. */
    public static final List<String> SPACER_DISPLAYS = List.of("block", "inline-block", "inline");

    /** Ids never deleted by the cleanup script without {@code --include-starters}. */
    public static final List<String> IDS = withVersions(List.of(YOUTUBE_VIDEO_ID, IMAGE_ID, TEXT_ONLY_ID,
            CONTAINER_ID, PILGRIMAGES_ID, PHOTO_ALBUMS_ID, FILE_ID, DOCUMENT_LIST_ID, PERSON_ID, PEOPLE_LIST_ID,
            SPACER_ID,
            REGISTRATION_RECEIVED_ID, REGISTRATION_APPROVED_ID, SUPPORT_REQUEST_ID,
            PAYMENT_CONFIRMATION_ID, PAYMENT_FAILED_ID, CHECKOUT_CONFIRMATION_ID, STORE_ORDER_CONFIRMATION_ID,
            ORG_INVITE_ID, BANK_VERIFY_ID,
            BAND_HERO_ID, BAND_SPLIT_ID, BAND_CTA_ID, BAND_TESTIMONIAL_ID, BAND_TEXT_ID,
            FEATURE_CARD_ID, STAT_ITEM_ID,
            BAND_FEATURES_ID, BAND_STATS_ID, BAND_FAQ_ID, BAND_LOGOS_ID,
            TRIP_SCHEDULE_ID, TRIP_REGISTRATION_ID, TRIP_PICTURES_ID, TRIP_DETAILS_ID, METRIC_GRAPH_ID, GRAPH_GRID_ID,
            ReminderDefaults.BALANCE_DUE_ID, ReminderDefaults.WAIVER_ID, ReminderDefaults.PASSPORT_ID,
            ReminderDefaults.COUNTDOWN_ID), NoticeStarters.IDS);

    private StarterTemplates() {
    }

    public static List<ContentTemplate> all() {
        final List<ContentTemplate> all = new ArrayList<>(List.of(
                tagged(youtubeVideo(), "video"), tagged(image(), "picture"), tagged(textOnly(), "text"),
                tagged(container(), "group"), tagged(pilgrimages(), "trips"), tagged(photoAlbums(), "photos", "trips"),
                tagged(file(), "documents"), tagged(documentList(), "documents", "group"),
                tagged(person(), "people"), tagged(peopleList(), "people", "group"),
                tagged(spacer(), "spacer", "space", "layout"),
                registrationReceived(), registrationApproved(), supportRequest(),
                paymentConfirmation(), paymentFailed(), checkoutConfirmation(), storeOrderConfirmation(),
                orgInvite(), bankVerify(),
                band(bandHero(), "hero", "header", "banner"), band(bandSplit(), "text", "picture"),
                band(bandCta(), "button", "invitation", "cta"), band(bandTestimonial(), "testimonial", "quote"),
                band(bandText(), "text"),
                childOnly(featureCard(), "features", "cards"), childOnly(statItem(), "stats", "numbers"),
                band(bandFeatures(), "features", "cards", "group"), band(bandStats(), "stats", "numbers", "group"),
                band(bandFaq(), "faq", "questions", "group"), band(bandLogos(), "logos", "partners", "group"),
                tagged(tripSchedule(), "events"), tagged(tripRegistration(), "events"),
                tagged(tripPictures(), "trip", "pictures"), tagged(tripDetails(), "trip", "details"),
                tagged(metricGraph(), "metrics", "graph", "chart"), tagged(graphGrid(), "metrics", "graph", "group")));
        // The trip reminders' starting texts (docs/reminders.md): MAIL kind, so an org rewords its own copy.
        for (final ReminderDefaults.Text text : ReminderDefaults.TEXTS) {
            all.add(mail(text.id(), text.subject(), text.description(), text.body()));
        }
        // The office notices and the chat's mail (NoticeStarters): the words their senders always wrote.
        all.addAll(NoticeStarters.all());
        // Last: the other-language versions of the email starters ({id}@es), each a MAIL row of its own.
        for (final StarterTranslations.Version version : StarterTranslations.installed()) {
            all.add(mail(version.id(), version.subject(), StarterTranslations.descriptionOf(version), version.body()));
        }
        return List.copyOf(all);
    }

    /** The starters' ids, the notices', then the language versions' ids: the order {@link #all()} lists them. */
    private static List<String> withVersions(final List<String> ids, final List<String> notices) {
        final List<String> all = new ArrayList<>(ids);
        all.addAll(notices);
        StarterTranslations.installed().forEach(version -> all.add(version.id()));
        return List.copyOf(all);
    }

    // --- what the Add dialog reads: search tags and "where it fits" (2026-11) ---

    /** The tag every band carries besides its own: the old "Band:" name prefix, kept findable. */
    private static final String FULL_WIDTH_TAG = "full-width";

    private static ContentTemplate tagged(final ContentTemplate template, final String... tags) {
        template.setTags(List.of(tags));
        return template;
    }

    /** A band: made for full-width pages (it still renders inside a classic page's card, so it is never hidden). */
    private static ContentTemplate band(final ContentTemplate template, final String... tags) {
        final List<String> all = new ArrayList<>(List.of(tags));
        all.add(FULL_WIDTH_TAG);
        template.setTags(all);
        template.setFullWidth(true);
        return template;
    }

    /** A leaf made for one band's row: offered inside a group, never at page level. */
    private static ContentTemplate childOnly(final ContentTemplate template, final String... tags) {
        template.setChildOnly(true);
        return tagged(template, tags);
    }

    /** The item titles a group's sample render shows when the group has no list of its own. */
    private static final List<String> DEFAULT_SAMPLE_TITLES = List.of("First item", "Second item", "Third item");

    /**
     * Titles for the sample items of a group template's sample render, where the group's row shows them (a
     * feature card's heading, a question): what a real section would say, not the template's name three times.
     */
    private static final Map<String, List<String>> SAMPLE_CHILD_TITLES = Map.of(
            BAND_FEATURES_ID, List.of("Group chat", "Online payments", "One itinerary"),
            BAND_FAQ_ID, List.of("When does registration open?", "What is included?", "Can I bring my family?"),
            CONTAINER_ID, List.of("Welcome evening", "Day trip", "Closing dinner"));

    /** The titles of the sample items a group template's sample render lists; a generic three for any other id. */
    public static List<String> sampleChildTitles(final String containerTemplateId) {
        return SAMPLE_CHILD_TITLES.getOrDefault(containerTemplateId == null ? "" : containerTemplateId,
                DEFAULT_SAMPLE_TITLES);
    }

    // --- the band family ---

    private static final String TONE_HINT = "The section's background: plain, tint, dark or transparent "
            + "(blank = plain)";

    /**
     * The Spacer's Tone: the bands' menu (owner, 2026-11-25: "the same background options as the Heading and text
     * template"), but blank is no background at all, the spacer's look before it had a tone.
     */
    private static final String SPACER_TONE_HINT = "The spacer's background: plain, tint, dark or transparent "
            + "(blank = none, the page shows through)";

    /** The band tone, a menu of {@link #TONES} since 2026-11-25 (a free-text prompt before). */
    private static Placeholder tone() {
        return choice("tone", "Tone", TONE_HINT, TONES, "tint");
    }

    /** A pick-one prompt of a hand-written template: a menu of exactly {@code options}. */
    private static Placeholder choice(final String name, final String label, final String hint,
            final List<String> options, final String sample) {
        return new Placeholder(name, Placeholder.Type.CHOICE, label, hint, false, sample, options, null);
    }

    /** A CSS length prompt ({@link Placeholder#FORMAT_CSS_LENGTH}): safe to write inside a style attribute. */
    private static Placeholder length(final String name, final String label, final String hint,
            final String sample) {
        return new Placeholder(name, Placeholder.Type.TEXT, label, hint, false, sample, null,
                Placeholder.FORMAT_CSS_LENGTH);
    }

    private static Placeholder text(final String name, final String label, final String hint,
            final boolean required) {
        return new Placeholder(name, Placeholder.Type.TEXT, label, hint, required);
    }

    /** As {@link #text}, with the value the template picker's thumbnail shows for the prompt. */
    private static Placeholder text(final String name, final String label, final String hint,
            final boolean required, final String sample) {
        return new Placeholder(name, Placeholder.Type.TEXT, label, hint, required, sample);
    }

    /** A rich-text prompt, with the thumbnail's sample markup. */
    private static Placeholder richText(final String name, final String label, final String hint,
            final boolean required, final String sample) {
        return new Placeholder(name, Placeholder.Type.RICH_TEXT, label, hint, required, sample);
    }

    private static Placeholder link(final String name, final String label, final String hint,
            final boolean required) {
        return new Placeholder(name, Placeholder.Type.URL, label, hint, required);
    }

    private static Placeholder image(final String name, final String label, final String hint) {
        return new Placeholder(name, Placeholder.Type.IMAGE_URL, label, hint, false);
    }

    private static ContentTemplate standard(final String id, final String name, final String description,
            final String body, final List<Placeholder> placeholders) {
        return new ContentTemplate(id, 0, name, description, body, placeholders, null, null);
    }

    private static ContentTemplate containerBand(final String id, final String name, final String description,
            final String body, final List<String> allowedChildren, final Integer maxChildren) {
        return new ContentTemplate(id, 0, name, description, body, List.of(), null, null,
                TemplateKind.CONTAINER, allowedChildren, maxChildren, null);
    }

    /**
     * The opening band: a headline, an optional line under it, up to two buttons and an optional picture.
     * Each button is ONE anchor whose whole content is its text, written tight (no whitespace inside), so a
     * blank text leaves an empty element that the stylesheet's {@code :empty} rule hides; the picture's
     * element likewise disappears on a blank URL ({@code img[src=""]}). No tone: the hero always wears the
     * deep gradient of the site's own colors. The picture's size (2026-11-25) is a class from a menu, or a typed
     * width written as the art's {@code flex-basis}, which a percentage resolves against the banner's own width;
     * a blank width leaves exactly {@code style="flex-basis:"}, which the stylesheet reads as "no width given".
     */
    private static ContentTemplate bandHero() {
        final String body = """
                <section class="band band-hero">
                    <div class="band-inner hero">
                        <div class="hero-copy">
                            <div class="eyebrow">{{eyebrow}}</div>
                            <h1 class="hero-headline">{{headline}}</h1>
                            <div class="hero-sub">{{subheadline}}</div>
                            <div class="cta-row"><a class="cta cta-primary" href="{{primaryUrl}}">{{primaryText}}</a>
                                <a class="cta cta-secondary" href="{{secondaryUrl}}">{{secondaryText}}</a></div>
                        </div>
                        <div class="hero-art hero-art-{{imageSize}}" style="flex-basis:{{imageWidth}}">
                            <img src="{{imageUrl}}" alt="{{imageAlt}}" loading="lazy" /></div>
                    </div>
                </section>
                """;
        return standard(BAND_HERO_ID, "Opening banner",
                "The full-width opening section of a page: a short label, a headline, a line under it, one or "
                        + "two buttons and an optional picture beside the text.",
                body, List.of(
                        text("eyebrow", "Eyebrow", "A few words above the headline, e.g. the product or "
                                + "organization name; blank shows nothing", false, "Save the date"),
                        text("headline", "Headline", "The one sentence the page is about", true,
                                "A weekend that changes how you see your city"),
                        text("subheadline", "Subheadline", "A line or two under the headline", false,
                                "March 5 to 7, 2027. Three days of talks, prayer and music."),
                        text("primaryText", "Primary button text", "Blank hides the button", false, "Register"),
                        link("primaryUrl", "Primary button link", "A page on this site (/trip/...), "
                                + "an anchor (#section) or an https:// URL", false),
                        text("secondaryText", "Secondary button text", "Blank hides the button", false,
                                "Schedule"),
                        link("secondaryUrl", "Secondary button link", "As above", false),
                        image("imageUrl", "Picture", "Shown beside the text; blank lets the text span "
                                + "the band"),
                        text("imageAlt", "Picture description", "For screen readers, when there is a "
                                + "picture", false),
                        choice("imageSize", "Picture size", "How much of the banner the picture takes: small, "
                                + "medium, large or half (blank = large)", HERO_PICTURE_SIZES, null),
                        length("imageWidth", "Picture width", "A width such as 320px or 40%, instead of the "
                                + "size above; blank uses the size", null)));
    }

    /**
     * Text beside a picture. With no picture, an icon (a PrimeIcons class such as {@code pi-users}) stands
     * in its place, and with neither the copy spans the band; {@code side} puts the art left or right.
     */
    private static ContentTemplate bandSplit() {
        final String body = """
                <section class="band band-{{tone}}">
                    <div class="band-inner split split-{{side}}">
                        <div class="split-art"><img src="{{imageUrl}}" alt="{{imageAlt}}" loading="lazy" />
                            <i class="split-icon pi {{icon}}" data-icon="{{icon}}"></i></div>
                        <div class="split-copy">
                            <h2 class="band-heading">{{heading}}</h2>
                            <div class="band-body">{{body}}</div>
                            <a class="band-link" href="{{linkUrl}}">{{linkText}}</a>
                        </div>
                    </div>
                </section>
                """;
        return standard(BAND_SPLIT_ID, "Text beside a picture",
                "A heading and rich text on one side, a picture (or a large icon) on the other; a full-width "
                        + "section in the page's chosen tone.",
                body, List.of(tone(),
                        choice("side", "Picture side", "Which side the picture is on (blank = left)", SIDES, null),
                        image("imageUrl", "Picture", "Blank shows the icon instead, or nothing"),
                        text("imageAlt", "Picture description", "For screen readers", false),
                        text("icon", "Icon", "A PrimeIcons class such as pi-users, shown when there is no "
                                + "picture; blank shows nothing", false),
                        text("heading", "Heading", "The section's heading", true, "Who this is for"),
                        richText("body", "Content", "The section's text", false,
                                "<p>Families, students and parish groups travel together; first-timers are"
                                + " paired with someone who has been before.</p>"),
                        text("linkText", "Link text", "An optional link under the text; blank hides it",
                                false),
                        link("linkUrl", "Link", "A page on this site, an anchor or an https:// URL", false)));
    }

    /** A call to action: a heading, a line of text, one button and optional small print. */
    private static ContentTemplate bandCta() {
        final String body = """
                <section class="band band-{{tone}}">
                    <div class="band-inner cta-band">
                        <h2 class="band-heading">{{heading}}</h2>
                        <div class="band-body">{{text}}</div>
                        <div class="cta-row"><a class="cta cta-primary" href="{{buttonUrl}}">{{buttonText}}</a></div>
                        <div class="band-note">{{note}}</div>
                    </div>
                </section>
                """;
        return standard(BAND_CTA_ID, "Call to action",
                "A centered heading, a line of text and one button; usually the last section of a page, "
                        + "in the dark tone.",
                body, List.of(tone(),
                        text("heading", "Heading", "What you are inviting the reader to do", true, "Join us"),
                        richText("text", "Content", "A sentence or two under the heading", false,
                                "<p>Places are limited and the early rate ends soon.</p>"),
                        text("buttonText", "Button text", "The button's label", true, "Register now"),
                        link("buttonUrl", "Button link", "A page on this site (/account/...), an anchor or "
                                + "an https:// URL", true),
                        text("note", "Small print", "An optional line under the button", false)));
    }

    /** One quotation with who said it. The photo is decorative, so its alt text is deliberately empty. */
    private static ContentTemplate bandTestimonial() {
        final String body = """
                <section class="band band-{{tone}}">
                    <div class="band-inner testimonial">
                        <img class="testimonial-photo" src="{{photoUrl}}" alt="" loading="lazy" />
                        <blockquote class="testimonial-quote"><div class="band-body">{{quote}}</div></blockquote>
                        <div class="testimonial-name">{{name}}</div>
                        <div class="testimonial-role">{{role}}</div>
                    </div>
                </section>
                """;
        return standard(BAND_TESTIMONIAL_ID, "Quote",
                "A centered quotation with the speaker's name, role and optional photo.",
                body, List.of(tone(),
                        richText("quote", "Quotation", "What they said", false,
                                "<p>I came for the talks and left with friends for life.</p>"),
                        text("name", "Name", "Who said it; blank shows nothing", false, "Maria S."),
                        text("role", "Role", "Their role or organization; blank shows nothing", false,
                                "2026 attendee"),
                        image("photoUrl", "Photo", "A small round portrait; blank shows none")));
    }

    /** A heading over rich text, in a readable column. */
    private static ContentTemplate bandText() {
        final String body = """
                <section class="band band-{{tone}}">
                    <div class="band-inner band-prose">
                        <h2 class="band-heading">{{heading}}</h2>
                        <div class="band-body">{{body}}</div>
                    </div>
                </section>
                """;
        return standard(BAND_TEXT_ID, "Heading and text",
                "A full-width section holding a heading and rich text in a readable column.",
                body, List.of(tone(),
                        text("heading", "Heading", "Blank shows no heading", false, "About"),
                        richText("body", "Content", "The section's text", false,
                                "<p>Tell visitors what this is about: who it is for, what happens and why it"
                                + " matters.</p>")));
    }

    /**
     * One card of a Features band. Its HEADING is the instance's title, written by the band's row
     * ({@code {{child:title}}}); the card itself holds the icon and the text, so the stylesheet can set
     * the icon beside the heading.
     */
    private static ContentTemplate featureCard() {
        final String body = """
                <div class="feature-card">
                    <i class="feature-icon pi {{icon}}" data-icon="{{icon}}"></i>
                    <div class="feature-text">{{text}}</div>
                </div>
                """;
        return standard(FEATURE_CARD_ID, "Feature card",
                "One card in a Feature cards section: the item's title is its heading; an icon and a short text "
                        + "go with it.",
                body, List.of(
                        text("icon", "Icon", "A PrimeIcons class such as pi-globe; blank shows no icon",
                                false),
                        richText("text", "Content", "A sentence or two", false,
                                "<p>A sentence or two about this feature.</p>")));
    }

    /** One figure of a Stats band: a big value over a small label. */
    private static ContentTemplate statItem() {
        final String body = """
                <div class="stat"><div class="stat-value">{{value}}</div><div class="stat-label">{{label}}</div></div>
                """;
        return standard(STAT_ITEM_ID, "Stat item",
                "One figure in a Key numbers section: a large value with a short label under it.",
                body, List.of(
                        text("value", "Value", "The big figure or phrase", true, "1,200"),
                        text("label", "Label", "What the value is", true, "attendees last year")));
    }

    private static ContentTemplate bandFeatures() {
        final String body = """
                <section class="band band-plain">
                    <div class="band-inner">
                        <h2 class="band-heading band-center">{{container:title}}</h2>
                        <div class="featureGrid">
                        {{children:start}}
                            <div class="feature-cell"><h3 class="feature-title">{{child:title}}</h3>{{child}}</div>
                        {{children:end}}
                        </div>
                    </div>
                </section>
                """;
        return containerBand(BAND_FEATURES_ID, "Feature cards",
                "A full-width section laying its Feature cards out in a responsive grid under the section's "
                        + "title. Add only Feature cards to it.",
                body, List.of(FEATURE_CARD_ID), null);
    }

    private static ContentTemplate bandStats() {
        final String body = """
                <section class="band band-dark">
                    <div class="band-inner">
                        <h2 class="band-heading band-center">{{container:title}}</h2>
                        <div class="statGrid">
                        {{children:start}}
                            <div class="stat-cell">{{child}}</div>
                        {{children:end}}
                        </div>
                    </div>
                </section>
                """;
        return containerBand(BAND_STATS_ID, "Key numbers",
                "A dark full-width section showing up to four Stat items in a row under the section's title.",
                body, List.of(STAT_ITEM_ID), STATS_MAX);
    }

    /** Each child is a question: the child's TITLE is the question and its text the answer. */
    private static ContentTemplate bandFaq() {
        final String body = """
                <section class="band band-tint">
                    <div class="band-inner band-prose">
                        <h2 class="band-heading band-center">{{container:title}}</h2>
                        <div class="faqList">
                        {{children:start}}
                            <details class="faqItem"><summary class="faqQuestion">{{child:title}}</summary>
                                <div class="faqAnswer">{{child}}</div></details>
                        {{children:end}}
                        </div>
                    </div>
                </section>
                """;
        return containerBand(BAND_FAQ_ID, "Questions and answers",
                "A full-width section of questions that open to show their answers. Add Text Only items: "
                        + "each item's title is the question and its text the answer.",
                body, List.of(TEXT_ONLY_ID), null);
    }

    private static ContentTemplate bandLogos() {
        final String body = """
                <section class="band band-plain">
                    <div class="band-inner">
                        <h2 class="band-heading band-center">{{container:title}}</h2>
                        <div class="logoStrip">
                        {{children:start}}
                            <div class="logo-cell">{{child}}</div>
                        {{children:end}}
                        </div>
                    </div>
                </section>
                """;
        return containerBand(BAND_LOGOS_ID, "Logo strip",
                "A full-width row of small logos (Image items) under the section's title, e.g. the "
                        + "organizations or partners a site wants to name.",
                body, List.of(IMAGE_ID), null);
    }

    /**
     * Sent when an org admin invites an email address that has no account yet ({@code OrgCommands}). The
     * site is a TOKEN, never a name in the copy: an org with its own subdomain invites people to ITS site
     * ({@code siteName} = the org's name, {@code siteHost} = {@code acme.unitetrip.com}), and every other org
     * to the shared site it is listed on. Installed rows are runtime-editable and are NOT rewritten by a
     * later install, so a deployment that installed the older, host-naming copy must re-install (or edit)
     * this template to get the tokens.
     *
     * <p>{@code createAccountUrl} (the name is kept for installed rows) is the site's LOGIN page with the
     * invitee's address pre-filled, not the create-account page: the login step checks whether an account
     * exists by now and either signs the person in or carries the address on to Create Account.
     */
    private static ContentTemplate orgInvite() {
        final String body = """
                <p><b>{{orgName}}</b> has invited you to join them on {{siteName}}.</p>
                <p><a href="{{createAccountUrl}}">Sign in or create your account</a> to get started.</p>
                <p>Once you have an account, {{orgName}}'s administrator will be able to add you as a
                member, and you will see your organization's trips and information when you sign in.</p>
                <p>Questions? Just reply to this email.</p>
                """;
        return mail(ORG_INVITE_ID, "{{orgName}} invites you to {{siteHost}}",
                "Sent when an organization admin invites an email address that has no account yet. "
                        + "Tokens: orgName, siteName (the site's name: the organization's own for a "
                        + "subdomain site, else the shared site's), siteHost (its hostname), "
                        + "createAccountUrl (the site's login page with the address pre-filled).",
                body);
    }

    /** Sent to the registering account owner the moment a registration (or family party) is submitted. */
    private static ContentTemplate registrationReceived() {
        final String body = """
                <p>Thank you for registering for <b>{{tripTitle}}</b>!</p>
                <p>We received your application for:</p>
                {{travelersBlock}}
                <p>The next step is approval: we review every registration, and you will hear from us once
                yours is confirmed.</p>
                <p><a href="{{tripUrl}}">{{tripLinkLabel}}</a></p>
                <p>Questions? Just reply to this email and we will get back to you.</p>
                """;
        return mail(REGISTRATION_RECEIVED_ID, "Registration received - {{tripTitle}}",
                "Sent to the registrant (the account owner for a family) when a registration is submitted. "
                        + "Tokens: tripTitle, tripUrl, tripLinkLabel (the link's words, for the kind of trip), "
                        + "travelersBlock (the submitted travelers as HTML).",
                body);
    }

    /** Sent when an administrator approves one registration. */
    private static ContentTemplate registrationApproved() {
        final String body = """
                <p>Welcome to <b>{{tripTitle}}</b>, {{firstName}}!</p>
                <p>Your registration has been approved. We are so glad you are coming.</p>
                {{ticketBlock}}
                <p><a href="{{itineraryUrl}}">{{itineraryLinkLabel}}</a></p>
                <p>Please make sure <a href="{{profileUrl}}">your profile</a> is complete (passport,
                birthdate, emergency contact): we need it for travel arrangements.</p>
                <p>Questions? Just reply to this email and we will get back to you.</p>
                """;
        return mail(REGISTRATION_APPROVED_ID, "You're confirmed - {{tripTitle}}",
                "Sent to a person (or, if they have no email, their family's managers) when their "
                        + "registration is approved. Tokens: tripTitle, firstName, itineraryUrl, "
                        + "itineraryLinkLabel (the link's words, for the kind of trip), profileUrl, "
                        + "ticketBlock (a conference's ticket link, empty otherwise).",
                body);
    }

    /** Sent to every support-channel admin when a member files a support request. */
    private static ContentTemplate supportRequest() {
        final String body = """
                <p>{{requestBlock}}</p>
                <p style="font-size:0.85em;color:#666;">You are receiving this because you are a support
                channel admin (Settings page). The requester cannot see the channel; follow up with them
                directly.</p>
                """;
        return mail(SUPPORT_REQUEST_ID, "{{subject}}",
                "Sent to support-channel admins when a member files a request. Tokens: subject, "
                        + "requestBlock (the request as HTML, including the admin action link).",
                body);
    }

    // A mail starter: the NAME is the subject-line template, the body is HTML with {{tokens}}.

    /**
     * Sent to the payer when a payment completes. Tokens (filled by PaymentMailer, never authors):
     * payerName, tripTitle, totalPaid, feeNote, donationAmount, donationNote, captureId, processorName,
     * paymentDate, orgName, amountsBlock (Raw HTML table of person -> amount).
     */
    private static ContentTemplate paymentConfirmation() {
        final String body = """
                <p>Dear {{payerName}},</p>
                <p>Thank you! Your payment of <b>{{totalPaid}}</b> for <b>{{tripTitle}}</b> was received
                by {{orgName}}.</p>
                {{amountsBlock}}
                <p>{{feeNote}}</p>
                <p>{{donationNote}}</p>
                <p style="font-size:0.85em;color:#666;">Processor: {{processorName}} &middot;
                transaction id {{captureId}} &middot; {{paymentDate}}</p>
                """;
        return mail(PAYMENT_CONFIRMATION_ID, "Payment received - {{tripTitle}}",
                "Payment confirmation email; the name doubles as the subject line.", body);
    }

    /**
     * Sent when a payment that was ACCEPTED and shown as "processing" later fails -- a bank debit returned
     * days after the payer left the page. Tokens: the confirmation's set plus failureReason.
     */
    private static ContentTemplate checkoutConfirmation() {
        final String body = """
                <p>Dear {{payerName}},</p>
                <p>Thank you for registering for <b>{{tripTitle}}</b> ({{tripDates}}).</p>
                {{registrantsBlock}}
                <p>{{statusNote}}</p>
                <p>Total paid: <b>{{totalPaid}}</b> ({{paymentMethod}}). {{feeNote}}</p>
                <p style="font-size:0.85em;color:#666;">{{orgName}} &middot; reference {{captureId}}
                &middot; {{paymentDate}}</p>
                """;
        return mail(CHECKOUT_CONFIRMATION_ID, "Registration confirmed - {{tripTitle}}",
                "Sent when a priced checkout is paid: each person's registration type, price, status and ticket; "
                        + "the name doubles as the subject line.", body);
    }

    /**
     * Sent to the buyer when a store order is paid (docs/store.md, "The confirmation"). Tokens, filled by
     * {@code StoreMailer}, never by authors: buyerName, orgName (the SELLER: the organization), orderNumber,
     * itemsBlock (raw HTML: each item with its options, quantity and price), subtotal, taxLine (raw HTML: one
     * paragraph naming the jurisdiction and the tax, or nothing for a store that collects none), totalPaid,
     * paymentMethod (how it was paid), pickupBlock (raw HTML: where and when to pick up), orderUrl, policyUrl (the
     * store's Terms of Sale and Refund policy as the buyer accepted them), sellerBlock (raw HTML: the seller's
     * postal address and contact email as the order snapshotted them, each after a line break; nothing for an
     * order holding neither), captureId, paymentDate.
     *
     * <p>The last two paragraphs say who the seller is, with its address, and that the platform is not. Every
     * order confirmation must: an organization rewording its copy keeps both.
     */
    private static ContentTemplate storeOrderConfirmation() {
        final String body = """
                <p>Dear {{buyerName}},</p>
                <p>Thank you for your order from <b>{{orgName}}</b>. Your order number is
                <b>{{orderNumber}}</b>.</p>
                {{itemsBlock}}
                <p>Subtotal: {{subtotal}}</p>
                {{taxLine}}
                <p>Total paid: <b>{{totalPaid}}</b> ({{paymentMethod}})</p>
                <p><b>Pickup</b></p>
                {{pickupBlock}}
                <p><a href="{{orderUrl}}">See your order</a> &middot;
                <a href="{{policyUrl}}">Terms of Sale and Refund policy</a></p>
                <p style="font-size:0.85em;color:#666;">Sold by {{orgName}}{{sellerBlock}}</p>
                <p style="font-size:0.85em;color:#666;">UniteTrip provides the software and is not the seller.
                Reference {{captureId}} &middot; {{paymentDate}}</p>
                """;
        return mail(STORE_ORDER_CONFIRMATION_ID, "Order {{orderNumber}} confirmed - {{orgName}}",
                "Sent when a store order is paid: the order number, the seller, each item, the tax, the total, how "
                        + "it was paid, where to pick it up and the store's policies; the name doubles as the "
                        + "subject line.", body);
    }

    private static ContentTemplate paymentFailed() {
        final String body = """
                <p>Dear {{payerName}},</p>
                <p>Unfortunately your payment of <b>{{totalPaid}}</b> for <b>{{tripTitle}}</b> did not go
                through: {{failureReason}}.</p>
                <p>Nothing was recorded on your balance with {{orgName}}, and you were not charged. Please
                make the payment again, or reply to this email if you have questions.</p>
                <p style="font-size:0.85em;color:#666;">Processor: {{processorName}} &middot;
                reference {{captureId}}</p>
                """;
        return mail(PAYMENT_FAILED_ID, "Payment not completed - {{tripTitle}}",
                "Sent when an accepted payment (a bank debit) later fails; the name doubles as the subject line.",
                body);
    }

    private static ContentTemplate bankVerify() {
        final String body = """
                <p>Dear {{payerName}},</p>
                <p>Your payment of <b>{{totalPaid}}</b> for <b>{{tripTitle}}</b> is waiting for one more step.
                {{processorName}} is sending a small deposit to your bank account to make sure the account is
                yours. It usually arrives in one or two business days.</p>
                <p>When it arrives, open your payment and enter what the deposit shows:
                <a href="{{verifyUrl}}">Confirm my bank account</a>. {{verifyByNote}}</p>
                <p>Nothing has been charged yet. Reply to this email if you have questions.</p>
                """;
        return mail(BANK_VERIFY_ID, "Please confirm your bank account - {{tripTitle}}",
                "Sent when a bank payment waits for the payer to confirm the bank's small deposit, and again two "
                        + "days before the time to confirm it runs out; the name doubles as the subject line.",
                body);
    }

    private static ContentTemplate mail(final String id, final String subject, final String description,
            final String body) {
        return new ContentTemplate(id, 0, subject, description, body,
                List.of(), null, null, TemplateKind.MAIL, null, null, null);
    }

    private static ContentTemplate container() {
        return new ContentTemplate(CONTAINER_ID, 0, "Container",
                "Holds an ordered list of other content items, with an optional heading. The body is the "
                        + "row wrapped around EACH child: {{child}} marks where the item renders, and "
                        + "{{child:title}} / {{child:id}} / {{child:index}} read that item's properties.",
                ContentRenderer.DEFAULT_CHILD_ROW,
                List.of(), null, null, TemplateKind.CONTAINER, null, null, null);
    }

    private static ContentTemplate pilgrimages() {
        return programmatic(PILGRIMAGES_ID, "Trip Listings",
                "The public trips of one language as picture cards, straight from the trip data.");
    }

    private static ContentTemplate photoAlbums() {
        return programmatic(PHOTO_ALBUMS_ID, "Trip Photo Albums",
                "A photo gallery per recent trip, from the publicly-visible chat photos.");
    }

    private static ContentTemplate file() {
        return programmatic(FILE_ID, "File (from media library)",
                "A link to one media-library document; its name and size stay in sync with the library.");
    }

    /**
     * The Documents group: its title, then each File on a cross-bullet row. The row owns the bullet because a File
     * draws none (it is the document alone), and a File whose document is hidden draws nothing, row included.
     */
    public static final String DOCUMENT_LIST_BODY = """
            <div class="band-prose">
            <h3 class="contentTitle">{{container:title}}</h3>
            <ul class="qopBullets" style="font-size:1.15em;">{{children:start}}
                <li>{{child}}</li>{{children:end}}
            </ul></div>""";

    private static ContentTemplate documentList() {
        return containerBand(DOCUMENT_LIST_ID, "Document list",
                "A heading over documents from the media library, each on its own cross-bullet row. Add only "
                        + "File items to it.",
                DOCUMENT_LIST_BODY, List.of(FILE_ID), null);
    }

    private static ContentTemplate person() {
        return programmatic(PERSON_ID, "Person (from account)",
                "One person's card: photo, name, role and contact details, read live from their account.");
    }

    private static ContentTemplate tripSchedule() {
        return programmatic(TRIP_SCHEDULE_ID, "Event schedule",
                "The event's public agenda by day, straight from its itinerary events (presenter, room, track).");
    }

    private static ContentTemplate tripRegistration() {
        return programmatic(TRIP_REGISTRATION_ID, "Registration",
                "Registration status, places left, prices, a countdown and the Register button, from the event.");
    }

    /**
     * The Trip Detail Pictures layout (docs/content-templates.md, "Live sections with a layout"): the built-in hero
     * of {@code WEB-INF/tripTopPictures.xhtml}, token for token. One picture (or Show: cover only) is the cover in
     * its placeholder color; two or more are the gallery, the component the page draws at {@code {{trip:gallery}}}.
     */
    public static final String TRIP_PICTURES_LAYOUT = """
            <div class="tripHero">
                {{#trip:single}}<span class="tripHeroMedia" style="background-color:{{trip:coverColor}}">\
            {{trip:cover}}</span>{{/trip:single}}
                {{#trip:gallery}}{{trip:gallery}}{{/trip:gallery}}
            </div>
            """;

    /**
     * The Trip Details layout: the built-in facts block of {@code WEB-INF/tripTopFacts.xhtml}, element for element.
     * One card of three zones: the trip (its dates with the days to go, its destination), its people, and the
     * price with the Register link and the flyer. Each fact is a block, kept when the trip has it and the section
     * shows it; the labels are the reader's language. A layout cannot ask "any of these", so a zone holding no fact
     * is hidden by the stylesheet ({@code tripCards.css}), which is also why every line break here sits between two
     * elements of a flex or grid box, where it draws nothing.
     *
     * <p>Two of its words are whole elements the server builds ({@code TripLayoutCommands}), as the pictures
     * layout's {@code {{trip:cover}}} is, because a starter must be something any page editor may save
     * ({@code TemplateScriptTest}): {@code {{trip:countdown}}}, the "days to go" chip, whose {@code data-}
     * attributes are the countdown script's own and so not an author's to type; and {@code {{trip:registerLink}}},
     * the Register link, whose address would otherwise be a placeholder at the start of an {@code href}.
     *
     * <p>The classes an organization's stylesheet may hook ({@code tripFacts}, {@code tripFact},
     * {@code tripFactDates}, {@code tripFactPrice}, {@code tripFactNote}, {@code flyerLink}) are on the elements
     * they were always on. {@code tripFactsPanel} is what the stylesheet's rules for this look key on, so a stored
     * copy of the earlier one-line layout, which lacks it, still draws as a line.
     */
    public static final String TRIP_DETAILS_LAYOUT = """
            <div class="tripFacts tripFactsPanel">
                <div class="tripFactsZone tripFactsZone-trip">
                    {{#trip:dates}}<p class="tripFact tripFactDates">
                        <i class="pi pi-calendar" aria-hidden="true"></i><span>{{trip:dates}}</span>
                        {{trip:countdown}}
                    </p>{{/trip:dates}}
                    {{#trip:destination}}<p class="tripFact tripFactPlace">
                        <i class="pi pi-map-marker" aria-hidden="true"></i><span>{{trip:destination}}</span>
                    </p>{{/trip:destination}}
                </div>
                <div class="tripFactsZone tripFactsZone-staff">
                    {{#trip:director}}<p class="tripFact tripFactStaff">
                        <b>{{trip:directorLabel}}</b><span>{{trip:director}}</span>
                    </p>{{/trip:director}}
                    {{#trip:guide}}<p class="tripFact tripFactStaff">
                        <b>{{trip:guideLabel}}</b><span>{{trip:guide}}</span>
                    </p>{{/trip:guide}}
                    {{#trip:coordinators}}<p class="tripFact tripFactStaff">
                        <b>{{trip:coordinatorsLabel}}</b><span>{{trip:coordinators}}</span>
                    </p>{{/trip:coordinators}}
                </div>
                <div class="tripFactsZone tripFactsZone-cost">
                    {{#trip:price}}<p class="tripFact tripFactPrice">
                        <b>{{trip:priceLabel}}</b><span class="tripFactAmount">{{trip:price}}</span>
                        <span class="tripFactNote textMuted">{{trip:priceTerms}}</span>
                    </p>{{/trip:price}}
                    <div class="tripFactsActions">
                        {{#trip:register}}{{trip:registerLink}}{{/trip:register}}
                        {{#trip:flyer}}<a href="{{trip:flyerUrl}}" target="_blank" rel="nofollow noopener"
                                class="tripFact flyerLink"><i class="pi pi-file" aria-hidden="true"></i>
                            <span>{{trip:flyerLabel}}</span></a>{{/trip:flyer}}
                    </div>
                </div>
            </div>
            """;

    private static ContentTemplate tripPictures() {
        return programmatic(TRIP_PICTURES_ID, "Trip Detail Pictures",
                "The trip's pictures: the cover large and the rest as a gallery, or the cover alone.",
                TRIP_PICTURES_LAYOUT);
    }

    private static ContentTemplate tripDetails() {
        return programmatic(TRIP_DETAILS_ID, "Trip Details",
                "The trip's facts (dates, destination, staff, price, flyer) and its Register button, read from "
                        + "the trip.",
                TRIP_DETAILS_LAYOUT);
    }

    private static ContentTemplate metricGraph() {
        return programmatic(METRIC_GRAPH_ID, "Metric graph",
                "One of the app's own per-minute numbers over the last hours or days, for site admins only.");
    }

    /**
     * Metric graphs on a four-column grid (the dashboard): each child is a grid cell, and the cell spans the
     * columns and rows its graph's Width and Height ask for (site.css, {@code .metricGrid}, read through
     * {@code :has()} because a row cannot read a child's values). Narrow screens fall back to two columns, then one.
     */
    private static ContentTemplate graphGrid() {
        final String body = """
                <div class="metricGrid">
                {{children:start}}
                    <div class="metricCell">{{child}}</div>
                {{children:end}}
                </div>
                """;
        return new ContentTemplate(GRAPH_GRID_ID, 0, "Graph grid",
                "Metric graphs on a four-column grid, each as wide and as tall as its own settings say. Add only "
                        + "Metric graph items to it.",
                body, List.of(), null, null, TemplateKind.CONTAINER, List.of(METRIC_GRAPH_ID), null, null);
    }

    /**
     * A list of Person cards, one row each (the board of directors). The row layout lives in site.css
     * ({@code .peopleList} / {@code .peopleRow}); the body only names the classes, so a template edit cannot
     * desynchronize the four columns the person fragment emits.
     */
    private static ContentTemplate peopleList() {
        final String body = """
                <div class="peopleList">
                {{children:start}}
                    <div class="peopleRow">{{child}}</div>
                {{children:end}}
                </div>
                """;
        return new ContentTemplate(PEOPLE_LIST_ID, 0, "People list",
                "An ordered list of Person cards (photo, name, role, email, phone), one per row. Add only "
                        + "Person items to it.",
                body, List.of(), null, null, TemplateKind.CONTAINER, List.of(PERSON_ID), null, null);
    }

    /** A programmatic starter is a thin row over its registered type: same id, the type's properties. */
    private static ContentTemplate programmatic(final String typeId, final String name,
            final String description) {
        return programmatic(typeId, name, description, "");
    }

    /** As above, with a layout body, for a type that draws one ({@link TripLayout}). */
    private static ContentTemplate programmatic(final String typeId, final String name,
            final String description, final String layout) {
        final ProgrammaticContentTemplate type = ProgrammaticTypes.byId(typeId)
                .orElseThrow(() -> new IllegalStateException("No programmatic type: " + typeId));
        return new ContentTemplate(typeId, 0, name, description, layout,
                type.getProperties(), null, null, TemplateKind.PROGRAMMATIC, null, null, typeId);
    }

    private static ContentTemplate youtubeVideo() {
        final String body = """
                <div class="contentItem contentVideo">
                    <div style="position:relative;width:100%;max-width:840px;margin:0 auto;aspect-ratio:16/9;">
                        <iframe style="position:absolute;top:0;left:0;width:100%;height:100%;"
                                src="{{videoUrl}}" title="{{caption}}" frameborder="0"
                                allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope;
                                picture-in-picture; web-share" allowfullscreen="allowfullscreen"></iframe>
                    </div>
                    <div style="text-align:center;font-size:1.05em;margin-top:6px;">{{caption}}</div>
                </div>
                """;
        return new ContentTemplate(YOUTUBE_VIDEO_ID, 0, "YouTube Video",
                "A responsively-sized YouTube video with a caption underneath.", body,
                List.of(new Placeholder("videoUrl", Placeholder.Type.VIDEO_URL, "Video URL",
                                "Paste any YouTube link (watch, share, or shorts form)", true),
                        new Placeholder("caption", Placeholder.Type.TEXT, "Caption",
                                "Short text shown under the video", false)),
                null, null);
    }

    private static ContentTemplate image() {
        // A blank width renders width="" -- an invalid value the browser IGNORES, so leaving the prompt
        // empty shows the image at its natural size (capped by the max-width) rather than at width zero.
        final String body = """
                <div class="contentItem contentImage" style="text-align:center;">
                    <a href="{{linkUrl}}" target="_blank" rel="noopener">
                        <img src="{{imageUrl}}" alt="{{altText}}" width="{{width}}"
                                style="max-width:100%;height:auto;" loading="lazy" />
                    </a>
                    <div style="font-size:1.05em;margin-top:6px;">{{caption}}</div>
                </div>
                """;
        return new ContentTemplate(IMAGE_ID, 0, "Image",
                "A centered image, optionally linked, with a rich-text caption.", body,
                List.of(new Placeholder("imageUrl", Placeholder.Type.IMAGE_URL, "Image",
                                "The picture to show", true),
                        new Placeholder("width", Placeholder.Type.TEXT, "Width (pixels)",
                                "Displayed width in pixels, e.g. 212; blank = natural size", false),
                        new Placeholder("linkUrl", Placeholder.Type.URL, "Link URL",
                                "Optional page to open when the image is clicked", false),
                        new Placeholder("altText", Placeholder.Type.TEXT, "Alt text",
                                "Short description for screen readers", true),
                        new Placeholder("caption", Placeholder.Type.RICH_TEXT, "Caption",
                                "Optional rich-text caption under the image", false)),
                null, null);
    }

    /**
     * Empty room on a page (2026-11-25, the owner's request, for what a plain-text section holding an empty
     * styled div did before). Every value lands inside a {@code style} attribute, so each is checked: the
     * lengths are {@link Placeholder#FORMAT_CSS_LENGTH} (anything else renders as nothing) and {@code display}
     * is a menu. Blank height is the stylesheet's default ({@code .tripSpacer}); blank width spans the page.
     */
    private static ContentTemplate spacer() {
        final String body = """
                <div class="tripSpacer tone-{{tone}}" style="height:{{height}};width:{{width}};display:{{display}}"
                        aria-hidden="true"></div>
                """;
        return new ContentTemplate(SPACER_ID, 0, "Spacer",
                "Empty room between sections: as tall (and as wide) as you say.", body,
                List.of(length("height", "Height", "How tall, such as 20px, 2em or 5vh (blank = 20px)", "40px"),
                        length("width", "Width", "How wide, such as 200px or 50% (blank = the whole width)", null),
                        choice("display", "Layout", "block starts on a line of its own; inline-block and inline "
                                + "sit beside what is next to them (blank = block)", SPACER_DISPLAYS, null),
                        choice("tone", "Tone", SPACER_TONE_HINT, TONES, null)),
                null, null);
    }

    private static ContentTemplate textOnly() {
        final String body = """
                <div class="contentItem contentText">{{body}}</div>
                """;
        return new ContentTemplate(TEXT_ONLY_ID, 0, "Text Only",
                "A free-form rich-text block.", body,
                List.of(new Placeholder("body", Placeholder.Type.RICH_TEXT, "Content",
                        "The text to show", false, "<p>A free-form block of text, formatted as you like.</p>")),
                null, null);
    }
}

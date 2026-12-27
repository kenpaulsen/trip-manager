package org.paulsens.trip.content;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.config.Configurator;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Attribute;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;
import org.paulsens.trip.model.Placeholder;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * A live section's layout body (docs/content-templates.md, "Live sections with a layout"): its tokens, blocks,
 * gallery slot and escaping, and what a save refuses.
 */
public class TripLayoutTest {

    private static final TripLayout.Vocabulary FACTS = new TripFactsType().layoutVocabulary();
    private static final TripLayout.Vocabulary PICTURES = new TripPicturesType().layoutVocabulary();

    private static TripLayout.Data data(final Map<String, String> text, final Set<String> blocks) {
        return new TripLayout.Data(text, Map.of(), blocks, Map.of(TripLayout.PROP_TONE, "tint"));
    }

    @Test
    public void aValueIsEscapedAndAMissingOneDrawsNothing() {
        final TripLayout.Rendered out = TripLayout.render("<p>{{trip:destination}}|{{trip:guide}}</p>",
                data(Map.of("destination", "<b>Rome & \"Assisi\"</b>"), Set.of()));
        Assert.assertEquals(out.before(), "<p>&lt;b&gt;Rome &amp; &quot;Assisi&quot;&lt;/b&gt;|</p>");
        Assert.assertEquals(out.after(), "");
        Assert.assertFalse(out.slot());
    }

    @Test
    public void markupTheServerBuiltIsWrittenAsBuilt() {
        final TripLayout.Data built = new TripLayout.Data(Map.of("cover", "<not used>"),
                Map.of("cover", "<img src=\"/c.jpg\" alt=\"A &amp; B\" />"), Set.of(), Map.of());
        Assert.assertEquals(TripLayout.render("<span>{{trip:cover}}</span>", built).before(),
                "<span><img src=\"/c.jpg\" alt=\"A &amp; B\" /></span>", "the html map wins over the text map");
    }

    @Test
    public void aBlockIsKeptOnlyWhenItsNameIsListed() {
        final String body = "{{#trip:price}}P{{/trip:price}}{{#trip:guide}}G{{/trip:guide}}";
        Assert.assertEquals(TripLayout.render(body, data(Map.of(), Set.of("price"))).before(), "P");
        Assert.assertEquals(TripLayout.render(body, data(Map.of(), Set.of())).before(), "");
        final String nested = "{{#trip:price}}a{{#trip:guide}}b{{/trip:guide}}c{{/trip:price}}";
        Assert.assertEquals(TripLayout.render(nested, data(Map.of(), Set.of("price"))).before(), "ac");
        Assert.assertEquals(TripLayout.render(nested, data(Map.of(), Set.of("price", "guide"))).before(), "abc");
        Assert.assertEquals(TripLayout.render(nested, data(Map.of(), Set.of("guide"))).before(), "",
                "an inner block goes with the block around it");
    }

    @Test
    public void aTypedValueIsNeverReadAgainAsAToken() {
        final TripLayout.Rendered out = TripLayout.render("<i>{{trip:destination}}</i><b>{{tone}}</b>",
                data(Map.of("destination", "{{tone}} {{trip:guide}} {{#trip:price}}", "guide", "G"), Set.of()));
        Assert.assertEquals(out.before(), "<i>{{tone}} {{trip:guide}} {{#trip:price}}</i><b>tint</b>");
    }

    @Test
    public void aPropertyIsFilledEscapedAndAMissingOneDrawsNothing() {
        final TripLayout.Data hostile = new TripLayout.Data(Map.of(), Map.of(), Set.of(),
                Map.of(TripLayout.PROP_TONE, "\"><script>"));
        Assert.assertEquals(TripLayout.render("<div class=\"x {{tone}}\">", hostile).before(),
                "<div class=\"x &quot;&gt;&lt;script&gt;\">");
        Assert.assertEquals(TripLayout.render("<div class=\"x {{tone}}\">",
                new TripLayout.Data(Map.of(), Map.of(), Set.of(), Map.of())).before(), "<div class=\"x \">");
    }

    @Test
    public void theBodyIsCutAtTheGallerySlot() {
        final String body = "<div class=\"hero\">{{#trip:gallery}}{{trip:gallery}}{{/trip:gallery}}</div>";
        final TripLayout.Rendered shown = TripLayout.render(body, data(Map.of(), Set.of(TripLayout.GALLERY)));
        Assert.assertTrue(shown.slot());
        Assert.assertEquals(shown.before(), "<div class=\"hero\">");
        Assert.assertEquals(shown.after(), "</div>");
        final TripLayout.Rendered hidden = TripLayout.render(body, data(Map.of(), Set.of()));
        Assert.assertFalse(hidden.slot(), "a slot inside a dropped block is gone with it");
        Assert.assertEquals(hidden.before(), "<div class=\"hero\"></div>");
    }

    @Test
    public void aBlankBodyDrawsNothing() {
        for (final String blank : new String[] {null, "", "  \n"}) {
            Assert.assertEquals(TripLayout.render(blank, data(Map.of(), Set.of())),
                    new TripLayout.Rendered("", "", false));
            Assert.assertNull(TripLayout.problem(blank, FACTS), "blank is the built-in layout");
        }
    }

    /** The address an external trip's provider gave: the only part of the Register link a person outside types. */
    private static final String HOSTILE_LINK = "<a class=\"tripJoin\" "
            + "href=\"https://x.example/onmouseover=alert(1)//\">Register</a>";

    private static TripLayout.Data hostile(final Set<String> blocks) {
        return new TripLayout.Data(Map.of(), Map.of("registerLink", HOSTILE_LINK), blocks,
                Map.of(TripLayout.PROP_TONE, "{{trip:registerLink}}"));
    }

    /** What a refused body draws, with every block kept and with none: nothing, whatever the trip has. */
    private static void assertRefusedAndBlank(final String body, final String messagePart) {
        final String problem = TripLayout.problem(body, FACTS);
        Assert.assertNotNull(problem, "refused at save: " + body);
        Assert.assertTrue(problem.contains(messagePart), problem);
        for (final Set<String> blocks : List.of(Set.<String>of(), Set.of("guide", "register", "price"))) {
            Assert.assertEquals(TripLayout.render(body, hostile(blocks)), new TripLayout.Rendered("", "", false),
                    "a stored body like this draws nothing: " + body);
        }
    }

    /**
     * The save's script check reads the body as typed, and cutting blocks out came after it: a word typed in two
     * halves around an empty block was no word when checked and the Register link's markup when drawn, inside the
     * attribute it was typed in (review of d13e5874, 2026-12-27).
     */
    @Test
    public void aBlockMarkInsideAnotherWordIsRefusedAndDrawsNothing() {
        final String inWord = "inside another word";
        assertRefusedAndBlank("<div title=\"{{trip:{{#trip:register}}{{/trip:register}}registerLink}}\">Hover</div>",
                "inside a tag");
        assertRefusedAndBlank("<p>{{trip:{{#trip:register}}{{/trip:register}}registerLink}}</p>", inWord);
        assertRefusedAndBlank("<p>{{trip:{{#trip:guide}}x{{/trip:guide}}countdown}}</p>", inWord);
        assertRefusedAndBlank("<p>{{{#trip:guide}}{{/trip:guide}}{trip:registerLink}}</p>", inWord);
        assertRefusedAndBlank("<p>{{#trip:guide}}{{{{/trip:guide}}trip:registerLink}}</p>", inWord);
        assertRefusedAndBlank("<p>{{trip:registerLink}{{#trip:guide}}{{/trip:guide}}}</p>", inWord);
        assertRefusedAndBlank("<p>{{#trip:guide}}{{trip:{{/trip:guide}}registerLink}}</p>", inWord);
        assertRefusedAndBlank("<p>{{to{{#trip:guide}}{{/trip:guide}}ne}}</p>", inWord);
    }

    /**
     * A block the trip has nothing for is cut out whole, so a mark inside a tag can take that tag's closing quote
     * with it: the harmless attribute text after it then becomes the tag's own attributes.
     */
    @Test
    public void aBlockMarkInsideATagIsRefusedAndDrawsNothing() {
        final String handler = " onmouseover=alert(1) ";
        for (final String body : List.of(
                "<div title=\"{{#trip:guide}}\">{{/trip:guide}}<b data-x=\"" + handler + "\">Hover</b></div>",
                "<div title='{{#trip:guide}}'>{{/trip:guide}}<b data-x='" + handler + "'>Hover</b></div>",
                "<div {{#trip:guide}}title=\"x\"{{/trip:guide}}>Hover</div>",
                "<div title=\"a>b {{#trip:guide}}\">{{/trip:guide}}<b data-x=\"" + handler + "\">Hover</b></div>",
                "<div title=\"x\"{{#trip:guide}}>a</div><div>{{/trip:guide}}b</div>",
                "<{{#trip:guide}} {{/trip:guide}}b" + handler + ">Hover</b>",
                "<p>a</p><{{#trip:guide}}>{{/trip:guide}}b" + handler + ">Hover</b>",
                "<p>1 <{{#trip:guide}}{{/trip:guide}}img src=x onerror=alert(1)></p>",
                "<div>{{#trip:guide}}<b title=\"{{/trip:guide}}\">x</b></div>",
                "<b>x</b {{#trip:guide}}{{/trip:guide}}>",
                "<div title=\"{{#trip:guide}}{{/trip:guide}}")) {
            assertRefusedAndBlank(body, "inside a tag");
        }
    }

    /**
     * A comment whose opening sits in one block and whose end in another hid a tag from the structure check as
     * typed, and the trip with neither block got the tag (second review of 049a2dec, 2026-12-27); a textarea did
     * the same. A mark may not stand where a browser reads text, and the save reads the body without its blocks too.
     */
    @Test
    public void aBlockMarkInsideACommentOrPlainTextIsRefusedAndDrawsNothing() {
        final String tag = "<div x=\"\" x={{trip:destination}}>Hover</div>";
        for (final String body : List.of(
                "{{#trip:guide}}<!-- >{{/trip:guide}}" + tag + "{{#trip:guide}}-->{{/trip:guide}}",
                "{{#trip:guide}}<textarea>{{/trip:guide}}" + tag + "{{#trip:guide}}</textarea>{{/trip:guide}}",
                "{{#trip:guide}}<TEXTAREA x=\"1\">{{/trip:guide}}" + tag + "{{#trip:guide}}</textarea>{{/trip:guide}}",
                "<!-- a > {{#trip:guide}}-->{{/trip:guide}}" + tag + "<!-- -->",
                "<style>.a > .b {}{{#trip:guide}}</style>{{/trip:guide}}<p>x</p>",
                "<title>a{{#trip:guide}}b{{/trip:guide}}</title>",
                "<p>a</p><!-- one --><!-- two > {{#trip:guide}}x{{/trip:guide}}")) {
            assertRefusedAndBlank(body, "inside a comment");
        }
        for (final String body : List.of("<!-- a > b --><p>{{#trip:guide}}x{{/trip:guide}}</p><!-- c -->",
                "<style>.a > .b {}</style>{{#trip:guide}}<p>x</p>{{/trip:guide}}")) {
            Assert.assertNull(TripLayout.problem(body, FACTS), body);
        }
        final String bare = TripLayout.problem("<b>{{#trip:guide}}</b>{{/trip:guide}}", FACTS);
        Assert.assertNotNull(bare, "fine with the block, an unclosed b without it");
        Assert.assertTrue(bare.contains("none of the blocks"), bare);
        final String later = TripLayout.problem("<p>a</p>\n{{#trip:guide}}<i>b\nc</i>\n{{/trip:guide}}\n"
                + "<b>{{#trip:price}}</b>{{/trip:price}}", FACTS);
        Assert.assertTrue(later.contains("line 5"), "the line it was typed on, not the line left after the cut: "
                + later);
    }

    /**
     * A trip has any mix of a layout's blocks, and only "all" and "none" were judged: one block opened a select
     * and another closed it, so a trip with a guide and no price left the select open over the section after
     * the layout (review of 1e121f85, 2026-12-27). A mark stands in ordinary markup, never under svg, math or
     * select, and each block's own content is whole by itself.
     */
    @Test
    public void aBlockIsWholeByItselfAndItsMarksStandInOrdinaryMarkup() {
        for (final String body : List.of(
                "{{#trip:guide}}<select>{{/trip:guide}}{{#trip:price}}</select>{{/trip:price}}",
                "<svg>{{#trip:guide}}<path d=\"M0 0\"/>{{/trip:guide}}</svg>",
                "<math><mi>{{#trip:guide}}x{{/trip:guide}}</mi></math>",
                "<select><option>a</option>{{#trip:guide}}<option>b</option>{{/trip:guide}}</select>")) {
            assertRefusedAndBlank(body, "svg, math or select");
        }
        for (final String body : List.of(
                "{{#trip:guide}}<div class=\"a\">{{/trip:guide}}x{{#trip:price}}</div>{{/trip:price}}",
                "<p>a</p>{{#trip:guide}}<ul><li>b{{/trip:guide}}{{#trip:price}}</li></ul>{{/trip:price}}",
                "{{#trip:guide}}<b>{{#trip:price}}</b>{{/trip:price}}<i>x</i>{{/trip:guide}}{{#trip:register}}"
                        + "<b></b>{{/trip:register}}")) {
            final String problem = TripLayout.problem(body, FACTS);
            Assert.assertNotNull(problem, body);
            Assert.assertTrue(problem.contains("complete by itself"), problem);
        }
        // Named on the line the author typed it on, not counted from the block's opening mark.
        final String late = TripLayout.problem("<p>a</p>\n<p>b</p>\n{{#trip:guide}}<i>x</i>\n<div class=\"a\">"
                + "{{/trip:guide}}x{{#trip:price}}</div>{{/trip:price}}", FACTS);
        Assert.assertTrue(late.contains("line 4"), late);
        for (final String body : List.of(
                "{{#trip:guide}}<svg viewBox=\"0 0 1 1\"><path d=\"M0 0\"/></svg> {{trip:guide}}{{/trip:guide}}",
                "<ul>{{#trip:guide}}<li>{{trip:guide}}</li>{{/trip:guide}}{{#trip:price}}<li>{{trip:price}}</li>"
                        + "{{/trip:price}}</ul>",
                "{{#trip:guide}}<div>{{#trip:price}}<p>{{trip:price}}</p>{{/trip:price}}</div>{{/trip:guide}}")) {
            Assert.assertNull(TripLayout.problem(body, FACTS), body);
        }
    }

    /**
     * The drawing drops a word filled with markup that stands inside a tag, or after a less-than sign nothing
     * closes, and the page says nothing: the save has to. Before, "Children < 12" before the Register link saved
     * cleanly and drew no link.
     */
    @Test
    public void aMarkupWordTheDrawingWouldDropIsRefusedAtSave() {
        for (final String body : List.of("<p>Children < 12 travel free. {{trip:registerLink}}</p>",
                "<div title=\"{{trip:registerLink}}\">Hover</div>", "<p>1 < {{trip:countdown}}</p>",
                "<div title=\"a>b {{trip:countdown}}\">x</div>")) {
            final String problem = TripLayout.problem(body, FACTS);
            Assert.assertNotNull(problem, body);
            Assert.assertTrue(problem.contains("would not draw it") && problem.contains("&lt;"), problem);
        }
        Assert.assertNotNull(TripLayout.problem("<p>1 < {{trip:gallery}}</p>", PICTURES), "the slot as well");
        Assert.assertNotNull(TripLayout.problem("<p>1 < {{trip:cover}}</p>", PICTURES));
        Assert.assertNull(TripLayout.problem("<p>Children &lt; 12 travel free. {{trip:registerLink}}</p>", FACTS));
        for (final String commented : List.of("<!-- {{trip:registerLink}} sits in the sidebar --><p>x</p>",
                "<!-- <p>{{trip:registerLink}}</p> --><p>x</p>")) {
            Assert.assertNull(TripLayout.problem(commented, FACTS), "put out of the way on purpose: " + commented);
            Assert.assertTrue(Jsoup.parse(TripLayout.render(commented, hostile(Set.of())).before())
                    .select("a.tripJoin").isEmpty(), "and the page shows no link: " + commented);
        }
        Assert.assertNotNull(TripLayout.problem("<p>x</p><!-- {{trip:registerLink}} never closed", FACTS));
        Assert.assertNotNull(TripLayout.problem("<!-- <style> --><p>Children < 12 {{trip:registerLink}}</p>"
                + "<style>.a{}</style>", FACTS), "a style opened inside a comment that ended excuses nothing");
        Assert.assertNotNull(TripLayout.problem("<p title=\"<!--\">Children < 12 {{trip:registerLink}}</p><!-- x -->",
                FACTS), "nor does a comment opening typed inside a quoted value");
        Assert.assertNull(TripLayout.problem("<p>Children < 12: {{trip:destination}}</p><p>{{trip:registerLink}}</p>",
                FACTS), "a typed value is escaped and drawn anywhere; the link after a closed tag is drawn");
    }

    /** Marks between tags are what a layout is made of: around whole tags, beside text, and inside one another. */
    @Test
    public void blockMarksBetweenTagsAreFineAndDrawAsBefore() {
        for (final String body : List.of(
                "<div class=\"x\">{{#trip:guide}}<b title=\"a > b\">{{trip:guide}}</b>{{/trip:guide}}</div>",
                "{{#trip:guide}}<p>a</p>{{/trip:guide}}{{#trip:price}}b{{/trip:price}}",
                "<p>{{#trip:guide}}{{#trip:price}}{{trip:price}}{{/trip:price}}{{/trip:guide}}</p>",
                "<p>2 > 1 {{#trip:guide}}{{trip:guide}}{{/trip:guide}} {{tone}}{{#trip:price}}x{{/trip:price}}</p>",
                "<p>{{trip:guide}}{{#trip:guide}}x{{/trip:guide}}{{trip:price}}</p>")) {
            Assert.assertNull(TripLayout.problem(body, FACTS), body);
        }
        Assert.assertEquals(TripLayout.render("<p>{{trip:guide}}{{#trip:guide}}x{{/trip:guide}}{{tone}}</p>",
                data(Map.of("guide", "G"), Set.of("guide"))).before(), "<p>Gxtint</p>");
        for (final String starter : List.of(StarterTemplates.TRIP_DETAILS_LAYOUT,
                StarterTemplates.TRIP_PICTURES_LAYOUT)) {
            final TripLayout.Rendered drawn = TripLayout.render(starter, data(Map.of(), Set.of()));
            Assert.assertFalse(drawn.before().isBlank(), "a starter still draws");
        }
    }

    /** Every word a trip layout fills with markup, as the fill is handed them, each with the hostile address. */
    private static TripLayout.Data markupWords(final String destination) {
        return new TripLayout.Data(Map.of("destination", destination),
                Map.of("registerLink", HOSTILE_LINK, "countdown", "<span class=\"chip\" title=\"onmouseover=alert(1)\">"
                        + "3 days</span>", "cover", "<img src=\"/c.jpg\" alt=\"x onmouseover=alert(1)\">"),
                Set.of("guide"), Map.of(TripLayout.PROP_TONE, "tint"));
    }

    /**
     * The save's script check and the fill read words differently (the first from the outermost braces, the second
     * the innermost), so a word behind one more brace passed the check and was filled with the Register link inside
     * the attribute (review of 049a2dec, 2026-12-27). The drawing decides for itself, on the text it really draws:
     * render is called directly here, on bodies no save has seen.
     */
    @Test
    public void aMarkupWordInsideATagIsNeverDrawnHoweverItIsSpelled() {
        for (final String word : List.of("registerLink", "countdown", "cover")) {
            final String w = "{{trip:" + word + "}}";
            final String markup = markupWords("=").html().get(word);
            for (final String body : List.of(
                    "<div title=\"" + w + "\">Hover</div>",
                    "<div title=\"{" + w + "\">Hover</div>",
                    "<div title=\"{{x " + w + "\">Hover</div>",
                    "<div title=\"{{" + w + "}}\">Hover</div>",
                    "<div title='a " + w + "'>Hover</div>",
                    "<div title=" + w + ">Hover</div>",
                    "<div " + w + ">Hover</div>",
                    "<div title=\"a>b " + w + "\">Hover</div>",
                    "<{{tone}} title=\"a>" + w + "\">Hover</div>",
                    "<{{trip:guide}}b title=\"a>" + w + "\">Hover</b>",
                    "<div a{{trip:destination}}\"b>" + w + "\">Hover</div>",
                    "<div title=\"{{#trip:guide}}x{{/trip:guide}}\" data-x=\"" + w + "\">Hover</div>",
                    "<p>1 < " + w + "</p>",
                    "<!-- " + w + " -->",
                    "<b>x</b " + w + ">",
                    "<div title=\"" + w,
                    "<div title=\"a>b" + w,
                    "<div title='a>" + w,
                    "<div title=x" + w)) {
                final String drawn = TripLayout.render(body, markupWords("=")).before();
                Assert.assertFalse(drawn.contains(markup), body + " drew " + drawn);
                Assert.assertFalse(drawn.contains("alert(1)"), body + " drew " + drawn);
            }
            Assert.assertEquals(TripLayout.render("<p class=\"{{tone}}\">" + w + "</p>{" + w + "{{x " + w,
                    markupWords("=")).before(), "<p class=\"tint\">" + markup + "</p>{" + markup + "{{x " + markup,
                    "between tags it is drawn, whatever stands before it");
            Assert.assertEquals(TripLayout.render("<div>" + w + "</div><b title=\"a>{{x " + w, markupWords("="))
                    .before(), "<div>" + markup + "</div><b title=\"a>{{x ",
                    "each place is judged by itself: the tag left open at the end gets none");
        }
    }

    /** What a layout body is typed from: tags opened and left open, quotes, braces, whole words and halves of them. */
    private static final List<String> SPELLINGS = List.of("<div title=\"", "<b data-x='", "<i ", "<p>", "</p>", "<",
            ">", "\"", "'", "=", " ", "/", "{", "}", "{{", "}}", "a", "<!--", "-->", "{{trip:registerLink}}", "{{trip:",
            "registerLink}}", "{{trip:destination}}", "{{tone}}", "{{#trip:guide}}", "{{/trip:guide}}",
            "{{#trip:price}}", "{{/trip:price}}", "{{ \" b=' }}", "{{ ' }}", "<textarea>", "</textarea>", " x=\"\"",
            " x=");

    /**
     * Sixty thousand bodies nobody checked, typed at random from {@link #SPELLINGS}, each drawn for a trip whose
     * destination is "=" (escaping leaves it alone, and it can turn typed text into an attribute) with no block
     * kept, one, and both. Whatever comes out, a browser must find the Register link only as itself: nothing of it
     * as another tag's attribute, in a name or in a value. A failure names the body, so it can be drawn again.
     */
    @Test
    public void noSpellingPutsTheRegisterLinkInsideATag() {
        withoutBlankLayoutWarnings(TripLayoutTest::drawRandomBodies);
    }

    /**
     * Runs {@code work} with the layout's warnings off: each body drawn blank for a misplaced mark is warned
     * about once, and these loops draw tens of thousands of them, which buried the rest of the build's output.
     */
    private static void withoutBlankLayoutWarnings(final Runnable work) {
        final String logger = TripLayout.class.getName();
        final Level before = LogManager.getLogger(logger).getLevel();
        Configurator.setLevel(logger, Level.ERROR);
        try {
            work.run();
        } finally {
            Configurator.setLevel(logger, before);
        }
    }

    private static void drawRandomBodies() {
        final Random random = new Random(20261227L);
        final TripLayout.Data[] trips = {hostileTrip(Set.of()), hostileTrip(Set.of("guide")),
            hostileTrip(Set.of("guide", "price"))};
        for (int each = 0; each < 60_000; each++) {
            final StringBuilder body = new StringBuilder();
            for (int part = 1 + random.nextInt(12); part > 0; part--) {
                body.append(SPELLINGS.get(random.nextInt(SPELLINGS.size())));
            }
            for (final TripLayout.Data trip : trips) {
                final String drawn = TripLayout.render(body.toString(), trip).before();
                for (final Parser parser : List.of(Parser.htmlParser(), Parser.xmlParser())) {
                    Jsoup.parse(drawn, "", parser).getAllElements().forEach(element -> element.attributes()
                            .forEach(attribute -> assertNotOfTheLink(element, attribute, body + " drew " + drawn)));
                }
            }
        }
    }

    private static TripLayout.Data hostileTrip(final Set<String> blocks) {
        return new TripLayout.Data(Map.of("destination", "="), Map.of("registerLink", HOSTILE_LINK), blocks,
                Map.of(TripLayout.PROP_TONE, "tint"));
    }

    /** The link's own two attributes on its own tag are the link; its words anywhere else are a tag it broke into. */
    private static void assertNotOfTheLink(final Element element, final Attribute attribute, final String what) {
        final String key = attribute.getKey().toLowerCase(Locale.ROOT);
        final String value = attribute.getValue();
        final boolean own = "a".equals(element.normalName()) && ("class".equals(key) && "tripJoin".equals(value)
                || "href".equals(key) && "https://x.example/onmouseover=alert(1)//".equals(value));
        Assert.assertFalse(!own && Stream.of("tripjoin", "x.example", "onmouseover")
                .anyMatch(word -> key.contains(word) || value.toLowerCase(Locale.ROOT).contains(word)),
                "<" + element.normalName() + " " + key + "=" + value + "> in what " + what);
    }

    /** The gallery is a whole component the page draws in the cut: a slot inside a tag is no slot. */
    @Test
    public void aGallerySlotInsideATagIsNoSlot() {
        final TripLayout.Data data = data(Map.of(), Set.of(TripLayout.GALLERY));
        for (final String body : List.of("<div title=\"{{trip:gallery}}\">x</div>",
                "<div title=\"{{{trip:gallery}}\">x</div>", "<div {{trip:gallery}}>x</div>",
                "<div title=\"a>{{x {{trip:gallery}}\">x</div>", "<p>1 < {{trip:gallery}}</p>")) {
            final TripLayout.Rendered drawn = TripLayout.render(body, data);
            Assert.assertFalse(drawn.slot(), body);
            Assert.assertEquals(drawn.after(), "", body);
            Assert.assertFalse(drawn.before().contains("gallery"), body + " drew " + drawn.before());
        }
        final TripLayout.Rendered second = TripLayout.render(
                "<div title=\"{{trip:gallery}}\">a</div>{{trip:gallery}}<p>b</p>{{trip:gallery}}", data);
        Assert.assertEquals(second, new TripLayout.Rendered("<div title=\"\">a</div>", "<p>b</p>", true),
                "the first slot between tags is the one; the others draw nothing");
    }

    /**
     * A section's property is whatever was stored for it, and a layout writes its Tone inside a class attribute:
     * filled before the trip's values, a Tone of {{trip:registerLink}} became the link's markup there.
     */
    @Test
    public void aPropertyHoldingATripWordStaysThatText() {
        Assert.assertEquals(TripLayout.render("<div class=\"x {{tone}}\">{{trip:registerLink}}</div>",
                hostile(Set.of())).before(), "<div class=\"x {{trip:registerLink}}\">" + HOSTILE_LINK + "</div>");
    }

    /** The verdict is remembered per body, and forgetting the lot when there are too many changes no answer. */
    @Test
    public void manyBodiesStillGetTheirOwnVerdict() {
        withoutBlankLayoutWarnings(TripLayoutTest::drawSixHundredOfEach);
    }

    private static void drawSixHundredOfEach() {
        for (int each = 0; each < 600; each++) {
            Assert.assertEquals(TripLayout.render("<p>" + each + "{{#trip:guide}}x{{/trip:guide}}</p>",
                    data(Map.of(), Set.of("guide"))).before(), "<p>" + each + "x</p>");
            Assert.assertEquals(TripLayout.render("<p title=\"" + each + "{{#trip:guide}}\">{{/trip:guide}}</p>",
                    data(Map.of(), Set.of("guide"))).before(), "");
        }
    }

    @Test
    public void theStarterLayoutsAreClean() {
        Assert.assertNull(TripLayout.problem(StarterTemplates.TRIP_DETAILS_LAYOUT, FACTS));
        Assert.assertNull(TripLayout.problem(StarterTemplates.TRIP_PICTURES_LAYOUT, PICTURES));
        Assert.assertNull(HtmlCheck.templateProblem(StarterTemplates.TRIP_DETAILS_LAYOUT));
        Assert.assertNull(HtmlCheck.templateProblem(StarterTemplates.TRIP_PICTURES_LAYOUT));
        Assert.assertNull(TripLayout.problem("<div class=\"{{tone}}\">{{#trip:dates}}{{trip:dates}}{{/trip:dates}}"
                + "</div>", FACTS));
    }

    @Test
    public void aSaveRefusesWhatTheSectionDoesNotKnow() {
        Assert.assertTrue(TripLayout.problem("<p>{{trip:nope}}</p>", FACTS).contains("{{trip:nope}}"));
        Assert.assertNotNull(TripLayout.problem("{{trip:gallery}}", FACTS), "the facts line has no gallery");
        Assert.assertNull(TripLayout.problem("<div>{{trip:gallery}}</div>", PICTURES));
        Assert.assertNotNull(TripLayout.problem("{{trip:dates}}", PICTURES), "a facts value is not a picture's");
        Assert.assertTrue(TripLayout.problem("{{#trip:nope}}x{{/trip:nope}}", FACTS).contains("nope"));
        Assert.assertTrue(TripLayout.problem("{{#trip:price}}x", FACTS).contains("price"), "opened, not closed");
        Assert.assertTrue(TripLayout.problem("{{/trip:price}}x{{#trip:price}}", FACTS).contains("price"),
                "closed before it is opened");
        Assert.assertNotNull(TripLayout.problem("<b>{{color}}</b>", FACTS), "not one of the section's properties");
        Assert.assertNotNull(TripLayout.problem("{{trip:gallery}}<p></p>{{trip:gallery}}", PICTURES),
                "one gallery");
    }

    @Test
    public void blocksNestedPastTheLimitAreRefused() {
        final List<String> names = List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "j");
        final TripLayout.Vocabulary deep = new TripLayout.Vocabulary(List.of(), names, List.of());
        final StringBuilder body = new StringBuilder();
        names.forEach(name -> body.append("{{#trip:").append(name).append("}}"));
        names.reversed().forEach(name -> body.append("{{/trip:").append(name).append("}}"));
        Assert.assertNotNull(TripLayout.problem(body.toString(), deep), "ten deep");
        Assert.assertNull(TripLayout.problem("{{#trip:a}}{{#trip:b}}x{{/trip:b}}{{/trip:a}}", deep), "two deep");
    }

    @Test
    public void theReferenceListsEveryWord() {
        final String facts = TripLayout.reference(FACTS);
        Assert.assertTrue(facts.contains("{{trip:dates}}") && facts.contains("{{trip:flyerLabel}}"), facts);
        Assert.assertTrue(facts.contains("{{#trip:flyer}}") && facts.contains("{{tone}}"), facts);
        Assert.assertFalse(facts.contains("gallery"), facts);
        Assert.assertTrue(facts.contains("{{trip:countdown}}") && facts.contains("{{trip:registerLink}}")
                && facts.contains("{{#trip:register}}"), facts);
        Assert.assertTrue(new TripFactsType().choicesFor("shown").stream()
                .noneMatch(choice -> TripLayout.REGISTER.equals(choice.value())),
                "the Register block is the page's to decide, never one of the facts a section picks");
        final String pictures = TripLayout.reference(PICTURES);
        Assert.assertTrue(pictures.contains(TripLayout.GALLERY_SLOT) && pictures.contains("{{#trip:single}}"),
                pictures);
    }

    @Test
    public void theToneIsOneOfTheBandsOrNone() {
        Assert.assertEquals(TripLayout.toneClass("tint"), "tone-tint");
        Assert.assertEquals(TripLayout.toneClass("transparent"), "tone-transparent");
        for (final String none : new String[] {null, "", "Dark", "tint\" onload=\"x"}) {
            Assert.assertEquals(TripLayout.toneClass(none), "", String.valueOf(none));
        }
        Assert.assertEquals(TripLayout.toneChoices().stream().map(ProgrammaticContentTemplate.Choice::value)
                .toList(), StarterTemplates.TONES);
    }

    @Test
    public void bothLiveSectionsOfferTheTone() {
        for (final ProgrammaticContentTemplate type : List.of(new TripFactsType(), new TripPicturesType())) {
            final Placeholder tone = type.getProperties().stream()
                    .filter(ph -> TripLayout.PROP_TONE.equals(ph.getName())).findFirst().orElseThrow();
            Assert.assertEquals(tone.getType(), Placeholder.Type.CHOICE);
            Assert.assertEquals(type.choicesFor(TripLayout.PROP_TONE), TripLayout.toneChoices());
            Assert.assertTrue(type.layoutVocabulary().properties().contains(TripLayout.PROP_TONE));
        }
        Assert.assertFalse(new TripFactsType().choicesFor("shown").isEmpty(), "its own menu is still there");
        Assert.assertFalse(new TripPicturesType().choicesFor("show").isEmpty());
        Assert.assertNull(ProgrammaticTypes.byId(StarterTemplates.TRIP_SCHEDULE_ID).orElseThrow()
                .layoutVocabulary(), "any other live type has no layout");
    }

    /** A File's words carry its own prefix (2026-11-26): filled the same way, and only its own pass a save. */
    @Test
    public void aFileLayoutUsesItsOwnWordsAndNoOthers() {
        final TripLayout.Vocabulary file = new FileType().layoutVocabulary();
        Assert.assertEquals(file.prefix(), TripLayout.FILE);
        final TripLayout.Data doc = new TripLayout.Data(Map.of("title", "Guide <2026>", "url", "/d/g.pdf"), Map.of(),
                Set.of(), Map.of());
        Assert.assertEquals(TripLayout.render(TripLayout.FILE,
                "<a href=\"{{file:url}}\">{{file:title}}</a>{{#file:description}}D{{/file:description}}", doc)
                        .before(), "<a href=\"/d/g.pdf\">Guide &lt;2026&gt;</a>", "no description, no block");
        Assert.assertEquals(TripLayout.render(TripLayout.FILE, "{{trip:gallery}}x", doc).before(), "{{trip:gallery}}x",
                "only a trip section is cut at a gallery slot");
        Assert.assertNull(TripLayout.problem("<a href=\"{{file:url}}\">{{file:title}}</a> {{file:size}}"
                + "{{#file:description}}<p>{{file:description}}</p>{{/file:description}}", file));
        Assert.assertNotNull(TripLayout.problem("{{trip:destination}}", file), "a trip word in a File layout");
        Assert.assertNotNull(TripLayout.problem("{{file:title}}", new TripFactsType().layoutVocabulary()),
                "a File word in a trip layout");
        Assert.assertNotNull(TripLayout.problem("{{container:title}}", file), "a group's word");
        Assert.assertNotNull(TripLayout.problem("{{file:pages}}", file), "a word the File type does not have");
        Assert.assertNotNull(TripLayout.problem("{{tone}}", file), "a File has no Tone");
        Assert.assertEquals(TripLayout.reference(file),
                "{{file:title}} {{file:url}} {{file:size}} {{file:description}} {{#file:description}}");
    }
}

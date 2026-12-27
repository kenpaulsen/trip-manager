package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Attribute;
import org.jsoup.nodes.Element;
import org.jsoup.parser.ParseSettings;
import org.jsoup.parser.Parser;
import org.jsoup.parser.Tag;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.TemplateKind;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Script in a template body (owner, 2026-12-02): exactly four constructs are script -- a {@code <script>} element,
 * an {@code on*} attribute, a {@code javascript:}/{@code vbscript:} address, and a reserved {@code data-} attribute
 * -- and {@link TemplateScript#strip} cuts those spans out of the text as typed, leaving every other character
 * where it was. The template body never goes through the page sanitizer, so the round trip must be byte-exact.
 */
public class TemplateScriptTest {

    private static final TemplateScript.TokenRules NONE = TemplateScript.TokenRules.TEXT;
    /** The placeholders a renderer screens to an address, which alone may start one. */
    private static final TemplateScript.TokenRules ADDRESSES =
            new TemplateScript.TokenRules(Set.of("img")::contains, Set.of(), Set.of());
    private static final String PREFIX = "<p>before {{msg}}</p>";
    private static final String SUFFIX = "<p>after {{msg}}</p>";

    /** Each attack, the exact body {@code strip} leaves, and a word its note must carry. */
    private static final List<String[]> ATTACKS = List.of(
            new String[] {"<script>alert(1)</script>", "", "<script>"},
            new String[] {"<SCRIPT>alert(1)</SCRIPT>", "", "<script>"},
            new String[] {"<svg><script>alert(1)</script><circle r=\"1\"/></svg>", "<svg><circle r=\"1\"/></svg>",
                    "<script>"},
            new String[] {"<div ONCLICK=\"go()\">x</div>", "<div >x</div>", "onclick"},
            new String[] {"<div onclick=go()>x</div>", "<div >x</div>", "onclick"},
            new String[] {"<div onclick='go()' class=\"c\">x</div>", "<div  class=\"c\">x</div>", "onclick"},
            new String[] {"<img src=x onerror=alert(1)>", "<img src=x >", "onerror"},
            new String[] {"<a href=\" java\tscript:alert(1)\">x</a>", "<a >x</a>", "href"},
            new String[] {"<a href=\"JaVaScRiPt:alert(1)\">x</a>", "<a >x</a>", "href"},
            new String[] {"<a href=\"&#106;avascript:alert(1)\">x</a>", "<a >x</a>", "href"},
            new String[] {"<a href='vbscript:x'>x</a>", "<a >x</a>", "href"},
            new String[] {"<a href=javascript:x onclick=y>q</a>", "<a  >q</a>", "onclick"},
            new String[] {"<form action=\"javascript:x\"><button formaction='JAVASCRIPT:y'>b</button></form>",
                    "<form ><button >b</button></form>", "formaction"},
            new String[] {"<svg><a xlink:href=\"javascript:x\">l</a></svg>", "<svg><a >l</a></svg>", "xlink:href"},
            new String[] {"<button data-pfconfirmcommand=\"x\">b</button>", "<button >b</button>",
                    "data-pfconfirmcommand"},
            new String[] {"<iframe srcdoc=\"&lt;script&gt;fetch('/api')&lt;/script&gt;\"></iframe>",
                    "<iframe ></iframe>", "srcdoc"},
            new String[] {"<div><noscript><div title=\"</noscript><img src=x onerror=alert(1)>\"></div></noscript>"
                    + "</div>", "<div></div>", "<noscript>"},
            new String[] {"<noembed><img src=x></noembed>", "", "<noembed>"},
            new String[] {"<svg><set attributeName=\"href\" to=\"javascript:alert(1)\"></set></svg>",
                    "<svg><set attributeName=\"href\" ></set></svg>", "<set>"},
            new String[] {"<table><tr><td>{{a}}</td></tr><script>x</script></table>",
                    "<table><tr><td>{{a}}</td></tr></table>", "<script>"});

    @Test
    public void everyAttackIsFoundAndCutExactly() {
        for (final String[] attack : ATTACKS) {
            final String body = PREFIX + attack[0] + SUFFIX;
            final List<String> notes = TemplateScript.find(body, NONE);
            Assert.assertFalse(notes.isEmpty(), "not found: " + attack[0]);
            Assert.assertTrue(notes.stream().anyMatch(note -> note.contains(attack[2])),
                    attack[0] + " -> " + notes);
            final String stripped = TemplateScript.strip(body, NONE);
            Assert.assertEquals(stripped, PREFIX + attack[1] + SUFFIX, attack[0]);
            Assert.assertTrue(TemplateScript.find(stripped, NONE).isEmpty(), "nothing left: " + stripped);
        }
    }

    @Test
    public void theNotesSayWhatGoesOncePerConstruct() {
        Assert.assertEquals(TemplateScript.find("<script>a</script><script>b</script>", NONE),
                List.of(Text.get("server.templateScript.script")), "the same construct twice is one note");
        Assert.assertEquals(TemplateScript.find("<div onclick=\"x\">a</div>", NONE),
                List.of(Text.get("server.templateScript.handler", "onclick", "div")));
        Assert.assertEquals(TemplateScript.find("<a href=\"javascript:x\">a</a>", NONE),
                List.of(Text.get("server.templateScript.address", "href", "a")));
        Assert.assertEquals(TemplateScript.find("<button data-pfconfirmcommand=\"x\">b</button>", NONE),
                List.of(Text.get("server.templateScript.reservedData", "data-pfconfirmcommand", "button")));
        Assert.assertEquals(TemplateScript.find("<a href=javascript:x onclick=y>q</a>", NONE).size(), 2,
                "two constructs on one element, two notes");
        Assert.assertEquals(TemplateScript.strip("<script>a</script><script>b</script>", NONE), "");
    }

    /** Everything that is not script is the author's: tokens, region markers, comments, tables, frames, CSS. */
    @Test
    public void aCleanBodyComesBackByteIdentical() {
        final List<String> clean = List.of(
                "<p>{{msg}}</p><!-- {{#each items}} --><table><tr><td>{{a}}</td></tr></table>"
                        + "<iframe src=\"https://x.example\"></iframe><style>p{color:red}</style>",
                "{{#each speakers}}<div class=\"card\">{{name}}</div>{{/each}}",
                "<table>{{rows}}<tr><td>{{a}}</td><td>{{b}}</td></tr></table>",
                "<a href=\"https://ok.example\" title=\"onclick\">ok</a><p data-safe=\"1\">t</p>",
                "<a href=\"/trips/{{u}}\">x</a><img src=\"{{img}}\" alt=\"{{t}}\"><a href=\"{{img}}\">y</a>",
                "<div style=\"width:{{t}}\">x</div>",
                "<a href=\"mailto:{{t}}\">m</a><a href=\"https://x.example/?q={{t}}\">q</a>",
                "plain text, no markup",
                "  <p>\n\tindented &amp; escaped &lt;b&gt;\n</p>  ",
                // A comma or semicolon in one address is part of it; only values and srcset list several.
                "<a href=\"https://maps.example/?q={{lat}},{{lng}}\">Map</a>",
                "<a href=\"/list?ids=1,{{t}}\">l</a><a href=\"/path;jsessionid={{t}}\">p</a>",
                // Script-like words in a quoted value or in prose are no attribute, and a lone "<" is text.
                "<a href=\"https://example.org/signup?online=1\">Sign up</a>",
                "<a href=\"https://example.org/?a=1&amp;onboarding=true\">Go</a>",
                "<p>Buy one = get one free</p><p>Learn JavaScript: the basics</p>",
                "<p>Kids</p>\nAges 5 < 10 ride free");
        for (final String body : clean) {
            Assert.assertTrue(TemplateScript.find(body, ADDRESSES).isEmpty(), body);
            Assert.assertSame(TemplateScript.strip(body, ADDRESSES), body, "no script: the body itself");
        }
        Assert.assertTrue(TemplateScript.find(null, NONE).isEmpty());
        Assert.assertTrue(TemplateScript.find(" ", NONE).isEmpty());
        Assert.assertNull(TemplateScript.strip(null, NONE));
        Assert.assertEquals(TemplateScript.strip("", NONE), "");
    }

    @Test
    public void strippingLeavesTheTokensAndTheMarkupAroundTheCutsInPlace() {
        final String body = "<!-- {{#each items}} --><table><tr><td onclick=\"x\">{{a}}</td></tr></table>"
                + "<script>steal()</script><iframe src=\"https://x.example\"></iframe>"
                + "<style>td{color:red}</style><!-- {{/each}} -->";
        Assert.assertEquals(TemplateScript.strip(body, NONE),
                "<!-- {{#each items}} --><table><tr><td >{{a}}</td></tr></table>"
                        + "<iframe src=\"https://x.example\"></iframe><style>td{color:red}</style><!-- {{/each}} -->");
    }

    /**
     * What no cut can remove is refused, with a note: script-like text this check's parse did not place (jsoup drops
     * a bare table row with its attributes; a comment or textarea a browser might read otherwise), and a placeholder
     * whose TEXT value could become script once filled, since a TEXT value is only HTML-escaped.
     */
    @Test
    public void whatNoCutCanRemoveIsRefused() {
        final List<String> refused = List.of(
                "<tr onclick=\"alert(1)\"><td>x</td></tr>",
                "<tr><td background=\"&#106;avascript:x\">x</td></tr>",
                "<p>a<!-- <script>x</script> --></p>",
                "<textarea><script>x</script></textarea>",
                "<tr data-pfconfirmcommand=\"x\"><td>x</td></tr>",
                "<a href=\"{{u}}\">More</a>",
                "<a href=\" {{img}}{{u}}\">More</a>",
                "<img src=\"/x.png\" {{h}}>",
                "<img alt={{t}} src=\"/x.png\">",
                "<a{{t}} href=\"/x\">x</a>",
                "<p><{{t}}></p>",
                "<div o{{x}}nclick=\"y\">x</div>",
                "<svg><animate attributeName=\"href\" values=\"{{t}}\"/></svg>",
                "<svg><animate attributeName=\"href\" values=\"/x;{{t}}\"/></svg>",
                "<iframe src=\"j{{t}}\"></iframe>",
                "<a href=\"java{{t}}\">x</a>",
                "<a href=\"\u0001{{t}}\">x</a>",
                "<a href=\"&#106;{{t}}\">x</a>",
                "<a href={{img}}>x</a>",
                "<img srcset=\"/a.png 1x, {{t}} 2x\">",
                // As a browser's tokenizer reads them: "=" and a quote before a name start that name.
                "<tr =\" onclick=alert(1) \"><td>x</td></tr>",
                "<tr x\"y onclick=alert(1) z\"w><td>x</td></tr>",
                "<tr title=x onclick=alert(1)><td>x</td></tr>",
                // A browser ends a declaration at the first ">", whatever quotes or brackets follow; no value may
                // swallow a name.
                "<![CDATA[ x > <tr onclick=alert(1)> ]]>",
                "<tr><td>a</td></tr><?x a=\"><tr onclick=alert(1)><td>x \"?></td></tr>",
                "<!DOCTYPE x [ > <tr onclick=alert(1)><td>x</td></tr> ]>",
                "<!x a=\"> <tr onclick=alert(1)><td>x\"></td></tr>",
                "<tr b=<![CDATA[ onclick=alert(1)><td>x</td></tr>",
                "<p>a</p><b",
                "<p>a</p></ b",
                "<p>a</p><",
                "<svg><script>x</svg>",
                // Raw-text elements end at their first end tag in a browser, whatever quote or comment is open.
                "<tr><td>a</td></tr><style><x a=\"</style><tr onclick=alert(1)><td>\"></td></tr>",
                "<tr><td>a<style><x a=\"</style></td></tr><tr onclick=alert(1)><td>\"></td></tr>",
                "<tr><td>a</td></tr><style>/* <x a=\"</style><tr onclick=alert(1)><td>x</td></tr><style>\"> */</style>",
                "<title><!--</title><tr onclick=alert(1)><td>x</td></tr>--></title>",
                "<xmp><x a=\"</xmp><tr onclick=alert(1)><td>\"</td></tr>",
                "<tr title=\"a>b\" onclick=alert(1)><td>x</td></tr>",
                // A placeholder in a dropped tag's name could fill in as " onclick=...".
                "<tr x{{t}}onclick=alert(1)><td>y</td></tr>",
                "<tr{{t}}><td>y</td></tr>",
                "<tr {{t}}><td>y</td></tr>",
                "<tr a=\"x>\"",
                // A placeholder unquoted in a table part the body's own parse drops.
                "<tr class=a{{t}}><td>y</td></tr>",
                "<td title=a{{t}}>y</td>");
        for (final String body : refused) {
            Assert.assertFalse(TemplateScript.find(body, ADDRESSES).isEmpty(), "not found: " + body);
            Assert.assertNull(TemplateScript.strip(body, ADDRESSES), "refused, not cut: " + body);
        }
        Assert.assertTrue(TemplateScript.find("<a href=\"{{u}}\">More</a>", ADDRESSES).get(0).contains("{{u}}"));
    }

    /** Fragments a fuzzed body is built from: tags a table drops, raw-text elements, quotes, declarations. */
    private static final List<String> FUZZ = List.of("<tr ", "<td ", "<p>", "</p>", "<table>", "</table>", "<select>",
            "<style>", "</style>", "<title>", "</title>", "<textarea>", "</textarea>", "<xmp>", "</xmp>",
            "<noframes>", "</noframes>", "<iframe>", "</iframe>", "<svg>", "</svg>", "<math>", "<mtext>",
            "<template>", "<!--", "-->", "<?", "<!DOCTYPE x [", "]>", "<![CDATA[", "]]>", "\"", "'", ">", "/", "=",
            " ", "onclick=alert(1)", "on", "click", "a=", "x", "{{t}}", "a={{t}}", "href=java", "script:x", "<a href=");
    private static final List<Element> CONTEXTS = List.of(new Element("body"), new Element("table"),
            new Element("tbody"), new Element("tr"), new Element("select"), new Element("template"),
            new Element(Tag.valueOf("svg", Parser.NamespaceSvg, ParseSettings.htmlDefault), ""),
            new Element(Tag.valueOf("math", Parser.NamespaceMathml, ParseSettings.htmlDefault), ""));

    /**
     * The oracle for the raw pass: whatever context a page puts a body in, a body {@code find} accepts holds no
     * script attribute under any of the parses a browser might make of it (as typed and with tokens empty).
     */
    @Test
    public void noBodyItAcceptsHoldsScriptInAnyContext() {
        final Random random = new Random(20261203L);
        int accepted = 0;
        for (int round = 0; round < 4000; round++) {
            final StringBuilder body = new StringBuilder();
            for (int part = 2 + random.nextInt(9); part > 0; part--) {
                body.append(FUZZ.get(random.nextInt(FUZZ.size())));
            }
            if (TemplateScript.find(body.toString(), NONE).isEmpty()) {
                accepted++;
                assertNoScriptInAnyContext(body.toString());
                assertNoScriptInAnyContext(body.toString().replace("{{t}}", ""));
                // A TEXT value is only HTML-escaped: spaces and "=" come through as filled.
                assertNoScriptInAnyContext(body.toString().replace("{{t}}", "x onclick=alert(1) "));
            }
        }
        Assert.assertTrue(accepted > 200, "the fuzz must exercise accepted bodies too: " + accepted);
    }

    private static void assertNoScriptInAnyContext(final String body) {
        final List<Element> parses = new ArrayList<>(Jsoup.parse(body).getAllElements());
        for (final Element context : CONTEXTS) {
            Parser.htmlParser().parseFragmentInput(body, context, "").stream().filter(Element.class::isInstance)
                    .forEach(node -> parses.addAll(((Element) node).getAllElements()));
        }
        for (final Element element : parses) {
            for (final Attribute attribute : element.attributes()) {
                final String name = attribute.getKey().toLowerCase(Locale.ROOT);
                final String value = attribute.getValue().replaceAll("[\\s\\x00-\\x20]", "")
                        .toLowerCase(Locale.ROOT);
                Assert.assertFalse(name.startsWith("on") || "srcdoc".equals(name)
                        || value.contains("javascript:"), "accepted, yet <" + element.tagName() + " " + name
                        + "=" + attribute.getValue() + "> in " + body);
            }
        }
    }

    /** A template's own link, picture and video placeholders, a checked length and a child's id may start one. */
    @Test
    public void aTemplatesAddressPlaceholdersAreTheSafeOnes() {
        final ContentTemplate template = new ContentTemplate("ts-safe", 0, "Safe", null,
                "<a href=\"{{link}}\"><img src=\"{{pic}}\" alt=\"{{t}}\"></a><a href=\"{{t}}\">x</a>",
                List.of(new Placeholder("link", Placeholder.Type.URL, "Link", null, false),
                        new Placeholder("pic", Placeholder.Type.IMAGE_URL, "Picture", null, false),
                        new Placeholder("t", Placeholder.Type.TEXT, "Text", null, false)), null, null);
        Assert.assertEquals(TemplateScript.safeTokens(template),
                Set.of("link", "pic", "child:id", "child:index", "trip:flyerUrl", "trip:coverUrl", "file:url"));
        Assert.assertEquals(TemplateScript.find(template).size(), 1, TemplateScript.find(template).toString());
        Assert.assertNull(TemplateScript.strip(template));
        Assert.assertTrue(TemplateScript.find((ContentTemplate) null).isEmpty());

        template.setBody("<div title=\"{{t}}\" data-x=\"{{rich}}\">x</div>");
        template.setPlaceholders(List.of(new Placeholder("t", Placeholder.Type.TEXT, "Text", null, false),
                new Placeholder("rich", Placeholder.Type.RICH_TEXT, "Rich", null, false)));
        Assert.assertEquals(TemplateScript.find(template).size(), 1, "rich text, cleaned but quoted, in a tag");
        template.setBody("<div title=\"{{child}}\">x</div>");
        Assert.assertEquals(TemplateScript.find(template).size(), 1, "a container's child, markup, in a tag");
        template.setBody("<tr title=\"{{rich}}\"><td>y</td></tr>");
        template.setPlaceholders(List.of(new Placeholder("rich", Placeholder.Type.RICH_TEXT, "Rich", null, false)));
        Assert.assertFalse(TemplateScript.find(template).isEmpty(), "markup in a bare row the body's parse drops");
    }

    /**
     * The words a trip layout fills with markup (the cover picture, the countdown chip, the Register link) are
     * refused anywhere in a tag: their first quote would end the attribute, and an external trip's address would
     * then be read as attributes of the author's tag. As text between tags they are what the starters use.
     */
    @Test
    public void aTripLayoutsMarkupWordsAreRefusedInsideATag() {
        final ContentTemplate template = new ContentTemplate("ts-trip-markup", 0, "Trip markup", null, "",
                List.of(), null, null);
        for (final String word : List.of("trip:registerLink", "trip:countdown", "trip:cover", "trip:gallery")) {
            final String token = "{{" + word + "}}";
            for (final String body : List.of("<div title=\"" + token + "\">Hover</div>",
                    "<div title='" + token + "'>Hover</div>", "<div title=" + token + ">Hover</div>",
                    "<a href=\"/trips/" + token + "\">x</a>", "<tr data-x=\"" + token + "\"><td>y</td></tr>")) {
                template.setBody(body);
                Assert.assertFalse(TemplateScript.find(template).isEmpty(), body);
                Assert.assertNull(TemplateScript.strip(template), "nothing to cut, so the save is refused: " + body);
            }
            template.setBody("<p class=\"tripFacts\">" + token + "</p>");
            Assert.assertTrue(TemplateScript.find(template).isEmpty(), "as text between tags: " + word);
        }
    }

    /**
     * After a stray opening pair of braces this check read on to the next closing pair, "java" included, so the
     * address was never seen joined; the fill empties only the real word (a trip with no flyer, an optional link
     * left blank) and the page got a javascript: address (second review of 049a2dec, 2026-12-27).
     */
    @Test
    public void aStrayPairOfBracesHidesNoAddress() {
        final ContentTemplate template = new ContentTemplate("ts-stray", 0, "Stray", null, "",
                List.of(new Placeholder("link", Placeholder.Type.URL, "Link", null, false)), null, null);
        for (final String body : List.of(
                "<a title=\"{{\" href=\"java{{trip:flyerUrl}}script:alert(1)\">Click</a>",
                "<a title=\"{{\" href=\"java{{link}}script:alert(1)\">Click</a>",
                "<iframe title=\"{{\" src=\"java{{link}}script:alert(1)\"></iframe>",
                "<a title=\"{{ {\" href=\"jav{{link}}ascript:alert(1)\">Click</a>",
                "<p>{{</p><a href=\"java{{link}}script:alert(1)\">Click</a>")) {
            template.setBody(body);
            Assert.assertFalse(TemplateScript.find(template).isEmpty(), body);
        }
        template.setBody("<a title=\"{{\" href=\"/go/{{link}}\">Click</a>");
        Assert.assertTrue(TemplateScript.find(template).isEmpty(), TemplateScript.find(template).toString());
    }

    /**
     * A save runs on the request thread, and production is one task. One stray opening pair of braces made the
     * token patterns try every way to read what followed: 2,000 spaces took 22 seconds, a 285 KB body with quotes
     * 52 (review of eac01503, 2026-12-27); thousands of openings that never end, or of tokens in one address, took
     * ten (review of dc1a8211). Each body here is a worst case of that size, and each has to cost about what an
     * ordinary body of its length costs on the machine the test runs on: the allowance is measured first, from
     * such a body, since a build server is many times slower than a laptop and a fixed limit would fail there
     * or catch nothing here.
     */
    @Test(timeOut = 600_000)
    public void aStrayOpeningPairCostsNoMoreThanTheBodyIsLong() {
        final String ordinary = "<p class=\"a\">Dear {{label}}, <b>welcome</b> &amp; thank you. </p>".repeat(5_000);
        checkedIn(ordinary);
        final long allowance = 1_000 + 8 * Math.max(checkedIn(ordinary), checkedIn(ordinary));
        for (final String body : List.of(
                "<p>{{" + " ".repeat(300_000) + "</p>",
                "<p>{{" + "\"a' = ".repeat(60_000) + "</p>",
                "<p>" + "{{ ".repeat(100_000) + "</p>",
                "<p>{{" + "a b ".repeat(80_000) + "</p>",
                "<p>{{label" + " ".repeat(150_000) + "x" + " ".repeat(150_000) + "</p>",
                "<p>" + "{{ \" ".repeat(60_000) + "}}</p>",
                "<p title=\"{{" + " ".repeat(200_000) + "\">x</p>",
                "<p>&" + "a".repeat(300_000) + "</p><a href=\"&" + "a".repeat(200_000) + "\">x</a>",
                "<p>{{trip:registerLink}}</p><!--" + "<style </p> ".repeat(16_000) + "-->",
                "<p>{{r}}</p>" + "<svg ".repeat(20_000) + "{{#trip:guide}}x{{/trip:guide}}" + "<!--".repeat(20_000),
                "<a href=\"" + "{{label}}".repeat(16_000) + "\">x</a>",
                "<img srcset=\"" + "/a.png 1x, {{label}}".repeat(8_000) + "\" alt=\"\">",
                "<p>" + "<!-- {{r}} -->".repeat(8_000) + "</p>",
                // A placeholder after each of thousands of comments or icons, once looked up in all of them
                // (3.7 seconds), and thousands of block marks, each once read back to the start (2.9 seconds).
                "<!---->{{r}}".repeat(50_000),
                "<svg></svg>{{r}}".repeat(40_000),
                "<svg ".repeat(60_000) + "{{#trip:guide}}x{{/trip:guide}}" + "<!--".repeat(60_000),
                "<p>{{#trip:guide}}a{{/trip:guide}}</p>".repeat(20_000),
                // Comments that each end the other way, once searched to the far end at every one (6.5 seconds).
                "<!----!>{{label}}".repeat(40_000) + "<!-- x -->",
                "<!-- a -->{{label}}".repeat(40_000) + "<!----!>",
                "<a b=\"".repeat(40_000) + "{{label}}",
                "<textarea>".repeat(30_000) + "{{label}}" + "</textarea ".repeat(30_000))) {
            final long took = checkedIn(body);
            Assert.assertTrue(took < allowance, took + " ms against an allowance of " + allowance + " ms for "
                    + body.length() + " characters starting " + body.substring(0, 40));
        }
    }

    /** How many milliseconds the save checks and the drawing take over one body. */
    private static long checkedIn(final String body) {
        final ContentTemplate template = new ContentTemplate("ts-slow", 0, "Slow", null, body,
                List.of(new Placeholder("label", Placeholder.Type.TEXT, "Label", null, false),
                        new Placeholder("r", Placeholder.Type.RICH_TEXT, "R", null, false)), null, null);
        final long start = System.nanoTime();
        Assert.assertNotNull(TemplateScript.find(template));
        TripLayout.problem(body, new TripFactsType().layoutVocabulary());
        Assert.assertNotNull(TripLayout.render(body, new TripLayout.Data(Map.of(), Map.of(), Set.of(), Map.of())));
        return (System.nanoTime() - start) / 1_000_000;
    }

    /**
     * Rich text, a group's item and its title are markup a person typed. Cleaning keeps their comments and style
     * blocks as typed, so inside a comment a rich text holding a style block whose CSS says "-->" ended the
     * comment early and the rest of the CSS was read as tags; a text-only element ends the same way, and svg,
     * math and select read a style block's content as markup (review of dc1a8211, 2026-12-27).
     */
    @Test
    public void typedMarkupStandsOnlyWhereABrowserReadsOrdinaryMarkup() {
        final ContentTemplate section = new ContentTemplate("ts-typed", 0, "Typed", null, "",
                List.of(new Placeholder("r", Placeholder.Type.RICH_TEXT, "R", null, false),
                        new Placeholder("label", Placeholder.Type.TEXT, "Label", null, false)), null, null);
        final ContentTemplate group = new ContentTemplate("ts-typed-group", 0, "Typed group", null, "", List.of(),
                null, null);
        group.setKind(TemplateKind.CONTAINER);
        final List<String> around = List.of("<!-- %s -->", "<!-- old: %s", "<p>a</p><!-- a > b %s -->",
                "<textarea>%s</textarea>", "<title>%s</title>", "<style>%s</style>", "<xmp>%s</xmp>",
                "<iframe>%s</iframe>", "<svg><text>%s</text></svg>", "<SVG><desc>%s</desc></SVG>",
                "<math><mi>%s</mi></math>", "<select><option>%s</option></select>", "<![CDATA[ %s ]]>",
                "<svg><g><!-- </svg> --><text>%s</text></g></svg>", "<textarea><p>x</p>%s", "<svg><svg></svg>%s</svg>",
                "<!-- <!-- --> <textarea> --> %s </textarea>", "<noscript>%s</noscript>");
        for (final String place : around) {
            section.setBody("<p>Hello</p>" + place.formatted("{{r}}"));
            Assert.assertFalse(TemplateScript.find(section).isEmpty(), section.getBody());
            section.setBody("<p>Hello</p>" + place.formatted("{{ r }}"));
            Assert.assertFalse(TemplateScript.find(section).isEmpty(), section.getBody());
            for (final String word : List.of("{{child}}", "{{container:title}}")) {
                group.setBody("{{child}}" + place.formatted(word));
                Assert.assertFalse(TemplateScript.find(group).isEmpty(), group.getBody());
            }
        }
        for (final String body : List.of("<p>Hello</p><!-- a note -->{{r}}<!-- {{label}} -->",
                "<svg><circle r=\"4\"/></svg><p>{{r}}</p><svg><circle r=\"2\"/></svg>",
                "<style>.a > .b { color: red }</style><div class=\"a\">{{r}}</div><textarea>{{label}}</textarea>",
                "<select><option>{{label}}</option></select>{{r}}",
                // A comment or a value that only NAMES an element opens nothing, and an svg icon closes itself
                // (review of 2355a8e9: each was refused as "inside a comment, a text-only element...").
                "<!-- <style> moved to site.css --><div>{{r}}</div>",
                "<!-- the <title> prompt goes first --><h2>{{label}}</h2>{{r}}",
                "<svg class=\"i\"/><p>{{r}}</p>",
                "<p title=\"<!-- <textarea>\">{{r}}</p>")) {
            section.setBody(body);
            Assert.assertTrue(TemplateScript.find(section).isEmpty(), body + ": " + TemplateScript.find(section));
        }
        group.setBody("<!-- the list --><h2>{{container:title}}</h2><ul>{{children:start}}<li>{{child}}</li>"
                + "{{children:end}}</ul>");
        Assert.assertTrue(TemplateScript.find(group).isEmpty(), TemplateScript.find(group).toString());
    }

    /**
     * A placeholder may stand in two places: a quoted attribute value of a complete start tag, and ordinary text
     * between complete tags. Naming the places it may NOT stand left one more each round: an end tag, a doctype,
     * a comment opening an empty value completes (review of 2355a8e9, 2026-12-27). So everything else is refused,
     * and a body that holds a placeholder is written strictly.
     */
    @Test
    public void aPlaceholderStandsInAQuotedValueOrInOrdinaryTextAndNowhereElse() {
        final ContentTemplate section = new ContentTemplate("ts-place", 0, "Place", null, "",
                List.of(new Placeholder("r", Placeholder.Type.RICH_TEXT, "R", null, false),
                        new Placeholder("label", Placeholder.Type.TEXT, "Label", null, false)), null, null);
        for (final String body : List.of(
                "<p class=\"{{label}}\" title='{{label}} and {{label}}'>{{label}}</p>{{r}}",
                "<img src=\"/a.png\" alt=\"{{label}}\"/><br><hr />{{label}}",
                "<table width=600 cellpadding=0><tr><td hidden>{{label}}</td></tr></table>",
                "<!DOCTYPE html><html><head><title>{{label}} | Site</title></head><body>{{r}}</body></html>",
                "<!-- <p class=\"x\">{{label}}</p> --><p>{{label}}</p><!--{{label}}--><!-- {{label}}-->",
                "<textarea name=\"n\">{{label}}</textarea><style>.a > .b { color: {{label}} }</style>",
                "<style>.a::before { content: \"<\" }</style><p>{{label}}</p>",
                "<svg viewBox=\"0 0 1 1\"><title>Icon</title><text x=\"{{label}}\">{{label}}</text></svg>{{r}}",
                "<p>1 &lt; 2 {{label}}</p>",
                "<p>1 < 2, and no placeholder anywhere</p>")) {
            section.setBody(body);
            Assert.assertEquals(TemplateScript.find(section), List.of(), body);
        }
        final List<String> outside = List.of(
                // An end tag, a doctype, a declaration, a processing instruction, a CDATA section.
                "<p>a</p {{r}}>", "<p>a</p {{label}}>", "<p>a</p{{label}}>", "<!doctype html {{r}}><p>x</p>",
                "<!doctype {{label}}><p>x</p>", "<p>a</p><!-{{label}}- > {{r}} -->",
                "<p>a</p><!{{label}}-- > {{r}} -->",
                "<p>a</p><!-{{nope}}- >{{r}}<!-- -->", "<?xml {{label}}?><p>x</p>", "<![CDATA[ {{label}} ]]>",
                // Right after the <, in a name, between attributes, in a bare value.
                "<{{label}}>", "</{{label}}>", "<p{{label}}>x</p>", "<p {{label}}>x</p>",
                "<p a=\"b\" {{label}}=\"c\">x</p>",
                "<p class={{label}}>x</p>", "<p class=a{{label}}>x</p>", "<p class=\"a\"{{label}}>x</p>",
                // A body that holds a placeholder is written whole.
                "<p>1 < 2 {{label}}</p>", "<p>{{label}}</p><b", "<a href=\"/x\"title=\"{{label}}\">x</a>",
                "<p>{{label}}</p><!-- never closed", "<p>{{label}}</p><textarea>never closed",
                "<p>{{label}}</p><a href=\"/x>y</a>", "<p>{{label}}</p></ p>", "<p>{{label}}</p><plaintext>",
                // In a comment: markup a person typed never, anything else not where dashes would end it.
                "<!-- {{r}} -->", "<!-- {{label}}> x -->", "<!--{{label}}-> x -->", "<!-- --{{label}}!> x -->",
                "<!-- -{{label}}-!> x -->", "<!--{{label}}>x-->", "<!--!> {{r}} -->", "<!--{{label}}!> x -->",
                // In text-only content: never beside a <, which could be put together into its end.
                "<textarea>{{label}}</tex{{label}}tarea><b>x</b></textarea>", "<title>a < {{label}}</title>",
                "<textarea>{{r}}</textarea>", "<style>{{label}}</sty{{label}}le>",
                // Under svg, math, select: no markup value, and no text-only content with a < in it.
                "<svg><text>{{r}}</text></svg>", "<select><option>{{r}}</option></select>",
                "<svg><title>a<b</title></svg>{{label}}", "<math><style><!--</style>{{label}}--></math>");
        for (final String body : outside) {
            section.setBody(body);
            Assert.assertFalse(TemplateScript.find(section).isEmpty(), body);
            Assert.assertNull(TemplateScript.strip(section), "nothing a cut removes: " + body);
        }
        // Each note says what is wrong, and only that: a tag broken by a missing space is named once, with no
        // word about quoting a value that is quoted; a lone < is shown with what follows it.
        section.setBody("<a href=\"/x\"class=\"{{label}}\">x</a>");
        Assert.assertEquals(TemplateScript.find(section).size(), 1, TemplateScript.find(section).toString());
        section.setBody("<p>{{label}}</p><!-- never closed <b>{{label}}</b> {{label}}");
        Assert.assertEquals(TemplateScript.find(section).size(), 1, TemplateScript.find(section).toString());
        section.setBody("<p>fewer if x < 12, {{label}}</p>");
        Assert.assertTrue(TemplateScript.find(section).get(0).contains("< 12, "), TemplateScript.find(section).get(0));
        // An email fills any name it is handed, and titles itself.
        final ContentTemplate mail = new ContentTemplate("ts-place-mail", 0, "Mail", null, "", List.of(), null, null);
        mail.setKind(TemplateKind.MAIL);
        mail.setBody("<!DOCTYPE html><html><head><title>{{subject}}</title><style>a { color: red }</style></head>"
                + "<body><!--[if mso]><p>{{firstName}}</p><![endif]--><p>Dear {{firstName}},</p></body></html>");
        Assert.assertEquals(TemplateScript.find(mail), List.of());
        mail.setBody("<p>Dear {{firstName}}</p {{firstName}}>");
        Assert.assertFalse(TemplateScript.find(mail).isEmpty());
    }

    /**
     * Every check reads a group's body as typed, which is the page of a group with exactly one item. A group with
     * none draws the wrapper alone, and one with two draws the row twice: a comment opened in the wrapper and
     * closed in the row held the group's title once the row was gone, and one opened in the row and closed after
     * it held the second item (review of 2355a8e9, 2026-12-27).
     */
    @Test
    public void aGroupsRowAndItsWrapperAreEachWholeAlone() {
        final ContentTemplate group = new ContentTemplate("ts-rows", 0, "Rows", null, "",
                List.of(new Placeholder("r", Placeholder.Type.RICH_TEXT, "R", null, false),
                        new Placeholder("t", Placeholder.Type.TEXT, "T", null, false)), null, null);
        group.setKind(TemplateKind.CONTAINER);
        for (final String body : List.of(
                "<!-- {{children:start}}--><p>{{child}}</p>{{children:end}}{{container:title}}<!-- -->",
                "<!-- {{children:start}}--><p>{{child}}</p>{{children:end}}{{r}}<!-- -->",
                "{{children:start}}<p>{{child}}</p><!-- {{children:end}} -->",
                "{{children:start}}<p>{{child}}</p><textarea>{{children:end}}</textarea>",
                "{{children:start}}<p>{{child}}{{container:title}}</p><!-- {{children:end}} -->",
                "<!-{{t}}- >{{child}}<!-- -->",
                "<div>{{child}}</div {{container:title}}>", "<div>{{child}}</div {{r}}>", "<div>a</div {{child}}>",
                "{{child}}<h2>a</h2 {{container:title}}>",
                // Each marker in ordinary text, and still not whole alone.
                "<ul>{{children:start}}<li>{{child}}{{children:end}}</li></ul>",
                "<div>{{children:start}}<div>{{child}}</div></div>{{children:end}}<h2>{{container:title}}</h2>",
                "<svg>{{children:start}}</svg><p>{{child}}</p>{{children:end}}<h2>{{container:title}}</h2>",
                "<select>{{children:start}}<option>{{child}}</option>{{children:end}}</select>",
                // The wrapper is judged as a group with no items draws it, its two halves JOINED: these make a
                // character reference that no reading with the row's line breaks between them shows.
                "<div>a &{{children:start}}\n<p>{{child}}</p>\n{{children:end}}foo; b</div>",
                "<div><b>{{{children:start}}\n<p>{{child}}</p>\n{{children:end}}{</b>}}</div>",
                // A dotless i is no i to a browser: the title runs on to the real end tag, over the marker.
                "{{children:start}}<p>{{child}}</p><title></t\u0131tle>{{children:end}}</title>")) {
            group.setBody(body);
            Assert.assertFalse(TemplateScript.find(group).isEmpty(), body);
            Assert.assertNull(TemplateScript.strip(group), "no cut mends it, so nothing is handed back: " + body);
        }
        // Each part's problem is named on the line the author typed it on.
        group.setBody("<ul>\n{{children:start}}\n<li>{{child}}\n<b>{{children:end}}</b></li>\n</ul>");
        Assert.assertTrue(TemplateScript.find(group).stream().anyMatch(note -> note.contains("<b>")
                && note.contains("line 4")), TemplateScript.find(group).toString());
        group.setBody("<ul>\n{{children:start}}<li>\n{{child}}</li>{{children:end}}</ul>\n<b>");
        Assert.assertTrue(TemplateScript.find(group).stream().anyMatch(note -> note.contains("line 4")),
                TemplateScript.find(group).toString());
        // Script a cut does remove, in a group that is whole: the strip still works.
        group.setBody("<ul onclick=\"a()\">{{children:start}}<li>{{child}}</li>{{children:end}}</ul>");
        Assert.assertEquals(TemplateScript.strip(group),
                "<ul >{{children:start}}<li>{{child}}</li>{{children:end}}</ul>");
        // And one whose script goes while its row stays unfinished is refused whole.
        group.setBody("<ul onclick=\"a()\">{{children:start}}<li>{{child}}{{children:end}}</li></ul>");
        Assert.assertNull(TemplateScript.strip(group));
        for (final String body : List.of(
                "<h2>{{container:title}}</h2><ul>{{children:start}}<li>{{child}}</li>{{children:end}}</ul>",
                "<table>{{children:start}}<tr><td>{{child}}</td><td>{{child:title}}</td></tr>{{children:end}}</table>",
                "<div class=\"grid\" title=\"{{t}}\">\n{{children:start}}\n<div id=\"c{{child:index}}\">{{child}}"
                        + "</div>\n{{children:end}}\n</div>{{r}}",
                "<!-- one card per item --><div class=\"card\"><h3>{{child:title}}</h3>{{child}}</div>")) {
            group.setBody(body);
            Assert.assertEquals(TemplateScript.find(group), List.of(), body);
        }
    }

    /**
     * A length and a child's index were allowed unquoted as "a word or a number, never a space or a quote". Both
     * can be empty, and after an empty value the next character decides what the attribute is: the quote opened a
     * quoted value the check never read, and the rich text inside it broke out of the tag.
     */
    @Test
    public void noTokenAtAllGoesUnquoted() {
        final Placeholder length = new Placeholder("w", Placeholder.Type.TEXT, "W", null, false, null, null,
                Placeholder.FORMAT_CSS_LENGTH);
        final ContentTemplate template = new ContentTemplate("ts-bare", 0, "Bare", null, "",
                List.of(length, new Placeholder("r", Placeholder.Type.RICH_TEXT, "R", null, false),
                        new Placeholder("u", Placeholder.Type.URL, "U", null, false)), null, null);
        for (final String body : List.of("<div a={{w}}\"</a>{{r}}\" x>H</div>",
                "<div a={{w}}{{w}}\"</a>{{r}}\" x>H</div>",
                "<div style=height:{{w}}>H</div>", "<li data-n={{child:index}}>{{child}}</li>",
                "<li id={{child:id}}\"</a>{{r}}\" x>{{child}}</li>", "<a href={{u}}>x</a>")) {
            template.setBody(body);
            Assert.assertFalse(TemplateScript.find(template).isEmpty(), body);
        }
        template.setBody("<li id=\"item-{{child:id}}\" data-n=\"{{child:index}}\" style=\"height:{{w}}\">{{child}}"
                + "</li>");
        Assert.assertTrue(TemplateScript.find(template).isEmpty(), TemplateScript.find(template).toString());
    }

    /**
     * A prompt named like a built-in word fills nothing, so it may vouch for nothing: a link prompt called
     * "child:title" made a group's own word for an item's typed title pass for a screened address.
     */
    @Test
    public void aPromptNamedLikeABuiltInWordVouchesForNothing() {
        final ContentTemplate group = new ContentTemplate("ts-named", 0, "Named", null,
                "<a href=\"{{child:title}}\">C</a>{{child}}",
                List.of(new Placeholder("child:title", Placeholder.Type.URL, "T", null, false)), null, null);
        group.setKind(TemplateKind.CONTAINER);
        Assert.assertFalse(TemplateScript.find(group).isEmpty(), "an item's title is typed text, not a link");
        group.setBody("<a href=\"{{trip:destination}}\">C</a>{{child}}");
        group.setPlaceholders(List.of(new Placeholder("trip:destination", Placeholder.Type.URL, "D", null, false),
                new Placeholder("container:title", Placeholder.Type.URL, "C", null, false)));
        Assert.assertFalse(TemplateScript.find(group).isEmpty());
        group.setBody("<a href=\"{{container:title}}\">C</a>{{child}}");
        Assert.assertFalse(TemplateScript.find(group).isEmpty());
    }

    /**
     * A base tag runs nothing itself, and moves every root-relative address after it to the host it names: the
     * framework's own scripts, loaded at the end of the page, among them. The page's policy only reports it.
     */
    @Test
    public void aBaseTagIsRefused() {
        final ContentTemplate template = new ContentTemplate("ts-base", 0, "Base", null, "", List.of(), null, null);
        for (final String body : List.of("<base href=\"https://evil.example/\"><p>{{trip:destination}}</p>",
                "<BASE HREF=//evil.example/><p>x</p>", "<p>x</p><base target=\"_top\"/>",
                "<!-- <base href=\"https://evil.example/\"> -->", "<ba{{x}}se href=\"https://evil.example/\">")) {
            template.setBody(body);
            Assert.assertFalse(TemplateScript.find(template).isEmpty(), body);
            Assert.assertNull(TemplateScript.strip(template), "it has no end tag to cut to: " + body);
        }
        template.setBody("<p>The basement and the <b>base</b> camp: <basefont>.</p>");
        Assert.assertTrue(TemplateScript.find(template).isEmpty(), TemplateScript.find(template).toString());
    }

    /**
     * SMIL's values is a list of addresses, one per semicolon: a screened link can hold one ("#;javascript:..."),
     * and a text after any typed beginning can add its own item. No token belongs in it.
     */
    @Test
    public void aValuesListTakesNoToken() {
        final ContentTemplate template = new ContentTemplate("ts-values", 0, "Values", null, "",
                List.of(new Placeholder("u", Placeholder.Type.URL, "U", null, false),
                        new Placeholder("t", Placeholder.Type.TEXT, "T", null, false)), null, null);
        for (final String body : List.of(
                "<svg><a><animate attributeName=\"href\" values=\"{{u}}\"/><text>x</text></a></svg>",
                "<svg><a><animate attributeName=\"href\" values=\"#a{{t}}\"/><text>x</text></a></svg>",
                "<svg><a><animate attributeName=\"href\" VALUES=\"/x;{{u}}\"/><text>x</text></a></svg>",
                "<svg><a><animate attributeName=\"href\" values=\"/{{trip:destination}}\"/><text>x</text></a></svg>",
                "<svg><a><animate attributeName=\"href\" values=\"{{trip:flyerUrl}}0\"/><text>x</text></a></svg>",
                "<svg><a><animate attributeName=\"href\" values=\"&amp;colon;{{trip:destination}};0\"/></a></svg>",
                "<svg><a><animate attributeName=\"href\" values=\"{{child:index}}\"/><text>x</text></a></svg>")) {
            template.setBody(body);
            Assert.assertFalse(TemplateScript.find(template).isEmpty(), body);
        }
        template.setBody("<a href=\"&amp;colon;{{t}}\">x</a>");
        Assert.assertFalse(TemplateScript.find(template).isEmpty(), "a typed &amp;colon; is no colon: nothing decided");
        template.setBody("<a href=\"mailto&colon;{{t}}\">x</a>");
        Assert.assertTrue(TemplateScript.find(template).isEmpty(), "a typed &colon; is one");
        template.setBody("<svg><circle r=\"4\"><animate attributeName=\"r\" values=\"4;8;4\" dur=\"2s\"/></circle>"
                + "</svg>");
        Assert.assertTrue(TemplateScript.find(template).isEmpty(), TemplateScript.find(template).toString());
    }

    /**
     * A pair of braces around quotes is a token to nothing that fills a page, so the page draws it as typed, while
     * this check emptied it: its quotes moved the end of the tag for the check alone, and the address after it was
     * read as text (review of 40b99441, 2026-12-27).
     */
    @Test
    public void bracesAroundAQuoteHideNoAddress() {
        final ContentTemplate template = new ContentTemplate("ts-odd", 0, "Odd", null, "",
                List.of(new Placeholder("link", Placeholder.Type.URL, "Link", null, false)), null, null);
        for (final String body : List.of(
                "<a title=\"{{ \" b=' }}\" >' href=\"java{{trip:flyerUrl}}script:alert(1)\">Click</a>",
                "<a title=\"{{ \" b=' }}\" >' href=\"java{{link}}script:alert(1)\">Click</a>",
                "<a title='{{ ' b=\" }}' >\" href=\"java{{link}}script:alert(1)\">Click</a>",
                "<a title=\"{{ a b }}\" href=\"java{{link}}script:alert(1)\">Click</a>",
                "<p>{{ a = b }}</p>", "<p>{{ <b> }}</p>", "<p title=\"{{ ` }}\">x</p>")) {
            template.setBody(body);
            Assert.assertFalse(TemplateScript.find(template).isEmpty(), body);
        }
        template.setKind(TemplateKind.MAIL);
        template.setBody("<a title=\"{{ \" b=' }}\" >' href=\"java{{tripUrl}}script:alert(1)\">Click</a>");
        Assert.assertFalse(TemplateScript.find(template).isEmpty(), "an email body as well");
        template.setKind(TemplateKind.STANDARD);
        for (final String body : List.of("<p title=\"{{ link }}\">{{ a b }} { = } {{}}</p>",
                "<a href=\"/go/{{link}}\" title=\"a = b\">x</a>")) {
            template.setBody(body);
            Assert.assertTrue(TemplateScript.find(template).isEmpty(), body + ": " + TemplateScript.find(template));
        }
    }

    /**
     * A word's value can be the missing digits of a character reference, so the filled address spells a letter
     * neither reading of the body holds: 106 is j, x61 is a. A typed value does it (a trip's destination, a
     * document's title, any text prompt), and so does a number the rules trust anywhere (a child's index, a length).
     */
    @Test
    public void aWordDoesNotFinishACharacterReferenceInATag() {
        final Placeholder length = new Placeholder("w", Placeholder.Type.TEXT, "W", null, false, null, null,
                Placeholder.FORMAT_CSS_LENGTH);
        final ContentTemplate template = new ContentTemplate("ts-ref", 0, "Ref", null, "",
                List.of(new Placeholder("label", Placeholder.Type.TEXT, "Label", null, false), length), null, null);
        for (final String body : List.of(
                "<a href=\"&#{{trip:destination}}6;avascript:alert(1)\">C</a>",
                "<a href=\"&#{{file:title}}6;avascript:alert(1)\">C</a>",
                "<a href=\"&#{{label}}6;avascript:alert(1)\">C</a>",
                "<a href=\"&#1{{w}}6;avascript:alert(1)\">C</a>",
                "<a href=\"j&#x6{{child:index}};vascript:alert(1)\">C</a>",
                "<a href=\"java&{{label}};script:alert(1)\">C</a>",
                "<a href=\"java&Ta{{label}};script:alert(1)\">C</a>",
                "<a href=\"&#X{{child:index}}A;avascript:alert(1)\">C</a>")) {
            template.setBody(body);
            Assert.assertFalse(TemplateScript.find(template).isEmpty(), body);
            Assert.assertNull(TemplateScript.strip(template), "nothing to cut, so the save is refused: " + body);
        }
        for (final String body : List.of("<p title=\"Fish &amp; {{label}}\">R&D {{label}} &#{{label}};</p>",
                "<a href=\"/go?a=1&amp;b={{label}}&c={{label}}\">x</a>")) {
            template.setBody(body);
            Assert.assertTrue(TemplateScript.find(template).isEmpty(), body + ": " + TemplateScript.find(template));
        }
    }

    /**
     * A group's body is cut at its two region markers, and a group with no items draws the outer parts with the row
     * gone: a marker in one quoted value and its partner in another joined the first quote to the second's text.
     */
    @Test
    public void aGroupsRegionMarkersAreRefusedInsideATag() {
        final ContentTemplate group = new ContentTemplate("ts-region", 0, "Region", null, "", List.of(), null, null);
        group.setKind(TemplateKind.CONTAINER);
        for (final String body : List.of(
                "<div title=\"{{children:start}}\">{{child}}</div>"
                        + "<div data-x='{{children:end}}\" onmouseover=alert(1) '>z</div>",
                "<div title=\"{{ children:start }}\">{{child}}</div>{{children:end}}",
                "{{children:start}}{{child}}<div title='{{children:end}}'>z</div>")) {
            group.setBody(body);
            Assert.assertFalse(TemplateScript.find(group).isEmpty(), body);
        }
        group.setBody("<ul>{{children:start}}<li>{{child}}</li>{{children:end}}</ul>");
        Assert.assertTrue(TemplateScript.find(group).isEmpty(), TemplateScript.find(group).toString());
    }

    /**
     * The parser keeps the first of two attributes of one name and drops the second unread; a browser reads the
     * second before dropping it, so an unquoted token in it filled in as new attributes. Inside a comment or a
     * textarea the structure check saw no tag at all, which is how the pair reached a save.
     */
    @Test
    public void aTagNamingAnAttributeTwiceIsRefusedWhereverItSits() {
        final ContentTemplate template = new ContentTemplate("ts-twice", 0, "Twice", null, "",
                List.of(new Placeholder("place", Placeholder.Type.TEXT, "Place", null, false)), null, null);
        final String twice = "<div x=\"\" x={{place}}>Hover</div>";
        for (final String body : List.of(twice, "<!-- >" + twice + "-->", "<textarea>" + twice + "</textarea>",
                "<div x x>Hover</div>", "<div x=\"1\" title=\"a\" x=\"2\">Hover</div>",
                "<div x='' x = \"{{place}}\">Hover</div>", "<tr x x><td>y</td></tr>")) {
            template.setBody(body);
            Assert.assertFalse(TemplateScript.find(template).isEmpty(), body);
            Assert.assertNull(TemplateScript.strip(template), "nothing to cut, so the save is refused: " + body);
        }
        for (final String body : List.of("<div class=\"a\" title=\"{{place}}\" hidden data-x = 'y'>Hover</div>",
                "<input disabled value=\"x\"/><br/><img src=\"/a.png\" alt=\"\">",
                "<div x=\"1\">a</div><div x=\"2\">b</div>")) {
            template.setBody(body);
            Assert.assertTrue(TemplateScript.find(template).isEmpty(), body + ": " + TemplateScript.find(template));
        }
    }

    /**
     * This check once read a token from the first opening braces to the first closing ones while the fillers took
     * the innermost pair. Behind one more brace a word was named with a brace here, matched no rule, and was
     * filled all the same (review of 049a2dec, 2026-12-27): a trip layout's Register link, a hand-written
     * template's rich text, a typed value left unquoted.
     */
    @Test
    public void aTokenBehindAnotherBraceIsRefusedInsideATag() {
        final ContentTemplate template = new ContentTemplate("ts-brace", 0, "Brace", null, "",
                List.of(new Placeholder("body", Placeholder.Type.RICH_TEXT, "Body", null, false),
                        new Placeholder("label", Placeholder.Type.TEXT, "Label", null, false)), null, null);
        for (final String body : List.of("<div title=\"{{{trip:registerLink}}\">Hover</div>",
                "<div title=\"{{x {{trip:registerLink}}\">Hover</div>",
                "<div title='{{{{trip:countdown}}'>Hover</div>",
                "<p title=\"{{{body}}\">x</p>", "<p title=\"{{x {{ body }}\">x</p>",
                "<p title={{{label}}>x</p>", "<p title=\"a\" {{{label}}>x</p>",
                "<a href=\"{{{label}}\">x</a>", "<tr data-x=\"{{{body}}\"><td>y</td></tr>")) {
            template.setBody(body);
            Assert.assertFalse(TemplateScript.find(template).isEmpty(), body);
            Assert.assertNull(TemplateScript.strip(template), "nothing to cut, so the save is refused: " + body);
        }
        for (final String body : List.of("<p title=\"{{label}}\">{{{body}}}</p>", "<p>{ {{body}} }</p>",
                "<p title=\"{{label}} {{label}}\">{{body}}</p>")) {
            template.setBody(body);
            Assert.assertTrue(TemplateScript.find(template).isEmpty(),
                    body + ": " + TemplateScript.find(template));
        }
    }

    /** An email's addresses are Java's; but a first name is the person's own, so it may not go unquoted. */
    @Test
    public void anEmailMayStartAnAddressWithAnyTokenButNotLeaveOneUnquoted() {
        final ContentTemplate mail = new ContentTemplate("ts-mail", 0, "Mail", null,
                "<p>Hi {{firstName}}, <a href=\"{{tripUrl}}\">your trip</a></p>", List.of(), null, null);
        mail.setKind(TemplateKind.MAIL);
        Assert.assertTrue(TemplateScript.find(mail).isEmpty(), TemplateScript.find(mail).toString());
        mail.setBody("<img src={{firstName}}>");
        Assert.assertFalse(TemplateScript.find(mail).isEmpty());
        mail.setBody("<img src=\"/x.png\" alt={{child:id}}>");
        Assert.assertFalse(TemplateScript.find(mail).isEmpty(), "mail fills any key, a child's id too: none is plain");
        Assert.assertNull(TemplateScript.strip(mail));
    }

    /** Every built-in template stays savable by an author without JS Web Dev; an email's tokens are Java's. */
    @Test
    public void everyStarterTemplateIsFreeOfScript() {
        for (final ContentTemplate template : StarterTemplates.all()) {
            Assert.assertTrue(TemplateScript.find(template).isEmpty(),
                    template.getId() + " -> " + TemplateScript.find(template));
        }
    }
}

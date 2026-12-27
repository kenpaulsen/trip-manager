package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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

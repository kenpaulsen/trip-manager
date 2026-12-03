package org.paulsens.trip.content;

import java.util.List;
import java.util.Set;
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
                "  <p>\n\tindented &amp; escaped &lt;b&gt;\n</p>  ");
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
                "<a href={{img}}>x</a>");
        for (final String body : refused) {
            Assert.assertFalse(TemplateScript.find(body, ADDRESSES).isEmpty(), "not found: " + body);
            Assert.assertNull(TemplateScript.strip(body, ADDRESSES), "refused, not cut: " + body);
        }
        Assert.assertTrue(TemplateScript.find("<a href=\"{{u}}\">More</a>", ADDRESSES).get(0).contains("{{u}}"));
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

package org.paulsens.trip.content;

import java.util.List;
import java.util.Locale;
import org.jsoup.Jsoup;
import org.testng.Assert;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * One line of typed text for a site's chrome ({@link LineHtml}). Three promises: a line with no markup shows as it
 * always did, links and plain emphasis are kept, and nothing else that was typed reaches the page as markup.
 */
public class LineHtmlTest {

    @DataProvider
    public Object[][] kept() {
        return new Object[][] {
            {"by <a href=\"https://partner.example\">Partner</a>",
                "by <a href=\"https://partner.example\">Partner</a>"},
            {"<a href='http://partner.example/a?b=1'>P</a>", "<a href=\"http://partner.example/a?b&#61;1\">P</a>"},
            {"<a href=\"/privacy.jsf\">Privacy</a>", "<a href=\"/privacy.jsf\">Privacy</a>"},
            {"<a href=\"mailto:office@partner.example\">Write</a>",
                "<a href=\"mailto:office&#64;partner.example\">Write</a>"},
            {"<a href=\"tel:+15550100\">Call</a>", "<a href=\"tel:&#43;15550100\">Call</a>"},
            {"<b>b</b> <strong>s</strong> <i>i</i> <em>e</em> <u>u</u> <s>x</s> <small>m</small>",
                "<b>b</b> <strong>s</strong> <i>i</i> <em>e</em> <u>u</u> <s>x</s> <small>m</small>"},
            {"one<br>two<br/>three", "one<br />two<br />three"},
            {"<b>open <a href=\"https://partner.example\">link",
                "<b>open <a href=\"https://partner.example\">link</a></b>"},
        };
    }

    @Test(dataProvider = "kept")
    public void linksAndPlainEmphasisAreKept(final String typed, final String written) {
        Assert.assertEquals(LineHtml.html(typed), written);
    }

    @Test
    public void aLinkThatOpensANewTabDoesNotHandItsOpenerOverAndStillSaysWhereItCameFrom() {
        Assert.assertEquals(LineHtml.html("<a href=\"https://partner.example\" target=\"_blank\">P</a>"),
                "<a href=\"https://partner.example\" target=\"_blank\" rel=\"noopener\">P</a>");
        Assert.assertEquals(LineHtml.html("<a href=\"https://partner.example\" target=\"_top\" rel=\"opener\">P</a>"),
                "<a href=\"https://partner.example\">P</a>", "only a new tab may be asked for, and no rel is typed");
    }

    @DataProvider
    public Object[][] text() {
        return new Object[][] {
            {"A registered charity", "A registered charity"},
            {"  Tom & Jerry's \"Tours\"  ", "Tom &amp; Jerry&#39;s &quot;Tours&quot;"},
            {"5 > 4 & 3", "5 &gt; 4 &amp; 3"},
        };
    }

    @Test(dataProvider = "text")
    public void aLineWithNoMarkupIsEscapedText(final String typed, final String written) {
        Assert.assertFalse(LineHtml.hasMarkup(typed));
        Assert.assertEquals(LineHtml.html(typed), written);
        Assert.assertEquals(LineHtml.html(typed, "color:#00ff00"), written, "no link, so no style to add");
        Assert.assertSame(LineHtml.text(typed), typed, "text is handed on as it is");
    }

    @Test
    public void nothingIsAnEmptyLine() {
        Assert.assertEquals(LineHtml.html(null), "");
        Assert.assertEquals(LineHtml.html("   "), "");
        Assert.assertEquals(LineHtml.html(null, "color:#00ff00"), "");
        Assert.assertNull(LineHtml.text(null));
    }

    @Test
    public void aLessThanThatIsNotATagStaysText() {
        Assert.assertEquals(LineHtml.html("I <3 trips & more"), "I &lt;3 trips &amp; more");
        Assert.assertEquals(LineHtml.html("&lt;b&gt; typed as text <b>b</b>"), "&lt;b&gt; typed as text <b>b</b>");
    }

    @DataProvider
    public Object[][] hostile() {
        return new Object[][] {
            {"<script>alert(1)</script>after"},
            {"<img src=x onerror=alert(1)>"},
            {"<img src=\"x\"onerror=alert(1)>"},
            {"<svg/onload=alert(1)>"},
            {"<a href=\"javascript:alert(1)\">x</a>"},
            {"<a href=\"JaVaScRiPt:alert(1)\">x</a>"},
            {"<a href=\"jav&#97;script:alert(1)\">x</a>"},
            {"<a href=\" javascript:alert(1)\">x</a>"},
            {"<a href=\"data:text/html,<script>alert(1)</script>\">x</a>"},
            {"<a href=\"vbscript:x\">x</a>"},
            {"<a href=\"https://partner.example\" onclick=\"alert(1)\" onmouseover=\"alert(1)\">x</a>"},
            {"<a href=\"https://partner.example\" style=\"position:fixed;inset:0\" class=\"c\" id=\"form\">x</a>"},
            {"<style>body{display:none}</style>"},
            {"<iframe src=\"https://partner.example\"></iframe>"},
            {"<iframe srcdoc=\"<script>alert(1)</script>\"></iframe>"},
            {"<form action=\"https://partner.example\"><input name=\"password\"><button>Go</button></form>"},
            {"<base href=\"https://partner.example/\">"
                + "<meta http-equiv=\"refresh\" content=\"0;url=//partner.example\">"},
            {"<link rel=\"stylesheet\" href=\"https://partner.example/x.css\">"},
            {"<object data=\"x\"></object><embed src=\"x\">"},
            {"<math><a xlink:href=\"javascript:alert(1)\">x</a></math>"},
            {"<div style=\"position:fixed\">d</div><span style=\"color:red\">s</span><p>p</p><h1>h</h1>"},
            {"<a href=\"https://partner.example/?q=<a style=x \">x</a>"},
            {"<b onfocus=alert(1) tabindex=0>b</b>"},
        };
    }

    @Test(dataProvider = "hostile")
    public void nothingThatRunsOrRestylesThePageIsWritten(final String typed) {
        for (final String written : List.of(LineHtml.html(typed), LineHtml.html(typed, "color:#00ff00"))) {
            final String lower = written.toLowerCase(Locale.ROOT);
            for (final String never : List.of("<script", "<img", "<svg", "<style", "<iframe", "<form", "<input",
                    "<button", "<base", "<meta", "<link", "<object", "<embed", "<math", "<div", "<span", "<p>",
                    "<h1", "javascript:", "vbscript:", "data:", "srcdoc", "onerror", "onload", "onclick",
                    "onmouseover", "onfocus", "tabindex", "class=", "id=", "position:")) {
                Assert.assertFalse(lower.contains(never), "\"" + never + "\" survived in: " + written);
            }
        }
    }

    @Test
    public void aLinkWithNoUsableAddressIsWrittenAsItsWords() {
        Assert.assertEquals(LineHtml.html("<a>words</a>"), "words");
        Assert.assertEquals(LineHtml.html("<a name=\"n\">words</a>"), "words");
        Assert.assertEquals(LineHtml.html("<a href=\"javascript:alert(1)\">words</a>"), "words");
        // target alone would keep the element from being empty: it is still no link.
        Assert.assertEquals(LineHtml.html("<a href=\"javascript:alert(1)\" target=\"_blank\">words</a>"), "words");
        Assert.assertEquals(LineHtml.html("<a target=\"_blank\">words</a> <b>b</b>", "color:#00ff00"),
                "words <b>b</b>");
    }

    /** An address in angle brackets is text, in a line that is otherwise text and in one that holds markup. */
    @Test
    public void anAddressTypedInAngleBracketsIsKeptAsText() {
        Assert.assertEquals(text(LineHtml.html("Write <office@example.org>")), "Write <office@example.org>");
        Assert.assertEquals(text(LineHtml.html("<b>Write</b> <office@example.org> or see <https://example.org/a>")),
                "Write <office@example.org> or see <https://example.org/a>");
        Assert.assertTrue(LineHtml.html("<b>Write</b> <office@example.org>").startsWith("<b>Write</b> &lt;office"));
        Assert.assertEquals(LineHtml.text("Write <office@example.org>"), "Write <office@example.org>");
        Assert.assertEquals(LineHtml.text("<b>Write</b> <office@example.org>"), "Write <office@example.org>");
        // Only the bracket is escaped, so nothing typed after an address gets past the list.
        Assert.assertEquals(text(LineHtml.html("<x@y><script>alert(1)</script>")), "<x@y>");
        Assert.assertFalse(LineHtml.html("<a@b onclick=\"alert(1)\">x</a@b>").contains("onclick"));
    }

    /** What a browser would show for the written HTML: its text, entities decoded. */
    private static String text(final String html) {
        return Jsoup.parse(html).text();
    }

    @Test
    public void everyLinkTakesTheStyleItIsGivenAndOnlyALinkDoes() {
        Assert.assertEquals(
                LineHtml.html("<b>by</b> <a href=\"https://partner.example\">P</a>, <a href=\"/terms.jsf\">T</a>",
                        "color:#00ff00"),
                "<b>by</b> <a style=\"color:#00ff00\" href=\"https://partner.example\">P</a>,"
                        + " <a style=\"color:#00ff00\" href=\"/terms.jsf\">T</a>");
        Assert.assertEquals(LineHtml.html("<a href=\"https://partner.example\">P</a>", null),
                "<a href=\"https://partner.example\">P</a>", "no style chosen: the theme's own link color");
        // The words "<a " typed as text, or hidden in an address, are not a link and get no style.
        Assert.assertEquals(LineHtml.html("&lt;a href=x&gt; <b>b</b>", "color:#00ff00"),
                "&lt;a href&#61;x&gt; <b>b</b>");
        Assert.assertEquals(LineHtml.html("<a href=\"https://partner.example/?q=<a x\">P</a>", "color:#00ff00"),
                "<a style=\"color:#00ff00\" href=\"https://partner.example/?q&#61;&lt;a%20x\">P</a>");
        // A style is escaped where it is written, though a caller only ever passes a screened color.
        Assert.assertEquals(LineHtml.html("<a href=\"/a.jsf\">A</a>", "color:\"><script>"),
                "<a style=\"color:&quot;&gt;&lt;script&gt;\" href=\"/a.jsf\">A</a>");
    }

    @Test
    public void theWordsAloneAreWhatAReaderWithNoMarkupGets() {
        Assert.assertEquals(LineHtml.text("by <a href=\"https://partner.example\">Partner</a> &amp; <b>friends</b>"),
                "by Partner & friends");
        Assert.assertEquals(LineHtml.text("one<br>two"), "one two");
        Assert.assertEquals(LineHtml.text("<script>alert(1)</script>after"), "after");
    }
}

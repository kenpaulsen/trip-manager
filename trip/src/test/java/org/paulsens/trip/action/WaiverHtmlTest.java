package org.paulsens.trip.action;

import java.util.List;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/** {@link WaiverHtml}: what the PDF's text keeps, and the hash. The publish check is {@code HtmlCheckTest}. */
public class WaiverHtmlTest {

    @Test
    public void textKeepsParagraphsAndBullets() {
        assertEquals(WaiverHtml.toText(null), "");
        assertEquals(WaiverHtml.toText("<h2>Release</h2><p>I accept &amp; agree&nbsp;&mdash; fully.</p>"
                + "<ul><li>One</li><li>Two &#x2019;s &#8220;q&#8221;</li></ul><p>A<br>B</p>"),
                "Release\n\nI accept & agree — fully.\n\n• One\n• Two ’s “q”\n\nA\nB");
        assertEquals(WaiverHtml.toText("&lt;b&gt; &quot;x&quot; &apos;y&#39; &ndash; &lsquo;&rsquo;&ldquo;&rdquo;"
                + "&hellip; &#99999999;"), "<b> \"x\" 'y' – ‘’“”…");
        assertTrue(WaiverHtml.isBlank("<p><br></p>"));
        assertFalse(WaiverHtml.isBlank("<p>x</p>"));
        assertFalse(WaiverHtml.isBlank("<p> one = x</p>"), "prose that looks like a handler is text");
    }

    /** A signed copy is drawn from this text again on every download, so odd markup keeps reading as it always has. */
    @Test
    public void textOfOddMarkupStaysTheSame() {
        assertEquals(WaiverHtml.toText("<p>A</p><style>p { color: red }</style >"
                + "<SCRIPT src=\"x\">b > c</script\n><p>B</p>"),
                "A\n\nB", "an element dropped with its content");
        assertEquals(WaiverHtml.toText("a<script>b<style>c</style>d<script>e"), "abde", "never closed, so not dropped");
        assertEquals(WaiverHtml.toText("a<script>b</script>c<script>d</script>e"), "ace");
        assertEquals(WaiverHtml.toText("a<style>b</script>c</style>d<script"), "ad<script");
        assertEquals(WaiverHtml.toText("a<script </script>b</script>c"), "ac", "the opening tag ends at its first >");
        assertEquals(WaiverHtml.toText("a<scripts>b</scripts>c"), "abc", "another name is only a tag");
        assertEquals(WaiverHtml.toText("<p>A</p><!-- one > two --><p>B</p>"), "A\ntwo -->\n\nB");
        assertEquals(WaiverHtml.toText("x<!-- <script> -->y<!-- </script> -->z"), "xz");
        assertEquals(WaiverHtml.toText("5 < 6 <li"), "5 < 6 <li", "no tag without its end");
        assertEquals(WaiverHtml.toText("a <li b<p>c"), "a\n\u2022 c");
    }

    /** Text of any length follows the same rules. */
    @Test(timeOut = 10_000)
    public void longTextFollowsTheSameRules() {
        final int many = 50_000;
        assertEquals(WaiverHtml.toText("<p>Terms</p><!-- " + "<script>".repeat(many) + " -->"), "Terms\n-->");
        assertEquals(WaiverHtml.toText("<script>a</script>b".repeat(many)), "b".repeat(many));
        assertEquals(WaiverHtml.toText("a" + "<script ".repeat(many) + ">b"), "ab");
        for (final String part : List.of("<script>", "<li", "<p", "</p", "<", "</script")) {
            final String text = "a" + part.repeat(many);
            assertEquals(WaiverHtml.toText(text), part.endsWith(">") ? "a" : text, part);
        }
    }

    @Test
    public void hashAndSlug() {
        assertEquals(WaiverHtml.sha256(""), "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        assertEquals(WaiverHtml.sha256(null), WaiverHtml.sha256(""));
        assertEquals(WaiverHtml.slug("Code of Conduct!"), "code-of-conduct");
        assertEquals(WaiverHtml.slug(null), "document");
        assertEquals(WaiverHtml.slug("!!!"), "document");
    }
}

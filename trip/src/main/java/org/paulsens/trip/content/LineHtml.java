package org.paulsens.trip.content;

import java.util.List;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.owasp.html.HtmlPolicyBuilder;
import org.owasp.html.PolicyFactory;
import org.paulsens.trip.util.Html;

/**
 * The allowlist for ONE LINE of typed text that a site's chrome writes unescaped on every one of its pages: an
 * organization's footer text. Links and plain emphasis, and nothing else.
 *
 * <p>Narrow on purpose, and not {@link PageHtml}. That list is as wide as a page's own content needs (style blocks,
 * frames, pictures, classes and ids), and what it keeps stays on the page it was typed for. A footer is drawn on
 * every page of its site, the sign-in and payment pages among them, where a style block or a frame typed by one
 * organization's administrator could cover the page's own controls. So this list keeps only what a line of text
 * needs: {@code a} with an address, {@code b}, {@code strong}, {@code i}, {@code em}, {@code u}, {@code s},
 * {@code small} and {@code br}. No style, class or id, no picture, no frame, no block element.
 *
 * <p>A link keeps its {@code href} when it is relative or starts with {@code http}, {@code https}, {@code mailto}
 * or {@code tel}, and {@code target="_blank"} when typed. A link that opens a new tab is given
 * {@code rel="noopener"} and not {@code noreferrer}, which would hide this site from the page it opens (the same
 * choice {@link PageHtml} makes). An {@code a} left with no address is written as its text alone, whatever else
 * was typed on it.
 *
 * <p>Markup or text is decided the way a title's is ({@link PageHtml#titleHasMarkup}): a line with no {@code <} is
 * text and is escaped, so a line typed before links were allowed shows exactly as it did. The line is cleaned
 * where it is written out, never where it is saved, so a row written by hand is as safe as one the page saved.
 *
 * <p>One thing typed in angle brackets is kept as the text it is: an address, as in
 * {@code Write <office@example.org>}. Read as a tag it is one no list allows, and the address would vanish from
 * the page without a word ({@link #ADDRESS_IN_BRACKETS}).
 */
public final class LineHtml {

    /**
     * The {@code <} of an email or web address typed in angle brackets ({@code <office@example.org>},
     * {@code <https://example.org>}): no space up to the {@code >}, and an {@code @} or {@code ://} inside. It is
     * written as an entity before the line is cleaned. Escaping a {@code <} can only ever take markup away.
     */
    private static final Pattern ADDRESS_IN_BRACKETS = Pattern.compile("<(?=[^\\s<>]*(?:@|://)[^\\s<>]*>)");

    private static final PolicyFactory POLICY = new HtmlPolicyBuilder()
            .allowElements("b", "strong", "i", "em", "u", "s", "small", "br")
            // The attributes are screened before this is asked: an address that was refused is not in the list.
            // Without it an a that keeps only target="_blank" would still be written, a link that goes nowhere.
            .allowElements((name, attrs) -> hasAttribute(attrs, "href") ? name : null, "a")
            .allowAttributes("href").onElements("a")
            .allowAttributes("target").matching(true, "_blank").onElements("a")
            .allowUrlProtocols("https", "http", "mailto", "tel")
            .skipRelsOnLinks("noreferrer")
            .toFactory();

    private LineHtml() {
    }

    /** Whether the flat name, value, name, value list an element policy is handed names {@code attribute}. */
    private static boolean hasAttribute(final List<String> attrs, final String attribute) {
        for (int i = 0; i < attrs.size(); i += 2) {
            if (attribute.equals(attrs.get(i))) {
                return true;
            }
        }
        return false;
    }

    private static String withAddressesAsText(final String line) {
        return ADDRESS_IN_BRACKETS.matcher(line).replaceAll("&lt;");
    }

    /** Whether the line is markup (it holds a {@code <}) or text. */
    public static boolean hasMarkup(final String line) {
        return PageHtml.titleHasMarkup(line);
    }

    /**
     * The line as HTML that is safe to write unescaped: text escaped, markup with only the allowlist left. Never
     * null; a null or blank line is "".
     */
    public static String html(final String line) {
        if (line == null || line.isBlank()) {
            return "";
        }
        return hasMarkup(line) ? POLICY.sanitize(withAddressesAsText(line.trim())) : Html.escape(line.trim());
    }

    /**
     * {@link #html(String)} with {@code linkStyle} as the {@code style} of every link in it; a null style changes
     * nothing. For a color the site chose for its footer links, which only an inline style carries past the
     * theme's own rule.
     *
     * <p>The style is added to the CLEANED line, where every link is written as {@code <a href=...>} (one with no
     * address is not written at all) and a {@code <} that is not a tag is written as an entity, so the text
     * {@code <a } can only be the start of a link.
     */
    public static String html(final String line, final String linkStyle) {
        final String clean = html(line);
        return linkStyle == null ? clean : clean.replace("<a ", "<a style=\"" + Html.escape(linkStyle) + "\" ");
    }

    /**
     * The line's words with no markup, for a reader that draws none (a native app, through the REST API). A line
     * that is text is returned as it is, null included.
     */
    public static String text(final String line) {
        return hasMarkup(line) ? Jsoup.parse(withAddressesAsText(line)).text() : line;
    }
}

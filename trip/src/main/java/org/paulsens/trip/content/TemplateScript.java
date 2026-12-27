package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Attribute;
import org.jsoup.nodes.Comment;
import org.jsoup.nodes.DataNode;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.Range;
import org.jsoup.nodes.TextNode;
import org.jsoup.parser.Parser;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.TemplateKind;

/**
 * Script in a template body, which only a JS Web Dev ({@code jsWebDev}, global, granted by site admins) may save
 * (owner, 2026-12-02; it replaced the planned {@code webDeveloper} of docs/migrations/html-clean.md). One sign-in
 * cookie covers every *.unitetrip.com site, so a script on one organization's site runs as whoever opens it.
 *
 * <p>Script is a {@code <script>} element, an {@code on*} event attribute, a {@code javascript:} or
 * {@code vbscript:} address in any attribute, a frame's {@code srcdoc}, a {@code data-} attribute a script on the
 * site's pages acts on ({@link PageHtml#isReservedData}), and a {@code noscript}/{@code noembed}/{@code noframes}
 * element (jsoup reads its inside as markup, a browser as text, so a check can be shown one page and a browser
 * run another). A {@code <base>} tag counts too: it runs nothing, and moves every root-relative address after it,
 * the framework's own scripts included, to another host. Everything else an Org Web Dev types stays theirs: HTML,
 * CSS, frames.
 *
 * <p>A template body never goes through {@link PageHtml} (the library rewrites {@code {{tokens}}} and moves text
 * out of tables). So this cuts the exact source spans jsoup reports for those constructs out of the text as typed,
 * and leaves every other character where it was. Two things are refused rather than cut, since no cut can be
 * placed for them: (1) script-like text still in what is left (an event attribute, a script tag or address, a
 * reserved data attribute), which is where jsoup and a browser parse the same bytes differently, such as a bare
 * {@code <tr>} jsoup drops with its attributes; (2) a placeholder anywhere but the places it is allowed.
 *
 * <p>A placeholder is ALLOWED in two places, and refused everywhere else ({@link #placeNotes}); round after
 * round of naming the places it may not stand found one more (reviews of 2026-12-27):
 * <ul>
 * <li>inside a quoted attribute value of a complete, well-formed start tag, under the rules for values: not a
 *     markup value (rich text, a container's child or title), not in an SVG animation's {@code values} list,
 *     not right after the start of a character reference, and not starting an address whose scheme the text
 *     before it has not fixed, unless it is a link, picture or video placeholder, which the renderer screens
 *     ({@link #rules});</li>
 * <li>in ordinary text, between complete tags; a markup value not under {@code svg}, {@code math} or
 *     {@code select}.</li>
 * </ul>
 * One exception is kept, because authors comment a block out and emails title themselves: a placeholder whose
 * value is NOT markup a person typed may stand inside a comment that ends or an element whose content is text
 * (a title, a textarea, a style block), where its value cannot move the end of what it stands in
 * ({@link #hiddenNote} says why). And the body of a template that holds a placeholder is written strictly: every
 * {@code <} starts a complete tag, end tag, comment or doctype ({@link MarkupScan}).
 */
public final class TemplateScript {

    /**
     * Anything between the INNERMOST pair of braces, no brace inside: the most any filler could take for a token
     * (an email fills whatever key it is handed, as typed). Read from the first opening pair to the first closing
     * one instead, this check once disagreed with every fill about where a token is: after a stray opening pair
     * in an earlier attribute, an address typed as "java", a word, "script:..." was one long token here ("java"
     * included), and joined to {@code javascript:} once the real word was filled with nothing (review of
     * 049a2dec, 2026-12-27).
     *
     * <p>Every pattern here gives nothing back once it has read a run (the possessive {@code *+}), and the spaces
     * around a name are trimmed in code ({@link #nameOf}), never matched: a save runs on the request thread, and
     * one stray opening pair before 2,000 spaces, or before a long body with many quotes, once took the check
     * from milliseconds to most of a minute (review of eac01503, 2026-12-27).
     */
    private static final Pattern TOKEN = Pattern.compile("\\{\\{([^{}]*+)\\}\\}");
    /** The characters a word a page's fillers know is made of ({@code ContentRenderer}, {@code TripLayout}). */
    static final String WORD_CHARS = "[#/A-Za-z0-9_.:-]*+";
    /**
     * A token a page's fillers can actually fill, so the only kind a page ever draws empty. {@link #TOKEN} also
     * takes {@code {{ " b=' }}}, which no page filler touches: emptied here and drawn as typed there, its quotes
     * moved the end of the tag for this check alone, and the address after it was read as text (review of
     * 40b99441, 2026-12-27). The body is read with these emptied as well as with every {@link #TOKEN} emptied.
     */
    private static final Pattern WORD_TOKEN = Pattern.compile("\\{\\{\\s*+" + WORD_CHARS + "\\s*+\\}\\}");
    /**
     * A pair of braces holding what no placeholder's name has, and what changes how the markup around it reads:
     * the first such character after the opening pair, then anything to the closing one.
     */
    private static final Pattern ODD_TOKEN = Pattern.compile("\\{\\{[^{}\"'`<>=]*+[\"'`<>=][^{}]*+\\}\\}");
    /**
     * A token right after the start of a character reference: its value can supply the rest. Neither reading of
     * the body holds the letter {@code &#}, a word filled with 10, and {@code 6;} spell (106 is j), and a number
     * ({@code j&#x6}, a child's index, {@code ;}) is trusted anywhere in an address. The x of a hexadecimal
     * reference is one of the letters; nothing is tried twice (the run of letters and digits gives nothing back).
     */
    private static final Pattern OPEN_REFERENCE = Pattern.compile("&#?[0-9A-Za-z]*+\\{\\{");

    /** Elements cut whole: their inside is script, or is read as markup by jsoup and as text by a browser. */
    private static final Set<String> SCRIPT_ELEMENTS = Set.of("script", "noscript", "noembed", "noframes");

    /** Attributes whose value a browser follows as an address (SMIL's to/values/from/by set one on svg). */
    private static final Set<String> ADDRESS_ATTRIBUTES = Set.of("href", "src", "action", "formaction",
            "xlink:href", "poster", "data", "background", "cite", "ping", "srcset", "lowsrc", "dynsrc", "to",
            "values", "from", "by");

    /** Tokens whose value can never become script: screened addresses, a checked length, a child's id or index. */
    private static final Set<Placeholder.Type> ADDRESS_TYPES =
            Set.of(Placeholder.Type.URL, Placeholder.Type.IMAGE_URL, Placeholder.Type.VIDEO_URL);
    /** Tokens code fills with a screened address or a number: a child's id and index, and the trip page layouts'
     *  links (the flyer through {@code TripCommands.flyerLink}, the cover and a file from the media library). */
    private static final Set<String> SAFE_CODE_TOKENS = Set.of("child:id", "child:index", "trip:flyerUrl",
            "trip:coverUrl", "file:url");
    /**
     * Tokens code fills with MARKUP, quotes and all: never inside a tag. A container's child and title (cleaned,
     * but with quotes left in the text), and every word a trip page layout fills from {@code TripLayout.Data.html}
     * (the cover picture, the countdown chip, the Register link). The first quote of such a value ends the
     * attribute it was typed in, and what follows is read as attributes: an external trip's address
     * {@code https://x.example/onmouseover=...} would become a handler. A new {@code html} word belongs here too.
     * The gallery slot is one of them: the body is cut there and the page draws a whole component in the gap. So
     * are a group's two region markers: its body is cut at each, and a group with no items draws the outer parts
     * with the row between them gone, which joined the quote before one marker to the text after the other.
     */
    private static final Set<String> MARKUP_CODE_TOKENS = Set.of("child", "container:title", "trip:cover",
            "trip:countdown", "trip:registerLink", "trip:gallery", "children:start", "children:end");
    /**
     * The markup words whose markup a person typed: a group's item (its sections, rich text among them) and its
     * title. Cleaned, and still theirs: {@code PageHtml.clean} keeps an author's comments and style blocks as
     * typed, so their text can END whatever surrounds the word (see {@link #hiddenNote}). The trip layouts'
     * words are built by the server and hold nothing typed outside an escaped attribute.
     */
    private static final Set<String> TYPED_MARKUP_TOKENS = Set.of("child", "container:title");
    /** A group's two region markers: the body is cut at each, so each stands in ordinary text or nowhere. */
    private static final Set<String> REGION_MARKERS = Set.of("children:start", "children:end");
    /** Elements whose text a browser does not read as a page's ordinary markup ({@link MarkupScan}). */
    private static final Set<String> NOT_MARKUP = Stream.concat(MarkupScan.TEXT_ELEMENTS.stream(),
            MarkupScan.FOREIGN_ELEMENTS.stream()).collect(Collectors.toUnmodifiableSet());
    /** What, right after a placeholder in a comment, a value of dashes would turn into the comment's end. */
    private static final List<String> COMMENT_ENDERS = List.of(">", "->", "!>", "-!>");
    /** How much of a broken piece a note shows. */
    private static final int SHOWN = 40;
    /** Characters that, once in an address before a token, have already decided its scheme. */
    private static final Pattern SCHEME_DECIDED = Pattern.compile("[/?#:]");

    /** What a browser reads as script in raw bytes, wherever this check's parse put it (or did not). */
    private static final List<Pattern> RAW_SCRIPT = List.of(
            // A base tag runs no script itself; it moves every root-relative address after it, the framework's own
            // scripts at the end of the page included, to the host it names. It has no end tag, so nothing is cut.
            Pattern.compile("(?i)<(?:script|noscript|noembed|noframes|base)(?![a-z0-9-])"),
            Pattern.compile("</?\\s*\\{\\{"));
    /** What separates attributes inside a tag. */
    private static final String HTML_SPACES = " \t\n\f\r";
    private static final Pattern RAW_ADDRESS = Pattern.compile("(?:java|vb)script:");
    /** Where a browser may start reading a start tag: a {@code <} and an ASCII letter. */
    private static final Pattern TAG_OPEN = Pattern.compile("<[a-zA-Z]");
    /** Characters the raw pass may tokenize per character of the text before it refuses (see rawNotes). */
    private static final int RAW_BUDGET_PER_CHAR = 8;
    private static final int RAW_BUDGET_FLOOR = 1 << 16;
    /** A {@code <} that opens a tag, comment or declaration, or that the page's next character may finish. */
    private static final Pattern TAG_START = Pattern.compile("<(?:[a-zA-Z/!?]|\\{\\{|\\z)");

    private TemplateScript() {
    }

    /** Whether a page fills {@code token} (a name as typed between braces, prefix and all) with markup. */
    static boolean fillsMarkup(final String token) {
        return MARKUP_CODE_TOKENS.contains(token);
    }

    /** One construct found: what it is, in words, and the source span to cut (end exclusive). */
    private record Cut(String note, int start, int end) {

        boolean placed() {
            return start >= 0 && end > start;
        }
    }

    /**
     * What each token of a body may become once filled: an address it may start (a screened one); markup, which no
     * tag may hold; and, among the markup, what a PERSON typed (rich text, a group's child and title), which may
     * stand only where a browser reads ordinary markup ({@link #placeNotes}).
     */
    record TokenRules(Predicate<String> address, Set<String> markup, Set<String> typed) {

        /** Nothing screened, nothing markup: every token treated as typed text. */
        static final TokenRules TEXT = new TokenRules(name -> false, Set.of(), Set.of());
    }

    /** {@link #find(String, TokenRules)} for a template, under its own {@link #rules}. */
    public static List<String> find(final ContentTemplate template) {
        return template == null ? List.of() : find(template, template.getPlaceholders());
    }

    /** {@link #strip(String, TokenRules)} for a template, under its own {@link #rules}. */
    public static String strip(final ContentTemplate template) {
        return template == null ? null : strip(template, template.getPlaceholders());
    }

    /**
     * {@link #find(ContentTemplate)} with {@code prompts} in place of the template's own list: a save judges the
     * prompts as it will STORE them (names trimmed, settings their type cannot use dropped), since the rules trust
     * a prompt's name, type and format.
     */
    public static List<String> find(final ContentTemplate template, final List<Placeholder> prompts) {
        if (template == null) {
            return List.of();
        }
        final List<String> found = find(template.getBody(), rules(template.getKind(), prompts));
        return template.getKind() != TemplateKind.CONTAINER ? found
                : Stream.concat(found.stream(), groupNotes(template.getBody()).stream()).distinct().toList();
    }

    /**
     * A group's body is drawn in pieces: what stands before its rows once, the row once per item (so not at all
     * for a group with no items), what stands after once. Every check here reads the body as typed, which is the
     * page of a group with exactly one item. So the row, and the wrapper without it, must each be whole on its
     * own: a comment opened in the wrapper and closed in the row held a group's title once the row was gone, and
     * one opened in the row and closed after it held the second item. The markers themselves stand in ordinary
     * text ({@link #placeNotes}), so no tag or comment is cut; this adds that every element is closed where it
     * was opened.
     */
    private static List<String> groupNotes(final String body) {
        if (body == null || TOKEN.matcher(body).results().noneMatch(token -> REGION_MARKERS.contains(nameOf(token)))) {
            return List.of();
        }
        final ContentRenderer.ContainerBody parts = ContentRenderer.containerBody(body);
        // Each is DECIDED on exactly what is drawn (the row; the wrapper's two halves joined, as a group with no
        // items draws them). Only the words of a problem already found are read with line breaks added, so it
        // names the line the author typed it on: deciding the wrapper with the row's line breaks in the middle
        // accepted "a &" + "foo; b", which joined is a character reference.
        final String row = HtmlCheck.templateProblem(parts.row()) == null ? null
                : HtmlCheck.problemOnItsLines(parts.beforeAll(), parts.row());
        final String wrapper = HtmlCheck.templateProblem(parts.beforeAll() + parts.afterAll()) == null ? null
                : wrapperOnItsLines(parts);
        return Stream.of(row == null ? null : Text.get("server.templateScript.rowAlone", row),
                wrapper == null ? null : Text.get("server.templateScript.wrapperAlone", wrapper))
                .filter(Objects::nonNull).toList();
    }

    /** The wrapper's problem with the row's line breaks kept between its halves; the bare answer if that hides it. */
    private static String wrapperOnItsLines(final ContentRenderer.ContainerBody parts) {
        final String placed = HtmlCheck.templateProblem(
                parts.beforeAll() + parts.row().replaceAll("[^\\n]", "") + parts.afterAll());
        return placed != null ? placed : HtmlCheck.templateProblem(parts.beforeAll() + parts.afterAll());
    }

    /**
     * {@link #strip(ContentTemplate)} with {@code prompts} in place of the template's own list. Null too for a
     * group whose row or wrapper is still not whole alone: no cut mends that, and a body handed back unchanged
     * was stored by "save without it".
     */
    public static String strip(final ContentTemplate template, final List<Placeholder> prompts) {
        if (template == null) {
            return null;
        }
        final String stripped = strip(template.getBody(), rules(template.getKind(), prompts));
        return stripped == null || template.getKind() != TemplateKind.CONTAINER || groupNotes(stripped).isEmpty()
                ? stripped : null;
    }

    /**
     * A template's token rules. An email's values are escaped text that Java chose (an address it builds itself), so
     * any of its tokens may start an address; but a person's own words fill some of them (a first name), and the
     * registration approval and the payment settings preview the body on an admin page, so an email's tokens may not
     * go unquoted or name a tag either. Elsewhere only a screened address ({@link #safeTokens}) may start one.
     */
    static TokenRules rules(final ContentTemplate template) {
        return rules(template.getKind(), template.getPlaceholders());
    }

    private static TokenRules rules(final TemplateKind kind, final List<Placeholder> prompts) {
        if (kind == TemplateKind.MAIL) {
            // Mail fills any key it is handed (a trip editor's extra tokens too) and screens none.
            return new TokenRules(name -> true, Set.of(), Set.of());
        }
        final Set<String> typed = Stream.concat(TYPED_MARKUP_TOKENS.stream(), named(prompts)
                .filter(ph -> ph.getType() == Placeholder.Type.RICH_TEXT).map(Placeholder::getName))
                .collect(Collectors.toUnmodifiableSet());
        final Set<String> markup = Stream.concat(MARKUP_CODE_TOKENS.stream(), typed.stream())
                .collect(Collectors.toUnmodifiableSet());
        return new TokenRules(safeTokens(prompts)::contains, markup, typed);
    }

    /**
     * The words for each script construct in the body, empty when there is none. The body is read twice, as typed
     * and with every token rendered empty, because a token inside a name ({@code o{{x}}nclick}) would otherwise
     * hide one; what is left after the cuts is searched as raw text; and an unfinished tag at its end is named too,
     * since the page goes on after it.
     *
     * @param tokens what each token may become once filled (see {@link #rules})
     */
    static List<String> find(final String body, final TokenRules tokens) {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        final List<Cut> cuts = cuts(body);
        final List<String> notes = new ArrayList<>(cuts.stream().map(Cut::note).toList());
        emptied(body).forEach(text -> notes.addAll(cuts(text).stream().map(Cut::note).toList()));
        ODD_TOKEN.matcher(body).results()
                .forEach(odd -> notes.add(Text.get("server.templateScript.oddToken", odd.group())));
        notes.addAll(tokenNotes(body, tokens));
        notes.addAll(placeNotes(body, tokens));
        notes.addAll(strandedInTree(body, tokens));
        notes.addAll(rawNotes(cutOut(body, cuts.stream().filter(Cut::placed).toList()), tokens));
        if (unfinishedTag(body)) {
            notes.add(Text.get("server.templateScript.unfinished"));
        }
        return notes.stream().distinct().toList();
    }

    /**
     * The body without its script constructs, every other character unchanged; the body itself when there is
     * none; null when a construct's span cannot be placed exactly, or when what it found is no construct a cut
     * removes (the caller then refuses the save).
     */
    static String strip(final String body, final TokenRules tokens) {
        if (find(body, tokens).isEmpty()) {
            return body;
        }
        final List<Cut> cuts = cuts(body);
        if (unfinishedTag(body) || !cuts.stream().allMatch(Cut::placed)) {
            return null;
        }
        final String stripped = cutOut(body, cuts);
        return find(stripped, tokens).isEmpty() ? stripped : null;
    }

    /** The template's placeholders a renderer screens to an address or a length, and a child's id and index. */
    static Set<String> safeTokens(final ContentTemplate template) {
        return safeTokens(template.getPlaceholders());
    }

    private static Set<String> safeTokens(final List<Placeholder> prompts) {
        return Stream.concat(SAFE_CODE_TOKENS.stream(), named(prompts)
                .filter(ph -> ADDRESS_TYPES.contains(ph.getType())
                        || Placeholder.FORMAT_CSS_LENGTH.equals(ph.getFormat()))
                .map(Placeholder::getName)).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * The prompts a filler can fill by name. One named like a built-in word ("child:title") fills nothing, and must
     * vouch for nothing: declared as a link, it made the group's own {{child:title}}, an item's typed title, pass
     * for a screened address.
     */
    private static Stream<Placeholder> named(final List<Placeholder> prompts) {
        return prompts.stream().filter(ph -> PlaceholderRows.isName(ph.getName()));
    }

    /** A token's name as a filler reads it: what stands between the braces, without the spaces around it. */
    private static String nameOf(final MatchResult token) {
        return token.group(1).strip();
    }

    private static String withoutTokens(final String body) {
        return TOKEN.matcher(body).replaceAll("");
    }

    /**
     * The body as a page can draw it with its tokens empty: every word a page's fillers know gone
     * ({@link #WORD_TOKEN}), and everything between braces gone ({@link #TOKEN}, an email's reading). One text when
     * the two are the same.
     */
    private static List<String> emptied(final String body) {
        return Stream.of(WORD_TOKEN.matcher(body).replaceAll(""), withoutTokens(body)).distinct().toList();
    }

    /**
     * A tag opened after the last {@code >}: one the body never finishes, which the page's next markup would. A
     * {@code <} that starts no tag ({@code 5 < 10}) is text to a browser, as {@code HtmlCheck} also accepts it.
     */
    private static boolean unfinishedTag(final String body) {
        return body != null && TAG_START.matcher(body.substring(body.lastIndexOf('>') + 1)).find();
    }

    private static String cutOut(final String body, final List<Cut> cuts) {
        final StringBuilder out = new StringBuilder(body.length());
        int at = 0;
        for (final Cut cut : cuts.stream().sorted(Comparator.comparingInt(Cut::start)).toList()) {
            if (cut.start() >= at) {
                out.append(body, at, cut.start());
                at = cut.end();
            } else if (cut.end() > at) {
                // An attribute inside a script element already cut: the outer cut covers it.
                at = cut.end();
            }
        }
        return out.append(body.substring(Math.min(at, body.length()))).toString();
    }

    private static Document parse(final String body) {
        return Jsoup.parse(body, "", Parser.htmlParser().setTrackPosition(true));
    }

    private static List<Cut> cuts(final String body) {
        if (body.isBlank()) {
            return List.of();
        }
        final List<Cut> found = new ArrayList<>();
        for (final Element element : parse(body).getAllElements()) {
            if (SCRIPT_ELEMENTS.contains(element.normalName()) && element.sourceRange().isTracked()) {
                found.add(elementCut(element, body));
            }
            for (final Attribute attribute : element.attributes()) {
                final String note = attributeNote(element, attribute);
                if (note != null) {
                    found.add(attributeCut(note, attribute, body));
                }
            }
        }
        return found;
    }

    /** The whole element, but only when it ends in its own end tag: one closed some other way (by an outer svg's
     *  end tag, or the end of the body) would take the markup after it along. */
    private static Cut elementCut(final Element element, final String body) {
        final String name = element.normalName();
        final Range end = element.endSourceRange();
        final int start = element.sourceRange().startPos();
        final boolean closed = end.isTracked() && end.endPos() > start && end.endPos() <= body.length()
                && Pattern.compile("(?is).*</" + name + "\\s*>").matcher(body.substring(start, end.endPos()))
                        .matches();
        final String note = "script".equals(name) ? Text.get("server.templateScript.script")
                : Text.get("server.templateScript.element", name);
        return new Cut(note, start, closed ? end.endPos() : -1);
    }

    private static Cut attributeCut(final String note, final Attribute attribute, final String body) {
        final Range.AttributeRange range = attribute.sourceRange();
        return range.nameRange().isTracked()
                ? new Cut(note, range.nameRange().startPos(), attributeEnd(range, body)) : new Cut(note, -1, -1);
    }

    /** The end of the attribute as typed: its name alone, or its value and, when quoted, the closing quote. */
    private static int attributeEnd(final Range.AttributeRange range, final String body) {
        final Range value = range.valueRange();
        if (!value.isTracked() || value.endPos() <= range.nameRange().endPos()
                && value.startPos() <= range.nameRange().endPos()) {
            return range.nameRange().endPos();
        }
        return value.endPos() + (quoted(value, body) ? 1 : 0);
    }

    /** jsoup's value range leaves out the quotes; the cut takes the closing one too, so none is left behind. */
    private static boolean quoted(final Range value, final String body) {
        final int open = value.startPos() - 1;
        return open >= 0 && value.endPos() < body.length()
                && (body.charAt(open) == '"' || body.charAt(open) == '\'')
                && body.charAt(value.endPos()) == body.charAt(open);
    }

    private static String attributeNote(final Element element, final Attribute attribute) {
        final String name = MarkupScan.lower(attribute.getKey());
        if (name.startsWith("on")) {
            return Text.get("server.templateScript.handler", name, element.normalName());
        }
        if ("srcdoc".equals(name)) {
            return Text.get("server.templateScript.srcdoc", element.normalName());
        }
        if (scriptAddress(attribute.getValue())) {
            return Text.get("server.templateScript.address", name, element.normalName());
        }
        if (name.startsWith("data-") && PageHtml.isReservedData(name)) {
            return Text.get("server.templateScript.reservedData", name, element.normalName());
        }
        return null;
    }

    /** A browser ignores whitespace and control characters inside a scheme, so they are ignored here too. */
    private static boolean scriptAddress(final String value) {
        return RAW_ADDRESS.matcher(squeezed(value)).find();
    }

    private static String squeezed(final String text) {
        return MarkupScan.lower(text.chars().filter(ch -> ch > 0x20).collect(StringBuilder::new,
                StringBuilder::appendCodePoint, StringBuilder::append).toString());
    }

    /**
     * Script left after the cuts, as typed and with tokens emptied: each is refused, never cut, since this check's
     * parse did not place it. Which {@code <} a browser reads as a tag depends on where the page puts the body (a
     * table drops a bare {@code <tr>}'s tag in one place and keeps it in another; a comment, {@code <style>} or
     * {@code <title>} turns markup into text), so no single parse is the browser's. Every {@code <} and letter is
     * read as the start of a tag, whatever came before it, and each tag's attributes as the HTML tokenizer reads
     * them, which is the same in every context: a superset of what any browser sees, and still nothing for a word
     * in a quoted value or in prose ({@code ?online=1}, {@code one = one}). A tag the body never finishes is
     * refused, and so is a body that would take more than {@link #RAW_BUDGET_PER_CHAR} characters of reading per
     * character (a tag inside thousands of quoted tags), which no template a person writes comes near. Each tag
     * read as typed also answers to the placeholder rules ({@link #tokenNotes}), so a token unquoted in a bare
     * {@code <tr>} the body's own parse dropped is refused as it is in a {@code <p>}.
     */
    private static List<String> rawNotes(final String rest, final TokenRules tokens) {
        final List<String> found = new ArrayList<>();
        final List<String> texts = Stream.concat(Stream.of(rest), emptied(rest).stream()).toList();
        for (int reading = 0; reading < texts.size(); reading++) {
            final String text = texts.get(reading);
            final boolean asTyped = reading == 0;
            for (final Pattern pattern : RAW_SCRIPT) {
                pattern.matcher(text).results().forEach(hit -> found.add(unplaced(hit.group())));
            }
            final int[] budget = {RAW_BUDGET_FLOOR + RAW_BUDGET_PER_CHAR * text.length()};
            final Matcher open = TAG_OPEN.matcher(text);
            while (open.find()) {
                final ReadTag read = startTagAt(text, open.start(), budget);
                if (read == null) {
                    // The save is refused either way; reading on could only cost more.
                    found.add(Text.get("server.templateScript.unfinished"));
                    break;
                }
                found.addAll(rawNotes(read.tag()));
                if (repeatsAnAttribute(read)) {
                    found.add(Text.get("server.templateScript.repeated", read.tag().tagName()));
                }
                if (asTyped) {
                    read.tag().attributes().forEach(attribute ->
                            found.addAll(tokenNotes(read.tag(), attribute, read.source(), tokens)));
                    OPEN_REFERENCE.matcher(read.source().substring(0, typedLength(read))).results()
                            .forEach(hit -> found.add(Text.get("server.templateScript.reference", hit.group(),
                                    read.tag().tagName())));
                }
            }
        }
        return found;
    }

    /**
     * The start tag at {@code at} as the HTML tokenizer reads it, or null when the text ends inside it or the
     * budget runs out. jsoup's XML parser runs that same tokenizer and differs only in the tree it builds after
     * the first tag, which is never read. The text is handed over to its first {@code >}, then its second, fourth
     * and so on, so a tag that ends at its first {@code >} (nearly all) costs its own length.
     */
    private static ReadTag startTagAt(final String text, final int at, final int[] budget) {
        for (int ends = 1; ; ends *= 2) {
            final int end = nthIndexOf(text, '>', at, ends);
            final String tail = end < 0 ? text.substring(at) : text.substring(at, end + 1);
            budget[0] -= tail.length();
            if (budget[0] < 0) {
                return null;
            }
            final Document read = Jsoup.parse(tail, "", Parser.xmlParser().setTrackPosition(true));
            if (!read.children().isEmpty()) {
                return new ReadTag(read.child(0), tail);
            }
            if (end < 0) {
                return null;
            }
        }
    }

    /** A start tag read on its own, and the text it was read from (its source positions count from there). */
    private record ReadTag(Element tag, String source) {
    }

    /** How much of the text a tag was read from is the tag itself. */
    private static int typedLength(final ReadTag read) {
        final Range range = read.tag().sourceRange();
        return range.isTracked() ? Math.min(range.endPos(), read.source().length()) : read.source().length();
    }

    /**
     * Whether the tag names an attribute twice. The parser keeps the first and silently drops the rest, so nothing
     * here ever judged a repeat, while a browser still READS it before dropping it: an unquoted token in one
     * ({@code <div x="" x={{place}}>}) fills in as new attributes. With every attribute the parser kept blanked
     * out of the tag's text, the same tokenizer must find none left; one whose place in the text is unknown
     * counts as a repeat, since nobody can tell.
     */
    private static boolean repeatsAnAttribute(final ReadTag read) {
        final char[] rest = read.source().toCharArray();
        for (final Attribute attribute : read.tag().attributes()) {
            final Range.AttributeRange range = attribute.sourceRange();
            final int from = range.nameRange().isTracked() ? range.nameRange().startPos() : -1;
            final int to = from < 0 ? -1 : typedEnd(read.source(), range.nameRange().endPos());
            if (from < 0 || to < from || to > rest.length) {
                return true;
            }
            Arrays.fill(rest, from, to, ' ');
        }
        final Document again = Jsoup.parse(new String(rest), "", Parser.xmlParser());
        return again.children().isEmpty() || !again.child(0).attributes().isEmpty();
    }

    /**
     * Where the attribute whose name ends at {@code nameEnd} ends as typed, by the tokenizer's own steps after a
     * name: spaces, an equals sign, spaces, then a quoted value to its closing quote or a bare one to the next
     * space or {@code >}. The parser's value range cannot say: it is empty for {@code x=""} and for {@code x}.
     */
    private static int typedEnd(final String source, final int nameEnd) {
        final int equals = afterSpaces(source, nameEnd);
        if (equals >= source.length() || source.charAt(equals) != '=') {
            return nameEnd;
        }
        final int value = afterSpaces(source, equals + 1);
        if (value >= source.length() || source.charAt(value) == '>') {
            return value;
        }
        final char first = source.charAt(value);
        if (first == '"' || first == '\'') {
            final int close = source.indexOf(first, value + 1);
            return close < 0 ? source.length() : close + 1;
        }
        int end = value;
        while (end < source.length() && source.charAt(end) != '>' && HTML_SPACES.indexOf(source.charAt(end)) < 0) {
            end++;
        }
        return end;
    }

    private static int afterSpaces(final String source, final int from) {
        int at = from;
        while (at < source.length() && HTML_SPACES.indexOf(source.charAt(at)) >= 0) {
            at++;
        }
        return at;
    }

    /**
     * Where each start tag of {@code text} begins and ends ({@code [from, to)}), tags read as {@link #rawNotes} reads
     * them: from EVERY {@code <} that could open one, wherever a parse of the whole text would put it (a comment,
     * another tag's attribute value), since a renderer that cuts pieces out of the text can move it anywhere. A tag
     * that cannot be read (the text ends inside it, or the reading budget ran out) has no end at all
     * ({@link Integer#MAX_VALUE}), so the very end of the text is inside it too: whatever is put there, or comes
     * after on the page, is what finishes it. A caller asking "is this inside a tag" must hear yes when nobody can
     * tell.
     */
    static List<int[]> startTagSpans(final String text) {
        final List<int[]> spans = new ArrayList<>();
        final int[] budget = {RAW_BUDGET_FLOOR + RAW_BUDGET_PER_CHAR * text.length()};
        final Matcher open = TAG_OPEN.matcher(text);
        while (open.find()) {
            final ReadTag read = startTagAt(text, open.start(), budget);
            if (read == null) {
                spans.add(new int[] {open.start(), Integer.MAX_VALUE});
                break;
            }
            final int end = open.start() + typedLength(read);
            // A tag the tokenizer gave up on at the end of the text is as unfinished as one it could not read.
            spans.add(new int[] {open.start(), text.charAt(end - 1) == '>' ? end : Integer.MAX_VALUE});
        }
        return spans;
    }

    /** The index of the {@code n}th {@code ch} from {@code from}, or -1 when there are fewer. */
    private static int nthIndexOf(final String text, final char ch, final int from, final int n) {
        int at = from - 1;
        for (int left = n; left > 0; left--) {
            at = text.indexOf(ch, at + 1);
            if (at < 0) {
                return -1;
            }
        }
        return at;
    }

    /** The script in one tag a browser may read: a placeholder in its name, or a script attribute. */
    private static List<String> rawNotes(final Element tag) {
        final List<String> found = new ArrayList<>();
        if (tokenIn(tag.tagName())) {
            found.add(unplaced("<" + tag.tagName()));
        }
        tag.attributes().asList().stream().map(TemplateScript::rawScript).filter(Objects::nonNull)
                .forEach(hit -> found.add(unplaced(hit)));
        return found;
    }

    private static boolean tokenIn(final String name) {
        return name.contains("{{") || name.contains("}}");
    }

    /** What makes an attribute script, as the author typed it ({@code onclick=}, {@code javascript:}), or null. */
    private static String rawScript(final Attribute attribute) {
        final String name = MarkupScan.lower(attribute.getKey());
        // A placeholder in a name could fill in as " onclick=..." (a TEXT value is only HTML-escaped).
        if (name.startsWith("on") || "srcdoc".equals(name) || tokenIn(name)
                || name.startsWith("data-") && PageHtml.isReservedData(name)) {
            return name + "=";
        }
        final Matcher address = RAW_ADDRESS.matcher(squeezed(Parser.unescapeEntities(attribute.getValue(), true)));
        return address.find() ? address.group() : null;
    }

    private static String unplaced(final String text) {
        return Text.get("server.templateScript.unplaced", text.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT));
    }

    /** Placeholders a filled TEXT value could turn into script (see the class comment), each named once. */
    private static List<String> tokenNotes(final String body, final TokenRules tokens) {
        final List<String> found = new ArrayList<>();
        for (final Element element : parse(body).getAllElements()) {
            if (element.normalName().contains("{{")) {
                found.add(Text.get("server.templateScript.tokenPlace", element.normalName(), element.normalName()));
            }
            for (final Attribute attribute : element.attributes()) {
                found.addAll(tokenNotes(element, attribute, body, tokens));
            }
        }
        return found;
    }

    private static List<String> tokenNotes(final Element element, final Attribute attribute, final String body,
            final TokenRules tokens) {
        final String name = MarkupScan.lower(attribute.getKey());
        final String tag = element.normalName();
        if (name.contains("{{") || name.contains("}}")) {
            return List.of(Text.get("server.templateScript.tokenPlace", name, tag));
        }
        final String value = attribute.getValue();
        final Range valueRange = attribute.sourceRange().valueRange();
        final boolean unquoted = valueRange.isTracked() && !quoted(valueRange, body);
        final List<String> found = new ArrayList<>();
        final Matcher token = TOKEN.matcher(value);
        int typedFrom = 0;
        boolean decided = false;
        while (token.find()) {
            final String tokenName = nameOf(token);
            decided = schemeDecided(name, decided, value.substring(typedFrom, token.start()));
            typedFrom = token.end();
            // No token goes unquoted. A length or a child's index was once let through as "a word or a number,
            // never a space or a quote", but both can be EMPTY, and after an empty value the next character decides
            // what the attribute is: in a={{w}}"..." the quote opened a quoted value this check never read.
            if (unquoted || tokens.markup().contains(tokenName)) {
                found.add(Text.get("server.templateScript.tokenPlace", token.group(), tag));
            } else if ("values".equals(name)) {
                // SMIL's values is a LIST of addresses: a screened link holding a semicolon ("#;javascript:...")
                // adds one of its own, and so does a text after any typed beginning.
                found.add(Text.get("server.templateScript.tokenList", token.group(), tag));
            } else if (ADDRESS_ATTRIBUTES.contains(name) && !decided && !tokens.address().test(tokenName)) {
                found.add(Text.get("server.templateScript.tokenAddress", token.group(), name, tag));
            }
        }
        return found;
    }

    /**
     * Whether the address text before a token has fixed its scheme ({@code /trips/}, {@code mailto:}), so no filled
     * value can make it {@code javascript:}. Tokens before it may render empty, and a browser ignores spaces and
     * control characters. Asked once per token with only what was typed since the token before it
     * ({@code typed}), and what was {@code decided} by then: reading the whole text before each token again took
     * 16,000 tokens in one address ten seconds. Only the last item counts in {@code srcset}, which lists several
     * at {@code ,}; in any other attribute a comma or semicolon is part of the one address
     * ({@code ?q={{lat}},{{lng}}}). {@code values} takes no token at all. The value came decoded from the parser:
     * decoding it again read a typed {@code &amp;colon;} as the colon it is not.
     */
    private static boolean schemeDecided(final String attribute, final boolean decided, final String typed) {
        final int item = "srcset".equals(attribute) ? typed.lastIndexOf(',') : -1;
        return item < 0 && decided || SCHEME_DECIDED.matcher(squeezed(typed.substring(item + 1))).find();
    }

    /**
     * Each placeholder that stands anywhere but the two places one may stand (see the class comment), and each
     * piece of the body that is not written whole, when the body holds a placeholder at all. One pass over the
     * body in order ({@link MarkupScan}), the placeholders and the pieces walked together.
     */
    private static List<String> placeNotes(final String body, final TokenRules tokens) {
        final List<MatchResult> placeholders = TOKEN.matcher(body).results().toList();
        if (placeholders.isEmpty()) {
            return List.of();
        }
        final MarkupScan scan = MarkupScan.of(body);
        final List<MarkupScan.Piece> pieces = scan.pieces();
        final List<int[]> values = scan.values();
        final List<String> found = new ArrayList<>(pieces.stream().map(piece -> pieceNote(body, piece))
                .filter(Objects::nonNull).toList());
        int piece = 0;
        int value = 0;
        for (final MatchResult token : placeholders) {
            while (pieces.get(piece).end() <= token.start()) {
                piece++;
            }
            while (value < values.size() && values.get(value)[1] < token.end()) {
                value++;
            }
            final boolean quoted = value < values.size() && values.get(value)[0] <= token.start();
            final String note = placeNote(body, token, pieces.get(piece), quoted, tokens);
            if (note != null) {
                found.add(note);
            }
        }
        return found;
    }

    /**
     * What is wrong with a piece itself: it is not written whole, or it is text-only content with a {@code <}
     * under svg, math or select, where one browser reads that content as text and another as markup.
     */
    private static String pieceNote(final String body, final MarkupScan.Piece piece) {
        if (piece.kind() == MarkupScan.Kind.BROKEN) {
            return Text.get("server.templateScript.broken", shown(body, piece));
        }
        return piece.kind() == MarkupScan.Kind.RAW_TEXT && piece.foreign() && !piece.plain()
                ? Text.get("server.templateScript.textLess", shown(body, piece)) : null;
    }

    /** The start of a piece; of a broken one, with what follows it, since a lone {@code <} says nothing alone. */
    private static String shown(final String body, final MarkupScan.Piece piece) {
        final int end = piece.kind() == MarkupScan.Kind.BROKEN ? body.length() : piece.end();
        final String text = body.substring(piece.start(), Math.min(end, piece.start() + SHOWN));
        return text.replaceAll("\\s+", " ") + (end > piece.start() + SHOWN ? "..." : "");
    }

    /** A markup value where a browser does not read ordinary markup, said of what the value is. */
    private static String notMarkupNote(final MatchResult token, final TokenRules tokens) {
        return Text.get(tokens.typed().contains(nameOf(token)) ? "server.templateScript.tokenText"
                : "server.templateScript.tokenMarkup", token.group());
    }

    /** Why {@code token} may not stand in {@code piece}, or null when it may. */
    private static String placeNote(final String body, final MatchResult token, final MarkupScan.Piece piece,
            final boolean quoted, final TokenRules tokens) {
        final String name = nameOf(token);
        if (token.end() > piece.end()) {
            return Text.get("server.templateScript.tokenOutside", token.group());
        }
        return switch (piece.kind()) {
            case TEXT -> piece.foreign() && tokens.markup().contains(name) ? notMarkupNote(token, tokens) : null;
            case START_TAG -> quoted ? null : Text.get("server.templateScript.tokenOutside", token.group());
            case COMMENT, RAW_TEXT -> hiddenNote(body, token, piece, tokens);
            // The piece itself is named (pieceNote): "put it in a quoted value" was untrue of a placeholder that
            // stands in one, in a tag broken somewhere else.
            case BROKEN -> null;
            default -> Text.get("server.templateScript.tokenOutside", token.group());
        };
    }

    /**
     * A placeholder inside a comment that ends, or inside the content of a text-only element. Allowed when its
     * value cannot move the end of what it stands in:
     * <ul>
     * <li>never markup a person typed (rich text, a group's child or title), nor a group's region marker.
     *     Cleaning keeps a comment and a style block as typed, so in {@code <!-- {{r}} -->} a rich text holding a
     *     style block whose CSS says {@code -->} ended the comment early and the rest of that CSS was read as
     *     tags; and a body cut at a marker inside a comment leaves half a comment in each piece;</li>
     * <li>any other value is escaped text ({@code &}, {@code <}, {@code >} and both quotes), a screened address,
     *     a number, or markup the server builds whose every {@code >} follows a quote or a name. A comment ends
     *     at {@code -->} or {@code --!>}: the value has no {@code >} to give, so it can only lend its dashes to
     *     a {@code >} typed right after it ({@link #COMMENT_ENDERS}), or vanish and let the dashes before it
     *     meet that {@code >}. Both need one of those four right after the placeholder, and that is refused;</li>
     * <li>text-only content ends at {@code </} and the element's name. The value has no {@code <} to give, and
     *     the content it stands in may hold none either, so no end can be put together from typed pieces
     *     ({@code </tex{{x}}tarea>}).</li>
     * </ul>
     * What an early end would uncover is typed text, and every tag in typed text is read as live by
     * {@link #rawNotes} wherever it stands, a comment included.
     */
    private static String hiddenNote(final String body, final MatchResult token, final MarkupScan.Piece piece,
            final TokenRules tokens) {
        final String name = nameOf(token);
        if (guarded(name, tokens) || piece.foreign() && tokens.markup().contains(name)) {
            return notMarkupNote(token, tokens);
        }
        if (piece.kind() == MarkupScan.Kind.COMMENT) {
            return COMMENT_ENDERS.stream().anyMatch(ender -> body.startsWith(ender, token.end()))
                    ? Text.get("server.templateScript.tokenComment", token.group()) : null;
        }
        return piece.plain() ? null : Text.get("server.templateScript.textLess", shown(body, piece));
    }

    /**
     * A second opinion on {@link #placeNotes} for markup a person typed and a group's markers, by the parse
     * instead of the letters:
     * the placeholder in a comment node, a data node, or text under svg, math, select or a text-only element.
     * It refuses what a parser's tree puts there even where the letters read otherwise.
     */
    private static List<String> strandedInTree(final String body, final TokenRules tokens) {
        if (TOKEN.matcher(body).results().noneMatch(token -> typedMarkup(token, tokens))) {
            return List.of();
        }
        final List<String> found = new ArrayList<>();
        for (final Element element : parse(body).getAllElements()) {
            final boolean notMarkup = NOT_MARKUP.contains(element.normalName())
                    || element.parents().stream().anyMatch(parent -> NOT_MARKUP.contains(parent.normalName()));
            element.childNodes().stream().map(node -> strandedText(node, notMarkup)).filter(Objects::nonNull)
                    .flatMap(text -> TOKEN.matcher(text).results()).filter(token -> typedMarkup(token, tokens))
                    .forEach(token -> found.add(notMarkupNote(token, tokens)));
        }
        return found;
    }

    /** Markup a person typed, or a group's region marker: what no comment or text-only content may hold. */
    private static boolean typedMarkup(final MatchResult token, final TokenRules tokens) {
        return guarded(nameOf(token), tokens);
    }

    private static boolean guarded(final String name, final TokenRules tokens) {
        return tokens.typed().contains(name) || REGION_MARKERS.contains(name);
    }

    /** What a node holds that is not ordinary markup: a comment's or a data node's text, or text inside one. */
    private static String strandedText(final Node node, final boolean notMarkup) {
        if (node instanceof Comment comment) {
            return comment.getData();
        }
        if (node instanceof DataNode data) {
            return data.getWholeData();
        }
        return notMarkup && node instanceof TextNode text ? text.getWholeText() : null;
    }
}

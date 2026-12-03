package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Attribute;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Range;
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
 * run another). Everything else an Org Web Dev types stays theirs: HTML, CSS, frames.
 *
 * <p>A template body never goes through {@link PageHtml} (the library rewrites {@code {{tokens}}} and moves text
 * out of tables). So this cuts the exact source spans jsoup reports for those constructs out of the text as typed,
 * and leaves every other character where it was. Two things are refused rather than cut, since no cut can be
 * placed for them: (1) script-like text still in what is left (an event attribute, a script tag or address, a
 * reserved data attribute), which is where jsoup and a browser parse the same bytes differently, such as a bare
 * {@code <tr>} jsoup drops with its attributes; (2) a placeholder where a filled value could become script, since
 * a TEXT value is only HTML-escaped: inside a tag or attribute name, in an unquoted value, a markup value (rich
 * text, a container's child or title) anywhere in a tag, or starting an address whose scheme the text before it has
 * not fixed, unless it is a link, picture or video placeholder, which the renderer screens ({@link #rules}).
 */
public final class TemplateScript {

    /** A placeholder token as {@code ContentRenderer} fills it: an empty or unknown one renders as nothing. */
    private static final Pattern TOKEN = Pattern.compile("\\{\\{\\s*(.*?)\\s*\\}\\}", Pattern.DOTALL);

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
    /** Tokens whose value is a word or a number, never a space or a quote: the only ones that may go unquoted. */
    private static final Set<String> PLAIN_CODE_TOKENS = Set.of("child:id", "child:index");
    /** Tokens a container fills with MARKUP (cleaned, but with quotes left in its text): never inside a tag. */
    private static final Set<String> MARKUP_CODE_TOKENS = Set.of("child", "container:title");
    /** Characters that, once in an address before a token, have already decided its scheme. */
    private static final Pattern SCHEME_DECIDED = Pattern.compile("[/?#:]");

    /** What a browser reads as script in raw bytes, wherever this check's parse put it (or did not). */
    private static final List<Pattern> RAW_SCRIPT = List.of(
            Pattern.compile("(?i)<(?:script|noscript|noembed|noframes)(?![a-z0-9-])"),
            Pattern.compile("</?\\s*\\{\\{"));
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

    /** One construct found: what it is, in words, and the source span to cut (end exclusive). */
    private record Cut(String note, int start, int end) {

        boolean placed() {
            return start >= 0 && end > start;
        }
    }

    /**
     * What each token of a body may become once filled: an address it may start (a screened one), a value that may go
     * unquoted (a word or a number), and markup, which no tag may hold.
     */
    record TokenRules(Predicate<String> address, Set<String> plain, Set<String> markup) {

        /** Nothing screened, nothing plain, nothing markup: every token treated as typed text. */
        static final TokenRules TEXT = new TokenRules(name -> false, Set.of(), Set.of());
    }

    /** {@link #find(String, TokenRules)} for a template, under its own {@link #rules}. */
    public static List<String> find(final ContentTemplate template) {
        return template == null ? List.of() : find(template.getBody(), rules(template));
    }

    /** {@link #strip(String, TokenRules)} for a template, under its own {@link #rules}. */
    public static String strip(final ContentTemplate template) {
        return template == null ? null : strip(template.getBody(), rules(template));
    }

    /**
     * A template's token rules. An email's values are escaped text that Java chose (an address it builds itself), so
     * any of its tokens may start an address; but a person's own words fill some of them (a first name), and the
     * registration approval and the payment settings preview the body on an admin page, so an email's tokens may not
     * go unquoted or name a tag either. Elsewhere only a screened address ({@link #safeTokens}) may start one.
     */
    static TokenRules rules(final ContentTemplate template) {
        if (template.getKind() == TemplateKind.MAIL) {
            // Mail fills any key it is handed (a trip editor's extra tokens too) and screens none: nothing is plain.
            return new TokenRules(name -> true, Set.of(), Set.of());
        }
        final Set<String> plain = Stream.concat(PLAIN_CODE_TOKENS.stream(), template.getPlaceholders().stream()
                .filter(ph -> Placeholder.FORMAT_CSS_LENGTH.equals(ph.getFormat())).map(Placeholder::getName))
                .collect(Collectors.toUnmodifiableSet());
        final Set<String> markup = Stream.concat(MARKUP_CODE_TOKENS.stream(), template.getPlaceholders().stream()
                .filter(ph -> ph.getType() == Placeholder.Type.RICH_TEXT).map(Placeholder::getName))
                .collect(Collectors.toUnmodifiableSet());
        return new TokenRules(safeTokens(template)::contains, plain, markup);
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
        notes.addAll(cuts(withoutTokens(body)).stream().map(Cut::note).toList());
        notes.addAll(tokenNotes(body, tokens));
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
        return Stream.concat(SAFE_CODE_TOKENS.stream(), template.getPlaceholders().stream()
                .filter(ph -> ADDRESS_TYPES.contains(ph.getType())
                        || Placeholder.FORMAT_CSS_LENGTH.equals(ph.getFormat()))
                .map(Placeholder::getName)).collect(Collectors.toUnmodifiableSet());
    }

    private static String withoutTokens(final String body) {
        return TOKEN.matcher(body).replaceAll("");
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
        final String name = attribute.getKey().toLowerCase(Locale.ROOT);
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
        return text.chars().filter(ch -> ch > 0x20).collect(StringBuilder::new,
                StringBuilder::appendCodePoint, StringBuilder::append).toString().toLowerCase(Locale.ROOT);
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
        for (final boolean asTyped : new boolean[] {true, false}) {
            final String text = asTyped ? rest : withoutTokens(rest);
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
                if (asTyped) {
                    read.tag().attributes().forEach(attribute ->
                            found.addAll(tokenNotes(read.tag(), attribute, read.source(), tokens)));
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
        final String name = attribute.getKey().toLowerCase(Locale.ROOT);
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
        final String name = attribute.getKey().toLowerCase(Locale.ROOT);
        final String tag = element.normalName();
        if (name.contains("{{") || name.contains("}}")) {
            return List.of(Text.get("server.templateScript.tokenPlace", name, tag));
        }
        final String value = attribute.getValue();
        final Range valueRange = attribute.sourceRange().valueRange();
        final boolean unquoted = valueRange.isTracked() && !quoted(valueRange, body);
        final List<String> found = new ArrayList<>();
        final Matcher token = TOKEN.matcher(value);
        while (token.find()) {
            final String tokenName = token.group(1);
            if (tokens.markup().contains(tokenName) || unquoted && !tokens.plain().contains(tokenName)) {
                found.add(Text.get("server.templateScript.tokenPlace", token.group(), tag));
            } else if (ADDRESS_ATTRIBUTES.contains(name) && !tokens.address().test(tokenName)
                    && !schemeDecided(name, value.substring(0, token.start()))) {
                found.add(Text.get("server.templateScript.tokenAddress", token.group(), name, tag));
            }
        }
        return found;
    }

    /**
     * Whether the address text before a token has already fixed its scheme ({@code /trips/}, {@code mailto:}), so
     * no filled value can make it {@code javascript:}. Tokens before it may render empty, and a browser ignores
     * spaces and control characters. Only the last item counts where an attribute lists several ({@code values} at
     * {@code ;}, {@code srcset} at {@code ,}); in any other one a comma or semicolon is part of the one address
     * ({@code ?q={{lat}},{{lng}}}).
     */
    private static boolean schemeDecided(final String attribute, final String before) {
        final String text = withoutTokens(Parser.unescapeEntities(before, true));
        final String item = switch (attribute) {
            case "values" -> text.substring(text.lastIndexOf(';') + 1);
            case "srcset" -> text.substring(text.lastIndexOf(',') + 1);
            default -> text;
        };
        return SCHEME_DECIDED.matcher(squeezed(item)).find();
    }
}

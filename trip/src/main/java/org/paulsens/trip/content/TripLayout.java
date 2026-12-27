package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.util.Html;

/**
 * The layout body of a live section (docs/content-templates.md, "Live sections with a layout"): the HTML a template
 * author writes for Trip Details or Trip Detail Pictures, with the trip's own values as tokens, or for a File, with the
 * document's. Pure text in, text out: a bean ({@code TripLayoutCommands}, {@code FileLayoutCommands}) gathers the
 * values, and this fills them in. Each type's words carry its own prefix ({@link Vocabulary#prefix}: {@code trip} or
 * {@code file}); the forms below are written with {@code trip}.
 *
 * <ul>
 * <li>{@code {{trip:name}}} is a value, HTML-escaped ({@link Data#text}), or markup this server built and escaped
 *     itself ({@link Data#html}: the cover picture). A name with no value renders nothing.</li>
 * <li>{@code {{#trip:name}} ... {{/trip:name}}} keeps what it holds only when {@code name} is one of
 *     {@link Data#blocks} (a fact the trip has and the section shows, the trip having pictures, ...), so a missing
 *     fact leaves no empty label behind.</li>
 * <li>{@value #GALLERY_SLOT} is not text: it marks where the picture gallery (a PrimeFaces component) goes. The body
 *     is cut there into a {@link Rendered#before} and an {@link Rendered#after}, and the page draws the gallery
 *     between them, the way a group's row is cut at its {@code {{child}}}.</li>
 * <li>{@code {{name}}} (no colon) is one of the section's own properties ({@link Data#properties}: its Tone),
 *     escaped like a hand-written template's value.</li>
 * </ul>
 * The colon form never collides with a hand-written template's {@code {{name}}} tokens (ContentRenderer's token
 * pattern has no colon), as {@code {{container:title}}} does not.
 */
@Slf4j
public final class TripLayout {

    /** Where the gallery component goes; the body is cut there. */
    public static final String GALLERY_SLOT = "{{trip:gallery}}";
    /** The slot's own name, which is also a block ({@code {{#trip:gallery}}}): two or more pictures, not cover only. */
    public static final String GALLERY = "gallery";

    /**
     * The Trip Details block around the Register link ({@code {{#trip:register}}}): kept while this viewer has
     * somewhere to go ({@code TripLayoutCommands.join}). A block and not a fact ({@code TripPageCommands.FACTS}): a
     * fact is something the section's "Facts shown" picks, and one alone makes the section worth drawing; the
     * button is neither.
     */
    public static final String REGISTER = "register";

    /** The trip page sections' prefix ({@code {{trip:dates}}}). */
    public static final String TRIP = "trip";
    /** A File item's prefix ({@code {{file:title}}}). */
    public static final String FILE = "file";
    /** Any prefixed word, whatever its prefix: a save refuses one whose prefix is not the type's own. */
    private static final Pattern ANY_WORD = Pattern.compile("\\{\\{[#/]?([A-Za-z]+):[A-Za-z]*}}");
    private static final Pattern PROPERTY = Pattern.compile("\\{\\{([A-Za-z0-9_]+)}}");
    /** The section property naming its background: the bands' Tone, one of {@link StarterTemplates#TONES}. */
    public static final String PROP_TONE = "tone";

    /** Enough rounds for blocks inside blocks of other names; a body needing more is refused at save. */
    private static final int MAX_DEPTH = 8;
    /** A word written whole between a pair of braces: a value, a property or a block mark, nothing a word lacks. */
    private static final Pattern WHOLE_WORD = Pattern.compile("\\{\\{\\s*+" + TemplateScript.WORD_CHARS + "\\s*+}}");
    /** How many texts each cache below remembers before it starts over: a site has a handful of layouts. */
    private static final int CACHE_LIMIT = 256;
    /** A body's {@link #misplacedMark} verdict, by prefix and body. */
    private static final Map<String, Boolean> PLACED = new ConcurrentHashMap<>();
    /** A drawn text's start tags ({@link TemplateScript#startTagSpans}), by that text. */
    private static final Map<String, MarkupScan.Spans> TAGS = new ConcurrentHashMap<>();

    private TripLayout() {
    }

    /**
     * What a body may use, for its check at save and for the template editor's reference: the words' prefix, the
     * value tokens, the block names and the section's property names.
     */
    public record Vocabulary(String prefix, List<String> values, List<String> blocks, List<String> properties) {
        /** A trip page section's words. */
        public Vocabulary(final List<String> values, final List<String> blocks, final List<String> properties) {
            this(TRIP, values, blocks, properties);
        }
    }

    /**
     * One prefix's patterns, built once per prefix (there are two). {@code filled} is every word a fill replaces,
     * a value (group 1) or one of the section's properties (group 2).
     */
    private record Words(Pattern value, Pattern block, Pattern mark, Pattern filled) {
        private static final Map<String, Words> BY_PREFIX = new ConcurrentHashMap<>();

        static Words of(final String prefix) {
            return BY_PREFIX.computeIfAbsent(prefix, p -> new Words(
                    Pattern.compile("\\{\\{" + p + ":([A-Za-z]+)}}"),
                    Pattern.compile("\\{\\{#" + p + ":([A-Za-z]+)}}(.*?)\\{\\{/" + p + ":\\1}}", Pattern.DOTALL),
                    Pattern.compile("\\{\\{([#/])" + p + ":([A-Za-z]*)}}"),
                    Pattern.compile("\\{\\{(?:" + p + ":([A-Za-z]+)|([A-Za-z0-9_]+))}}")));
        }
    }

    /** A block mark where none may be: the message to show for it, and the mark as written. */
    private record Misplaced(String messageKey, String mark) {
    }

    /** Markup waiting to go into a drawn text at {@code at}; null markup is the gallery slot, where the text is cut. */
    private record Insert(int at, String markup) {
    }

    /** A body with its escaped words filled in, and what is still to be placed in it, in order. */
    private record Draft(String text, List<Insert> inserts) {
    }

    /**
     * One trip's values for one section: {@code text} escaped as it is filled in, {@code html} trusted markup this
     * server built, {@code blocks} the names whose blocks are kept, {@code properties} the section's own values.
     */
    public record Data(Map<String, String> text, Map<String, String> html, Set<String> blocks,
            Map<String, String> properties) {
    }

    /** A filled body, cut at the gallery slot ({@code slot} false: no slot survived, all of it is in before). */
    public record Rendered(String before, String after, boolean slot) {
    }

    /**
     * The section's Tone as the CSS class its wrapper wears ({@code tone-tint}), or "" for none: blank, or anything
     * that is not one of the tones, draws the section with no background of its own, exactly as before tones.
     */
    public static String toneClass(final String tone) {
        return tone != null && StarterTemplates.TONES.contains(tone) ? "tone-" + tone : "";
    }

    /** The Tone menu's options, the bands' own (each value is its own label, as the bands' menu shows it). */
    public static List<ProgrammaticContentTemplate.Choice> toneChoices() {
        return StarterTemplates.TONES.stream().map(tone -> new ProgrammaticContentTemplate.Choice(tone, tone))
                .toList();
    }

    /**
     * Every word of {@code words} as the template editor's reference card lists them, space-separated: the values
     * ({@code {{trip:dates}}}), the blocks by their opening mark ({@code {{#trip:dates}}}), the gallery slot when the
     * section has a gallery, and the properties ({@code {{tone}}}).
     */
    public static String reference(final Vocabulary words) {
        final List<String> all = new ArrayList<>();
        words.values().forEach(name -> all.add("{{" + words.prefix() + ":" + name + "}}"));
        words.blocks().forEach(name -> all.add("{{#" + words.prefix() + ":" + name + "}}"));
        if (words.blocks().contains(GALLERY)) {
            all.add(GALLERY_SLOT);
        }
        words.properties().forEach(name -> all.add("{{" + name + "}}"));
        return String.join(" ", all);
    }

    /** Fills a trip section's {@code body} with {@code data}; a blank body renders nothing. */
    public static Rendered render(final String body, final Data data) {
        return render(TRIP, body, data);
    }

    /**
     * Fills {@code body}, whose words carry {@code prefix}, with {@code data}; a blank body renders nothing. Only a
     * trip section has a gallery slot.
     *
     * <p>A body with a block mark where a save refuses one ({@link #misplacedMark}) renders nothing either. A save
     * checks the body as typed, and cutting blocks out of it could draw something else than was checked; a body
     * stored before that check existed is rechecked only when it is saved again, so the drawing must not rely on
     * the save. For the same reason a word filled with markup, and the gallery slot, is placed only between tags
     * of the text actually drawn ({@link #place}), however the body spelled it.
     */
    public static Rendered render(final String prefix, final String body, final Data data) {
        if (body == null || body.isBlank()) {
            return new Rendered("", "", false);
        }
        final Words words = Words.of(prefix);
        if (!marksPlaced(prefix, words, body)) {
            return new Rendered("", "", false);
        }
        return place(draft(words, keepBlocks(words, body, data.blocks()), data, TRIP.equals(prefix)));
    }

    /**
     * What is wrong with a layout body, in words the template editor shows, or null: a token, block or property
     * this section does not know (another type's word among them: {@code {{trip:dates}}} in a File layout), a block
     * opened and not closed (or closed and not opened), blocks nested too deep, or more than one gallery slot. Blank
     * is fine: it means the built-in layout.
     */
    public static String problem(final String body, final Vocabulary words) {
        if (body == null || body.isBlank()) {
            return null;
        }
        final Matcher any = ANY_WORD.matcher(body);
        while (any.find()) {
            if (!words.prefix().equals(any.group(1))) {
                return Text.get("feedback.tripLayout.unknownToken", any.group());
            }
        }
        final Words patterns = Words.of(words.prefix());
        final Matcher value = patterns.value().matcher(body);
        while (value.find()) {
            if (!knownValue(value.group(1), words)) {
                return Text.get("feedback.tripLayout.unknownToken", value.group());
            }
        }
        final String marks = marksProblem(patterns, body, words);
        if (marks != null) {
            return marks;
        }
        final Misplaced misplaced = misplacedMark(patterns, body);
        if (misplaced != null) {
            return Text.get(misplaced.messageKey(), misplaced.mark());
        }
        final String undrawn = undrawnMarkup(words.prefix(), patterns, body);
        if (undrawn != null) {
            return Text.get("feedback.tripLayout.markupInTag", undrawn);
        }
        // The caller checked the body with every block kept; a trip with none of them draws this one. Each dropped
        // block leaves its line breaks, so a problem is named on the line the author typed it on.
        final String bare = patterns.mark().matcher(body).find()
                ? HtmlCheck.templateProblem(keepAll(patterns, body, true)) : null;
        if (bare != null) {
            return Text.get("feedback.tripLayout.withoutBlocks", bare);
        }
        final String part = partBlock(patterns, body);
        if (part != null) {
            return part;
        }
        final Matcher property = PROPERTY.matcher(body);
        while (property.find()) {
            if (!words.properties().contains(property.group(1))) {
                return Text.get("feedback.tripLayout.unknownToken", property.group());
            }
        }
        if (body.indexOf(GALLERY_SLOT) != body.lastIndexOf(GALLERY_SLOT)) {
            return Text.get("feedback.tripLayout.oneGallery", GALLERY_SLOT);
        }
        return null;
    }

    /**
     * The first block whose own content is not whole (something opened in it and closed outside, or the other
     * way round), in words, or null. The body is judged with every block kept (the caller) and with every block
     * dropped; a trip has any mix of them, and every mix is whole when each block is whole by itself. The rule
     * refuses more than it must: a block holding an end tag and then a start tag of the same element is whole
     * in every mix and refused all the same, because telling those apart would mean judging every mix. Read from
     * the outermost blocks inwards, each round with the marks of the last taken out. The problem names the line
     * the author typed it on: the content is read again behind the line breaks that stand before it.
     */
    private static String partBlock(final Words patterns, final String body) {
        String out = body;
        for (int round = 0; round < MAX_DEPTH; round++) {
            final Matcher block = patterns.block().matcher(out);
            boolean any = false;
            while (block.find()) {
                any = true;
                if (HtmlCheck.templateProblem(block.group(2)) != null) {
                    return Text.get("feedback.tripLayout.blockAlone", block.group(1),
                            HtmlCheck.problemOnItsLines(out.substring(0, block.start(2)), block.group(2)));
                }
            }
            if (!any) {
                return null;
            }
            out = patterns.block().matcher(out).replaceAll(match -> Matcher.quoteReplacement(match.group(2)));
        }
        return null;
    }

    /**
     * The first word filled with markup (or the gallery slot) that {@link #place} would not draw, because it
     * stands inside a tag or after a {@code <} no {@code >} closes, or null. Said at save, since the page says
     * nothing: "Children < 12 travel free", then the Register link, drew no link. A word inside a closed comment
     * is not one of these.
     */
    private static String undrawnMarkup(final String prefix, final Words patterns, final String body) {
        final List<MatchResult> markup = patterns.value().matcher(body).results()
                .filter(word -> TemplateScript.fillsMarkup(prefix + ":" + word.group(1))).toList();
        if (markup.isEmpty()) {
            return null;
        }
        final MarkupScan.Spans tags = tagSpans(body);
        // A word in a comment that ends (or in a textarea, a style) was put out of the way on purpose: nothing of
        // it was ever going to be drawn, so there is nothing to tell the author. Read in order, as a browser
        // does: counting every opening excused a link after "<!-- <style> -->" that a later style block "held",
        // and so did an opening typed inside a quoted attribute value.
        final MarkupScan.Spans closed = MarkupScan.of(body).hidden();
        return markup.stream().filter(word -> !closed.covers(word.start()) && inATag(body, tags, word.start()))
                .map(MatchResult::group).findFirst().orElse(null);
    }

    /** A value the section fills, or the gallery slot of a section that has a gallery. */
    private static boolean knownValue(final String name, final Vocabulary words) {
        return words.values().contains(name) || (GALLERY.equals(name) && words.blocks().contains(GALLERY));
    }

    private static String marksProblem(final Words patterns, final String body, final Vocabulary words) {
        final Map<String, Integer> open = new HashMap<>();
        final Matcher mark = patterns.mark().matcher(body);
        while (mark.find()) {
            final String name = mark.group(2);
            if (!words.blocks().contains(name)) {
                return Text.get("feedback.tripLayout.unknownBlock", mark.group());
            }
            open.merge(name, "#".equals(mark.group(1)) ? 1 : -1, Integer::sum);
            if (open.get(name) < 0) {
                return Text.get("feedback.tripLayout.unbalanced", name);
            }
        }
        for (final Map.Entry<String, Integer> each : open.entrySet()) {
            if (each.getValue() != 0) {
                return Text.get("feedback.tripLayout.unbalanced", each.getKey());
            }
        }
        if (patterns.mark().matcher(keepAll(patterns, body, false)).find()) {
            return Text.get("feedback.tripLayout.tooDeep");
        }
        return null;
    }

    /**
     * The body with every block kept ({@code dropped} false: what is left of a mark afterwards was nested too deep
     * or crossed), or with every block dropped down to the line breaks it held.
     */
    private static String keepAll(final Words patterns, final String body, final boolean dropped) {
        String out = body;
        for (int round = 0; round < MAX_DEPTH; round++) {
            out = patterns.block().matcher(out).replaceAll(match -> Matcher.quoteReplacement(
                    dropped ? match.group().replaceAll("[^\\n]", "") : match.group(2)));
        }
        return out;
    }

    /** {@link #misplacedMark} as yes or no, remembered per body: a page draws its layout on every view. */
    private static boolean marksPlaced(final String prefix, final Words patterns, final String body) {
        return remembered(PLACED, prefix + ':' + body, key -> marksPlacedOrSaid(patterns, body));
    }

    /** Says once per remembered body that a stored layout is drawn blank: nothing on the page would. */
    private static boolean marksPlacedOrSaid(final Words patterns, final String body) {
        final Misplaced misplaced = misplacedMark(patterns, body);
        if (misplaced != null) {
            // The mark is letters, a colon and braces by its pattern; none of the body's own text is logged.
            log.warn("A stored layout is drawn blank: its block mark {} stands inside a tag, a comment, plain text"
                    + " or another word ({}; a body of {} characters)", misplaced.mark(), misplaced.messageKey(),
                    body.length());
        }
        return misplaced == null;
    }

    /** {@code read} of {@code key}, remembered; a cache that has grown past its limit starts over. */
    private static <V> V remembered(final Map<String, V> cache, final String key, final Function<String, V> read) {
        if (cache.size() > CACHE_LIMIT) {
            cache.clear();
        }
        return cache.computeIfAbsent(key, read);
    }

    /**
     * The words of {@code kept} in ONE pass, so nothing filled in is ever read again as a word: a trip's typed value
     * (its destination, say) holding "{{tone}}" stays that text, and so does a property holding
     * "{{trip:registerLink}}" (a section's Tone is whatever was stored for it, and a layout writes it inside a
     * class attribute). Values and properties go in escaped; a word filled with markup, and the gallery slot of a
     * trip section, is only noted with where it falls in the text so far, for {@link #place} to decide.
     */
    private static Draft draft(final Words patterns, final String kept, final Data data, final boolean slot) {
        final StringBuilder text = new StringBuilder(kept.length());
        final List<Insert> inserts = new ArrayList<>();
        final Matcher word = patterns.filled().matcher(kept);
        while (word.find()) {
            word.appendReplacement(text, "");
            final String name = word.group(1);
            if (name == null) {
                text.append(property(word.group(2), data));
            } else if (slot && GALLERY.equals(name)) {
                inserts.add(new Insert(text.length(), null));
            } else if (data.html().containsKey(name)) {
                inserts.add(new Insert(text.length(), data.html().get(name)));
            } else {
                text.append(value(name, data));
            }
        }
        word.appendTail(text);
        return new Draft(text.toString(), inserts);
    }

    /**
     * Puts a draft's markup in, and cuts it at the gallery slot, wherever that falls BETWEEN tags of the text really
     * drawn; inside a tag the markup, or the slot, is dropped. Markup carries its own quotes: inside a tag its first
     * one ends the attribute it was put in, and what follows is read as attributes (an external trip's address
     * {@code https://x.example/onmouseover=...} as a handler). The save's script check refuses such a word in a
     * tag, but a stored body is not checked again until it is saved again, and that check once read words its own
     * way (the Register link's word behind three opening braces was a word named with a brace to it, and the link
     * to the fill). So the decision is made here as well, on the text the browser gets: its tags are read as that
     * check reads them, from every {@code <}, and anything after a {@code <} no {@code >} has closed counts as
     * inside one. Only the first slot between tags is one; a second draws nothing, as before.
     */
    private static Rendered place(final Draft draft) {
        final String text = draft.text();
        if (draft.inserts().isEmpty()) {
            return new Rendered(text, "", false);
        }
        final MarkupScan.Spans tags = remembered(TAGS, text, TripLayout::tagSpans);
        final StringBuilder out = new StringBuilder(text.length());
        int from = 0;
        int cut = -1;
        for (final Insert insert : draft.inserts()) {
            out.append(text, from, insert.at());
            from = insert.at();
            if (inATag(text, tags, insert.at())) {
                continue;
            }
            if (insert.markup() != null) {
                out.append(insert.markup());
            } else if (cut < 0) {
                cut = out.length();
            }
        }
        out.append(text, from, text.length());
        return cut < 0 ? new Rendered(out.toString(), "", false)
                : new Rendered(out.substring(0, cut), out.substring(cut), true);
    }

    private static MarkupScan.Spans tagSpans(final String text) {
        return MarkupScan.Spans.of(TemplateScript.startTagSpans(text));
    }

    /** Whether something put in before the character at {@code at} would land inside a tag of {@code text}. */
    private static boolean inATag(final String text, final MarkupScan.Spans tags, final int at) {
        return text.lastIndexOf('<', at - 1) > text.lastIndexOf('>', at - 1) || tags.covers(at);
    }

    /**
     * The first block mark that sits where cutting it, or its block, out of the body would change what the rest
     * means, or null. The save's other checks ({@code TemplateScript}, {@code HtmlCheck}) read the body AS TYPED,
     * and {@link #keepBlocks} then removes every mark and every block the trip has nothing for, so each mark must
     * stand where its going leaves the markup and the words around it exactly as they were read:
     * <ul>
     * <li>never inside a tag. {@code <div title="{{#trip:guide}}">{{/trip:guide}}<b data-x=" onmouseover=... ">}
     *     reads as a div and a harmless b; with no guide the block takes the div's closing quote with it, and the
     *     b's attribute text becomes the div's attributes. A tag is read as the script check reads one
     *     ({@link TemplateScript#startTagSpans}), and anything after a {@code <} that no {@code >} has closed counts
     *     too ({@code <{{#trip:guide}} {{/trip:guide}}b onmouseover=...>} is text as typed and a tag once cut);</li>
     * <li>never inside a comment, a CDATA section or an element whose content is text
     *     ({@link MarkupScan#TEXT_ELEMENTS}).
     *     With its opening in one block and its end in another, {@code <!-- >} hid a tag from the structure check
     *     as typed, and the trip with neither block got the tag;</li>
     * <li>never under {@code svg}, {@code math} or {@code select}, and in ordinary text by the in-order reading
     *     too ({@link MarkupScan}). One block opened a select and another closed it: a trip with a guide and no
     *     flyer left the select open over the section after the layout;</li>
     * <li>never inside another word or against a stray brace.
     *     {@code {{trip:{{#trip:register}}{{/trip:register}}registerLink}}} is no word as typed and
     *     {@code {{trip:registerLink}}} once the empty block is gone.</li>
     * </ul>
     * The starters keep every mark between tags, and so did every layout stored in production (scanned 2026-12-27).
     */
    private static Misplaced misplacedMark(final Words patterns, final String body) {
        final List<int[]> marks = patterns.mark().matcher(body).results()
                .map(found -> new int[] {found.start(), found.end()}).toList();
        if (marks.isEmpty()) {
            return null;
        }
        final MarkupScan.Spans tags = tagSpans(body);
        final MarkupScan.Spans hidden = MarkupScan.everyOpening(body);
        final char[] loose = looseBraces(body);
        // Where a loose pair opens and closes, found once: read back from each mark, 6,000 marks took 3 seconds.
        final String looseText = new String(loose);
        final TreeSet<Integer> opens = each("{{", looseText);
        final TreeSet<Integer> closes = each("}}", looseText);
        final List<MarkupScan.Piece> pieces = MarkupScan.of(body).pieces();
        int piece = 0;
        for (final int[] mark : marks) {
            final String written = body.substring(mark[0], mark[1]);
            if (hidden.covers(mark[0])) {
                return new Misplaced("feedback.tripLayout.markInText", written);
            }
            if (inATag(body, tags, mark[0])) {
                return new Misplaced("feedback.tripLayout.markInTag", written);
            }
            if (inAWord(loose, mark, opens, closes)) {
                return new Misplaced("feedback.tripLayout.markInWord", written);
            }
            while (pieces.get(piece).end() <= mark[0]) {
                piece++;
            }
            final MarkupScan.Piece at = pieces.get(piece);
            if (at.kind() != MarkupScan.Kind.TEXT || mark[1] > at.end()) {
                return new Misplaced("feedback.tripLayout.markInTag", written);
            }
            if (at.foreign()) {
                return new Misplaced("feedback.tripLayout.markInForeign", written);
            }
        }
        return null;
    }

    /**
     * The body with every whole word ({@link #WHOLE_WORD}: values, properties, block marks) blanked out, so the
     * only braces left are loose ones: pieces of a word that is not whole as typed.
     */
    private static char[] looseBraces(final String body) {
        final char[] loose = body.toCharArray();
        final Matcher whole = WHOLE_WORD.matcher(body);
        while (whole.find()) {
            Arrays.fill(loose, whole.start(), whole.end(), ' ');
        }
        return loose;
    }

    /**
     * Whether a mark touches a loose brace on either side, or follows a loose opening pair that nothing has closed:
     * either way its going could finish a word that was not there when the body was read.
     */
    private static boolean inAWord(final char[] loose, final int[] mark, final TreeSet<Integer> opens,
            final TreeSet<Integer> closes) {
        if (isBrace(loose, mark[0] - 1) || isBrace(loose, mark[1])) {
            return true;
        }
        final Integer open = opens.floor(mark[0] - 2);
        final Integer close = closes.floor(mark[0] - 2);
        return open != null && (close == null || open > close);
    }

    /** Every place {@code pair} stands in {@code text}, overlapping ones too. */
    private static TreeSet<Integer> each(final String pair, final String text) {
        final TreeSet<Integer> found = new TreeSet<>();
        for (int at = text.indexOf(pair); at >= 0; at = text.indexOf(pair, at + 1)) {
            found.add(at);
        }
        return found;
    }

    private static boolean isBrace(final char[] text, final int at) {
        return at >= 0 && at < text.length && (text[at] == '{' || text[at] == '}');
    }

    private static String keepBlocks(final Words patterns, final String body, final Set<String> blocks) {
        String out = body;
        for (int round = 0; round < MAX_DEPTH && patterns.block().matcher(out).find(); round++) {
            out = patterns.block().matcher(out)
                    .replaceAll(match -> Matcher.quoteReplacement(blockText(match, blocks)));
        }
        return patterns.mark().matcher(out).replaceAll("");
    }

    private static String blockText(final MatchResult match, final Set<String> blocks) {
        return blocks.contains(match.group(1)) ? match.group(2) : "";
    }

    private static String value(final String name, final Data data) {
        final String text = data.text().get(name);
        return text == null ? "" : Html.escape(text);
    }

    private static String property(final String name, final Data data) {
        final String value = data.properties().get(name);
        return value == null ? "" : Html.escape(value);
    }
}

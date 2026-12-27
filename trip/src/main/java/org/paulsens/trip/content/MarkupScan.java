package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * A body read once, in order, into the pieces a browser reads it as: ordinary text, start tags (with each quoted
 * attribute value), end tags, comments, the content of an element whose content is text, a doctype, and
 * {@link Kind#BROKEN}: anything after a {@code <} that is none of those, written whole and well-formed. By the
 * letters alone, with no parse, because the checks that ask ({@link TemplateScript}, {@link TripLayout}) must not
 * depend on one parser's repairs of a body that is cut and filled afterwards.
 *
 * <p>It is strict on purpose. A browser reads {@code a < b}, a tag with a quote in an attribute's name, or two
 * attributes with no space between them, each by a repair of its own, and what a filled value does next to one
 * depends on the repair. Here every such thing is one BROKEN piece, and the script check refuses a body that
 * holds a placeholder and a BROKEN piece: what is left is markup every reader takes the same way.
 *
 * <p>A broken piece ends at the first {@code >} after it (a {@code <} that could start nothing is a piece by
 * itself), which is where a browser's repair ends at the latest only for a tag whose quoted value holds a
 * {@code >}: after a broken piece this reading may be back in ordinary text sooner than a browser is, so it sees
 * the comments and tags a browser sees and possibly more, never fewer.
 *
 * <p>{@link #everyOpening} is the other reading, for a caller that REFUSES on a yes: each opening counted
 * wherever it stands, even inside another stretch or an attribute's value.
 */
final class MarkupScan {

    /** What a piece of the body is. */
    enum Kind {
        /** Ordinary text between constructs: where a browser reads markup. */
        TEXT,
        /** A complete, well-formed start tag. */
        START_TAG,
        /** A complete end tag with nothing but its name. */
        END_TAG,
        /** A comment that ends. */
        COMMENT,
        /** What stands between the start and end tag of an element whose content is text. */
        RAW_TEXT,
        /** A doctype, complete and with no {@code <} inside. */
        DOCTYPE,
        /** Anything else that starts with {@code <}: unfinished, malformed, or a {@code <} that starts nothing. */
        BROKEN
    }

    /**
     * One piece: {@code [start, end)}.
     *
     * @param foreign whether it stands under {@code svg}, {@code math} or {@code select}
     * @param plain false only for RAW_TEXT that holds a {@code <}
     */
    record Piece(Kind kind, int start, int end, boolean foreign, boolean plain) {
    }

    /** Sorted stretches that do not overlap, asked "is this position strictly inside one" in logarithmic time. */
    static final class Spans {
        private final int[] starts;
        private final int[] ends;

        private Spans(final List<int[]> found) {
            final List<int[]> merged = new ArrayList<>();
            for (final int[] span : found) {
                final int[] last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
                if (last != null && span[0] < last[1]) {
                    last[1] = Math.max(last[1], span[1]);
                } else {
                    merged.add(new int[] {span[0], span[1]});
                }
            }
            starts = merged.stream().mapToInt(span -> span[0]).toArray();
            ends = merged.stream().mapToInt(span -> span[1]).toArray();
        }

        /** Stretches given in the order they start; ones that overlap count as one. */
        static Spans of(final List<int[]> inOrder) {
            return new Spans(inOrder);
        }

        /** Whether {@code at} is after a stretch's first character and before its end. */
        boolean covers(final int at) {
            int low = 0;
            int high = starts.length - 1;
            while (low <= high) {
                final int middle = (low + high) >>> 1;
                if (starts[middle] < at) {
                    low = middle + 1;
                } else {
                    high = middle - 1;
                }
            }
            return high >= 0 && at < ends[high];
        }
    }

    /** Content a browser reads as plain text, so a tag typed inside is no tag. */
    static final List<String> TEXT_ELEMENTS = List.of("textarea", "title", "style", "script", "xmp", "iframe",
            "noembed", "noframes", "noscript", "plaintext");
    /**
     * Content read by other rules than a page's: inside {@code svg} and {@code math} a {@code style} element's
     * content is markup, not CSS, and a {@code select} drops and keeps tags by a list of its own.
     */
    static final Set<String> FOREIGN_ELEMENTS = Set.of("svg", "math", "select");
    /** The two whose start tag a browser lets close itself ({@code <svg/>}); {@code <select/>} stays open. */
    private static final Set<String> SELF_CLOSING = Set.of("svg", "math");

    private static final int MALFORMED = -1;
    private static final int UNCLOSED = -2;
    private static final String SPACES = " \t\n\f\r";
    private static final String NOT_IN_A_NAME = SPACES + "\"'<>/=`";
    private static final String NOT_IN_A_BARE_VALUE = SPACES + "\"'<>`";
    private static final Pattern EVERY_OPENING = Pattern.compile(
            "<!--|<!\\[CDATA\\[|<(" + String.join("|", TEXT_ELEMENTS) + ")(?![A-Za-z0-9-])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern END_TAG = Pattern.compile("</([A-Za-z]++)");
    private static final Pattern COMMENT_END = Pattern.compile("-->");
    private static final Pattern CDATA_END = Pattern.compile("]]>");

    private final String body;
    private final List<Piece> pieces = new ArrayList<>();
    private final List<int[]> values = new ArrayList<>();
    private final List<String> open = new ArrayList<>();
    /**
     * Where the next {@code -->} and the next {@code --!>} are, each looked up again only once the reading has
     * passed it (-2 not looked up yet, -1 none left): 40,000 comments that each end the other way took 6 seconds
     * when one of the two was searched for afresh at every comment.
     */
    private int dashEnd = -2;
    private int bangEnd = -2;
    private int textFrom;

    private MarkupScan(final String body) {
        this.body = body;
    }

    /** The body read in order. Its pieces cover it from first character to last, none of them empty. */
    static MarkupScan of(final String body) {
        final MarkupScan scan = new MarkupScan(body == null ? "" : body);
        scan.read();
        return scan;
    }

    List<Piece> pieces() {
        return pieces;
    }

    /** Every quoted attribute value of a well-formed start tag, without its quotes, in order. */
    List<int[]> values() {
        return values;
    }

    /** Whether any piece is {@link Kind#BROKEN}. */
    boolean broken() {
        return pieces.stream().anyMatch(piece -> piece.kind() == Kind.BROKEN);
    }

    /** The comments and text-only contents that end: where what is typed was put out of a browser's way. */
    Spans hidden() {
        return Spans.of(pieces.stream().filter(piece -> piece.kind() == Kind.COMMENT || piece.kind() == Kind.RAW_TEXT)
                .map(piece -> new int[] {piece.start() - 1, piece.end()}).toList());
    }

    private void read() {
        int at = 0;
        while (at < body.length()) {
            final int less = body.indexOf('<', at);
            if (less < 0) {
                break;
            }
            at = construct(less);
        }
        text(body.length());
    }

    /** Reads what the {@code <} at {@code less} starts, and answers where the reading goes on. */
    private int construct(final int less) {
        final char next = less + 1 < body.length() ? body.charAt(less + 1) : ' ';
        if (isLetter(next)) {
            return startTag(less);
        }
        if (next == '/' && less + 2 < body.length() && isLetter(body.charAt(less + 2))) {
            return endTag(less);
        }
        if (body.startsWith("<!--", less)) {
            return comment(less);
        }
        if ("<!doctype".equals(lower(body.substring(less, Math.min(body.length(), less + 9))))) {
            return doctype(less);
        }
        // "</>", "<!x", "<?x": a browser reads each to the next ">" as a comment of its own making.
        return next == '/' || next == '!' || next == '?' ? broken(less, afterNext('>', less))
                : broken(less, less + 1);
    }

    /**
     * {@code text} with its ASCII capitals lowered and every other character as it is: how a browser compares an
     * element's or attribute's name. Java's own folding takes a dotless i for an i and a long s for an s, so
     * {@code </t&#305;tle>} ended a title here that a browser reads straight through.
     */
    static String lower(final String text) {
        final char[] chars = text.toCharArray();
        for (int at = 0; at < chars.length; at++) {
            if (chars[at] >= 'A' && chars[at] <= 'Z') {
                chars[at] += 'a' - 'A';
            }
        }
        return new String(chars);
    }

    private static boolean isLetter(final char ch) {
        return ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z';
    }

    private void text(final int to) {
        if (to > textFrom) {
            pieces.add(new Piece(Kind.TEXT, textFrom, to, !open.isEmpty(), true));
        }
    }

    private int piece(final Kind kind, final int from, final int to) {
        text(from);
        pieces.add(new Piece(kind, from, to, !open.isEmpty(), true));
        textFrom = to;
        return to;
    }

    private int broken(final int from, final int to) {
        return piece(Kind.BROKEN, from, to);
    }

    /** The position after the next {@code ch} from {@code from}, or the end of the body. */
    private int afterNext(final char ch, final int from) {
        final int found = body.indexOf(ch, from);
        return found < 0 ? body.length() : found + 1;
    }

    private int comment(final int less) {
        // "<!-->" and "<!--->" are whole comments: that end may start inside the opening. The other end may
        // not: "<!--!>" is a comment still open, and read as closed it put what follows in ordinary text.
        if (dashEnd != -1 && dashEnd < less + 2) {
            dashEnd = body.indexOf("-->", less + 2);
        }
        final int dashes = dashEnd;
        if (bangEnd != -1 && bangEnd < less + 4) {
            bangEnd = body.indexOf("--!>", less + 4);
        }
        final int bang = bangEnd < 0 ? Integer.MAX_VALUE : bangEnd + 4;
        final int end = Math.min(dashes < 0 ? Integer.MAX_VALUE : dashes + 3, bang);
        return end == Integer.MAX_VALUE ? broken(less, body.length()) : piece(Kind.COMMENT, less, end);
    }

    private int doctype(final int less) {
        final int end = body.indexOf('>', less);
        final int inner = body.indexOf('<', less + 1);
        return end < 0 || inner >= 0 && inner < end ? broken(less, afterNext('>', less))
                : piece(Kind.DOCTYPE, less, end + 1);
    }

    private int endTag(final int less) {
        final int nameEnd = nameEnd(less + 2);
        final int close = afterSpaces(nameEnd);
        if (close >= body.length() || body.charAt(close) != '>') {
            return broken(less, afterNext('>', less));
        }
        final int end = piece(Kind.END_TAG, less, close + 1);
        // Only the innermost one: a stray end tag leaves the reading under svg, the side that refuses more.
        if (!open.isEmpty() && open.get(open.size() - 1).equals(lower(body.substring(less + 2, nameEnd)))) {
            open.remove(open.size() - 1);
        }
        return end;
    }

    private int nameEnd(final int from) {
        int at = from;
        while (at < body.length() && NOT_IN_A_NAME.indexOf(body.charAt(at)) < 0) {
            at++;
        }
        return at;
    }

    private int afterSpaces(final int from) {
        int at = from;
        while (at < body.length() && SPACES.indexOf(body.charAt(at)) >= 0) {
            at++;
        }
        return at;
    }

    /**
     * A start tag as it must be written to count: a name, then attributes each after a space, a value quoted
     * whole or bare with no quote, {@code <} or backtick in it, and {@code >} or {@code />} at the end.
     */
    private int startTag(final int less) {
        final int nameEnd = nameEnd(less + 1);
        final List<int[]> quoted = new ArrayList<>();
        int at = nameEnd;
        while (true) {
            final int next = afterSpaces(at);
            if (next >= body.length()) {
                return broken(less, body.length());
            }
            final char ch = body.charAt(next);
            if (ch == '>' || ch == '/' && next + 1 < body.length() && body.charAt(next + 1) == '>') {
                return started(less, nameEnd, next + (ch == '>' ? 1 : 2), ch == '/', quoted);
            }
            final int after = next == at ? MALFORMED : attribute(next, quoted);
            if (after < 0) {
                // A quote nothing closes takes the rest of the body with it, in a browser too.
                return broken(less, after == UNCLOSED ? body.length() : afterNext('>', less));
            }
            at = after;
        }
    }

    /**
     * Reads one attribute from its name, notes a quoted value, and answers where it ends, or {@link #MALFORMED},
     * or {@link #UNCLOSED} for a quoted value the body never closes.
     */
    private int attribute(final int from, final List<int[]> quoted) {
        final int nameEnd = nameEnd(from);
        if (nameEnd == from) {
            return MALFORMED;
        }
        final int equals = afterSpaces(nameEnd);
        if (equals >= body.length() || body.charAt(equals) != '=') {
            return nameEnd;
        }
        final int value = afterSpaces(equals + 1);
        if (value >= body.length()) {
            return UNCLOSED;
        }
        final char first = body.charAt(value);
        if (first == '"' || first == '\'') {
            final int close = body.indexOf(first, value + 1);
            if (close >= 0) {
                quoted.add(new int[] {value + 1, close});
            }
            return close < 0 ? UNCLOSED : close + 1;
        }
        int end = value;
        while (end < body.length() && NOT_IN_A_BARE_VALUE.indexOf(body.charAt(end)) < 0) {
            end++;
        }
        return end == value ? MALFORMED : end;
    }

    private int started(final int less, final int nameEnd, final int end, final boolean selfClosed,
            final List<int[]> quoted) {
        final String name = lower(body.substring(less + 1, nameEnd));
        piece(Kind.START_TAG, less, end);
        values.addAll(quoted);
        if (FOREIGN_ELEMENTS.contains(name) && !(selfClosed && SELF_CLOSING.contains(name))) {
            open.add(name);
        }
        return TEXT_ELEMENTS.contains(name) ? rawText(name, end) : end;
    }

    /** The content of a text-only element: to the first end tag of its name, which must then be written whole. */
    private int rawText(final String name, final int from) {
        // A plaintext element has no end tag at all: the rest of the page is its content.
        int end = "plaintext".equals(name) ? -1 : body.indexOf("</", from);
        while (end >= 0 && !endsRawText(name, end)) {
            end = body.indexOf("</", end + 2);
        }
        if (end < 0) {
            // Never ended: the page after the body would be its content. With nothing after it, the tag itself
            // is the broken piece (no piece is empty).
            final Piece tag = pieces.remove(pieces.size() - 1);
            return broken(tag.start(), body.length());
        }
        if (end > from) {
            final int less = body.indexOf('<', from);
            pieces.add(new Piece(Kind.RAW_TEXT, from, end, !open.isEmpty(), less < 0 || less >= end));
            textFrom = end;
        }
        return endTag(end);
    }

    private boolean endsRawText(final String name, final int at) {
        final int after = at + 2 + name.length();
        return after <= body.length() && name.equals(lower(body.substring(at + 2, after)))
                && (after == body.length() || (SPACES + "/>").indexOf(body.charAt(after)) >= 0);
    }

    /**
     * Every stretch a browser may read as plain text, each opening counted wherever it stands: a comment, a CDATA
     * section, or a text-only element, from its opening to its first end, or with no end
     * ({@link Integer#MAX_VALUE}) when the body never ends it. More than any browser finds, so the reading for a
     * caller that refuses on a yes. Each kind's ends are read once: a body may open thousands.
     */
    static Spans everyOpening(final String body) {
        final Map<String, TreeSet<Integer>> tags = new HashMap<>();
        END_TAG.matcher(body).results().forEach(end -> tags
                .computeIfAbsent(lower(end.group(1)), name -> new TreeSet<>()).add(end.start()));
        final TreeSet<Integer> comments = starts(COMMENT_END, body);
        final TreeSet<Integer> sections = starts(CDATA_END, body);
        return Spans.of(EVERY_OPENING.matcher(body).results()
                .map(opening -> new int[] {opening.start(), endOf(body, opening, comments, sections, tags)})
                .toList());
    }

    private static TreeSet<Integer> starts(final Pattern pattern, final String body) {
        final TreeSet<Integer> found = new TreeSet<>();
        pattern.matcher(body).results().forEach(hit -> found.add(hit.start()));
        return found;
    }

    private static int endOf(final String body, final MatchResult opening, final TreeSet<Integer> comments,
            final TreeSet<Integer> sections, final Map<String, TreeSet<Integer>> tags) {
        final String element = opening.group(1);
        if (element != null) {
            return first(tags.get(lower(element)), opening.end(), 0);
        }
        return body.startsWith("<!--", opening.start()) ? first(comments, opening.start() + 2, 3)
                : first(sections, opening.end(), 3);
    }

    private static int first(final TreeSet<Integer> ends, final int from, final int length) {
        final Integer end = ends == null ? null : ends.ceiling(from);
        return end == null ? Integer.MAX_VALUE : end + length;
    }
}

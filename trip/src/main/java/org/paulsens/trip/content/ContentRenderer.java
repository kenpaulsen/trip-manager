package org.paulsens.trip.content;

import java.net.URI;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.util.Html;

/**
 * Substitutes a {@link ContentInstance}'s values into its {@link ContentTemplate}'s body.
 *
 * <p>Tokens are written <code>{{name}}</code> -- a syntax that survives WYSIWYG round trips and cannot
 * collide with EL ({@code #{}}) or JSF markup. Escaping is decided by the placeholder's declared type, which
 * is the security model: the rendered string is emitted with {@code escape="false"}, so everything except
 * {@link Placeholder.Type#RICH_TEXT} must be neutralized here. TEXT is HTML-escaped; image and video URLs
 * must parse as http(s) or render empty, a link URL may also be site-relative or a fragment
 * ({@link #requireLinkUrl}), and all are attribute-escaped; RICH_TEXT, and a title that carries markup, go
 * through the allowlist cleaner ({@link PageHtml}, medjugorje#158) here as well as when they are saved, so a row
 * that reached storage some other way (a script, a restore, a row older than the cleaner) is still clean on the
 * page. The template BODY is written as stored: see docs/content-templates.md, "Typed HTML and the allowlist".
 *
 * <p>A token with no matching declared placeholder, or a missing value, renders as the empty string: a
 * public page must never leak a literal <code>{{token}}</code>.
 */
public final class ContentRenderer {

    private static final Pattern TOKEN = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_.-]+)\\s*}}");
    /**
     * A CONTAINER body's own vocabulary, deliberately separate from {@link #TOKEN}: {@code {{child}}} marks
     * where the child renders and {@code {{child:prop}}} reads one of its properties. Keeping it out of
     * TOKEN means a STANDARD template can never accidentally declare a placeholder named "child", and
     * "Detect from body" never offers one.
     */
    private static final Pattern CHILD_TOKEN =
            Pattern.compile("\\{\\{\\s*child(?::([A-Za-z0-9_-]+))?\\s*}}");
    /**
     * A CONTAINER body's slot for the container instance's OWN title, so a band can place its heading inside
     * its own markup (centered, above a grid) instead of receiving it as a separate block above the band.
     * Like {@link #CHILD_TOKEN}, the ':' keeps it out of the STANDARD vocabulary.
     */
    private static final Pattern CONTAINER_TITLE_TOKEN = Pattern.compile("\\{\\{\\s*container:title\\s*}}");
    /** Delimits the repeated region, so the body can also carry a wrapper emitted once around the list. */
    private static final Pattern CHILDREN_REGION =
            Pattern.compile("\\{\\{\\s*children:(start|end)\\s*}}");
    /**
     * Everything one fragment of a CONTAINER body may read, as ONE pattern for ONE pass: {@code {{child}}} and
     * {@code {{child:prop}}} (group 1, the property), {@code {{container:title}}} (group 2) and a field the
     * template declares, {@code {{name}}} (group 3). One pass because what a pass writes is data: a child's title
     * or a field's value that spells a token must never be read as one, and two passes, in either order, read
     * what the first one wrote.
     */
    private static final Pattern CONTAINER_TOKEN = Pattern.compile(
            "\\{\\{\\s*(?:child(?::([A-Za-z0-9_-]+))?|(container:title)|([A-Za-z0-9_.-]+))\\s*}}");
    /** The one name a CONTAINER's field may not take: {@code {{child}}} is where its body puts each item. */
    public static final String CHILD_SLOT_NAME = "child";
    private static final String START = "start";
    private static final String END = "end";
    /** YouTube watch/short/shorts forms whose video id should be rewritten to the embed URL. */
    private static final Pattern YOUTUBE = Pattern.compile(
            "^https?://(?:www\\.|m\\.)?(?:youtube\\.com/(?:watch\\?(?:.*&)?v=|shorts/|embed/)|youtu\\.be/)"
                    + "([A-Za-z0-9_-]{5,20}).*$");

    private ContentRenderer() {
    }

    /** The distinct token names appearing in a body, in first-appearance order -- for "detect from body". */
    public static Set<String> tokenNames(final String body) {
        final LinkedHashSet<String> names = new LinkedHashSet<>();
        if (body != null) {
            final Matcher matcher = TOKEN.matcher(body);
            while (matcher.find()) {
                names.add(matcher.group(1));
            }
        }
        return names;
    }

    /**
     * {@link #tokenNames} for a CONTAINER body: the fields it reads, which never include its own word for
     * where an item goes. Every other word of a container's vocabulary carries a ':' and is no token at all.
     */
    public static Set<String> containerTokenNames(final String body) {
        final Set<String> names = tokenNames(body);
        names.remove(CHILD_SLOT_NAME);
        return names;
    }

    /** @return the template body with every token replaced by its typed, escaped value. */
    public static String render(final ContentTemplate template, final ContentInstance instance) {
        return render(template, instance, UnaryOperator.identity());
    }

    /**
     * {@link #render(ContentTemplate, ContentInstance)}, with every LINK value ({@link Placeholder.Type#URL}) first
     * passed through {@code linkTarget}: the page's chance to point a stored link at where it leads NOW (a trip's
     * Register link, {@code TripPageCommands.contentLink}). What it answers is screened like any stored link.
     */
    public static String render(final ContentTemplate template, final ContentInstance instance,
            final UnaryOperator<String> linkTarget) {
        if (template == null || template.getBody() == null || instance == null) {
            return "";
        }
        final Map<String, String> values = instance.getValues();
        final Matcher matcher = TOKEN.matcher(template.getBody());
        final StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            final String name = matcher.group(1);
            final Placeholder declared = template.getPlaceholders().stream()
                    .filter(ph -> ph.getName().equals(name))
                    .findFirst()
                    .orElse(null);
            matcher.appendReplacement(out,
                    Matcher.quoteReplacement(renderValue(declared, values.get(name), linkTarget)));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String renderValue(final Placeholder declared, final String raw,
            final UnaryOperator<String> linkTarget) {
        if (declared == null || raw == null || raw.isBlank()) {
            return "";
        }
        // A length may be written inside a style attribute (the spacer, the banner picture's width), where escaping
        // alone would still let a typed "1px;position:fixed" restyle the page: anything but a length renders "".
        if (Placeholder.FORMAT_CSS_LENGTH.equals(declared.getFormat())) {
            return Placeholder.isLength(raw) ? raw.trim() : "";
        }
        return switch (declared.getType()) {
            case TEXT, CHOICE, MULTI_CHOICE, PERSON, ORDER -> Html.escape(raw);
            case RICH_TEXT -> PageHtml.clean(raw);
            case IMAGE_URL -> Html.escape(requireHttpUrl(raw));
            case URL -> Html.escape(requireLinkUrl(linkTarget.apply(raw)));
            case VIDEO_URL -> Html.escape(normalizeVideoUrl(raw));
        };
    }

    /**
     * Whether a container body places its own title itself. When it does, the page must not ALSO write
     * the title above the body ({@code ContentCommands.renderTitle} answers "" for such a container), or
     * every band would carry its heading twice.
     */
    public static boolean hasContainerTitleSlot(final String body) {
        return body != null && CONTAINER_TITLE_TOKEN.matcher(body).find();
    }

    /**
     * A CONTAINER's own fields as the page writes them: each declared placeholder's value typed, escaped and
     * cleaned exactly as a STANDARD body's is ({@link #renderValue}), a blank one as "". Rendered once per
     * container and handed to every fragment, so a rich-text field is cleaned once however many items the
     * container holds.
     */
    public static Map<String, String> containerValues(final ContentTemplate template,
            final ContentInstance container, final UnaryOperator<String> linkTarget) {
        if (template == null || container == null) {
            return Map.of();
        }
        final Map<String, String> rendered = new HashMap<>();
        for (final Placeholder declared : template.getPlaceholders()) {
            rendered.put(declared.getName(),
                    renderValue(declared, container.getValues().get(declared.getName()), linkTarget));
        }
        return rendered;
    }

    /** {@link #fillContainerTokens(String, ContentInstance, Map)} for a container that has no fields. */
    public static String fillContainerTokens(final String part, final ContentInstance container) {
        return fillContainerTokens(part, container, Map.of());
    }

    /**
     * Fills the once-around wrapper of a container's body: {@code {{container:title}}} with the container
     * instance's title (plain text escaped, markup cleaned, the same WYSIWYG/raw escape hatch
     * {@link #renderContainerTitle} honors, validated at save; blank as "", so an untitled band's heading
     * element is empty and its stylesheet hides it) and each {@code {{name}}} with the container's own field
     * ({@link #containerValues}; a name the template does not declare as "", like a STANDARD body's). The
     * wrapper has no child: a {@code {{child:...}}} written there draws nothing.
     */
    public static String fillContainerTokens(final String part, final ContentInstance container,
            final Map<String, String> values) {
        return fillFragment(part, container, values, null);
    }

    /** The child a row is written around; a wrapper passes none. */
    private record RowChild(ContentInstance child, boolean rendersOwnHeading, int index) {
    }

    private static String fillFragment(final String part, final ContentInstance container,
            final Map<String, String> values, final RowChild around) {
        if (part == null || part.isEmpty()) {
            return "";
        }
        final Matcher token = CONTAINER_TOKEN.matcher(part);
        final StringBuilder out = new StringBuilder();
        while (token.find()) {
            token.appendReplacement(out, Matcher.quoteReplacement(containerToken(token, container, values, around)));
        }
        token.appendTail(out);
        return out.toString();
    }

    private static String containerToken(final Matcher token, final ContentInstance container,
            final Map<String, String> values, final RowChild around) {
        if (token.group(2) != null) {
            return titleText(container == null ? null : container.getTitle());
        }
        if (token.group(3) != null) {
            return values.getOrDefault(token.group(3), "");
        }
        // A child's property, or a bare slot left in a fragment (a second one in the row, any in the wrapper).
        return around == null ? ""
                : childProperty(token.group(1), around.child(), around.rendersOwnHeading(), around.index());
    }

    /** The title as text for a band's own heading element: escaped, or cleaned when it carries markup. */
    static String titleText(final String title) {
        if (title == null || title.isBlank()) {
            return "";
        }
        return PageHtml.titleHasMarkup(title) ? PageHtml.clean(title) : Html.escape(title.trim());
    }

    /**
     * A container instance's on-page title. Plain text gets the site's default heading treatment; a title
     * containing markup renders as typed, cleaned (the WYSIWYG/raw escape hatch). Blank renders
     * nothing -- an untitled container is legal.
     */
    public static String renderContainerTitle(final String title) {
        if (title == null || title.isBlank()) {
            return "";
        }
        if (PageHtml.titleHasMarkup(title)) {
            return PageHtml.clean(title);
        }
        return "<h3 class=\"contentTitle\">" + Html.escape(title.trim()) + "</h3>";
    }

    /**
     * The row a container wraps around each of its children when its body says nothing else. It reproduces
     * exactly what the page markup used to hardcode, so seeding it changes no rendered byte.
     */
    public static final String DEFAULT_CHILD_ROW = "<div class=\"contentTitle\">{{child:title}}</div>{{child}}";

    /** The two halves of a container's row for one child: the markup around {@code {{child}}}. */
    public record ChildRow(String before, String after) {
    }

    /**
     * A container body's three parts. {@code beforeAll}/{@code afterAll} are emitted ONCE around the whole
     * child list -- the wrapper a row cannot express ({@code <ul>}, {@code <table>}) -- and {@code row} is
     * repeated per child. A body with no region markers is entirely a row, which is what every container
     * written before they existed is.
     */
    public record ContainerBody(String beforeAll, String row, String afterAll) {
    }

    /**
     * Parses a container body into its once-around wrapper and its per-child row:
     *
     * <pre>
     * &lt;ul&gt;                      &lt;- beforeAll
     * {{children:start}}
     *   &lt;li&gt;{{child}}&lt;/li&gt;      &lt;- row, repeated
     * {{children:end}}
     * &lt;/ul&gt;                     &lt;- afterAll
     * </pre>
     *
     * <p>Anything unusable -- blank, no {@code {{child}}} in the row, a region opened and never closed --
     * degrades to the built-in row with no wrapper. Half a wrapper would emit an unclosed {@code <ul>} into
     * the page, and dropping the children outright is the one failure an editor cannot diagnose.
     */
    public static ContainerBody containerBody(final String body) {
        final ContainerBody parsed = body == null || body.isBlank() ? null : parseContainerBody(body);
        return parsed != null && hasChildSlot(parsed.row())
                ? parsed : new ContainerBody("", DEFAULT_CHILD_ROW, "");
    }

    /**
     * @return the body's three parts exactly as written, or null when its region markers are not a single
     *         well-ordered pair. No markers at all is not malformed: the whole body is then the row.
     */
    private static ContainerBody parseContainerBody(final String body) {
        final Matcher region = CHILDREN_REGION.matcher(body);
        int beforeEnd = -1;
        int rowStart = -1;
        int rowEnd = -1;
        int afterStart = -1;
        int markers = 0;
        while (region.find()) {
            markers++;
            if (START.equals(region.group(1)) && rowStart < 0 && rowEnd < 0) {
                beforeEnd = region.start();
                rowStart = region.end();
            } else if (END.equals(region.group(1)) && rowStart >= 0 && rowEnd < 0) {
                rowEnd = region.start();
                afterStart = region.end();
            } else {
                return null;
            }
        }
        if (markers == 0) {
            return new ContainerBody("", body, "");
        }
        return markers == 2 && rowEnd >= 0
                ? new ContainerBody(body.substring(0, beforeEnd), body.substring(rowStart, rowEnd),
                        body.substring(afterStart))
                : null;
    }

    /**
     * @return why this body cannot be saved as a container's, or null when it is fine. Blank is fine and
     *         means the built-in row.
     */
    public static String containerBodyProblem(final String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        final Matcher region = CHILDREN_REGION.matcher(body);
        int starts = 0;
        int ends = 0;
        boolean endBeforeStart = false;
        while (region.find()) {
            if (START.equals(region.group(1))) {
                starts++;
            } else {
                ends++;
                endBeforeStart = endBeforeStart || starts == 0;
            }
        }
        if (starts > 1 || ends > 1) {
            return Text.get("server.containerBody.childrenOnce");
        }
        if (starts != ends || endBeforeStart) {
            return Text.get("server.containerBody.childrenPair");
        }
        // The RAW row, not containerBody()'s -- that one answers the built-in row for anything unusable,
        // which would report every slotless body as fine.
        final ContainerBody parsed = parseContainerBody(body);
        if (parsed == null || !hasChildSlot(parsed.row())) {
            return Text.get("server.containerBody.childSlotMissing");
        }
        return null;
    }

    /** @return true when the body marks where its children render -- the one thing a container body needs. */
    public static boolean hasChildSlot(final String body) {
        if (body == null) {
            return false;
        }
        final Matcher matcher = CHILD_TOKEN.matcher(body);
        while (matcher.find()) {
            if (matcher.group(1) == null) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@link #renderChildRow(String, ContentInstance, Map, ContentInstance, boolean, int)} for a row that reads
     * nothing of its container (the built-in row, a body that failed to resolve).
     */
    public static ChildRow renderChildRow(final String body, final ContentInstance child,
            final boolean childRendersOwnHeading, final int index) {
        return renderChildRow(body, null, Map.of(), child, childRendersOwnHeading, index);
    }

    /**
     * Splits a container's body at {@code {{child}}} and fills each half, so the page can emit the markup
     * around a child that is itself a JSF component tree (a programmatic fragment, the edit buttons) rather
     * than a string. The row is cut BEFORE anything is filled and each half is filled in one pass
     * ({@link #CONTAINER_TOKEN}): the child's properties, the container's title and the container's own fields.
     *
     * <p>Operates on the ROW part of the body ({@link #containerBody}), which for a body with no region
     * markers is the whole of it.
     *
     * @param values the container's fields as {@link #containerValues} rendered them
     * @param childRendersOwnHeading true for a child that titles itself from live data (a PROGRAMMATIC
     *         one), for which {@code {{child:title}}} is empty -- the instance title would duplicate it.
     */
    public static ChildRow renderChildRow(final String body, final ContentInstance container,
            final Map<String, String> values, final ContentInstance child,
            final boolean childRendersOwnHeading, final int index) {
        final String row = containerBody(body).row();
        final Matcher slot = CHILD_TOKEN.matcher(row);
        int start = row.length();
        int end = row.length();
        while (slot.find()) {
            if (slot.group(1) == null) {
                start = slot.start();
                end = slot.end();
                break;
            }
        }
        final RowChild around = new RowChild(child, childRendersOwnHeading, index);
        return new ChildRow(fillFragment(row.substring(0, start), container, values, around),
                fillFragment(row.substring(end), container, values, around));
    }

    /** Child properties a container may read. All escaped: a container body is markup, values are data. */
    private static String childProperty(final String property, final ContentInstance child,
            final boolean childRendersOwnHeading, final int index) {
        if (property == null || child == null) {
            return "";
        }
        return switch (property) {
            case "title" -> childRendersOwnHeading || child.getTitle() == null
                    ? "" : Html.escape(child.getTitle().trim());
            case "id" -> child.getId() == null ? "" : Html.escape(child.getId());
            case "index" -> String.valueOf(index + 1);
            default -> "";
        };
    }

    /** @return the URL when it parses as absolute http(s), else the empty string. */
    public static String requireHttpUrl(final String raw) {
        try {
            final URI uri = URI.create(raw.trim());
            final String scheme = uri.getScheme();
            if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                return raw.trim();
            }
        } catch (final IllegalArgumentException ignored) {
            // Fall through to empty: an unparseable URL must not reach the page.
        }
        return "";
    }

    /**
     * A LINK target ({@link Placeholder.Type#URL}): an absolute http(s) URL, a site-relative path
     * ({@code /account/createAccount.jsf}) or a page fragment ({@code #benefits}); anything else -- another
     * scheme, a protocol-relative {@code //host} (or its {@code /\host} spelling, which browsers read the
     * same way), a bare word -- renders "". Only links get this latitude: an image or a video source is
     * fetched, and stays absolute http(s) ({@link #requireHttpUrl}).
     */
    public static String requireLinkUrl(final String raw) {
        if (raw == null) {
            return "";
        }
        final String url = raw.trim();
        if (url.isEmpty()) {
            return "";
        }
        if (url.charAt(0) == '#') {
            return url;
        }
        if (url.charAt(0) == '/') {
            final boolean protocolRelative = url.length() > 1 && (url.charAt(1) == '/' || url.charAt(1) == '\\');
            return protocolRelative ? "" : url;
        }
        return requireHttpUrl(url);
    }

    /**
     * Normalizes the YouTube link forms people actually paste ({@code watch?v=}, {@code youtu.be/},
     * {@code /shorts/}, already-{@code /embed/}) to the embeddable URL; any other http(s) URL passes
     * through for non-YouTube players.
     */
    static String normalizeVideoUrl(final String raw) {
        final String url = requireHttpUrl(raw);
        if (url.isEmpty()) {
            return "";
        }
        final Matcher matcher = YOUTUBE.matcher(url);
        return matcher.matches() ? "https://www.youtube.com/embed/" + matcher.group(1) : url;
    }
}

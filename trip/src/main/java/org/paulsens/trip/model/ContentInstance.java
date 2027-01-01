package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.AllArgsConstructor;
import lombok.Data;
import org.paulsens.trip.content.StarterTemplates;

/**
 * A filled-in {@link ContentTemplate} placed in a page section: the Events list, the Introduction, and any
 * future template-driven spot. {@link #templateVersion} pins the template version the values were authored
 * against, so a later template edit cannot silently reshape published content -- the instance keeps
 * rendering its own version until someone re-saves it. An editor may instead choose {@link #stayOnLatest}: the
 * instance then always renders with the template's CURRENT version.
 *
 * <p>Mutable ({@code @Data}) because the content dialog edits it in place. Like {@code ContentTemplate},
 * this is one version; {@code ContentRecord} carries the undo history.
 */
@Data
@AllArgsConstructor
public final class ContentInstance implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /**
     * The order rows of one section are shown in: by position, ties by event date (none last), then id for stability.
     * One constant, because more than the page reads it: where two rows claim one source, the first in this order
     * keeps it ({@code PageTranslateCommands}, {@code migrate.VersionLinkMigration}).
     */
    public static final Comparator<ContentInstance> PAGE_ORDER = Comparator.comparingInt(ContentInstance::getPosition)
            .thenComparing(ContentInstance::getEventDate, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ContentInstance::getId);

    @JsonProperty("id")
    private String id;
    /** The page-section key this renders in, e.g. {@code home.events} or {@code home.intro}. */
    @JsonProperty("section")
    private String section;
    /**
     * The instance's heading. Editor lists always show it; on the page, CONTAINER instances render it as
     * their title (plain text gets the default heading style, markup renders verbatim -- see
     * {@code ContentRenderer.renderContainerTitle}), and hosting markup may show it for other kinds too
     * (the v1 Events section did).
     */
    @JsonProperty("title")
    private String title;
    @JsonProperty("templateId")
    private String templateId;
    @JsonProperty("templateVersion")
    private int templateVersion;
    /** Placeholder name to raw (unrendered) value. */
    @JsonProperty("values")
    private Map<String, String> values;
    /** When set, the instance stops rendering publicly once this moment passes. Null = never expires. */
    @JsonProperty("eventDate")
    private LocalDateTime eventDate;
    /** Display order within the section; lower first. */
    @JsonProperty("position")
    private int position;
    /** The instance's own undo version; assigned by the DAO on save. */
    @JsonProperty("version")
    private int version;
    @JsonProperty("modified")
    private LocalDateTime modified;
    @JsonProperty("modifiedBy")
    private String modifiedBy;
    /**
     * CONTAINER instances only: additional privileges whose holders may add/edit/reorder/delete this
     * container's CHILDREN (e.g. {@code mediaAdmin} on the Documents container) -- holding ANY listed
     * privilege is enough. Null/empty elsewhere and by default. Only a site-wide privilege the build knows
     * names anybody: a stored name that is not one names nobody. Settable only by a site admin --
     * {@code ContentCommands.saveContent} guards the field and silently drops names that are not a known
     * site-wide privilege with a stored row (the dialog's chips flag those red while editing).
     */
    @JsonProperty("editorPrivileges")
    private List<String> editorPrivileges;
    /**
     * CONTAINER instances only: when non-empty, the ONLY template ids this container accepts as children
     * -- a per-container tightening that takes precedence over the container TEMPLATE's own allow-list.
     * Null/empty defers to the template. Settable only by a contentAdmin.
     */
    @JsonProperty("allowedChildTemplateIds")
    private List<String> allowedChildTemplateIds;
    /**
     * The content dialog's "Stay on Latest" choice: the instance renders with its template's CURRENT version,
     * whatever {@link #templateVersion} says, and {@link #templateVersion} only records the version its values
     * were last saved against (a render carries them across IN MEMORY, {@code TemplateValueMigrator}'s rules,
     * and never writes). False, which is also every row written before the choice existed, pins the instance
     * to {@link #templateVersion} as before. Written only when true, so a pinned row's JSON is unchanged.
     */
    @JsonProperty("stayOnLatest")
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    private boolean stayOnLatest;
    /**
     * Whether a trip page's section links (the strip beside its Register button) list this section, as the editor
     * chose it (2026-11-25); null, every row written before the choice and every new one, means the template's
     * default ({@link #isShownInLinks}). Written only when chosen, so an untouched row's JSON is unchanged.
     */
    @JsonProperty("inLinks")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean inLinks;
    /**
     * A language version's link to the row of the page's own version it was copied from (2026-12, automatic
     * translation, {@code docs/i18n.md}): set only by the page-version copy, never by Clone, so a section cloned inside
     * a version starts unlinked. Null on every other row. Written only when set, like the two below.
     */
    @JsonProperty("sourceId")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String sourceId;
    /** What the source row held when this one was made from it ({@code PageTranslation.sourceHash}). */
    @JsonProperty("sourceHash")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String sourceHash;
    /**
     * What this row's own words were when the translation engine wrote them ({@code PageTranslation.wordsHash}):
     * when the row no longer matches it, a person has corrected the translation, and an update asks first.
     */
    @JsonProperty("machineHash")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String machineHash;

    /**
     * The templates whose sections are left out of the section links unless an editor ticks them: a spacer draws
     * nothing to go to, and the trip's pictures and facts are the top of the page already. By template ID: a
     * template of the same programmatic type made under another id defaults in (its editor unticks it), since this
     * model cannot resolve a template's type (docs/conference.md, "showNav").
     */
    private static final Set<String> OUT_OF_LINKS_BY_DEFAULT = Set.of(StarterTemplates.SPACER_ID,
            StarterTemplates.TRIP_PICTURES_ID, StarterTemplates.TRIP_DETAILS_ID);

    private ContentInstance() {
    }

    /** Compatibility constructor for pre-v2 call sites: no editor privileges, no child allow-list, pinned. */
    public ContentInstance(final String id, final String section, final String title, final String templateId,
            final int templateVersion, final Map<String, String> values, final LocalDateTime eventDate,
            final int position, final int version, final LocalDateTime modified, final String modifiedBy) {
        this(id, section, title, templateId, templateVersion, values, eventDate, position, version,
                modified, modifiedBy, null, null, false);
    }

    /** Compatibility constructor for call sites that predate {@link #sourceId}: an unlinked row. */
    public ContentInstance(final String id, final String section, final String title, final String templateId,
            final int templateVersion, final Map<String, String> values, final LocalDateTime eventDate,
            final int position, final int version, final LocalDateTime modified, final String modifiedBy,
            final List<String> editorPrivileges, final List<String> allowedChildTemplateIds,
            final boolean stayOnLatest, final Boolean inLinks) {
        this(id, section, title, templateId, templateVersion, values, eventDate, position, version,
                modified, modifiedBy, editorPrivileges, allowedChildTemplateIds, stayOnLatest, inLinks,
                null, null, null);
    }

    /** Compatibility constructor for call sites that predate {@link #inLinks}: the template's default applies. */
    public ContentInstance(final String id, final String section, final String title, final String templateId,
            final int templateVersion, final Map<String, String> values, final LocalDateTime eventDate,
            final int position, final int version, final LocalDateTime modified, final String modifiedBy,
            final List<String> editorPrivileges, final List<String> allowedChildTemplateIds,
            final boolean stayOnLatest) {
        this(id, section, title, templateId, templateVersion, values, eventDate, position, version,
                modified, modifiedBy, editorPrivileges, allowedChildTemplateIds, stayOnLatest, null);
    }

    /** Compatibility constructor for call sites that predate {@link #stayOnLatest}: a new row is pinned. */
    public ContentInstance(final String id, final String section, final String title, final String templateId,
            final int templateVersion, final Map<String, String> values, final LocalDateTime eventDate,
            final int position, final int version, final LocalDateTime modified, final String modifiedBy,
            final List<String> editorPrivileges, final List<String> allowedChildTemplateIds) {
        this(id, section, title, templateId, templateVersion, values, eventDate, position, version,
                modified, modifiedBy, editorPrivileges, allowedChildTemplateIds, false);
    }

    public Map<String, String> getValues() {
        if (values == null) {
            values = new HashMap<>();
        }
        return values;
    }

    public void setValues(final Map<String, String> values) {
        this.values = new HashMap<>(values);
    }

    /**
     * A LIST view over {@link #values} for MULTI_CHOICE properties: the editor binds a checkbox menu to
     * {@code listValues[name]}, and reads and writes go straight through to the single comma-separated
     * string in {@code values} -- no second field, nothing to keep in sync, and a row's JSON shape is
     * unchanged. Computed on each call (never a field), so nothing extra rides the serialized instance.
     *
     * <p>Values are typed {@code Object}, not {@code List<String>}, because of what the checkbox menu writes:
     * EL reports a map entry's type as {@code Object}, so the select-many component cannot tell a list is
     * wanted and hands back a {@code String[]}. A {@code List}-typed {@code put} then failed its generic cast
     * on every save with a box ticked (2026-10-28, the "Organizations shown" picker); {@code put} now takes
     * whatever arrives and {@link #pickedItems} normalizes it.
     */
    @JsonIgnore
    public Map<String, Object> getListValues() {
        return new ListValuesView();
    }

    /** A select-many submission as a list: an array, a collection, or a stored-form string; anything else = none. */
    public static List<String> pickedItems(final Object picked) {
        if (picked instanceof Object[] array) {
            return pickedItems(Arrays.asList(array));
        }
        if (picked instanceof Collection<?> items) {
            return items.stream().filter(Objects::nonNull).map(String::valueOf).toList();
        }
        if (picked instanceof String stored) {
            return splitList(stored);
        }
        return List.of();
    }

    /** The stored form of a list value split back into its items; null/blank = empty. Tolerates whitespace. */
    public static List<String> splitList(final String stored) {
        if (stored == null || stored.isBlank()) {
            return List.of();
        }
        return Arrays.stream(stored.split("[,\\s]+"))
                .map(String::trim)
                .filter(item -> !item.isEmpty())
                .distinct()
                .toList();
    }

    /** The list form joined back into the stored string (empty list = the value is removed). */
    public static String joinList(final List<String> items) {
        return items == null ? "" : items.stream()
                .filter(item -> item != null && !item.isBlank())
                .map(String::trim)
                .distinct()
                .collect(Collectors.joining(","));
    }

    /**
     * The map view {@link #getListValues()} answers; {@code put} writes through into {@link #values}.
     * Serializable only to satisfy the model-package ratchet -- it is computed per call and never stored.
     */
    private final class ListValuesView extends AbstractMap<String, Object> implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

        @Override
        public List<String> get(final Object key) {
            return key == null ? List.of() : splitList(getValues().get(key.toString()));
        }

        @Override
        public List<String> put(final String key, final Object items) {
            final List<String> before = get(key);
            final String joined = joinList(pickedItems(items));
            if (joined.isEmpty()) {
                getValues().remove(key);
            } else {
                getValues().put(key, joined);
            }
            return before;
        }

        @Override
        public boolean containsKey(final Object key) {
            return key != null && getValues().containsKey(key.toString());
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            final Set<Entry<String, Object>> entries = new LinkedHashSet<>();
            for (final Map.Entry<String, String> entry : getValues().entrySet()) {
                entries.add(Map.entry(entry.getKey(), splitList(entry.getValue())));
            }
            return entries;
        }
    }

    /** Whether this instance should render on public pages right now. */
    @JsonIgnore
    public boolean isVisibleAt(final LocalDateTime now) {
        return eventDate == null || !now.isAfter(eventDate);
    }

    /**
     * Whether the section links list this section: the editor's choice, else in for every template but the ones
     * that draw nothing to go to (a spacer) or are the page's top already (the trip's pictures and facts). The
     * strip also needs a title to name the link ({@code TripPageCommands} / {@code tripPageBody.xhtml}).
     */
    @JsonIgnore
    public boolean isShownInLinks() {
        return inLinks != null ? inLinks : shownByDefault();
    }

    /**
     * The content drawer's "Section links" box. JSF calls this on every submit of the drawer, changed or not, so the
     * template's default is stored as "no choice" (null): only an answer that differs from it is the editor's, and a
     * later change to the defaults still reaches every section nobody chose for.
     */
    @JsonIgnore
    public void setShownInLinks(final boolean shown) {
        inLinks = shown == shownByDefault() ? null : shown;
    }

    private boolean shownByDefault() {
        return templateId == null || !OUT_OF_LINKS_BY_DEFAULT.contains(templateId);
    }

    /** @return a copy safe to hand to the edit dialog without aliasing the cached instance. */
    public ContentInstance copy() {
        return new ContentInstance(id, section, title, templateId, templateVersion,
                new HashMap<>(getValues()), eventDate, position, version, modified, modifiedBy,
                editorPrivileges == null ? null : new ArrayList<>(editorPrivileges),
                allowedChildTemplateIds == null ? null : new ArrayList<>(allowedChildTemplateIds), stayOnLatest,
                inLinks, sourceId, sourceHash, machineHash);
    }
}

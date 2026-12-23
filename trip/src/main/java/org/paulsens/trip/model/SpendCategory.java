package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import org.paulsens.trip.util.Util;

/**
 * One of an organization's spending categories ({@link Organization#getSpendCategories()}): what its budget lines
 * and expense lines are filed under. A line stores the category's {@link #id}, never its name, so renaming a
 * category renames it on every line, and the ids of the categories that were fixed before organizations had
 * their own ({@code TRANSPORTATION}, {@code GENERAL}, ...) are those old names: no stored line was rewritten.
 *
 * <p>A <b>two-part</b> category ({@link #twoPart}) is one whose budget line may be typed as two amounts, the
 * person's share of the trip costs the budget already lists and the costs bought only for them
 * ({@link BudgetLine#getSharedTripCents()}). Each part may name a category of its own ({@link #sharedPartId},
 * {@link #ownPartId}): an expense may then be filed as "Leader : Airfare", and shows that part's accounting code.
 *
 * <p>A category is never deleted, only {@link #hidden}: it leaves the menus while the lines filed under it keep
 * its name and code (owner, 2026-12-23).
 *
 * @param id           stable identity: an old fixed name, or a UUID for a category an admin added
 * @param name         what menus and rows show, exactly as typed (owner, 2026-12-23: never translated)
 * @param code         the optional accounting code, shown under the name on the expense report; null = none
 * @param twoPart      whether a budget line of this category may be typed as two parts
 * @param sharedPartId the category of the shared trip costs part; null = none
 * @param ownPartId    the category of the part bought only for the person; null = none
 * @param hidden       whether the menus leave it out
 */
public record SpendCategory(String id, String name, String code, boolean twoPart, String sharedPartId,
        String ownPartId, boolean hidden) implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    @JsonCreator
    public SpendCategory(
            @JsonProperty("id") final String id,
            @JsonProperty("name") final String name,
            @JsonProperty("code") final String code,
            @JsonProperty("twoPart") final boolean twoPart,
            @JsonProperty("sharedPartId") final String sharedPartId,
            @JsonProperty("ownPartId") final String ownPartId,
            @JsonProperty("hidden") final boolean hidden) {
        this.id = Util.trimToNull(id);
        this.name = Util.trimToNull(name);
        this.code = Util.trimToNull(code);
        this.twoPart = twoPart;
        // Parts belong to a two-part category only: unticking it keeps nothing that could still be offered.
        this.sharedPartId = twoPart ? Util.trimToNull(sharedPartId) : null;
        this.ownPartId = twoPart ? Util.trimToNull(ownPartId) : null;
        this.hidden = hidden;
    }

    /** A plain category: one part, shown in the menus. */
    public static SpendCategory of(final String id, final String name) {
        return new SpendCategory(id, name, null, false, null, null, false);
    }

    /** A two-part category whose parts are filed under {@code sharedPartId} and {@code ownPartId}. */
    public static SpendCategory twoPart(final String id, final String name, final String sharedPartId,
            final String ownPartId) {
        return new SpendCategory(id, name, null, true, sharedPartId, ownPartId, false);
    }
}

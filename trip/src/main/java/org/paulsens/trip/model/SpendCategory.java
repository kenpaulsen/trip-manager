package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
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
 * <p>A <b>Split</b> category ({@link #twoPart}, the stored name from when the pages called it "two parts") is one
 * for a cost the group covers for one person (a leader's expenses, a scholarship). A line filed under it also
 * names a <b>sub-category</b>, any category that is not itself Split ("Leader : Airfare"), and shows that
 * sub-category's accounting code; {@link #ownPartId} is the sub-category a new line starts on (the category its
 * individual costs usually fall under), which each line may change. Its budget line may also be typed as two
 * amounts, the person's share of the trip costs the budget already lists and the costs bought only for them
 * ({@link BudgetLine#getSharedTripCents()}). The shared costs name no category (owner, 2026-12-24): they are
 * recorded by the trip's other lines, so the {@code sharedPartId} of the first release is read and dropped.
 *
 * <p>A category is never deleted, only {@link #hidden}: it leaves the menus while the lines filed under it keep
 * its name and code (owner, 2026-12-23).
 *
 * @param id        stable identity: an old fixed name, or a UUID for a category an admin added
 * @param name      what menus and rows show, exactly as typed (owner, 2026-12-23: never translated)
 * @param code      the optional accounting code, shown under the name on the expense report; null = none
 * @param twoPart   whether the category is Split
 * @param ownPartId the sub-category a new line of a Split category starts on; null = none
 * @param hidden    whether the menus leave it out
 */
@JsonIgnoreProperties({"sharedPartId"})
public record SpendCategory(String id, String name, String code, boolean twoPart, String ownPartId,
        boolean hidden) implements Serializable {
    @Serial
    // Not bumped when the shared part's category went (2026-12-24): a component an old stream still carries is
    // dropped on read, which is what is wanted.
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    @JsonCreator
    public SpendCategory(
            @JsonProperty("id") final String id,
            @JsonProperty("name") final String name,
            @JsonProperty("code") final String code,
            @JsonProperty("twoPart") final boolean twoPart,
            @JsonProperty("ownPartId") final String ownPartId,
            @JsonProperty("hidden") final boolean hidden) {
        this.id = Util.trimToNull(id);
        this.name = Util.trimToNull(name);
        this.code = Util.trimToNull(code);
        this.twoPart = twoPart;
        // A default belongs to a Split category only: unticking it keeps nothing that could still be offered.
        this.ownPartId = twoPart ? Util.trimToNull(ownPartId) : null;
        this.hidden = hidden;
    }

    /** A plain category: not Split, shown in the menus. */
    public static SpendCategory of(final String id, final String name) {
        return new SpendCategory(id, name, null, false, null, false);
    }

    /** A Split category whose lines start on the sub-category {@code ownPartId} (null for none). */
    public static SpendCategory split(final String id, final String name, final String ownPartId) {
        return new SpendCategory(id, name, null, true, ownPartId, false);
    }
}

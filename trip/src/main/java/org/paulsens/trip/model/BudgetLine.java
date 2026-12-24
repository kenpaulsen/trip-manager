package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.util.UUID;
import lombok.Builder;
import lombok.Data;
import org.paulsens.trip.util.Util;

/**
 * One typed line of a {@link TripBudget}: a SHARED whole-group cost filed under one of its organization's
 * {@link SpendCategory} ids, or an
 * INDIVIDUAL per-person amount (optionally per night of the trip). Money is long cents. The constructor
 * normalizes, so the builder, Jackson and {@code new BudgetLine()} all produce a line that obeys the rules:
 * a SHARED line always has a category and is never per night, an INDIVIDUAL line may have a category but never a
 * sub-category, the amount is never negative, and blank text is null.
 *
 * <p><b>A percent line</b> ({@code percentOf} set) takes {@code percentBps} basis points of another line of the
 * same kind (Tips = 10% of Guide). Its {@code amountCents} is DERIVED: {@code pay/BudgetMath.resolvePercents}
 * recomputes it on every save, so the stored amount always matches the line it follows and every reader can
 * keep using {@code amountCents}.
 *
 * <p>{@code offSite} ("paid before the trip") is stored inverted, paid during the trip being the default, so a
 * row written before the flag existed, a builder that never mentions it, and a session-revived object all read
 * as a payment during the trip.
 *
 * <p><b>A split line</b> ({@code sharedTripCents} not null; a typed SHARED line, whose category the organization
 * marks Split, the stored {@code twoPart}, when it is saved)
 * says how much of {@code amountCents} pays for that person's share of costs the budget ALREADY lists in its
 * other lines (the coach, the guide, the lodging). That part is nobody's to pay a second time, so
 * {@link #payableCents} leaves it out, while {@code amountCents} stays the whole amount: the group still has to
 * raise all of it, so the per-person figures keep counting it in full. Null means "not split", which is what
 * every line written before the field existed reads as, and counts in full everywhere.
 */
@Data
public final class BudgetLine implements Serializable {
    @Serial
    // Bumped to 2 (2026-12-23): category went from an enum to a category id, which an old stream cannot fill.
    private static final long serialVersionUID = 2L; // Pinned: SerializationCompatibilityTest says when to bump.
    // Not bumped for categoryPart (2026-12-24): a field an old stream lacks reads as null, which is "none".

    /** 1,000% in basis points: a sanity cap on a percent line, not a business rule. */
    public static final int MAX_PERCENT_BPS = 100_000;

    private String id;
    private BudgetLineKind kind;
    /**
     * A {@link SpendCategory} id of the trip's organization. Never null on a SHARED line; optional on an
     * INDIVIDUAL one (owner, 2026-12-24), where null reads "None".
     */
    private String category;
    /**
     * The sub-category of a SHARED line filed under a Split category ("Leader : Airfare"), a {@link SpendCategory}
     * id; null for none. Kept as chosen, so a later change to the category's default never re-files the line.
     */
    private String categoryPart;
    private String name;
    private long amountCents;
    private boolean perNight;
    private String note;
    private String payee;
    /** The id of the line this one is a percentage of; null for a fixed amount. */
    private String percentOf;
    /** The percentage in basis points (1250 = 12.5%); 0 unless {@code percentOf} is set. */
    private int percentBps;
    /** True when the line is paid BEFORE the trip: it is an Other Payment, not one of the Payees. */
    private boolean offSite;
    /** The part of the amount already in the budget's other lines; null when the line is not split. */
    private Long sharedTripCents;

    @Builder
    @JsonCreator
    public BudgetLine(
            @JsonProperty("id") final String id,
            @JsonProperty("kind") final BudgetLineKind kind,
            @JsonProperty("category") final String category,
            @JsonProperty("categoryPart") final String categoryPart,
            @JsonProperty("name") final String name,
            @JsonProperty("amountCents") final long amountCents,
            @JsonProperty("perNight") final boolean perNight,
            @JsonProperty("note") final String note,
            @JsonProperty("payee") final String payee,
            @JsonProperty("percentOf") final String percentOf,
            @JsonProperty("percentBps") final int percentBps,
            @JsonProperty("offSite") final boolean offSite,
            @JsonProperty("sharedTripCents") final Long sharedTripCents) {
        this.id = (id == null || id.isBlank()) ? UUID.randomUUID().toString() : id;
        this.kind = (kind == null) ? BudgetLineKind.SHARED : kind;
        final String categoryId = Util.trimToNull(category);
        if (this.kind == BudgetLineKind.SHARED) {
            this.category = (categoryId == null) ? SpendCategories.GENERAL : categoryId;
            this.categoryPart = Util.trimToNull(categoryPart);
            this.perNight = false;
        } else {
            this.category = categoryId;
            this.categoryPart = null;
            this.perNight = perNight;
        }
        this.name = Util.trimToNull(name);
        this.amountCents = Math.max(0L, amountCents);
        this.note = Util.trimToNull(note);
        this.payee = Util.trimToNull(payee);
        this.percentOf = Util.trimToNull(percentOf);
        this.percentBps = (this.percentOf == null) ? 0 : Math.min(MAX_PERCENT_BPS, Math.max(0, percentBps));
        this.offSite = offSite;
        this.sharedTripCents = (sharedTripCents != null && canSplit(this.kind, isPercent()))
                ? Long.valueOf(Math.min(this.amountCents, Math.max(0L, sharedTripCents))) : null;
    }

    /**
     * The line's half of the rule for which lines may be entered as two parts: a SHARED line whose amount is typed.
     * Not a percent line: its amount is derived on every save, so a part of it typed once would go stale. The
     * other half, a category its organization marks Split, needs the organization's list, so the budget's
     * dialog and its "Not split" hint ask it there ({@code BudgetCommands}); a line already split keeps its two
     * parts when its category later stops being Split, so unticking a category never rewrites a saved line.
     */
    public static boolean canSplit(final BudgetLineKind kind, final boolean percent) {
        return kind == BudgetLineKind.SHARED && !percent;
    }

    public BudgetLine() {
        this(null, null, null, null, null, 0L, false, null, null, null, 0, false, null);
    }

    /** What the line adds per person for a trip of {@code nights}: per-night lines multiply, the rest do not. */
    @JsonIgnore
    public long totalCents(final int nights) {
        return perNight ? amountCents * Math.max(0, nights) : amountCents;
    }

    @JsonIgnore
    public boolean isShared() {
        return kind == BudgetLineKind.SHARED;
    }

    /** Whether the amount is a percentage of another line rather than typed. */
    @JsonIgnore
    public boolean isPercent() {
        return percentOf != null;
    }

    /** Whether the amount was entered as two parts: shared trip costs and individual costs. */
    @JsonIgnore
    public boolean isSplit() {
        return sharedTripCents != null;
    }

    /**
     * What is actually paid to someone for this line: the whole amount, or for a split line only its individual
     * part, the rest being paid already through the budget's other lines.
     */
    @JsonIgnore
    public long payableCents() {
        return amountCents - ((sharedTripCents == null) ? 0L : sharedTripCents);
    }

    /** Whether the line is paid during the trip (listed with the Payees); the inverse of the stored flag. */
    @JsonIgnore
    public boolean isOnSite() {
        return !offSite;
    }
}

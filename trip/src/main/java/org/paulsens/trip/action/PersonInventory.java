package org.paulsens.trip.action;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.AllArgsConstructor;
import lombok.Value;
import lombok.With;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Person;

/**
 * Everything a removal or a merge would touch, found before anything changes ({@code docs/person-delete.md}):
 * one {@link Finding} per kind of data, with what happens to it, and for a merge the admin's choices. Built per
 * request by {@link PersonRemovalCommands#inventory}; it holds domain values only for the request that asked.
 */
@Value
public class PersonInventory {

    /** What happens to one kind of data. Declaration order is display order. */
    public enum Fate {
        /** A check that refuses until it is fixed. */
        BLOCK,
        /** Moves to the person who stays (a merge). */
        MOVE,
        DELETE,
        /** Kept, with the name and contact details removed. */
        SCRUB,
        /** Kept as a record, shown as "Deleted Account". */
        KEEP;

        public String getKey() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** The five checks that refuse a removal until fixed (owner decision 2026-12-19). */
    public enum Check {
        REGISTERED, PAYMENT, SOLE_MANAGER, SOLE_ADMIN, REACH
    }

    /** How the page groups findings in a merge's Activity step. Declaration order is display order. */
    public enum Group {
        TRIPS("common.trips"),
        MONEY("feedback.personRemoval.group.money"),
        FAMILY("common.family"),
        ORGANIZATIONS("common.organizations"),
        CONVERSATIONS("feedback.personRemoval.group.conversations"),
        CREATED("feedback.personRemoval.group.created"),
        RECORDS("feedback.personRemoval.group.records"),
        ACCOUNT("feedback.personRemoval.group.account"),
        PROFILE("common.profile");

        /** The shared words where the product already has them. */
        private final String labelKey;

        Group(final String labelKey) {
            this.labelKey = labelKey;
        }

        public String getLabel() {
            return Text.get(labelKey);
        }
    }

    /** One option the admin may pick for a finding in a merge. */
    @Value
    public static class Choice {
        /** Stable code the page posts back: {@code move}, {@code drop}, {@code keep}, {@code use}. */
        String code;
        String label;
        /** One line on the consequence, or null. */
        String note;
        Fate fate;
    }

    /** A family member offered as the new manager when the person is a family's only manager. */
    @Value
    public static class MemberOption {
        Person.Id id;
        String name;
        boolean canManage;
        /** Why they cannot manage, or null. */
        String reason;
    }

    /**
     * One thing a merge finding counts: a trip, an organization, a payment. Words for the page only; nothing acts
     * on an item ({@link PersonMergeItems}).
     */
    @Value
    public static class Item {
        /** What it is: the trip's title, the organization's name. */
        String label;
        /** Its dates, amount or place, or null. */
        String note;
        /** What the person who stays has of it, or null when there is nothing to compare. */
        String keeperHas;
        /** What the person going away has of it, or null. */
        String duplicateHas;
        /** Both people have it: the page marks it. */
        boolean both;
    }

    /** One kind of data and what happens to it. */
    @Value
    @AllArgsConstructor
    public static class Finding {
        /** Stable key, unique in the inventory, e.g. {@code REGISTRATION:tripId}. Merge choices are keyed by it. */
        String key;
        Group group;
        int count;
        /** What it is, in the reader's language, e.g. "Registration: Medjugorje, June 2027". */
        String label;
        /** Extra detail (both registered, amounts), or null. */
        String detail;
        /** The fate for a plain removal, or the fate of the default choice in a merge. */
        Fate fate;
        /** The check this finding raises, or null. */
        Check check;
        /** Why it is kept, scrubbed or refused, or null. */
        String why;
        /** A page that fixes a check, or null. */
        String fixUrl;
        String fixLabel;
        /** A merge's choices; empty when the outcome is fixed. */
        List<Choice> choices;
        /** The default choice's code, or null when there are no choices. */
        String defaultChoice;
        /** Both people have this (a registration for the same trip): the admin picks which one stays. */
        boolean conflict;
        /** For {@link Check#SOLE_MANAGER}: the members who could take over. */
        List<MemberOption> members;
        /** What the count is made of, in a merge; empty for a removal, or when the label already says it all. */
        @With
        List<Item> items;

        /** A finding before its items are known. */
        public Finding(final String key, final Group group, final int count, final String label, final String detail,
                final Fate fate, final Check check, final String why, final String fixUrl, final String fixLabel,
                final List<Choice> choices, final String defaultChoice, final boolean conflict,
                final List<MemberOption> members) {
            this(key, group, count, label, detail, fate, check, why, fixUrl, fixLabel, choices, defaultChoice,
                    conflict, members, List.of());
        }

        /** This line as a refusal that only a site admin can settle: the same count and items, and no choices. */
        Finding refusedForReach(final String reason) {
            return new Finding(key, group, count, label, null, Fate.BLOCK, Check.REACH, reason, null, null, List.of(),
                    null, false, List.of(), items);
        }

        /** The choice for {@code code}, or the default; null when this finding has no choices. */
        public Choice choice(final String code) {
            for (final Choice each : choices) {
                if (each.getCode().equals(code)) {
                    return each;
                }
            }
            for (final Choice each : choices) {
                if (each.getCode().equals(defaultChoice)) {
                    return each;
                }
            }
            return null;
        }

        public boolean isBlocking() {
            return fate == Fate.BLOCK;
        }

        /** Whether the items say what each of the two people has, so the page sets them side by side. */
        public boolean isCompared() {
            return items.stream().anyMatch(each -> each.getKeeperHas() != null);
        }

        public boolean isHasChoices() {
            return !choices.isEmpty();
        }
    }

    /** Findings that share a fate, as the drawer and the review list them. */
    @Value
    public static class FateGroup {
        Fate fate;
        String label;
        List<Finding> findings;
        int kinds;
        int total;
    }

    /** One field that differs between the two people, for the merge's Values step. */
    @Value
    public static class FieldDiff {
        /** Stable code the page posts back ({@code first}, {@code cell}, ...). */
        String field;
        String label;
        String keeperValue;
        String duplicateValue;
    }

    /** The person going away (or being removed). */
    Person.Id subjectId;
    /** The person who stays, for a merge; null for a removal. */
    Person.Id keeperId;
    String subjectName;
    String keeperName;
    List<Finding> findings;
    /** The merge's differing fields; empty for a removal. */
    List<FieldDiff> diffs;
    /** Chat messages, photos and comments the person wrote: the removal drawer suggests a merge when non-zero. */
    int chatCount;
    /**
     * In a merge, the duplicate's lodging bills for a bed the keeper could have on an upcoming trip, by the key of the
     * room finding that decides that bed: when the bed is freed, its bill is closed and not re-filed.
     */
    Map<String, String> bedBills;
    /**
     * Whether the one leaving is a record the old trash icon deleted: its row keeps the two names, marked
     * "Deleted (...)", so the group that says what is kept does not promise the name is removed.
     */
    boolean oldRecord;
    /**
     * In a merge, the trips on which the keeper takes a director or facilitator role from the duplicate, as the sheet
     * says they will. The merge asks again whether the caller may pass it on, and that answer is no on any doubt (a
     * lookup that failed once): a role named here that can no longer pass stops the merge instead of being dropped.
     */
    Set<String> roleTrips;

    /**
     * Whether a merge with these choices closes this ledger row of the duplicate's instead of leaving or re-filing it:
     * a bed the keeper is billed for already, or a lodging bill for a bed the merge frees.
     */
    boolean closesBill(final String txId, final PersonRemovalCommands.MergePlan plan) {
        if (finding(PersonRemovalCommands.BILLED_ONCE + txId) != null
                || finding(PersonRemovalCommands.BED_FREED + txId) != null) {
            return true;
        }
        final Finding room = bedBills.containsKey(txId) ? finding(bedBills.get(txId)) : null;
        return room != null && !PersonRemovalCommands.MOVE.equals(plan.codeFor(room));
    }

    /**
     * Whether this line's choice changes what is re-filed: the payments' own, and a bed that decides a bill
     * ({@link #closesBill}). The page works the balances out again when such a choice changes.
     */
    public boolean movesMoney(final Finding finding) {
        return "TRANSACTIONS".equals(finding.getKey()) || bedBills.containsValue(finding.getKey());
    }

    public boolean isMerge() {
        return keeperId != null;
    }

    /** Whether the page shows this line's count: not before a whole sentence, which a merge's sign-in line is. */
    public boolean counted(final Finding finding) {
        return !isMerge() || !"LOGIN".equals(finding.getKey());
    }

    public boolean isBlocked() {
        return findings.stream().anyMatch(Finding::isBlocking);
    }

    public List<Finding> getBlockers() {
        return findings.stream().filter(Finding::isBlocking).toList();
    }

    /** The finding for a key, or null. */
    public Finding finding(final String key) {
        for (final Finding each : findings) {
            if (each.getKey().equals(key)) {
                return each;
            }
        }
        return null;
    }

    /** The findings in one display group, in inventory order. */
    public List<Finding> inGroup(final Group group) {
        return findings.stream().filter(each -> each.getGroup() == group).toList();
    }

    /** The display groups that hold at least one finding. */
    public List<Group> getGroups() {
        final List<Group> out = new ArrayList<>();
        for (final Group group : Group.values()) {
            if (findings.stream().anyMatch(each -> each.getGroup() == group)) {
                out.add(group);
            }
        }
        return out;
    }

    /** The removal drawer's list: findings grouped by fate, blockers first. */
    public List<FateGroup> getFateGroups() {
        final List<FateGroup> out = new ArrayList<>();
        for (final Fate fate : Fate.values()) {
            final List<Finding> matching = findings.stream().filter(each -> each.getFate() == fate).toList();
            if (matching.isEmpty()) {
                continue;
            }
            final int total = matching.stream().mapToInt(Finding::getCount).sum();
            final String fateKey = "feedback.personRemoval.fate."
                    + (oldRecord && fate == Fate.SCRUB ? "scrubOld" : fate.getKey());
            out.add(new FateGroup(fate, Text.get(fateKey), matching, matching.size(), total));
        }
        return out;
    }
}

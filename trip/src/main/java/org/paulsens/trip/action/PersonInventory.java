package org.paulsens.trip.action;

import java.util.ArrayList;
import java.util.List;
import lombok.Value;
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

    /** One kind of data and what happens to it. */
    @Value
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
        /** A private field: the page masks both values until clicked. */
        boolean privateField;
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

    public boolean isMerge() {
        return keeperId != null;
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
        return fateGroups(findings);
    }

    /** Groups findings by fate in display order, labelling a merge's MOVE group with the keeper's name. */
    public List<FateGroup> fateGroups(final List<Finding> list) {
        final List<FateGroup> out = new ArrayList<>();
        for (final Fate fate : Fate.values()) {
            final List<Finding> matching = list.stream().filter(each -> each.getFate() == fate).toList();
            if (matching.isEmpty()) {
                continue;
            }
            final int total = matching.stream().mapToInt(Finding::getCount).sum();
            final String fateKey = "feedback.personRemoval.fate." + fate.getKey();
            final String label = fate == Fate.MOVE && keeperName != null
                    ? Text.get("feedback.personRemoval.fate.moveTo", keeperName)
                    : Text.get(fateKey);
            out.add(new FateGroup(fate, label, matching, matching.size(), total));
        }
        return out;
    }
}

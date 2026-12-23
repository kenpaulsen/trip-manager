package org.paulsens.trip.action;

import jakarta.enterprise.context.RequestScoped;
import jakarta.faces.context.FacesContext;
import jakarta.inject.Named;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.ListFormat;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.paulsens.trip.action.PersonInventory.FateGroup;
import org.paulsens.trip.action.PersonInventory.FieldDiff;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.action.PersonRemovalCommands.BalanceLine;
import org.paulsens.trip.action.PersonRemovalCommands.MergePlan;
import org.paulsens.trip.action.PersonRemovalCommands.Outcome;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.Util;

/**
 * The Manage People page's removal drawer and merge sheet ({@code admin/adminManagePerson.xhtml};
 * {@code docs/person-delete.md}). Request-scoped: an inventory is built at most once per request, from ids the
 * page passes, and nothing survives the request (page-state rule 1). Merge choices and picked values travel as
 * plain request parameters the sheet's form posts: {@code mc_<findingKey>} carries a choice code and
 * {@code mv_<field>=D} takes that field from the duplicate.
 */
@Named("removalPage")
@RequestScoped
public class PersonRemovalPage {

    /** Request parameter prefixes the merge sheet posts. */
    public static final String CHOICE_PREFIX = "mc_";
    public static final String VALUE_PREFIX = "mv_";

    private final Supplier<PersonRemovalCommands> removalSource;
    private final Supplier<Map<String, String>> paramSource;
    private final Map<String, PersonInventory> memo = new HashMap<>();

    public PersonRemovalPage() {
        this(() -> org.paulsens.trip.api.Beans.get(PersonRemovalCommands.class),
                () -> FacesContext.getCurrentInstance().getExternalContext().getRequestParameterMap());
    }

    /** Test seam: no container, no Faces request. */
    PersonRemovalPage(final Supplier<PersonRemovalCommands> removalSource,
            final Supplier<Map<String, String>> paramSource) {
        this.removalSource = removalSource;
        this.paramSource = paramSource;
    }

    private PersonRemovalCommands removal() {
        return removalSource.get();
    }

    private String param(final String name) {
        return Util.trimToNull(paramSource.get().get(name));
    }

    private static Person.Id id(final String value) {
        return value == null || value.isBlank() ? null : Person.Id.from(value.trim());
    }

    // ------------------------------------------------------------------ reads

    /** Whether the signed-in user may remove (or merge away) this person. */
    public boolean canRemove(final String personId) {
        return removal().canRemove(id(personId));
    }

    /** What removing the person would do; null for an unknown id. */
    public PersonInventory removalOf(final String personId) {
        if (personId == null || personId.isBlank()) {
            return null;
        }
        return memo.computeIfAbsent("r:" + personId, key -> removal().inventory(id(personId)));
    }

    /** What merging the duplicate into the keeper would do; null unless both are live, distinct people. */
    public PersonInventory mergeOf(final String duplicateId, final String keeperId) {
        if (duplicateId == null || keeperId == null || duplicateId.isBlank() || keeperId.isBlank()) {
            return null;
        }
        return memo.computeIfAbsent("m:" + duplicateId + ":" + keeperId,
                key -> removal().mergeInventory(id(duplicateId), id(keeperId)));
    }

    /** The choices and values this request posted, read against an inventory's findings and fields. */
    public MergePlan postedPlan(final PersonInventory inventory) {
        final Map<String, String> choices = new HashMap<>();
        final Set<String> take = new HashSet<>();
        if (inventory != null) {
            for (final Finding each : inventory.getFindings()) {
                final String code = param(CHOICE_PREFIX + each.getKey());
                if (code != null && each.isHasChoices()) {
                    choices.put(each.getKey(), code);
                }
            }
            for (final FieldDiff diff : inventory.getDiffs()) {
                if ("D".equals(param(VALUE_PREFIX + diff.getField()))) {
                    take.add(diff.getField());
                }
            }
        }
        return new MergePlan(choices, take);
    }

    /** The posted choice code for a finding, or its default: what the sheet shows as selected. */
    public String chosenCode(final Finding finding) {
        final String posted = param(CHOICE_PREFIX + finding.getKey());
        final PersonInventory.Choice choice = finding.choice(posted);
        return choice == null ? null : choice.getCode();
    }

    /** Whether the posted values take this field from the duplicate. */
    public boolean takesDuplicate(final String field) {
        return "D".equals(param(VALUE_PREFIX + field));
    }

    /**
     * How the Values step shows one differing field of one of the two people ({@code view} is that person's):
     * cell, address and notes follow the person's own knobs, the other private fields the fixed verdict, and
     * names are never withheld. Both columns ask here, so the keeper's and the duplicate's masks cannot drift
     * apart; the private flag comes from the diff, which is where the merge decides which fields are private.
     */
    public PrivacyView.State verdict(final PrivacyView view, final FieldDiff diff) {
        return switch (diff.getField()) {
            case "notes" -> view.getNotes();
            case "cell" -> view.getCell();
            case "address" -> view.getStreet();
            default -> diff.isPrivateField() ? view.getFixed() : PrivacyView.State.SHOW;
        };
    }

    /** The Review step's list: the merge's findings with the posted choices applied, grouped by fate. */
    public List<FateGroup> reviewGroups(final String duplicateId, final String keeperId) {
        final PersonInventory inventory = mergeOf(duplicateId, keeperId);
        if (inventory == null) {
            return List.of();
        }
        return inventory.fateGroups(removal().chosen(inventory, postedPlan(inventory)));
    }

    /** The keeper's balance per organization after the posted money choice. */
    public List<BalanceLine> balances(final String duplicateId, final String keeperId) {
        final PersonInventory inventory = mergeOf(duplicateId, keeperId);
        return inventory == null ? List.of() : removal().balancesAfter(inventory, postedPlan(inventory));
    }

    /** The field labels the posted values take from the duplicate, for the Review summary. */
    public List<String> takenLabels(final String duplicateId, final String keeperId) {
        final PersonInventory inventory = mergeOf(duplicateId, keeperId);
        if (inventory == null) {
            return List.of();
        }
        final Set<String> take = postedPlan(inventory).takeFields();
        return inventory.getDiffs().stream().filter(diff -> take.contains(diff.getField()))
                .map(FieldDiff::getLabel).toList();
    }

    /**
     * The same labels as one phrase in the reader's language ("cell phone and notes"), for the Review summary's
     * one message; blank when nothing is taken. A page cannot join a list in the reader's language itself.
     */
    public String takenText(final String duplicateId, final String keeperId) {
        final List<String> labels = takenLabels(duplicateId, keeperId);
        return labels.isEmpty() ? "" : ListFormat.getInstance(RequestContext.currentLocale(), ListFormat.Type.STANDARD,
                ListFormat.Style.FULL).format(labels);
    }

    // ------------------------------------------------------------------ commands

    /**
     * Removes the person named by {@code removeId}, confirmed by {@code removeChallenge}. On success the page
     * goes to the People list (the person no longer exists); a refusal stays, with its reason.
     */
    public String remove() {
        final Outcome outcome = removal().remove(id(param("removeId")), param("removeChallenge"), actor());
        return finish(outcome, "/admin/people.jsf?faces-redirect=true");
    }

    /**
     * Merges {@code mergeDuplicateId} into {@code mergeKeeperId} with the posted plan, confirmed by
     * {@code mergeChallenge}; on success the page opens the person who stays.
     */
    public String merge() {
        final String duplicateId = param("mergeDuplicateId");
        final String keeperId = param("mergeKeeperId");
        final PersonInventory inventory = mergeOf(duplicateId, keeperId);
        if (inventory == null) {
            PageFeedback.error(org.paulsens.trip.i18n.Text.get("api.shared.noSuchPerson"));
            return null;
        }
        final Outcome outcome = removal().merge(id(duplicateId), id(keeperId), postedPlan(inventory),
                param("mergeChallenge"), actor());
        return finish(outcome, "/admin/adminManagePerson.jsf?id="
                + URLEncoder.encode(keeperId, StandardCharsets.UTF_8) + "&faces-redirect=true");
    }

    /** The sole-manager fix: {@code newManagerId} becomes a manager of {@code removeId}'s family. */
    public void makeManager() {
        final Outcome outcome = removal().makeManager(id(param("removeId")), id(param("newManagerId")), actor());
        // The drawer is drawn again in this same request: an inventory read before the command (its rows decode
        // first) still has the check this just resolved.
        memo.clear();
        if (outcome.isOk()) {
            PageFeedback.info(outcome.getMessage());
        } else {
            PageFeedback.error(outcome.getMessage());
        }
    }

    private static String finish(final Outcome outcome, final String onSuccess) {
        if (!outcome.isOk()) {
            PageFeedback.error(outcome.getMessage());
            return null;
        }
        final FacesContext faces = FacesContext.getCurrentInstance();
        if (faces != null) {
            // The page redirects on success: the message must survive into the next request.
            faces.getExternalContext().getFlash().setKeepMessages(true);
        }
        PageFeedback.info(outcome.getMessage());
        return onSuccess;
    }

    private static AuditActor actor() {
        return AuditActor.current();
    }
}

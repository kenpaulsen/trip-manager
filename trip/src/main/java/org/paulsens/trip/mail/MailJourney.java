package org.paulsens.trip.mail;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.paulsens.trip.action.TemplateCommands;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.util.Util;

/**
 * The templates page's email view, "the journey" (the owner's pick of prototype run 2, 2026-12-16): every email the
 * system sends ({@link MailCatalog}), laid out along a trip, each stop split into what the traveler gets and what the
 * office gets. {@code docs/content-templates.md}, "The email journey".
 *
 * <p>Nothing here decides who may do what: the rows come from {@link TemplateCommands#getTemplatesFor}, the same
 * one-row-per-use-case list the page's table shows, so a card offers exactly the actions its table row would. Built
 * per request from the DAO caches (domain objects never sit in a view), which is why every method takes the page's
 * scope rather than remembering it.
 */
@Named("mailJourney")
@ApplicationScoped
public class MailJourney {
    private static final String MAIL = "MAIL";

    private final TemplateCommands templates;

    public MailJourney() {
        this(new TemplateCommands());
    }

    /** Test seam: the template lookups the cards are built from. */
    public MailJourney(final TemplateCommands templates) {
        this.templates = templates;
    }

    /**
     * One moment along a trip: its stage and the lanes of emails sent then, in the catalog's order. The support
     * lane is listed apart from the office's because a site setting addresses it, not the organization.
     */
    public record Stop(String stage, List<Card> traveler, List<Card> office, List<Card> support) {

        public int travelerCount() {
            return traveler.size();
        }

        public int officeCount() {
            return office.size();
        }

        public int supportCount() {
            return support.size();
        }
    }

    /**
     * One email. {@code template} is the row this scope edits (the organization's copy when it has one), null for
     * an email the code builds or one whose starter is not installed; {@code entry} is null for an email the
     * catalog does not name (one an organization wrote itself).
     */
    public record Card(String key, String name, String when, MailCatalog entry, ContentTemplate template) {

        /** Built by the code: listed so the journey is complete, never edited. */
        public boolean isBuiltIn() {
            return entry != null && !entry.isEditable();
        }

        /** An editable email with no row here: its starter is not installed yet (Install starter templates). */
        public boolean isMissing() {
            return entry != null && entry.isEditable() && template == null;
        }
    }

    /** Every stage that has at least one email, in the journey's order. */
    public List<Stop> stops(final String orgScope) {
        final Map<String, ContentTemplate> rows = rowsByUseCase(orgScope);
        return Arrays.stream(MailCatalog.Stage.values())
                .map(stage -> new Stop(stage.name(), cards(stage, MailCatalog.Lane.TRAVELER, rows),
                        cards(stage, MailCatalog.Lane.OFFICE, rows), cards(stage, MailCatalog.Lane.SUPPORT, rows)))
                .filter(stop -> stop.travelerCount() + stop.officeCount() + stop.supportCount() > 0)
                .toList();
    }

    /** The scope's emails the catalog does not name (an organization's own), by name: never left unreachable. */
    public List<Card> others(final String orgScope) {
        final Set<String> named = Arrays.stream(MailCatalog.values()).map(MailCatalog::templateId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        return rowsByUseCase(orgScope).entrySet().stream()
                .filter(row -> !named.contains(row.getKey()))
                .map(row -> new Card(row.getValue().getId(), row.getValue().getName(),
                        row.getValue().getDescription(), null, row.getValue()))
                .toList();
    }

    /**
     * Who the office lane is: the organization's short name (its abbreviation, else its name) when the page works
     * for one, else the words for every organization's office, since the site-wide page edits the default all of
     * them send.
     */
    public String officeLabel(final String orgScope) {
        final String scope = Util.trimToNull(orgScope);
        final Organization org = (scope == null) ? null : DAO.getInstance()
                .getOrganization(Organization.Id.from(scope), Cached.YES).orElse(null);
        return (org == null) ? Text.get("feedback.mailJourney.everyOffice") : org.getShortName();
    }

    private List<Card> cards(final MailCatalog.Stage stage, final MailCatalog.Lane lane,
            final Map<String, ContentTemplate> rows) {
        return Arrays.stream(MailCatalog.values())
                .filter(entry -> entry.stage() == stage && entry.lane() == lane)
                .map(entry -> new Card(entry.name(), Text.get(entry.nameKey()), Text.get(entry.whenKey()), entry,
                        entry.isEditable() ? rows.get(entry.templateId()) : null))
                .toList();
    }

    /**
     * The scope's MAIL rows keyed by the use case they serve: an organization's copy under the shared id it
     * customizes, so a card finds the row the organization actually sends whichever of the two it is.
     */
    private Map<String, ContentTemplate> rowsByUseCase(final String orgScope) {
        final Map<String, ContentTemplate> rows = new LinkedHashMap<>();
        templates.getTemplatesFor(MAIL, orgScope).forEach(row -> rows.put(useCaseOf(row), row));
        return rows;
    }

    private String useCaseOf(final ContentTemplate row) {
        final ContentTemplate shared = templates.siteDefault(row);
        return (shared == null) ? row.getId() : shared.getId();
    }
}

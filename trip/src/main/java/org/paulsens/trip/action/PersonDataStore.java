package org.paulsens.trip.action;

/**
 * Every DynamoDB table, and what removing a person does to the rows in it that name them
 * ({@code docs/person-delete.md}, "The registry"). {@code PersonDataRegistryTest} fails the build when a DAO
 * declares a table that is not listed here, so a new table cannot ship without someone deciding its fate: that is
 * how the old admin delete fell behind, one table at a time.
 *
 * <p>A table that holds no person's data is listed too, with {@link Fate#NONE} and the reason. The registry
 * catches a new TABLE only; a new person-id FIELD on an existing table is the pre-push checklist's line.
 */
public enum PersonDataStore {

    PEOPLE("people", Fate.SCRUB, "The row is emptied, then soft-deleted; money and audit rows still point at the id."),
    PASS("pass", Fate.DELETE, "The login, through the owner-checked account-deletion removal."),
    AUTH_TOKENS("auth_tokens", Fate.DELETE, "Bearer tokens, revoked with the login."),
    REMEMBER_ME("remember_me", Fate.DELETE, "Legacy remember-me rows, revoked with the login."),
    PASSKEYS("passkeys", Fate.DELETE, "Every passkey of the person."),
    PERSON_DATA("person_data", Fate.DELETE,
            "To-dos, notes, block list and push devices; the person is also taken off others' block lists."),
    ORG_MEMBERS("org_members", Fate.DELETE, "Membership rows; a merge adds the keeper's."),
    ORGANIZATIONS("organizations", Fate.DELETE, "The person's admin seat (adminIds); the sole admin is a check."),
    PRIVS("privs", Fate.DELETE, "Global, every trip's and every organization's grants."),
    FAMILY("family", Fate.DELETE, "Membership and manager seat; a sole manager with members is a check."),
    TRIPS("trips", Fate.DELETE, "Roster, directors and facilitators, on every trip."),
    TRIP_EVENTS("trip_events", Fate.DELETE, "Event participation and the person's private event note."),
    REGISTRATIONS("registrations", Fate.DELETE, "Every registration; one on a trip that has not ended is a check."),
    LODGING_RESERVATIONS("lodging_reservations", Fate.DELETE,
            "The person leaves every room (the reservation stays); an upcoming room is a check."),
    CHAT_MEMBERS("chat_members", Fate.DELETE, "Chat memberships (marked LEFT), drafts, and guest-channel rows."),
    CHAT_MESSAGES("chat_messages", Fate.KEEP,
            "Admin removal keeps the words under \"Deleted Account\"; self-service erases them; a merge re-points."),
    CHAT_REACTIONS("chat_reactions", Fate.KEEP, "Kept with the messages; self-service erases them."),
    MEDIA("media", Fate.KEEP, "Pictures belong to the organization; a merge can credit them to the keeper."),
    TRANSACTIONS("transactions", Fate.KEEP, "Money rows are never destroyed; a merge re-files them."),
    BINDINGS("bindings", Fate.KEEP, "A ledger row's trip links; a merge moves them with the re-filed row."),
    PAYMENTS("payments", Fate.KEEP, "Processor records; a payment still in flight is a check."),
    STORE_ORDERS("store_orders", Fate.KEEP, "Orders are records; a merge can move them to the keeper."),
    WAIVER_ACCEPTANCES("waiver_acceptances", Fate.KEEP, "Signatures are write-once."),
    TRIP_REMINDERS("trip_reminders", Fate.SCRUB, "Send rows lose the name and address; outreach stops go."),
    SCHEDULED_JOBS("scheduled_jobs", Fate.DELETE, "Trip messages still waiting to go to the person are canceled."),
    MAIL_PROBLEMS("mail_problems", Fate.DELETE, "The address's recorded problem, unless someone else uses it."),
    AUDIT("audit", Fate.KEEP, "Append-only history."),
    TRIP_EXPENSE_REPORTS("trip_expense_reports", Fate.KEEP, "Who recorded an expense is history; not itemized."),
    TRIP_BUDGETS("trip_budgets", Fate.KEEP, "Who created a budget is history; not itemized."),
    CONTENT("content", Fate.KEEP, "Who edited a page is history; not itemized."),
    TEMPLATES("templates", Fate.KEEP, "Who edited a template is history; not itemized."),
    ORG_WAIVERS("org_waivers", Fate.KEEP, "Who published a document version is history; not itemized."),
    CHAT_CHANNELS("chat_channels", Fate.KEEP, "Who created a chat is history."),
    CHAT_INVITES("chat_invites", Fate.KEEP, "Who created an invite link is history."),

    AIRPORTS("airports", Fate.NONE, "Reference data."),
    CONFIG("config", Fate.NONE, "Settings."),
    TODO_ITEMS("todo_items", Fate.NONE, "To-do definitions; a person's progress is person_data."),
    PAYMENT_PROCESSORS("payment_processors", Fate.NONE, "An organization's processor configuration."),
    MAIL_ROUTES("mail_routes", Fate.NONE, "Inbound mail routes, per address of an organization."),
    STORE_SETTINGS("store_settings", Fate.NONE, "An organization's store settings."),
    STORE_PRODUCTS("store_products", Fate.NONE, "Catalog rows."),
    LODGING_ACCOMMODATIONS("lodging_accommodations", Fate.NONE, "Hotels."),
    LODGING_OFFERS("lodging_offers", Fate.NONE, "A trip's room options."),
    LODGING_BLOCKS("lodging_blocks", Fate.NONE, "Nights a hotel took its rooms back."),
    LODGING_RATE_PLANS("lodging_rate_plans", Fate.NONE, "A hotel's rate plans.");

    /** What removal does to a table's rows that name the person. */
    public enum Fate {
        DELETE, SCRUB, KEEP,
        /** The table holds no person's data. */
        NONE
    }

    private final String table;
    private final Fate fate;
    private final String reason;

    PersonDataStore(final String table, final Fate fate, final String reason) {
        this.table = table;
        this.fate = fate;
        this.reason = reason;
    }

    public String getTable() {
        return table;
    }

    public Fate getFate() {
        return fate;
    }

    public String getReason() {
        return reason;
    }

    /** The entry for a table name, or null when the table is not registered. */
    public static PersonDataStore forTable(final String table) {
        for (final PersonDataStore store : values()) {
            if (store.table.equals(table)) {
                return store;
            }
        }
        return null;
    }
}

package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.ChatPhotos;
import org.paulsens.trip.action.OrgSet;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheConfig;
import org.paulsens.trip.cache.CacheInvalidation;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.cache.NearCacheClient;
import org.paulsens.trip.cache.NearCacheContext;
import org.paulsens.trip.cache.NoopCacheClient;
import org.paulsens.trip.cache.ValkeyCacheClient;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.mail.MailRoutes;
import org.paulsens.trip.model.Accommodation;
import org.paulsens.trip.model.Airport;
import org.paulsens.trip.model.AuditEvent;
import org.paulsens.trip.model.AuditPage;
import org.paulsens.trip.model.AuditQuery;
import org.paulsens.trip.model.AuthToken;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.Config;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentRecord;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.OrgMember;
import org.paulsens.trip.model.OrgOutreach;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.OutreachStop;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.RatePlan;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.ReservationOffer;
import org.paulsens.trip.model.RoomBlock;
import org.paulsens.trip.model.SettingDef;
import org.paulsens.trip.model.TemplateRecord;
import org.paulsens.trip.model.TodoItem;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripBudget;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.TripExpenseReport;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.model.WaiverAcceptance;
import org.paulsens.trip.model.WaiverDocument;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatDraft;
import org.paulsens.trip.model.chat.ChatInvite;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.chat.ChatPage;
import org.paulsens.trip.model.chat.ChatReaction;
import org.paulsens.trip.model.chat.ChatReactionSummary;
import org.paulsens.trip.model.chat.PhotoChatMeta;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.security.PasswordHasher;
import org.paulsens.trip.security.Pepper;
import org.paulsens.trip.site.DiscoverIndex;
import org.paulsens.trip.site.SiteIndex;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

@Slf4j
public final class DAO {
    @Getter
    private final ObjectMapper mapper;
    private final CacheClient cacheClient;
    /** Kept only for {@link #scanTable}; every other read and write goes through a domain DAO. */
    private final Persistence persistence;
    private final PersonDAO personDao;
    private final FamilyDAO familyDao;
    private final OrganizationDAO orgDao;
    private final AirportDAO airportDao;
    private final MailProblemDAO mailProblemDao;
    private final OrgMemberDAO orgMemberDao;
    private final PaymentProcessorDAO paymentProcessorDao;
    private final LodgingDAO lodgingDao;
    private final BudgetDAO budgetDao;
    private final ExpenseReportDAO expenseDao;
    private final WaiverDAO waiverDao;
    private final StoreDAO storeDao;
    private final ReminderDAO reminderDao;
    private final JobDAO jobDao;
    private final PaymentDAO paymentDao;
    private final MailRouteDAO mailRouteDao;
    private final TripEventDAO tripEventDao;
    private final TripDAO tripDao;
    private final RegistrationDAO regDao;
    private final TransactionDAO txDao;
    private final CredentialsDAO credDao;
    private final AuthTokenDAO authTokenDao;
    private final PasskeyDAO passkeyDao;
    private final TodoDAO todoDao;
    private final PersonDataValueDAO pdvDao;
    private final PrivilegesDAO privDao;
    private final ConfigDAO configDao;
    private final MediaDAO mediaDao;
    private final TemplateDAO templateDao;
    private final ContentDAO contentDao;
    private final AuditDAO auditDao;
    private final BindingDAO bindingDao;
    private final ChatDAO chatDao;
    private final ChatInviteDAO chatInviteDao;

    // This flag is set in the web.xml
    /** The one instance, built under {@code DAO.class} and published before seeding (read by name in tests). */
    private static volatile DAO inst;

    private DAO() {
        this(createTripPersistence(), createCacheClient());
    }

    private DAO(final Persistence persistence, final CacheClient cacheClient) {
        this.mapper = createObjectMapper();
        this.cacheClient = cacheClient;
        this.persistence = persistence;
        this.personDao = new PersonDAO(mapper, persistence, cacheClient);
        this.familyDao = new FamilyDAO(mapper, persistence, cacheClient);
        this.orgDao = new OrganizationDAO(mapper, persistence, cacheClient);
        this.airportDao = new AirportDAO(mapper, persistence, cacheClient);
        this.mailProblemDao = new MailProblemDAO(mapper, persistence, cacheClient);
        this.orgMemberDao = new OrgMemberDAO(mapper, persistence, cacheClient);
        this.paymentProcessorDao = new PaymentProcessorDAO(mapper, persistence, cacheClient);
        this.lodgingDao = new LodgingDAO(mapper, persistence, cacheClient);
        this.budgetDao = new BudgetDAO(mapper, persistence, cacheClient);
        this.expenseDao = new ExpenseReportDAO(mapper, persistence, cacheClient);
        this.waiverDao = new WaiverDAO(mapper, persistence, cacheClient);
        this.storeDao = new StoreDAO(mapper, persistence, cacheClient);
        // The cache is told one thing only, "this trip has nothing to send" (ReminderDAO.getPlanToSend): the plan
        // decides whether mail may go out and a send claim must never be a cache entry.
        this.reminderDao = new ReminderDAO(mapper, persistence, cacheClient);
        // No cacheClient: a job's claim is a conditional put, and must never be answered from a cache.
        this.jobDao = new JobDAO(mapper, persistence);
        // No cacheClient: payment rows authorize captures and steer money; a stale read double-charges.
        this.paymentDao = new PaymentDAO(mapper, persistence);
        // No cacheClient: the reconcile that writes the routes diffs against what is STORED.
        this.mailRouteDao = new MailRouteDAO(mapper, persistence);
        this.tripEventDao = new TripEventDAO(mapper, persistence, cacheClient);
        // Membership read past the near cache: the roster rule judges a save made right after its membership write.
        this.tripDao = new TripDAO(mapper, persistence, tripEventDao, cacheClient,
                (orgId, personId) -> orgMemberDao.getMember(Organization.Id.from(orgId), personId).isPresent());
        this.regDao = new RegistrationDAO(mapper, persistence, cacheClient);
        this.txDao = new TransactionDAO(mapper, persistence, cacheClient);
        this.credDao = new CredentialsDAO(persistence, personDao, createPasswordHasher());
        // No cacheClient HERE: auth-token rows authenticate, so a stale read is a security bug. The one
        // sanctioned exception is the ACCESS-token validation cache in TokenService (docs/api-tokens.md).
        this.authTokenDao = new AuthTokenDAO(persistence);
        this.passkeyDao = new PasskeyDAO(persistence);
        this.todoDao = new TodoDAO(mapper, persistence, cacheClient);
        this.pdvDao = new PersonDataValueDAO(mapper, persistence, cacheClient);
        this.privDao = new PrivilegesDAO(mapper, persistence, cacheClient);
        this.configDao = new ConfigDAO(mapper, persistence, cacheClient);
        this.mediaDao = new MediaDAO(mapper, persistence, cacheClient);
        this.templateDao = new TemplateDAO(mapper, persistence, cacheClient);
        this.contentDao = new ContentDAO(mapper, persistence, cacheClient);
        // No cacheClient: the audit table is write-heavy and read rarely, so caching it would cost
        // invalidation traffic to speed up something nobody does -- and a stale audit view is worse than a slow one.
        this.auditDao = new AuditDAO(mapper, persistence);
        this.bindingDao = new BindingDAO(persistence, cacheClient);
        this.chatDao = new ChatDAO(mapper, persistence, cacheClient);
        // No cacheClient: invite rows authorize, so a stale read is a security bug (a revoked link must die now).
        this.chatInviteDao = new ChatInviteDAO(persistence);
    }

    /**
     * The one DAO, built (and in local mode seeded) exactly once. Thread-safe: the audit sinks' writer threads
     * reach here too, and two threads that both saw no instance once built two and seeded them over each other
     * ("Failed to seed fake content", a test-order failure, 2026-11-02). The instance is published BEFORE seeding,
     * because the seed fans out (a trip's events resolve in a StructuredTaskScope) and those forks need it: holding
     * them on the lock until seeding finished deadlocked. A thread arriving mid-seed sees the instance as it fills,
     * exactly as before this was synchronized.
     */
    public static DAO getInstance() {
        final DAO existing = inst;
        if (existing != null) {
            return existing;
        }
        synchronized (DAO.class) {
            if (inst == null) {
                FakeData.initFakeData();
                inst = new DAO();
                FakeData.addFakeData();
            }
            return inst;
        }
    }

    /**
     * The shared cache client this DAO resolved, for collaborators that need the cache directly rather than
     * through a DAO -- today {@code ChatRateLimiter}, whose counters must be visible to every task.
     *
     * <p>Exposed deliberately, and read-only. The alternative in use before this existed was reflection into the
     * private field, which silently fell back to a private in-memory client whenever it failed, quietly turning
     * shared rate limits into per-instance ones.
     */
    public CacheClient getCacheClient() {
        return cacheClient;
    }

    /**
     * Selects the shared-cache client. Outside local mode the {@link CacheConfig} mode decides (valkey / memory /
     * off), so any external client using this library resolves identically and a write with
     * {@code TRIP_VALKEY_URI} set is immediately visible to every running instance.
     *
     * <p>Local mode uses the zero-dependency in-memory client, so unit tests and laptop runs need no daemon.
     * Faking the datastore and faking the cache are separate choices, though, and setting
     * {@value #LOCAL_USE_CONFIGURED_CACHE} opts local mode into whatever {@link CacheConfig} resolves. That
     * combination -- fake persistence behind a real Valkey -- is what lets the functional tests exercise
     * {@link ValkeyCacheClient} itself: its serialization, key layout, loaded-sentinels and TTLs, none of which
     * the in-memory client models.</p>
     */
    private static CacheClient createCacheClient() {
        return (FakeData.isLocal() && !localModeUsesConfiguredCache())
                ? new InMemoryCacheClient()
                : createConfiguredCacheClient();
    }

    /**
     * Opts local mode into the configured cache client.
     *
     * <p>Deliberately a system property with <em>no</em> environment-variable fallback, unlike every other cache
     * setting. {@code mvn test} runs in local mode ({@link LocalMode}, switched on by the surefire configuration),
     * so if this were inferred from {@code TRIP_VALKEY_URI}, running the unit tests in a shell that had sourced
     * the production CLI environment would silently point them at the live cache. A property only a test harness
     * passes cannot be switched on by an ambient variable.</p>
     */
    private static boolean localModeUsesConfiguredCache() {
        return Boolean.parseBoolean(System.getProperty(LOCAL_USE_CONFIGURED_CACHE));
    }

    static final String LOCAL_USE_CONFIGURED_CACHE = "trip.cache.local.useConfigured";

    private static CacheClient createConfiguredCacheClient() {
        final CacheConfig config = CacheConfig.resolve();
        log.info("Shared cache mode: {}", config.getMode());
        return switch (config.getMode()) {
            // Only the real shared cache gets the near-cache in front of it: the in-memory client IS the
            // local datastore (wrapping it would double the invalidation surface for no round trips saved),
            // and CacheSupport's instanceof check must keep seeing it directly.
            case VALKEY -> new NearCacheClient(new ValkeyCacheClient(config), DAO::readNearCacheTuning);
            case MEMORY -> new InMemoryCacheClient();
            case OFF -> new NoopCacheClient();
        };
    }

    /**
     * The near-cache's settings reader: {@code {ttlSeconds, checkSeconds}} through the normal DAL with
     * {@link Cached#NO}. Static and lazy on purpose -- it is handed to the client as a supplier before this
     * singleton exists, and only ever invoked from the client's tuning re-sync (admin save or its lazy
     * background check), never from the cache read path (the ConfigDAO-sits-on-these-caches cycle).
     */
    static long[] readNearCacheTuning() {
        return new long[] {
                settingSeconds(KnownSettings.CACHE_NEAR_TTL_SECONDS),
                settingSeconds(KnownSettings.CACHE_NEAR_CHECK_SECONDS)};
    }

    /** Package-private (not private) so DAOTest can pin the parse-and-fallback rules directly. */
    static long settingSeconds(final SettingDef def) {
        final String raw = getInstance().getConfig(def.getName(), Cached.NO)
                .map(Config::getValue).orElse(def.getDefaultValue());
        try {
            return Long.parseLong(raw.trim());
        } catch (final NumberFormatException ex) {
            return def.longDefault();
        }
    }

    // People
    public Boolean savePerson(final Person person) throws IOException {
        return personDao.savePerson(person);
    }
    /** People search that looks at cell and email only where the subject shares them with every user. */
    public List<Person> searchPeople(final String query, final int limit, final Cached cached) {
        return NearCacheContext.call(cached, () -> personDao.searchPeople(query, limit));
    }
    /** People search for a viewer with the given reach ({@link PersonMatch.Reach}), saying whether it was cut. */
    public PersonDAO.Search searchPeople(
            final String query, final int limit, final Cached cached, final PersonMatch.Reach reach) {
        return NearCacheContext.call(cached, () -> personDao.searchPeople(query, limit, reach));
    }
    public Optional<Person> getPerson(final Person.Id id, final Cached cached) {
        return NearCacheContext.call(cached, () -> personDao.getPerson(id));
    }
    /** The stored row, a soft-deleted one included, always read from the table. */
    public Optional<Person> getStoredPerson(final Person.Id id) {
        return personDao.getStoredPerson(id);
    }
    public Person getPersonByEmail(final String email, final Cached cached) {
        return NearCacheContext.call(cached, () -> personDao.getPersonByEmail(email));
    }

    // Families
    /**
     * Conditionally saves this family (optimistic version guard). Throws
     * {@link software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException} on a lost race --
     * the caller must re-read the family and recompute its change against the winning row.
     */
    public Boolean saveFamily(final Family family) throws IOException {
        return familyDao.saveFamily(family);
    }
    public Optional<Family> getFamily(final Family.Id id, final Cached cached) {
        return NearCacheContext.call(cached, () -> familyDao.getFamily(id));
    }
    public Boolean deleteFamily(final Family.Id id) {
        return familyDao.deleteFamily(id);
    }

    // Organizations (tenancy roots; see OrganizationDAO). No delete on purpose -- history hangs off orgs.
    /**
     * Conditionally saves this organization (optimistic version guard, like {@link #saveFamily}). Throws
     * {@link software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException} on a lost race.
     */
    public Boolean saveOrganization(final Organization org) throws IOException {
        final Boolean saved = orgDao.saveOrganization(org);
        if (Boolean.TRUE.equals(saved)) {
            // Slug assignments are ONLINE tier changes: the host->org index must see this save now, not at
            // its next timed refresh. Here (not in the command layer) so scripts and REST get it too.
            SiteIndex.getInstance().refresh();
            // An organization's name, logo and Shared sites choice all show in Discover: turning Shared sites
            // off must take its trips out on the next request here, not at the next timed rebuild.
            DiscoverIndex.getInstance().invalidate();
            // A slug, contact or custom-From change moves where mail to the organization's alias goes. Never
            // blocks this save (a background run, single-flight) and never throws.
            MailRoutes.getInstance().requestReconcile();
        }
        return saved;
    }

    /** As {@code getOrganization}, from the table and with a store failure thrown, not answered as empty. */
    public Optional<Organization> readOrganizationOrThrow(final Organization.Id id) {
        return orgDao.readOrganizationOrThrow(id);
    }

    public Optional<Organization> getOrganization(final Organization.Id id, final Cached cached) {
        return NearCacheContext.call(cached, () -> orgDao.getOrganization(id));
    }
    public List<Organization> getOrganizations(final Cached cached) {
        return NearCacheContext.call(cached, () -> orgDao.getOrganizations());
    }
    /** Same escape hatch as {@link #clearMediaCache()}, for rows written behind the DAO's back (migration). */
    public void clearOrganizationCache() {
        orgDao.clearCache();
    }

    // Airports: one list for every organization (docs/airports.md); a row is only ever created.
    /** Adds an airport; false when its code is already in the list (the stored one is kept). */
    public boolean addAirport(final Airport airport) throws IOException {
        return airportDao.addAirport(airport);
    }
    public Optional<Airport> getAirport(final String code, final Cached cached) {
        return NearCacheContext.call(cached, () -> airportDao.getAirport(code));
    }
    public List<Airport> getAirports(final Cached cached) {
        return NearCacheContext.call(cached, () -> airportDao.getAirports());
    }

    // Mail problems: the addresses our mail cannot reach (docs/mail-problems.md), keyed by address.
    /** Stores or replaces the problem recorded for its address. */
    public boolean saveMailProblem(final MailProblem problem) throws IOException {
        return mailProblemDao.saveMailProblem(problem);
    }
    public void removeMailProblem(final String address) {
        mailProblemDao.removeMailProblem(address);
    }
    public Optional<MailProblem> getMailProblem(final String address, final Cached cached) {
        return NearCacheContext.call(cached, () -> mailProblemDao.getMailProblem(address));
    }
    public List<MailProblem> getMailProblems(final Cached cached) {
        return NearCacheContext.call(cached, () -> mailProblemDao.getMailProblems());
    }

    // Org membership rows (source of truth; Person.orgIds is the derived reverse edge).
    public Boolean saveOrgMember(final OrgMember member) throws IOException {
        return orgMemberDao.saveMember(member);
    }
    public List<OrgMember> getOrgMembers(final Organization.Id orgId, final Cached cached) {
        return NearCacheContext.call(cached, () -> orgMemberDao.getMembers(orgId));
    }
    public Optional<OrgMember> getOrgMember(
            final Organization.Id orgId, final Person.Id personId, final Cached cached) {
        return NearCacheContext.call(cached, () -> orgMemberDao.getMember(orgId, personId));
    }
    public Boolean deleteOrgMember(final Organization.Id orgId, final Person.Id personId) {
        return orgMemberDao.deleteMember(orgId, personId);
    }

    // Payment-processor configs (org-partitioned; see PaymentProcessorDAO). Money-adjacent: readers that are
    // about to authorize or charge must pass Cached.NO.
    public Boolean savePaymentProcessorConfig(final PaymentProcessorConfig config) throws IOException {
        return paymentProcessorDao.saveConfig(config);
    }
    public List<PaymentProcessorConfig> getPaymentProcessorConfigs(
            final Organization.Id orgId, final Cached cached) {
        return NearCacheContext.call(cached, () -> paymentProcessorDao.getConfigs(orgId));
    }
    public Optional<PaymentProcessorConfig> getPaymentProcessorConfig(
            final Organization.Id orgId, final PaymentProcessorConfig.Id configId, final Cached cached) {
        return NearCacheContext.call(cached, () -> paymentProcessorDao.getConfig(orgId, configId));
    }
    public Boolean deletePaymentProcessorConfig(
            final Organization.Id orgId, final PaymentProcessorConfig.Id configId) {
        return paymentProcessorDao.deleteConfig(orgId, configId);
    }

    // Lodging (see LodgingDAO): global accommodations in one hash, trip-partitioned offers and reservations,
    // hotel-partitioned blocks and rate plans. Money-adjacent: a reader about to write bills or assign a room
    // passes Cached.NO.
    public Boolean saveAccommodation(final Accommodation acc) throws IOException {
        return lodgingDao.saveAccommodation(acc);
    }
    public Optional<Accommodation> getAccommodation(final Accommodation.Id id, final Cached cached) {
        return NearCacheContext.call(cached, () -> lodgingDao.getAccommodation(id));
    }
    public List<Accommodation> getAccommodations(final Cached cached) {
        return NearCacheContext.call(cached, () -> lodgingDao.getAccommodations());
    }
    public Boolean saveReservationOffer(final ReservationOffer offer) throws IOException {
        return lodgingDao.saveOffer(offer);
    }
    public List<ReservationOffer> getReservationOffers(final String tripId, final Cached cached) {
        return NearCacheContext.call(cached, () -> lodgingDao.getOffers(tripId));
    }
    public Optional<ReservationOffer> getReservationOffer(
            final String tripId, final ReservationOffer.Id id, final Cached cached) {
        return NearCacheContext.call(cached, () -> lodgingDao.getOffer(tripId, id));
    }
    public Boolean deleteReservationOffer(final String tripId, final ReservationOffer.Id id) {
        return lodgingDao.deleteOffer(tripId, id);
    }
    public Boolean saveReservation(final Reservation res) throws IOException {
        return lodgingDao.saveReservation(res);
    }
    public List<Reservation> getReservations(final String tripId, final Cached cached) {
        return NearCacheContext.call(cached, () -> lodgingDao.getReservations(tripId));
    }
    public Optional<Reservation> getReservation(final String tripId, final Reservation.Id id, final Cached cached) {
        return NearCacheContext.call(cached, () -> lodgingDao.getReservation(tripId, id));
    }
    /**
     * Every stay at one hotel across ALL trips, ending at or after {@code endingAfter} (the by-accommodation
     * GSI). Uncached and deliberately not org-filtered: the caller decides what a hotel's view may name.
     */
    public List<Reservation> getReservationsAt(final Accommodation.Id accId, final LocalDateTime endingAfter) {
        return lodgingDao.getReservationsAt(accId, endingAfter);
    }
    public Boolean saveRoomBlock(final RoomBlock block) throws IOException {
        return lodgingDao.saveBlock(block);
    }
    public List<RoomBlock> getRoomBlocks(final Accommodation.Id accId, final Cached cached) {
        return NearCacheContext.call(cached, () -> lodgingDao.getBlocks(accId));
    }
    public Optional<RoomBlock> getRoomBlock(final Accommodation.Id accId, final RoomBlock.Id id,
            final Cached cached) {
        return NearCacheContext.call(cached, () -> lodgingDao.getBlock(accId, id));
    }
    public Boolean deleteRoomBlock(final Accommodation.Id accId, final RoomBlock.Id id) {
        return lodgingDao.deleteBlock(accId, id);
    }
    public Boolean saveRatePlan(final RatePlan plan) throws IOException {
        return lodgingDao.savePlan(plan);
    }
    public List<RatePlan> getRatePlans(final String accId, final Cached cached) {
        return NearCacheContext.call(cached, () -> lodgingDao.getPlans(accId));
    }
    public Optional<RatePlan> getRatePlan(final String accId, final RatePlan.Id id, final Cached cached) {
        return NearCacheContext.call(cached, () -> lodgingDao.getPlan(accId, id));
    }
    public Boolean deleteRatePlan(final String accId, final RatePlan.Id id) {
        return lodgingDao.deletePlan(accId, id);
    }
    /** The trip-delete cascade: every offer and reservation of the trip; returns the rows deleted. */
    public int deleteLodgingForTrip(final String tripId) {
        return lodgingDao.deleteAllForTrip(tripId);
    }

    // Trip budgets (see BudgetDAO): one versioned row per trip. Throws ConditionalCheckFailedException on a lost
    // race and IllegalArgumentException for a row over the item cap.
    public Boolean saveTripBudget(final TripBudget budget) throws IOException {
        return budgetDao.saveBudget(budget);
    }
    public Optional<TripBudget> getTripBudget(final String tripId, final Cached cached) {
        return NearCacheContext.call(cached, () -> budgetDao.getBudget(tripId));
    }
    public Boolean deleteTripBudget(final String tripId) {
        return budgetDao.deleteBudget(tripId);
    }

    // Trip expense reports (see ExpenseReportDAO): the budget's shape, one versioned row per trip, the same two
    // exceptions.
    public Boolean saveTripExpenseReport(final TripExpenseReport report) throws IOException {
        return expenseDao.saveReport(report);
    }
    public Optional<TripExpenseReport> getTripExpenseReport(final String tripId, final Cached cached) {
        return NearCacheContext.call(cached, () -> expenseDao.getReport(tripId));
    }
    public Boolean deleteTripExpenseReport(final String tripId) {
        return expenseDao.deleteReport(tripId);
    }

    // Waivers (see WaiverDAO): an org's documents (versioned conditional put, every published text inline;
    // throws ConditionalCheckFailedException on a lost race and IllegalArgumentException over the item cap)
    // and the write-once acceptances, cached per trip. Those reads take no Cached flag on purpose: unbound, they
    // read the shared cache and never the near-cache heap, because they decide whether somebody may register.
    public Boolean saveWaiverDocument(final WaiverDocument doc) throws IOException {
        return waiverDao.saveDocument(doc);
    }
    public List<WaiverDocument> getWaiverDocuments(final String orgId, final Cached cached) {
        return NearCacheContext.call(cached, () -> waiverDao.getDocuments(orgId));
    }
    public Optional<WaiverDocument> getWaiverDocument(final String orgId, final String id, final Cached cached) {
        return NearCacheContext.call(cached, () -> waiverDao.getDocument(orgId, id));
    }
    /** True when this call wrote the row; false when that traveler, document and version were already signed. */
    public boolean saveWaiverAcceptance(final WaiverAcceptance acceptance) throws IOException {
        return waiverDao.saveAcceptance(acceptance);
    }
    public List<WaiverAcceptance> getWaiverAcceptances(final String tripId) {
        return waiverDao.getAcceptances(tripId);
    }
    public List<WaiverAcceptance> getWaiverAcceptances(final String tripId, final Person.Id personId) {
        return waiverDao.getAcceptances(tripId, personId);
    }

    // The store (see StoreDAO, docs/store.md): an org's settings and catalog are cached, versioned rows (a save
    // throws ConditionalCheckFailedException on a lost race and IllegalArgumentException over the item cap).
    public Optional<StoreSettings> getStoreSettings(final String orgId, final Cached cached) {
        return NearCacheContext.call(cached, () -> storeDao.getSettings(orgId));
    }
    public Boolean saveStoreSettings(final StoreSettings settings) throws IOException {
        return storeDao.saveSettings(settings);
    }
    public List<StoreProduct> getStoreProducts(final String orgId, final Cached cached) {
        return NearCacheContext.call(cached, () -> storeDao.getProducts(orgId));
    }
    public Optional<StoreProduct> getStoreProduct(final String orgId, final String productId, final Cached cached) {
        return NearCacheContext.call(cached, () -> storeDao.getProduct(orgId, productId));
    }
    public Boolean saveStoreProduct(final StoreProduct product) throws IOException {
        return storeDao.saveProduct(product);
    }
    public Boolean deleteStoreProduct(final String orgId, final String productId) {
        return storeDao.deleteProduct(orgId, productId);
    }
    // Store orders are UNCACHED and never deleted, so their reads take no Cached flag. A range is a key query
    // on the order id's UTC stamp: name a period, the partition is unbounded.
    /** True when this call wrote the order; false when it already existed (finalize ran before). */
    public boolean createStoreOrder(final StoreOrder order) throws IOException {
        return storeDao.createOrder(order);
    }
    public Optional<StoreOrder> getStoreOrder(final String orgId, final String orderId) {
        return storeDao.getOrder(orgId, orderId);
    }
    public Boolean saveStoreOrder(final StoreOrder order) throws IOException {
        return storeDao.saveOrder(order);
    }
    public List<StoreOrder> queryStoreOrders(final String orgId, final LocalDateTime fromInclusive,
            final LocalDateTime toExclusive) {
        return storeDao.queryOrders(orgId, fromInclusive, toExclusive);
    }
    public List<StoreOrder> queryStoreOrdersPage(final String orgId, final LocalDateTime fromInclusive,
            final LocalDateTime toExclusive, final String beforeOrderId, final int limit) {
        return storeDao.queryOrdersPage(orgId, fromInclusive, toExclusive, beforeOrderId, limit);
    }
    /** EVERY organization's orders of one buyer: the caller keeps only the organizations it may show. */
    public List<StoreOrder> getStoreOrdersOfBuyer(final Person.Id buyerId) {
        return storeDao.ordersOfBuyer(buyerId);
    }

    // Trip reminders (see ReminderDAO): the trip's scheduled messages (one versioned row; throws
    // ConditionalCheckFailedException on a lost race and IllegalArgumentException over the item cap) and the
    // write-once send ledger. All UNCACHED, which is why these reads take no Cached flag.
    public Boolean saveReminderPlan(final TripReminderPlan plan) throws IOException {
        return reminderDao.savePlan(plan);
    }
    public Optional<TripReminderPlan> getReminderPlan(final String tripId) {
        return reminderDao.getPlan(tripId);
    }
    /**
     * The quarter-hour sweep's read: the plan, uncached, except that a trip found with nothing to send is not
     * asked about again for an hour or until its plan is saved. Every other reader uses {@link #getReminderPlan}.
     */
    public Optional<TripReminderPlan> getReminderPlanToSend(final String tripId) {
        return reminderDao.getPlanToSend(tripId);
    }
    /** True when this call claimed the send; false when that traveler, reminder and date were already claimed. */
    public boolean claimReminderSend(final ReminderSend send) throws IOException {
        return reminderDao.claimSend(send);
    }
    /** True when this call took over an existing send row whose stored outcome {@code mayTake} accepts. */
    public boolean takeOverReminderSend(final ReminderSend claim, final Predicate<ReminderSend.Outcome> mayTake)
            throws IOException {
        return reminderDao.takeOverSend(claim, mayTake);
    }
    public boolean saveReminderSend(final ReminderSend send) throws IOException {
        return reminderDao.saveSend(send);
    }
    public boolean deleteReminderSend(final ReminderSend send) {
        return reminderDao.deleteSend(send);
    }
    public List<ReminderSend> getReminderSends(final String tripId) {
        return reminderDao.getSends(tripId);
    }
    /** Account deletion: the person's name and address leave the trip's send history; the rows stay. */
    public int scrubReminderSends(final String tripId, final Person.Id personId, final String email,
            final String erasedName) throws IOException {
        return reminderDao.scrubPerson(tripId, personId, email, erasedName);
    }
    public Boolean deleteRemindersForTrip(final String tripId) {
        return reminderDao.deleteTrip(tripId);
    }

    // An organization's outreach (see ReminderDAO, OrgOutreach): its one message (a versioned put answering false
    // on a lost race) and the people who asked it to stop. UNCACHED, like the rest of trip_reminders. Its sends
    // are ReminderSend rows of the organization's partition (TripReminderPlan.orgKey), read with
    // getReminderSends.
    public boolean saveOrgOutreach(final OrgOutreach outreach) throws IOException {
        return reminderDao.saveOutreach(outreach);
    }
    public Optional<OrgOutreach> getOrgOutreach(final String orgId) {
        return reminderDao.getOutreach(orgId);
    }
    /** True when this call wrote the person's stop row; false when they already had one. */
    public boolean createOutreachStop(final OutreachStop stop) throws IOException {
        return reminderDao.createStop(stop);
    }
    public boolean saveOutreachStop(final OutreachStop stop) throws IOException {
        return reminderDao.saveStop(stop);
    }
    public Optional<OutreachStop> getOutreachStop(final String orgId, final Person.Id personId) {
        return reminderDao.getStop(orgId, personId);
    }
    public List<OutreachStop> getOutreachStops(final String orgId) {
        return reminderDao.getStops(orgId);
    }
    public boolean deleteOutreachStop(final String orgId, final Person.Id personId) {
        return reminderDao.deleteStop(orgId, personId);
    }

    // Scheduled jobs (see JobDAO and docs/scheduler.md): the generic scheduler's rows. UNCACHED. A save answers
    // empty, never an exception, when the id was taken or the job changed under the caller.
    public Optional<Job> saveJob(final Job job) {
        return jobDao.save(job);
    }
    public Optional<Job> getJob(final String jobId) {
        return jobDao.get(jobId);
    }
    /** Jobs waiting with their time come, and running jobs whose lease ended, before {@code before}. */
    public List<Job> getDueJobs(final Instant before) {
        return jobDao.due(before);
    }
    public List<Job> getJobsOwnedBy(final String owner) {
        return jobDao.ownedBy(owner);
    }

    // Payments (uncached state machine; see PaymentDAO). Transitions throw ConditionalCheckFailedException
    // on a lost race -- the caller re-reads to find who won.
    public Boolean createPayment(final Payment payment) throws IOException {
        return paymentDao.createPayment(payment);
    }
    public Boolean transitionPayment(final Payment payment, final Payment.Status expectedStatus)
            throws IOException {
        return paymentDao.transitionPayment(payment, expectedStatus);
    }
    public Optional<Payment> getPayment(final String paymentId) {
        return paymentDao.getPayment(paymentId);
    }
    public Optional<PaymentDAO.Stored> getPaymentStored(final String paymentId) {
        return paymentDao.getPaymentStored(paymentId);
    }
    public Boolean replacePaymentIfUnchanged(final Payment payment, final String expectedContent)
            throws IOException {
        return paymentDao.replacePaymentIfUnchanged(payment, expectedContent);
    }
    public List<Payment> getAllPayments() {
        return paymentDao.getAllPayments();
    }
    public List<String> openPaymentIdsOf(final Person.Id payerId) {
        return paymentDao.openPaymentIdsOf(payerId);
    }

    /** Every payment id of a payer, newest first ({@link PaymentDAO#paymentIdsOf}). */
    public List<String> paymentIdsOf(final Person.Id payerId) {
        return paymentDao.paymentIdsOf(payerId);
    }

    // Inbound mail forwarding (see MailRouteDAO): UNCACHED. The app writes the route rows (one owner per address:
    // putMailRoute answers false, never throws, when another organization holds it); the sync Lambda alone writes
    // the status row.
    public List<MailRouteDAO.RouteRow> listMailRoutes() {
        return mailRouteDao.listRoutes();
    }
    public boolean putMailRoute(final String address, final String orgId, final String target) {
        return mailRouteDao.putRoute(address, orgId, target);
    }
    public void deleteMailRoute(final String address) {
        mailRouteDao.deleteRoute(address);
    }
    public Optional<MailRouteDAO.SyncStatus> readMailRouteStatus() {
        return mailRouteDao.readStatus();
    }

    // Trips
    public Boolean saveTrip(final Trip trip) throws IOException {
        final Boolean saved = tripDao.saveTrip(trip);
        if (Boolean.TRUE.equals(saved)) {
            // Here (not in the command layer) so every writer is covered: a trip taken off its homepage must
            // leave Discover on the next request. Only a mark; the rebuild is lazy (see DiscoverIndex).
            DiscoverIndex.getInstance().invalidate();
        }
        return saved;
    }
    public Optional<Trip> getTrip(final String id, final Cached cached) {
        return NearCacheContext.call(cached, () -> tripDao.getTrip(id));
    }
    /**
     * THE way to list trips: the {@code window}'s trips of the organizations {@code orgs} names, which the caller
     * proved its right to when it built them ({@link OrgSet}). There is no site-wide list (owner, 2026-12-01).
     */
    public List<Trip> listTrips(final OrgSet orgs, final TripWindow window, final Cached cached) {
        return orgs.isEmpty() ? List.of() : NearCacheContext.call(cached, () -> tripDao.listTrips(orgs.ids(), window));
    }
    /** For the health page: the trip lists are loaded, or one rebuild of them succeeds (a failure throws). */
    public boolean tripListsReady() {
        return tripDao.tripListsReady();
    }
    /** The trips of {@code orgs} whose roster holds {@code person}, in display order. */
    public List<Trip> listTripsForPerson(final OrgSet orgs, final Person.Id person, final Cached cached) {
        return orgs.isEmpty() ? List.of()
                : NearCacheContext.call(cached, () -> tripDao.listTripsForPerson(orgs.ids(), person));
    }
    /** Hard delete. Orchestrated by {@code TripDeleteCommands} -- dependent rows must already be gone. */
    public Boolean deleteTrip(final Trip trip) {
        final Boolean deleted = tripDao.deleteTrip(trip);
        DiscoverIndex.getInstance().invalidate();
        return deleted;
    }

    // Trip Events
    public TripEvent getTripEvent(final String id, final Cached cached) {
        return NearCacheContext.call(cached, () -> tripEventDao.getTripEvent(id));
    }
    /** Every event row's stored JSON, by id, uncached: for one-time data repairs only (migrate/). */
    public Map<String, String> rawTripEventContents() {
        return tripEventDao.rawTripEventContents();
    }
    /**
     * Every row's stored JSON by row id, in one of the three tables that hold hand-authored page HTML
     * ({@code trips}, {@code content}, {@code todo_items}), uncached: for one-time migrations only ({@link RawRows}).
     */
    public Map<String, String> rawRows(final String table) {
        return new RawRows(persistence).read(table);
    }
    /** Rewrites one such row only if it still holds {@code expected}; touches no cache ({@link RawRows}). */
    public boolean replaceRawRow(final String table, final String rowId, final String expected,
            final String replacement) {
        return new RawRows(persistence).replace(table, rowId, expected, replacement);
    }
    /** Rewrites one event row's stored JSON only if it still holds {@code expected}; for data repairs only. */
    public boolean replaceTripEventContent(final String id, final String expected, final String replacement) {
        return tripEventDao.replaceTripEventContent(id, expected, replacement);
    }
    public Boolean saveTripEvent(final TripEvent te) {
        return tripEventDao.saveTripEvent(te);
    }
    public Boolean saveAllTripEvents(final Trip trip) {
        return tripEventDao.saveAllTripEvents(trip);
    }
    public Boolean deleteTripEvent(final String id) {
        return tripEventDao.deleteTripEvent(id);
    }

    // Registrations
    public Boolean saveRegistration(final Registration reg) throws IOException {
        return regDao.saveRegistration(reg);
    }
    public Boolean deleteRegistration(final String tripId, final Person.Id userId) {
        return regDao.deleteRegistration(tripId, userId);
    }
    public int deleteRegistrationsForTrip(final String tripId) {
        return regDao.deleteAllForTrip(tripId);
    }
    public List<Registration> getRegistrations(final String tripId, final Cached cached) {
        return NearCacheContext.call(cached, () -> regDao.getRegistrations(tripId));
    }
    public Optional<Registration> getRegistration(final String tripId, final Person.Id userId, final Cached cached) {
        return NearCacheContext.call(cached, () -> regDao.getRegistration(tripId, userId));
    }

    // Transactions
    public List<Transaction> getTransactions(final Person.Id userId, final Cached cached) {
        return NearCacheContext.call(cached, () -> txDao.getTransactions(userId));
    }
    public Optional<Transaction> getTransaction(final Person.Id userId, final String txId, final Cached cached) {
        return NearCacheContext.call(cached, () -> txDao.getTransaction(userId, txId));
    }
    public Boolean saveTransaction(final Transaction tx) throws IOException {
        return txDao.saveTransaction(tx);
    }

    // Credentials
    public Creds adminGetCredsByEmail(final String email, final Cached cached) {
        return NearCacheContext.call(cached, () -> credDao.adminGetCredsByEmail(email));
    }
    public Creds getCredsByEmailAndPass(final String email, final String pass, final Cached cached) {
        return NearCacheContext.call(cached, () -> credDao.getCredsByEmailAndPass(email, pass));
    }
    public Creds getCredsByEmailAdminOnly(final String email, final Person.Id id, final Cached cached) {
        return NearCacheContext.call(cached, () -> credDao.getCredsByEmailAdminOnly(email, id));
    }
    /** No password check -- ONLY after the caller has verified identity via an email one-time code. */
    public Creds getCredsForCodeLogin(final String email, final Cached cached) {
        return NearCacheContext.call(cached, () -> credDao.getCredsForCodeLogin(email));
    }
    public Long updateLastLogin(final Creds creds) {
        return credDao.updateLastLogin(creds);
    }
    public Optional<Creds> createCreds(final String email) {
        return credDao.createCreds(email);
    }
    public Boolean saveCreds(final Creds creds) {
        return credDao.saveCreds(creds);
    }
    public Boolean removeCreds(final String email) {
        return credDao.removeCreds(email);
    }
    /**
     * Account deletion's removal of the login row: owner-checked, and NOT gated on the JSF admin view the way
     * {@link #removeCreds} is -- that gate answered "no row" to every self-service deletion from the app, so
     * the password row outlived the account and a later sign-up with the same address inherited it
     * (2026-09-16). A site admin deleting their own account loses their login like anyone else.
     */
    public Boolean removeCredsForAccountDeletion(final String email, final Person.Id owner) {
        return credDao.removeCredsAfterRekey(email, owner);
    }
    /** Deletes the row an email change moved OFF, owner-checked -- not account deletion. */
    public Boolean removeCredsAfterRekey(final String email, final Person.Id owner) {
        return credDao.removeCredsAfterRekey(email, owner);
    }

    // Auth tokens (remember-me cookies, API refresh/access tokens -- docs/api-tokens.md)
    public Optional<AuthToken> getAuthToken(final String selector, final Cached cached) {
        return NearCacheContext.call(cached, () -> authTokenDao.getToken(selector));
    }
    public Boolean saveAuthToken(final AuthToken token) {
        return authTokenDao.saveToken(token);
    }
    /** The rotation write, refused once the row no longer holds the validator that was read. */
    public Boolean rotateAuthToken(final AuthToken token, final String readValidatorHash) {
        return authTokenDao.rotateToken(token, readValidatorHash);
    }
    public Boolean deleteAuthToken(final String selector) {
        return authTokenDao.deleteToken(selector);
    }
    public List<AuthToken> deleteAuthTokensForUser(final Person.Id userId) {
        return authTokenDao.deleteAllForUser(userId);
    }
    /** Re-stamps this person's remember-me and API tokens after their login email moved. */
    public int updateAuthTokenEmailForUser(final Person.Id userId, final String newEmail) {
        return authTokenDao.updateEmailForUser(userId, newEmail);
    }
    public List<AuthToken> listAuthTokensForUser(final Person.Id userId) {
        return authTokenDao.listForUser(userId);
    }

    // Passkeys (WebAuthn credentials)
    public Optional<PasskeyCredential> getPasskey(final String credentialId, final Cached cached) {
        return NearCacheContext.call(cached, () -> passkeyDao.getPasskey(credentialId));
    }
    public List<PasskeyCredential> getPasskeysForUser(final Person.Id userId, final Cached cached) {
        return NearCacheContext.call(cached, () -> passkeyDao.getPasskeysForUser(userId));
    }
    public List<PasskeyCredential> getPasskeysForEmailAndRp(
            final String email, final String rpId, final Cached cached) {
        return NearCacheContext.call(cached, () -> passkeyDao.getPasskeysForEmailAndRp(email, rpId));
    }
    public Boolean savePasskey(final PasskeyCredential passkey) {
        return passkeyDao.savePasskey(passkey);
    }
    public Boolean deletePasskey(final String credentialId, final Person.Id owner) {
        return passkeyDao.deletePasskey(credentialId, owner);
    }
    /** Re-stamps this person's passkeys after their login email moved. */
    public int updatePasskeyEmailForUser(final Person.Id userId, final String newEmail) {
        return passkeyDao.updateEmailForUser(userId, newEmail);
    }

    // Todos
    public Boolean saveTodo(final TodoItem todo) throws IOException {
        return todoDao.saveTodo(todo);
    }
    public List<TodoItem> getTodoItems(final String tripId, final Cached cached) {
        return NearCacheContext.call(cached, () -> todoDao.getTodoItems(tripId));
    }
    public Optional<TodoItem> getTodoItem(final String tripId, final DataId pdvId, final Cached cached) {
        return NearCacheContext.call(cached, () -> todoDao.getTodoItem(tripId, pdvId));
    }
    public List<DataId> deleteTodoItemsForTrip(final String tripId) {
        return todoDao.deleteAllForTrip(tripId);
    }

    // Per-User Stored Data
    public Boolean savePersonDataValue(final PersonDataValue pdv) throws IOException {
        return pdvDao.savePersonDataValue(pdv);
    }
    public Boolean deletePersonDataValue(final Person.Id pid, final DataId pdvId) {
        return pdvDao.deletePersonDataValue(pid, pdvId);
    }
    /** Cross-person sweep by dataId (candidates via cache, then one table scan) -- the trip delete cascade. */
    public int deletePersonDataValuesByDataIds(final Set<DataId> targets, final Set<Person.Id> candidates) {
        return pdvDao.deleteAllByDataIds(targets, candidates);
    }
    public Map<DataId, PersonDataValue> getPersonDataValues(final Person.Id pid, final Cached cached) {
        return NearCacheContext.call(cached, () -> pdvDao.getPersonDataValues(pid));
    }
    public Optional<PersonDataValue> getPersonDataValue(final Person.Id pid, final DataId pdvId, final Cached cached) {
        return NearCacheContext.call(cached, () -> pdvDao.getPersonDataValue(pid, pdvId));
    }

    // Privileges
    public Boolean savePrivilege(final Privilege priv) {
        return privDao.savePrivilege(priv);
    }
    /** Hard-deletes one privilege ROW (holders and all) -- the trip delete cascade, nothing else. */
    public Boolean deletePrivilege(final String id) {
        return privDao.deletePrivilege(id);
    }
    // Managed media metadata (see MediaDAO); the bytes live in S3.
    public Optional<MediaItem> getMedia(final String id, final Cached cached) {
        return NearCacheContext.call(cached, () -> mediaDao.getMedia(id));
    }
    /**
     * Every media row: a strongly consistent SCAN of the table, uncached. Only for the admin media page and the write
     * paths that must know whether any row holds an object key; a page or a read by slot, album or id has its own
     * cached read below. {@code cached} is taken like every read's, and changes nothing here.
     */
    public List<MediaItem> getAllMedia(final Cached cached) {
        return NearCacheContext.call(cached, () -> mediaDao.getAllMedia());
    }
    public List<MediaItem> getMediaInSlot(final String slot, final Cached cached) {
        return NearCacheContext.call(cached, () -> mediaDao.getMediaInSlot(slot));
    }
    /** The library album: every row in no trip's chat or receipt album ({@code MediaDAO.getLibraryMedia}). */
    public List<MediaItem> getLibraryMedia(final Cached cached) {
        return NearCacheContext.call(cached, () -> mediaDao.getLibraryMedia());
    }
    // A chat-album write marks Discover stale: it holds each listed trip's public album, and a photo hidden or
    // removed there must leave Discover on the next request (see DiscoverIndex). Only a mark; the rebuild is lazy.
    // "Chat-album write" means the row is in a chat slot after the save OR was before it (an edit can move a row
    // out of a trip's album into the library). Other rows leave the index alone; a delete names only a row id, and
    // deletes are rare, so every one marks it.
    public Boolean saveMedia(final MediaItem item) {
        final boolean albumRow = item != null && (ChatPhotos.isChatSlot(item.getSlot()) || wasInChatSlot(item));
        final Boolean saved = mediaDao.saveMedia(item);
        if (albumRow) {
            DiscoverIndex.getInstance().invalidate();
        }
        return saved;
    }

    /** Whether the stored row this save replaces sits in a chat slot (read before the save overwrites it). */
    private boolean wasInChatSlot(final MediaItem item) {
        return item.getId() != null && getMedia(item.getId(), Cached.YES)
                .map(stored -> ChatPhotos.isChatSlot(stored.getSlot())).orElse(false);
    }
    public Boolean deleteMedia(final String id) {
        final Boolean deleted = mediaDao.deleteMedia(id);
        DiscoverIndex.getInstance().invalidate();
        return deleted;
    }
    /**
     * Drops the cached media inventory so the next read re-loads it from the table.
     *
     * <p>Needed whenever rows are written WITHOUT going through this DAO -- a maintenance script, a console
     * edit, a bulk import. Each album is cached under its own 'loaded' sentinel and lives in Valkey, so it
     * survives deploys and task restarts: rows written behind its back stay invisible until that album's soft
     * TTL (6 h) reloads it. That is exactly what happened after the media reconcile (2026-07-27), when the
     * whole table was one hash: 362 rows in the table, 30 on the page. A script that writes rows must also
     * write their {@code album} attribute (MediaDAO), or no album load will find them.
     */
    public void clearMediaCache() {
        mediaDao.clearCache();
        DiscoverIndex.getInstance().invalidate();
    }

    // Content templates (see TemplateDAO). saveTemplate assigns the next version and trims history to retain.
    public Boolean saveTemplate(final ContentTemplate template, final int retain) {
        return templateDao.saveTemplate(template, retain);
    }
    public List<ContentTemplate> getAllTemplates(final Cached cached) {
        return NearCacheContext.call(cached, () -> templateDao.getAllTemplates());
    }
    public Optional<ContentTemplate> getTemplate(final String id, final Cached cached) {
        return NearCacheContext.call(cached, () -> templateDao.getTemplate(id));
    }
    public Optional<ContentTemplate> getTemplate(final String id, final int version, final Cached cached) {
        return NearCacheContext.call(cached, () -> templateDao.getTemplate(id, version));
    }
    /** A template's CURRENT version from its own cache field: the render path's lookup for Stay on Latest content. */
    public Optional<ContentTemplate> getLatestTemplate(final String id, final Cached cached) {
        return NearCacheContext.call(cached, () -> templateDao.getLatestTemplate(id));
    }
    public Optional<TemplateRecord> getTemplateRecord(final String id, final Cached cached) {
        return NearCacheContext.call(cached, () -> templateDao.getTemplateRecord(id));
    }
    public Boolean deleteTemplate(final String id) {
        return templateDao.deleteTemplate(id);
    }
    /** Same escape hatch as {@link #clearMediaCache()}, for rows written behind the DAO's back. */
    public void clearTemplateCache() {
        templateDao.clearCache();
    }

    // Template-driven page content (see ContentDAO).
    public Boolean saveContent(final ContentInstance instance, final int retain) {
        return contentDao.saveContent(instance, retain);
    }
    public List<ContentInstance> getContentForSection(final String section, final Cached cached) {
        return NearCacheContext.call(cached, () -> contentDao.getContentForSection(section));
    }
    public Optional<ContentInstance> getContent(final String id, final Cached cached) {
        return NearCacheContext.call(cached, () -> contentDao.getContent(id));
    }
    public Optional<ContentRecord> getContentRecord(final String id, final Cached cached) {
        return NearCacheContext.call(cached, () -> contentDao.getContentRecord(id));
    }
    public List<ContentRecord> getAllContentRecords(final Cached cached) {
        return NearCacheContext.call(cached, () -> contentDao.getAllContentRecords());
    }
    public Boolean deleteContent(final String id) {
        return contentDao.deleteContent(id);
    }
    public Boolean reorderContent(final String section, final List<String> orderedIds) {
        return contentDao.reorderContent(section, orderedIds);
    }
    /** Same escape hatch as {@link #clearMediaCache()}, for rows written behind the DAO's back. */
    public void clearContentCache() {
        contentDao.clearCache();
    }

    // Runtime settings (see ConfigDAO). Reads never throw; callers always supply a default.
    public Optional<Config> getConfig(final String name, final Cached cached) {
        return NearCacheContext.call(cached, () -> configDao.getConfig(name));
    }
    /** Throws when the datastore cannot be reached: an uncached read for the deep health check. */
    public void probeDataStore(final Duration timeout) {
        configDao.probeTable(timeout);
    }
    public List<Config> getAllConfig(final Cached cached) {
        return NearCacheContext.call(cached, () -> configDao.getAllConfig());
    }
    public Boolean saveConfig(final Config config) {
        return configDao.saveConfig(config);
    }

    // Audit trail (see AuditDAO). Deliberately uncached: written constantly, read only by the admin page.
    public Boolean saveAuditEvent(final AuditEvent event) {
        return auditDao.saveAuditEvent(event);
    }
    public AuditPage getAuditEvents(final AuditQuery query, final Cached cached) {
        return NearCacheContext.call(cached, () -> auditDao.getAuditEvents(query));
    }
    public List<AuditEvent> exportAuditEvents(final AuditQuery query, final Cached cached) {
        return NearCacheContext.call(cached, () -> auditDao.exportAuditEvents(query));
    }

    public Optional<Privilege> getPrivilege(final String name, final Cached cached) {
        return NearCacheContext.call(cached, () -> privDao.getPrivilege(name));
    }
    public List<Privilege> getGlobalPrivileges(final Cached cached) {
        return NearCacheContext.call(cached, () -> privDao.getGlobalPrivileges());
    }
    public List<Privilege> getTripPrivileges(final String tripId, final Cached cached) {
        return NearCacheContext.call(cached, () -> privDao.getTripPrivileges(tripId));
    }
    /**
     * Whether {@link #getTripPrivileges} is answered from the cache. False while the shared cache is off or
     * failing, when each call scans the whole table: a caller in a loop asks after its first read and stops.
     */
    public boolean tripPrivilegesServedFromCache(final Cached cached) {
        return NearCacheContext.call(cached, () -> privDao.servesPartitions());
    }

    // Chat (see ChatDAO). Ships dark in P0; user-visible in P1.
    public Boolean saveChatChannel(final ChatChannel channel) {
        return chatDao.saveChannel(channel);
    }
    public Optional<ChatChannel> getChatChannel(final ChatChannel.Id id, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.getChannel(id));
    }
    public Boolean saveChatMembership(final ChatMembership member) {
        return chatDao.saveMembership(member);
    }
    public Optional<ChatMembership> getChatMembership(
            final ChatChannel.Id channelId, final Person.Id personId, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.getMembership(channelId, personId));
    }
    public List<ChatMembership> listChatMembers(final ChatChannel.Id channelId, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.listMembers(channelId));
    }
    public Optional<ChatMessage> saveChatMessage(
            final ChatMessage draft, final ChatChannel channel, final Trip trip) {
        return chatDao.saveMessage(draft, channel, trip);
    }
    public Optional<ChatMessage> getChatMessage(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.getMessage(channelId, msgId));
    }
    public Optional<ChatMessage> getVisibleChatMessage(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId,
            final ChatMembership member, final ChatChannel channel, final Trip trip,
            final java.time.Instant now, final Cached cached) {
        return NearCacheContext.call(cached,
                () -> chatDao.getVisibleMessage(channelId, msgId, member, channel, trip, now));
    }
    public Optional<ChatMessage> reassignChatMessageAuthor(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId, final Person.Id newAuthorId) {
        return chatDao.reassignAuthor(channelId, msgId, newAuthorId);
    }
    public Optional<ChatMessage> tombstoneChatMessage(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId, final String deletedBy) {
        return chatDao.tombstoneMessage(channelId, msgId, deletedBy);
    }
    public Optional<ChatMessage> removeChatAttachment(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId,
            final String s3Key, final String deletedBy) {
        return chatDao.removeAttachment(channelId, msgId, s3Key, deletedBy);
    }
    public Optional<ChatMessage> setChatAttachmentHidden(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId, final String s3Key, final boolean hidden) {
        return chatDao.setAttachmentHidden(channelId, msgId, s3Key, hidden);
    }
    public Optional<ChatMessage> rotateChatAttachment(final ChatChannel.Id channelId, final ChatMessage.Id msgId,
            final String s3Key, final int width, final int height, final long size, final String thumbKey) {
        return chatDao.rotateAttachment(channelId, msgId, s3Key, width, height, size, thumbKey);
    }
    public Optional<ChatMessage> findChatMessageWithAttachment(
            final ChatChannel.Id channelId, final String s3Key, final long fromMillis, final int maxPages) {
        return chatDao.findMessageWithAttachment(channelId, s3Key, fromMillis, maxPages);
    }
    public ChatPage getChatMessagesSince(
            final ChatChannel.Id channelId, final ChatMessage.Id since, final int limit,
            final ChatMembership member, final ChatChannel channel, final Trip trip,
            final java.time.Instant now, final Cached cached) {
        return NearCacheContext.call(cached,
                () -> chatDao.getMessagesSince(channelId, since, limit, member, channel, trip, now));
    }
    public ChatPage getChatMessagesBefore(
            final ChatChannel.Id channelId, final ChatMessage.Id before, final int limit,
            final ChatMembership member, final ChatChannel channel, final Trip trip,
            final java.time.Instant now, final Cached cached) {
        return NearCacheContext.call(cached,
                () -> chatDao.getMessagesBefore(channelId, before, limit, member, channel, trip, now));
    }
    public Boolean putChatReaction(final ChatReaction reaction) {
        return chatDao.putReaction(reaction);
    }
    public Boolean deleteChatReaction(
            final ChatChannel.Id channelId, final ChatMessage.Id targetMessageId,
            final Person.Id personId, final String emoji) {
        return chatDao.deleteReaction(channelId, targetMessageId, personId, emoji);
    }
    public int deleteChatReactionsBy(final ChatChannel.Id channelId, final Person.Id personId) {
        return chatDao.deleteReactionsBy(channelId, personId);
    }
    public Map<ChatMessage.Id, ChatReactionSummary> getChatReactionSummaries(
            final ChatChannel.Id channelId, final List<ChatMessage> messages, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.summariesForMessages(channelId, messages));
    }
    public Map<ChatMessage.Id, ChatReactionSummary> getChatReactionWindow(
            final ChatChannel.Id channelId, final ChatMessage.Id oldest, final ChatMessage.Id newest,
            final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.summariesForWindow(channelId, oldest, newest));
    }
    public Long getChatReactionsVersion(final ChatChannel.Id channelId, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.currentReactionsVersion(channelId));
    }
    public Optional<ChatMessage> editChatMessage(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId, final String newBody) {
        return chatDao.editMessage(channelId, msgId, newBody);
    }
    /** {@code rowFloor}: the joinedAt of the membership row to create for a reader with none; null creates none. */
    public Boolean saveChatCursor(final ChatChannel.Id channelId, final Person.Id personId,
            final ChatMessage.Id cursor, final Instant rowFloor) {
        return chatDao.saveCursor(channelId, personId, cursor, rowFloor);
    }
    // Drafts deliberately bypass the near cache: a just-sent message must clear the draft indicator on the
    // very next render, and per-person keys would only pollute the shared heap anyway.
    public Boolean saveChatDraft(
            final ChatChannel.Id channelId, final Person.Id personId, final ChatDraft draft) {
        return chatDao.saveDraft(channelId, personId, draft);
    }
    public Optional<ChatDraft> getChatDraft(final ChatChannel.Id channelId, final Person.Id personId) {
        return chatDao.getDraft(channelId, personId);
    }
    public Boolean deleteChatDraft(final ChatChannel.Id channelId, final Person.Id personId) {
        return chatDao.deleteDraft(channelId, personId);
    }
    /** Raw oldest-first rows after a cursor, for the unread count; never refills the chat's hot buffer. */
    public List<ChatMessage> getRawChatMessagesAfter(
            final ChatChannel.Id channelId, final ChatMessage.Id after, final int limit, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.rawMessagesAfter(channelId, after, limit));
    }
    public Optional<ChatMessage.Id> getChatCursor(
            final ChatChannel.Id channelId, final Person.Id personId, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.getCursor(channelId, personId));
    }
    public Map<String, String> getChatLastActivity(final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.lastActivity());
    }
    public Map<String, PhotoChatMeta> getPhotoChatMeta(final List<String> s3Keys, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.photoMeta(s3Keys));
    }
    /** Raw newest-first rows, unfiltered by visibility — plumbing for photo parent resolution, never display. */
    public List<ChatMessage> getRawChatMessagesBefore(
            final ChatChannel.Id channelId, final ChatMessage.Id before, final int limit, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.rawMessagesBefore(channelId, before, limit));
    }
    public Boolean invalidatePhotoChatMeta(final String s3Key) {
        return chatDao.invalidatePhotoMeta(s3Key);
    }
    public Boolean rollupPhotoToParent(final ChatChannel photoChannel) {
        return chatDao.rollupToParent(photoChannel);
    }
    public Optional<ChatChannel> purgeChatChannel(final ChatChannel.Id id) {
        return chatDao.purgeChannel(id);
    }
    public Boolean addGuestChatChannel(final Person.Id personId, final ChatChannel.Id channelId) {
        return chatDao.addGuestChannel(personId, channelId);
    }
    public Boolean removeGuestChatChannel(final Person.Id personId, final ChatChannel.Id channelId) {
        return chatDao.removeGuestChannel(personId, channelId);
    }
    public List<ChatChannel.Id> getGuestChatChannelIds(final Person.Id personId, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatDao.listGuestChannelIds(personId));
    }

    // Chat invites (see ChatInviteDAO)
    public Boolean saveChatInvite(final ChatInvite invite) {
        return chatInviteDao.saveInvite(invite);
    }
    public Optional<ChatInvite> getChatInvite(
            final ChatChannel.Id channelId, final String selector, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatInviteDao.getInvite(channelId, selector));
    }
    public List<ChatInvite> listChatInvites(final ChatChannel.Id channelId, final Cached cached) {
        return NearCacheContext.call(cached, () -> chatInviteDao.listInvites(channelId));
    }
    public Boolean deleteChatInvite(final ChatChannel.Id channelId, final String selector) {
        return chatInviteDao.deleteInvite(channelId, selector);
    }
    /** Counts one redemption; false only when the link no longer exists (revoked since it was read). */
    public boolean recordChatInviteUse(final ChatInvite invite) {
        return chatInviteDao.recordUse(invite);
    }

    // Bindings
    public Boolean saveBinding(final String id, final BindingType type,
            final String destId, final BindingType destType, final boolean bidirectionalBindings) {
        return bindingDao.saveBinding(id, type, destId, destType, bidirectionalBindings);
    }
    public List<String> getBindings(
            final String name, final BindingType type, final BindingType destType, final Cached cached) {
        return NearCacheContext.call(cached, () -> bindingDao.getBindings(name, type, destType));
    }
    public Boolean removeBinding(final String id, final BindingType type,
            final String destId, final BindingType destType, final boolean bidirectionalBindings) {
        return bindingDao.removeBinding(id, type, destId, destType, bidirectionalBindings);
    }

    /**
     * Every raw item of one table, read strongly consistently and never through a cache: the whole-table read of
     * the one-time ledger migration ({@code migrate/LedgerBindingCli}), which must see soft-deleted rows and the
     * stored JSON exactly as written, neither of which a domain DAO hands out. Read-only, and far too expensive
     * for a request: nothing a page or the API serves may call it. In local mode only the tables the fake backs
     * answer; the rest scan empty, because there the cache is the store.
     */
    public List<Map<String, AttributeValue>> scanTable(final String table) {
        return persistence.scanAll(scan -> scan.tableName(table).consistentRead(true));
    }

    /**
     * The invalidation scopes an operator (admin Settings, the REST endpoint, migration-script hooks) can
     * clear. Scopes rather than raw prefixes on purpose: {@code PERSON} knows it also means the email index
     * and the people search index -- key-layout knowledge that must not leak into shell scripts.
     */
    public enum CacheScope {
        PERSON, FAMILY, TRIP, TRIP_EVENT, REG, TX, TODO, PDV, PRIV, CONFIG, MEDIA, TEMPLATE, CONTENT,
        ORG, BINDING, LODGING, BUDGET, EXPENSE, WAIVER, STORE, CHAT_MEMBERS, AIRPORT, MAIL_PROBLEM, ALL
    }

    /**
     * Clears one scope's shared-cache namespaces -- Valkey and this JVM's near-cache heap (via
     * {@code clearNamespace}) -- then broadcasts the invalidation on
     * {@link CacheKeys#CACHE_INVAL_CHANNEL} so other instances drop their heap copies too. THE entry
     * point for making an out-of-band DynamoDB write visible; returns the cleared prefixes.
     */
    public List<String> invalidate(final CacheScope scope) {
        final List<String> prefixes = clearScope(scope);
        forgetLocalIndexLoads(prefixes);
        // Discover holds trips, organizations and settings already mapped: whatever was just made visible
        // may be in it, and marking it stale costs nothing when it was not.
        DiscoverIndex.getInstance().invalidate();
        CacheInvalidation.broadcast(cacheClient, prefixes);
        return prefixes;
    }

    /**
     * Forgets this instance's in-memory index loads that {@code prefixes} cover: after its own clear (a whole-cache
     * clear included, which does not go through the person scope) and when another instance's clear is broadcast
     * ({@code CacheInvalidationListener}).
     */
    public void forgetLocalIndexLoads(final List<String> prefixes) {
        personDao.forgetSearchLoad(prefixes);
    }

    /** How many clears covering the people search reached it: for the tests that pin both ways one arrives. */
    long peopleSearchClears() {
        return personDao.searchIndexClears();
    }

    private List<String> clearScope(final CacheScope scope) {
        return switch (scope) {
            case PERSON -> clearPersonScope();
            case FAMILY -> clearPrefix(CacheKeys.FAMILY_PREFIX);
            case TRIP -> clearTripScope();
            case TRIP_EVENT -> clearTripEventScope();
            case REG -> clearRegScope();
            case TX -> clearTxScope();
            case TODO -> clearTodoScope();
            case PDV -> clearPdvScope();
            case PRIV -> clearPrivScope();
            case CONFIG -> clearConfigScope();
            case MEDIA -> clearMediaScope();
            case TEMPLATE -> clearTemplateScope();
            case CONTENT -> clearContentScope();
            case ORG -> clearOrgScope();
            case BINDING -> clearBindingScope();
            case LODGING -> clearLodgingScope();
            case BUDGET -> clearPrefix(CacheKeys.BUDGET_PREFIX);
            case EXPENSE -> clearPrefix(CacheKeys.EXPENSE_PREFIX);
            case WAIVER -> clearWaiverScope();
            case STORE -> clearStoreScope();
            case CHAT_MEMBERS -> clearChatMembersScope();
            case AIRPORT -> clearAirportScope();
            case MAIL_PROBLEM -> clearMailProblemScope();
            case ALL -> clearAllScope();
        };
    }

    /**
     * The chat membership and guest-channel caches live under {@code chat:} (with the rest of chat), not {@code t1:},
     * but unlike the buffers, drafts and cursors there they are plain caches of {@code chat_members}: safe to drop,
     * and dropping them is the post-deploy step for rows an old task saved during a blue/green overlap.
     */
    private List<String> clearChatMembersScope() {
        cacheClient.clearNamespace(CacheKeys.CHAT_MEMBERS_PREFIX);
        cacheClient.clearNamespace(CacheKeys.CHAT_GUEST_CHANNELS_PREFIX);
        return List.of(CacheKeys.CHAT_MEMBERS_PREFIX, CacheKeys.CHAT_GUEST_CHANNELS_PREFIX);
    }

    /** "Clear caches": the data namespace, plus the chat caches that are pure copies of the table. */
    private List<String> clearAllScope() {
        final List<String> prefixes = new ArrayList<>(clearPrefix(CacheKeys.FORMAT_VERSION));
        prefixes.addAll(clearChatMembersScope());
        return prefixes;
    }

    private List<String> clearPrefix(final String prefix) {
        cacheClient.clearNamespace(prefix);
        return List.of(prefix);
    }

    private List<String> clearPersonScope() {
        personDao.clearCache();
        return List.of(CacheKeys.PERSON_PREFIX, CacheKeys.EMAIL_IDX, CacheKeys.PEOPLE_SEARCH);
    }

    private List<String> clearTripScope() {
        tripDao.clearCache();
        return List.of(CacheKeys.TRIP_PREFIX, CacheKeys.ORG_TRIPS_PREFIX, CacheKeys.ORG_TRIPS_ORGS,
                CacheKeys.ORG_TRIPS_LOADED);
    }

    private List<String> clearTripEventScope() {
        tripEventDao.clearCache();
        return List.of(CacheKeys.TRIP_EVENT_PREFIX);
    }

    private List<String> clearRegScope() {
        regDao.clearCache();
        return List.of(CacheKeys.REG_PREFIX);
    }

    private List<String> clearTxScope() {
        txDao.clearCache();
        return List.of(CacheKeys.TX_PREFIX);
    }

    private List<String> clearTodoScope() {
        todoDao.clearCache();
        return List.of(CacheKeys.TODO_PREFIX);
    }

    private List<String> clearPdvScope() {
        pdvDao.clearCache();
        return List.of(CacheKeys.PDV_PREFIX);
    }

    private List<String> clearPrivScope() {
        privDao.clearCache();
        return List.of(CacheKeys.PRIV_PREFIX, CacheKeys.PRIV_LOADED);
    }

    private List<String> clearConfigScope() {
        configDao.clearCache();
        return List.of(CacheKeys.CONFIG_PREFIX, CacheKeys.CONFIG_LOADED);
    }

    private List<String> clearMediaScope() {
        mediaDao.clearCache();
        return List.of(CacheKeys.MEDIA_PREFIX);
    }

    private List<String> clearTemplateScope() {
        templateDao.clearCache();
        return List.of(CacheKeys.TEMPLATE_PREFIX, CacheKeys.TEMPLATE_LOADED);
    }

    private List<String> clearContentScope() {
        contentDao.clearCache();
        return List.of(CacheKeys.CONTENT_PREFIX, CacheKeys.CONTENT_LOADED);
    }

    /** The airport list: after a script loads or corrects rows ({@code docs/airports.md}). */
    private List<String> clearAirportScope() {
        airportDao.clearCache();
        return List.of(CacheKeys.AIRPORT_PREFIX, CacheKeys.AIRPORT_LOADED);
    }

    /** The mail problems: after a script records or removes rows ({@code docs/mail-problems.md}). */
    private List<String> clearMailProblemScope() {
        mailProblemDao.clearCache();
        return List.of(CacheKeys.MAIL_PROBLEM_PREFIX, CacheKeys.MAIL_PROBLEM_LOADED);
    }

    /** Organizations, their memberships, and processor configs move together (one tenancy boundary). */
    private List<String> clearOrgScope() {
        orgDao.clearCache();
        cacheClient.clearNamespace(CacheKeys.ORG_MEMBER_PREFIX);
        cacheClient.clearNamespace(CacheKeys.PROCESSOR_PREFIX);
        return List.of(CacheKeys.ORG_PREFIX, CacheKeys.ORG_LOADED, CacheKeys.ORG_MEMBER_PREFIX,
                CacheKeys.PROCESSOR_PREFIX);
    }

    /**
     * Accommodations (whole-table hash), every trip's offers and reservations, every hotel's blocks and rate
     * plans.
     */
    private List<String> clearLodgingScope() {
        lodgingDao.clearCache();
        cacheClient.clearNamespace(CacheKeys.LODGING_OFFER_PREFIX);
        cacheClient.clearNamespace(CacheKeys.LODGING_RES_PREFIX);
        cacheClient.clearNamespace(CacheKeys.LODGING_BLOCK_PREFIX);
        cacheClient.clearNamespace(CacheKeys.LODGING_PLAN_PREFIX);
        return List.of(CacheKeys.LODGING_ACC_PREFIX, CacheKeys.LODGING_ACC_LOADED, CacheKeys.LODGING_OFFER_PREFIX,
                CacheKeys.LODGING_RES_PREFIX, CacheKeys.LODGING_BLOCK_PREFIX, CacheKeys.LODGING_PLAN_PREFIX);
    }

    /** An organization's documents and every trip's signatures. */
    private List<String> clearWaiverScope() {
        cacheClient.clearNamespace(CacheKeys.WAIVER_PREFIX);
        cacheClient.clearNamespace(CacheKeys.WAIVER_ACCEPT_PREFIX);
        return List.of(CacheKeys.WAIVER_PREFIX, CacheKeys.WAIVER_ACCEPT_PREFIX);
    }

    /** Every organization's store settings and catalog. Orders are not cached, so there is nothing of theirs. */
    private List<String> clearStoreScope() {
        cacheClient.clearNamespace(CacheKeys.STORE_SETTINGS_PREFIX);
        cacheClient.clearNamespace(CacheKeys.STORE_PRODUCT_PREFIX);
        return List.of(CacheKeys.STORE_SETTINGS_PREFIX, CacheKeys.STORE_PRODUCT_PREFIX);
    }

    private List<String> clearBindingScope() {
        bindingDao.clearCache();
        return List.of(CacheKeys.BIND_PREFIX);
    }

    /**
     * Drops every entry in the shared cache's data namespace (never a full FLUSH -- on ElastiCache Serverless that
     * would also wipe the distributed sessions). Used by tests and the admin "clear all caches" action; with the
     * shared cache this now flushes for every running instance at once, and broadcasts so other instances drop
     * their near-cache heap too.
     */
    public void clearAllCaches() {
        invalidate(CacheScope.ALL);
    }

    /**
     * The ONE configuration every stored row and cache blob is written and read with. Static, and touching no
     * datastore, so the offline migration tools parse a dump with exactly this mapper without building a DAO
     * (which would build the datastore clients): a copy of these lines would drift the day one is added here.
     */
    public static ObjectMapper createObjectMapper() {
        final ObjectMapper mapper = new ObjectMapper();
        mapper.setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL);
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        // Forward/backward compatibility: instances of different versions share the same Valkey cache blobs
        // (and DynamoDB rows), so reads must tolerate JSON written by a newer (or older) schema. Unknown JSON
        // properties are ignored rather than failing the read -- required for safe rolling deploys.
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        return mapper;
    }

    private static Persistence createTripPersistence() {
        final Persistence result;
        if (FakeData.isLocal()) {
            // Local development only -- don't talk to dynamo
            result = FakeData.createFakePersistence();
        } else {
            // The real deal
            result = new DynamoPersistence();
        }
        return result;
    }

    // In local mode the fake credentials are plaintext and nothing is persisted, so hashing needs no pepper -- and
    // resolving one would reach AWS Secrets Manager, which local dev and `mvn test` must never do (the same
    // isolation principle behind the cache's local opt-in). Only the real deployment resolves the configured pepper.
    private static PasswordHasher createPasswordHasher() {
        return FakeData.isLocal() ? new PasswordHasher(Pepper.none()) : PasswordHasher.getInstance();
    }
}

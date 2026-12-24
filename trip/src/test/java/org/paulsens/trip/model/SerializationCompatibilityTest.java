package org.paulsens.trip.model;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.paulsens.trip.action.BrandingPhotos;
import org.paulsens.trip.action.BudgetViews;
import org.paulsens.trip.action.ChatCommands;
import org.paulsens.trip.action.DateSpanForm;
import org.paulsens.trip.action.ExpenseViews;
import org.paulsens.trip.action.LedgerCommands;
import org.paulsens.trip.action.PaymentCommands;
import org.paulsens.trip.action.PrivacyView;
import org.paulsens.trip.action.ProfilePhotos;
import org.paulsens.trip.action.RegistrationCommands;
import org.paulsens.trip.action.ReminderViews;
import org.paulsens.trip.action.SpendCategoryCommands;
import org.paulsens.trip.action.SupportChatCommands;
import org.paulsens.trip.action.TripEventForm;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.chat.ChatPage;
import org.paulsens.trip.model.store.OrderAcceptance;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.OrderRefund;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.PendingOrder;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.ProductKind;
import org.paulsens.trip.model.store.ProductOption;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.ProductVisibility;
import org.paulsens.trip.model.store.StoreAccounts;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxLevel;
import org.paulsens.trip.model.store.TaxMode;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * Golden-stream compatibility: an object serialized by YESTERDAY's class must still read under today's.
 *
 * <p>Sessions live in Valkey and Redisson writes them with Kryo's {@code JavaSerializer} -- plain Java
 * serialization of everything in sessionScope and viewScope. {@link ModelSerializationTest} proves each class
 * can round-trip with itself; that says nothing about a stream written before the class changed, which is
 * what every live session is at the moment a deploy lands. So this test keeps one JDK-serialized instance per
 * session-borne type in {@code src/test/resources/serialized/<SimpleName>.ser}, written by the generator
 * below, and reads every one of them back on every build. Identity fields are compared with what the factory
 * wrote, so a stream that deserializes but reads garbage fails just like one that throws.
 *
 * <p><b>THE RULE, when this test fails after you changed a class:</b>
 * <ul>
 *   <li>If the change is <em>compatible</em> -- a new field with a safe default, a removed field -- keep the
 *       class's {@code serialVersionUID} and regenerate this class's fixture.</li>
 *   <li>If objects written before the change would be <em>UNSAFE</em> to read -- a field that must never be
 *       null, a changed meaning -- bump the class's {@code serialVersionUID} AND regenerate. The bump is a
 *       deliberate one-time re-login for every session holding that class, handled by
 *       {@code SessionRecoveryFilter}.</li>
 * </ul>
 *
 * <p>Regenerate (from {@code trip/trip}, then commit the {@code .ser} files with the change):
 * <pre>{@code mvn -q test -Dtest=SerializationCompatibilityTest -Dserialization.regenerate=true}</pre>
 *
 * <p>The pinning that introduced this test (2026-09-02) shifted every computed UID once, so the deploy that
 * shipped it was itself a one-time re-login for everyone -- see {@code docs/caching.md}.
 */
public class SerializationCompatibilityTest {

    /** System property that turns the {@link #regenerateIfAsked() generator} on; off by default. */
    static final String REGENERATE_PROPERTY = "serialization.regenerate";

    /** Relative to the module dir, which is surefire's working directory. */
    static final Path FIXTURE_DIR = Path.of("src", "test", "resources", "serialized");

    static final String REGENERATE_COMMAND = "cd trip/trip && mvn -q test -Dtest=SerializationCompatibilityTest"
            + " -D" + REGENERATE_PROPERTY + "=true";

    static final String RULE = "If the change is compatible (a new field with a safe default, a removed field)"
            + " keep the serialVersionUID and regenerate this class's fixture. If objects written before the change"
            + " would be UNSAFE to read (a field that must never be null, a changed meaning), bump the class's"
            + " serialVersionUID AND regenerate: the bump is a deliberate one-time re-login for every session"
            + " holding that class, handled by SessionRecoveryFilter. Regenerate with: " + REGENERATE_COMMAND;

    /**
     * One session-borne type: the reference instance the fixture holds, and the identity a read-back must
     * reproduce. The factory must be deterministic in the fields the identity reads.
     */
    record Fixture<T>(Class<T> type, Supplier<T> factory, Function<T, Object> identity) {

        String fileName() {
            return type.getSimpleName() + ".ser";
        }

        Object identityOf(final Object value) {
            return identity.apply(type.cast(value));
        }

        @Override
        public String toString() {
            return type.getSimpleName();
        }
    }

    private static <T> Fixture<T> of(final Class<T> type, final Supplier<T> factory,
            final Function<T, Object> identity) {
        return new Fixture<>(type, factory, identity);
    }

    private static final Instant WHEN = Instant.parse("2026-09-02T12:00:00Z");
    private static final LocalDateTime AT = LocalDateTime.of(2026, 9, 2, 12, 0);
    private static final Person.Id ADA = Person.Id.from("person-ada");
    private static final Person.Id BOB = Person.Id.from("person-bob");

    /**
     * Every type a page parks in viewScope or sessionScope, directly or inside another entry. Add a line here
     * for any new one (and run the regenerate command); the {@link ModelSerializationTest} pin ratchet catches
     * a missing {@code serialVersionUID}, this list is what catches an incompatible reshape.
     */
    private static final List<Fixture<?>> FIXTURES = List.of(
            of(AuditEvent.class, SerializationCompatibilityTest::auditEvent, AuditEvent::getActorEmail),
            of(AuditPage.class, SerializationCompatibilityTest::auditPage, p -> p.getEvents().get(0).getActorId()),
            of(AuditQuery.class, SerializationCompatibilityTest::auditQuery, AuditQuery::getActor),
            of(AuditScope.class, () -> AuditScope.org("acme"), AuditScope::orgId),
            of(Person.class, SerializationCompatibilityTest::person, p -> p.getId().getValue()),
            of(Trip.class, () -> Trip.builder().id("trip-rome").build(), Trip::getId),
            of(TripPageOptions.class, () -> new TripPageOptions("full-width", null, "#336699", Boolean.TRUE, null,
                    "https://cdn.example/page.css"), TripPageOptions::getStylesheetUrl),
            of(TripEvent.class, SerializationCompatibilityTest::tripEvent, TripEvent::getId),
            of(TripEventForm.class, SerializationCompatibilityTest::tripEventForm, TripEventForm::getEventId),
            of(ReminderViews.Form.class, SerializationCompatibilityTest::reminderForm, ReminderViews.Form::getName),
            of(DateSpanForm.class, SerializationCompatibilityTest::dateSpanForm, DateSpanForm::getStart),
            of(Registration.class, () -> new Registration("trip-rome", ADA, AT, Registration.Status.PENDING, null),
                    r -> r.getUserId().getValue()),
            of(Transaction.class, SerializationCompatibilityTest::transaction, t -> t.getUserId().getValue()),
            of(Organization.class, SerializationCompatibilityTest::organization, Organization::getName),
            of(SitePage.class, () -> new SitePage("mission", "Our Mission", null, "ABOUT", Map.of("es", "Mision"),
                    "PRIVILEGE", "HIDE", null, "@about", Boolean.TRUE, "contentAdmin", "about"), SitePage::name),
            of(Family.class, SerializationCompatibilityTest::family, Family::getId),
            of(ContentInstance.class, SerializationCompatibilityTest::contentInstance, ContentInstance::getId),
            of(ContentTemplate.class, SerializationCompatibilityTest::contentTemplate, ContentTemplate::getId),
            of(MediaItem.class, SerializationCompatibilityTest::mediaItem, MediaItem::getId),
            of(BadgeImage.class, () -> new BadgeImage("badgeImages/trip-rome/1.jpg", "Rome"), BadgeImage::getKey),
            of(TripPicture.class, () -> new TripPicture("tripPictures/trip-rome/1", "Rome", 1920, 1280, "#336699"),
                    TripPicture::getKey),
            of(Accommodation.class, SerializationCompatibilityTest::accommodation, Accommodation::getName),
            of(ReservationOffer.class, SerializationCompatibilityTest::reservationOffer, ReservationOffer::getName),
            of(Reservation.class, SerializationCompatibilityTest::reservation, Reservation::getNotes),
            of(RoomBlock.class, SerializationCompatibilityTest::roomBlock, RoomBlock::getReason),
            of(RateSchedule.class, SerializationCompatibilityTest::rateSchedule, RateSchedule::getNightlyCents),
            of(CostExtra.class, SerializationCompatibilityTest::costExtra, CostExtra::getLabel),
            of(Concession.class, SerializationCompatibilityTest::concession, Concession::getReason),
            of(RatePlan.class, SerializationCompatibilityTest::ratePlan, RatePlan::getName),
            of(TripBudget.class, SerializationCompatibilityTest::tripBudget, TripBudget::getTripId),
            of(BudgetLine.class, SerializationCompatibilityTest::budgetLine, BudgetLine::getName),
            of(BudgetLodgingLine.class, SerializationCompatibilityTest::budgetLodgingLine, BudgetLodgingLine::getLabel),
            of(BudgetViews.InputsForm.class, SerializationCompatibilityTest::inputsForm,
                    BudgetViews.InputsForm::getPeople),
            of(BudgetViews.LineForm.class, SerializationCompatibilityTest::lineForm, BudgetViews.LineForm::getName),
            of(BudgetViews.LodgingLineForm.class, SerializationCompatibilityTest::lodgingLineForm,
                    BudgetViews.LodgingLineForm::getOfferId),
            of(TripExpenseReport.class, SerializationCompatibilityTest::expenseReport, TripExpenseReport::getTripId),
            of(AdvanceEntry.class, SerializationCompatibilityTest::advanceEntry, AdvanceEntry::getCurrency),
            of(ExpenseViews.AdvanceForm.class, SerializationCompatibilityTest::advanceForm,
                    ExpenseViews.AdvanceForm::getType),
            of(ExpenseLine.class, SerializationCompatibilityTest::expenseLine, ExpenseLine::getDescription),
            of(CurrencyRate.class, () -> CurrencyRate.builder().code("EUR").perUsdMicros(830_000L).build(),
                    CurrencyRate::getPerUsdMicros),
            of(ExpenseViews.HeaderForm.class, SerializationCompatibilityTest::headerForm,
                    ExpenseViews.HeaderForm::getSubmittedBy),
            of(ExpenseViews.ExpenseForm.class, SerializationCompatibilityTest::expenseForm,
                    ExpenseViews.ExpenseForm::getDescription),
            of(ExpenseViews.CurrencyForm.class, SerializationCompatibilityTest::currencyForm,
                    ExpenseViews.CurrencyForm::getCode),
            of(ExpensePayment.class, SerializationCompatibilityTest::expensePayment, ExpensePayment::getMethod),
            // The category editor of the budget and expense pages, frozen in their view (2026-12-23).
            of(SpendCategoryCommands.ListForm.class, SerializationCompatibilityTest::categoryListForm,
                    form -> form.getRows().get(0).getCode()),
            of(ExpenseViews.PaymentForm.class, SerializationCompatibilityTest::paymentForm,
                    ExpenseViews.PaymentForm::getMethod),
            of(Payment.class, SerializationCompatibilityTest::payment, Payment::getOrderRef),
            of(Privilege.class, () -> new Privilege("peopleAdmin", "People admin", List.of(ADA)), Privilege::getId),
            of(TodoItem.class, SerializationCompatibilityTest::todoItem, TodoItem::getDataId),
            of(ChatPage.class, SerializationCompatibilityTest::chatPage, ChatPage::getCursor),
            of(RegistrationCommands.RegRow.class,
                    () -> new RegistrationCommands.RegRow("person-ada", AT, "Pending", "party-1"),
                    RegistrationCommands.RegRow::getUserId),
            of(ChatCommands.ChatSummary.class, SerializationCompatibilityTest::chatSummary,
                    s -> s.channel().getId().getValue()),
            of(PrivacyView.class, SerializationCompatibilityTest::privacyView, PrivacyView::getEmail),
            of(PaymentCommands.Quote.class, PaymentCommands.Quote::new, PaymentCommands.Quote::getProcessorLabel),
            of(PaymentCommands.Completion.class, PaymentCommands.Completion::new,
                    PaymentCommands.Completion::getDryRunLines),
            of(PaymentCommands.Start.class, PaymentCommands.Start::new, PaymentCommands.Start::getTotalFormatted),
            // The payment page's per-trip boxes (2026-12), frozen in its view.
            of(PaymentCommands.PayForm.class, () -> new PaymentCommands.PayForm(List.of(new PaymentCommands.PayLine(
                    "L0", "person-ada", new LedgerCommands.PayTrip("trip-golden", "Golden Trip", -5000L, false, true))),
                    true), form -> form.lines().get(0).trip().title()),
            of(ProfilePhotos.Slot.class, () -> new ProfilePhotos.Slot(1, "profile/person-ada/1-3.jpg", "/u/1"),
                    ProfilePhotos.Slot::key),
            of(BrandingPhotos.Version.class,
                    () -> new BrandingPhotos.Version("org/acme/branding/logo-2.png", "/u/logo", "logo", 2L, "today"),
                    BrandingPhotos.Version::key),
            of(SupportChatCommands.SupportMessage.class,
                    () -> new SupportChatCommands.SupportMessage("Ada", "2026-09-02 12:00", "Hello"),
                    SupportChatCommands.SupportMessage::author),
            // The store's models (docs/store.md): a pending order rides a Payment, the rest are page rows.
            of(StoreSettings.class, SerializationCompatibilityTest::storeSettings, StoreSettings::getName),
            of(StoreAccounts.class, () -> StoreAccounts.builder().sales("Shop Sales").build(), StoreAccounts::getSales),
            of(PickupLocation.class, SerializationCompatibilityTest::pickupLocation, PickupLocation::getName),
            of(TaxLevel.class, () -> new TaxLevel("State", 62_500), TaxLevel::getLabel),
            of(StoreProduct.class, SerializationCompatibilityTest::storeProduct, StoreProduct::getTitle),
            of(ProductOption.class, SerializationCompatibilityTest::productOption, ProductOption::getName),
            of(StoreVariant.class, SerializationCompatibilityTest::storeVariant, StoreVariant::getVariantId),
            of(PendingOrder.class, SerializationCompatibilityTest::pendingOrder, PendingOrder::getOrderNumber),
            of(StoreOrder.class, SerializationCompatibilityTest::storeOrder, StoreOrder::getOrderNumber),
            of(OrderLine.class, SerializationCompatibilityTest::orderLine, OrderLine::getTitle),
            of(OrderRefund.class, () -> new OrderRefund(AT.plusDays(3), 4547L, 347L), OrderRefund::getCents),
            of(OrderAcceptance.class, SerializationCompatibilityTest::orderAcceptance, OrderAcceptance::getTermsSha256),
            of(PickupSnapshot.class, () -> PickupSnapshot.of(pickupLocation()), PickupSnapshot::getJurisdictionLabel));

    // ------------------------------------------------------------------ factories (deterministic)

    private static AuditEvent auditEvent() {
        return new AuditEvent(WHEN, AuditAction.LOGIN, AuditOutcome.SUCCESS, "ada@example.com", "person-ada",
                "person", "bob@example.com", "person-bob", "signed in", null);
    }

    private static AuditPage auditPage() {
        return new AuditPage(List.of(auditEvent()), LocalDate.of(2026, 9, 1), true, 0);
    }

    private static AuditQuery auditQuery() {
        return AuditQuery.builder().before(WHEN).actor("ada@example.com").action(AuditAction.LOGIN)
                .outcome(AuditOutcome.SUCCESS).scope(AuditScope.org("acme")).build();
    }

    private static Person person() {
        return Person.builder().id(ADA).first("Ada").last("Lovelace").build();
    }

    private static DateSpanForm dateSpanForm() {
        final DateSpanForm span = new DateSpanForm();
        span.setStart(AT);
        span.setEnd(AT.plusDays(9));
        return span;
    }

    private static TripEventForm tripEventForm() {
        final TripEventForm form = new TripEventForm();
        form.setMode(TripEventForm.EDIT);
        form.setEventId("event-1");
        form.setType("FLIGHT");
        form.setFrom("PDX");
        form.setTo("FCO");
        form.setFlightNumber("AS 123");
        form.setStart(AT);
        form.setEnd(AT.plusHours(9));
        form.getParticipants().add(ADA);
        return form;
    }

    /** The Communications page's message dialog, parked in its view between the dialog's requests. */
    private static ReminderViews.Form reminderForm() {
        final ReminderViews.Form form = new ReminderViews.Form();
        form.setId("reminder-1");
        form.setName("Flight check-in");
        form.setAnchor("FIRST_FLIGHT");
        form.setUnit("HOURS");
        form.setDays(25);
        form.setSubject("Check in");
        form.setBody("<p>Hi</p>");
        return form;
    }

    private static TripEvent tripEvent() {
        return new TripEvent("event-1", null, "Arrival", "Gate B", AT, AT.plusHours(2), new ArrayList<>(List.of(ADA)),
                new HashMap<>(Map.of(ADA, "confirmed")));
    }

    private static Transaction transaction() {
        return new Transaction(null, ADA, "group-1", Transaction.Type.Tx, Transaction.TransactionType.Payment, AT,
                12.5f, "deposit", "first payment");
    }

    private static Organization organization() {
        final Organization org = Organization.builder().id(Organization.Id.from("org-acme")).name("Acme Inc")
                .abbreviation("Acme").contactEmail("info@acme.example").adminIds(List.of(ADA)).createdBy(ADA)
                .created(AT).version(3L).build();
        org.setSpendCategories(List.of(SpendCategory.of(SpendCategories.AIRFARE, "Airfare"),
                new SpendCategory(SpendCategories.LEADER, "Leader", "LDR-1", true, SpendCategories.AIRFARE, false),
                new SpendCategory(SpendCategories.GENERAL, "Misc", null, false, null, true)));
        return org;
    }

    private static Accommodation accommodation() {
        return Accommodation.builder().id(Accommodation.Id.from("acc-pansion")).name("Pansion")
                .address(new Address("Podbrdo 25", "Medjugorje", null, "88266")).email("info@pansion.example")
                .roomTypes(List.of(RoomType.builder().id("rt-double").name("Double").build()))
                .rooms(List.of(Room.builder().id("room-114").roomNumber("114").floor("1").roomTypeId("rt-double")
                        .mapRegion(Room.MapRegion.rect(10, 10, 5, 5)).build()))
                .floorMaps(List.of(new FloorMap("1", "media-1"))).createdBy(ADA).created(AT).build();
    }

    private static ReservationOffer reservationOffer() {
        return ReservationOffer.builder().id(ReservationOffer.Id.from("offer-double")).tripId("trip-rome")
                .name("Double room").accommodationId(Accommodation.Id.from("acc-pansion")).roomTypeId("rt-double")
                .tripEventId("event-1").nightlyPriceCents(5500).cost(rateSchedule()).costExtras(List.of(costExtra()))
                .ratePlanId("plan-autumn").ratePlanVersion(2L).defaultStart(AT).defaultEnd(AT.plusDays(3))
                .createdBy(ADA).created(AT).build();
    }

    private static RateSchedule rateSchedule() {
        return RateSchedule.builder().pricingModel(PricingModel.PER_ROOM).nightlyCents(5000)
                .overrides(Map.of("2026-09-03", 6000L)).build();
    }

    private static CostExtra costExtra() {
        return CostExtra.builder().label("City tax").basis(CostExtra.Basis.PER_PERSON_NIGHT).amountCents(250).build();
    }

    private static Concession concession() {
        return Concession.builder().kind(Concession.Kind.PERCENT).percentBps(1000).reason("Loyal pilgrim").by(ADA)
                .at(AT).build();
    }

    private static RatePlan ratePlan() {
        return RatePlan.builder().id(RatePlan.Id.from("plan-autumn"))
                .accommodationId(Accommodation.Id.from("acc-pansion")).name("Autumn rate")
                .roomTypeIds(List.of("rt-double")).validFrom(AT.toLocalDate()).validUntil(AT.toLocalDate().plusDays(30))
                .cost(rateSchedule()).costExtras(List.of(costExtra()))
                .linkedTripIds(List.of("trip-rome")).createdBy(ADA).created(AT).version(2L).build();
    }

    private static BudgetLine budgetLine() {
        return BudgetLine.builder().id("line-guide").kind(BudgetLineKind.SHARED).category(SpendCategories.LEADER)
                .categoryPart(SpendCategories.AIRFARE).name("Guide").amountCents(144_000).note("includes tip")
                .payee("Guide").build();
    }

    private static BudgetLodgingLine budgetLodgingLine() {
        return BudgetLodgingLine.builder().id("lodging-1").offerId("offer-double").label("Pansion · Double room")
                .nights(10).people(46).rooms(28).singles(10).payee("Huanita").note("rooms held").build();
    }

    private static TripBudget tripBudget() {
        return TripBudget.builder().tripId("trip-rome").orgId("org-acme").people(46).tripNights(10)
                .perPersonBudgetCents(40_000).toBillCents(100_000).lines(List.of(budgetLine()))
                .lodging(List.of(budgetLodgingLine())).createdBy(ADA).created(AT).version(2L).build();
    }

    private static BudgetViews.InputsForm inputsForm() {
        final BudgetViews.InputsForm form = new BudgetViews.InputsForm();
        form.setPeople(46);
        form.setTripNights(10);
        form.setPerPersonBudget(400.0);
        form.setToBill(1000.0);
        return form;
    }

    private static BudgetViews.LineForm lineForm() {
        final BudgetViews.LineForm form = new BudgetViews.LineForm();
        form.setId("line-guide");
        form.setName("Guide");
        form.setAmount(1440.0);
        form.setPayee("Guide");
        return form;
    }

    private static BudgetViews.LodgingLineForm lodgingLineForm() {
        final BudgetViews.LodgingLineForm form = new BudgetViews.LodgingLineForm();
        form.setOfferId("offer-double");
        form.setNights(10);
        form.setPeople(46);
        form.setRooms(28);
        form.setNeedsRooms(true);
        return form;
    }

    private static ExpenseLine expenseLine() {
        return ExpenseLine.builder().id("expense-candles").date(AT.toLocalDate()).category(SpendCategories.LEADER)
                .categoryPart(SpendCategories.AIRFARE)
                .description("Candles").currency("EUR").amountMinor(2_300L).budgetLineId("line-guide")
                .note("for the consecration").receiptIds(List.of("receipt-1")).paidStatus(ExpensePaidStatus.REIMBURSED)
                .build();
    }

    private static SpendCategoryCommands.ListForm categoryListForm() {
        final SpendCategoryCommands.Row row = new SpendCategoryCommands.Row();
        row.setId(SpendCategories.LEADER);
        row.setName("Leader");
        row.setCode("LDR-1");
        row.setTwoPart(true);
        row.setOwnPartId(SpendCategories.AIRFARE);
        final SpendCategoryCommands.ListForm form = new SpendCategoryCommands.ListForm();
        form.setVersion(4L);
        form.setOrgName("Acme Inc");
        form.setRows(new ArrayList<>(List.of(row)));
        form.setSelectedId(SpendCategories.LEADER);
        form.setRenaming(true);
        form.setNameTry("Group leader");
        form.setProblem("Name required");
        return form;
    }

    private static ExpensePayment expensePayment() {
        return ExpensePayment.builder().id("payment-1").date(AT.toLocalDate()).amountCents(-50_000L)
                .method("Zelle").note("Less the advance").lineIds(List.of("expense-candles")).recordedById(ADA)
                .recordedBy("Ada Lovelace").recordedOn(AT).build();
    }

    private static ExpenseViews.PaymentForm paymentForm() {
        final ExpenseViews.PaymentForm form = new ExpenseViews.PaymentForm();
        form.setId("payment-1");
        form.setDate(AT.toLocalDate());
        form.setAmount(-500.0);
        form.setMethod("Zelle");
        form.setLineIds(new ArrayList<>(List.of("expense-candles")));
        return form;
    }

    private static TripExpenseReport expenseReport() {
        return TripExpenseReport.builder().tripId("trip-rome").orgId("org-acme").submittedBy("Ada Lovelace")
                .submittedById(ADA).submittedOn(AT).advances(List.of(advanceEntry())).paymentInstructions("Zelle")
                .currencies(List.of(CurrencyRate.builder().code("EUR").perUsdMicros(830_000L).build()))
                .lines(List.of(expenseLine())).payments(List.of(expensePayment())).receiptIds(List.of("receipt-0"))
                .createdBy(ADA).created(AT).version(3L).build();
    }

    private static ExpenseViews.HeaderForm headerForm() {
        final ExpenseViews.HeaderForm form = new ExpenseViews.HeaderForm();
        form.setSubmittedBy("Ada Lovelace");
        form.setPaymentInstructions("Zelle");
        return form;
    }

    private static AdvanceEntry advanceEntry() {
        return AdvanceEntry.builder().id("advance-1").type(AdvanceType.PARTICIPANT).date(AT.toLocalDate())
                .currency("EUR").amountMinor(8_300L).note("handed over in Rome").fields(Map.of("from", "Ada"))
                .personIds(List.of(ADA.getValue())).transaction(AdvanceEntry.RecordedTransaction.builder()
                        .txId("tx-1").personId(ADA.getValue()).amountCents(10_000L).recordedOn(AT).build()).build();
    }

    private static ExpenseViews.AdvanceForm advanceForm() {
        final ExpenseViews.AdvanceForm form = new ExpenseViews.AdvanceForm();
        form.setType("PARTICIPANT");
        form.setAmount(83.0);
        form.setCurrency("EUR");
        form.setPersonIds(new ArrayList<>(List.of(ADA.getValue())));
        form.setRecordTransaction(true);
        form.setTransactionLine("A payment of $100.00 was recorded for Ada Lovelace on Oct 7, 2026.");
        form.setTransactionId("tx-1");
        return form;
    }

    private static ExpenseViews.ExpenseForm expenseForm() {
        final ExpenseViews.ExpenseForm form = new ExpenseViews.ExpenseForm();
        form.setId("expense-candles");
        form.setDate(AT.toLocalDate());
        form.setDescription("Candles");
        form.setCurrency("EUR");
        form.setAmount(23.0);
        form.setPaidStatus("ORG");
        return form;
    }

    private static ExpenseViews.CurrencyForm currencyForm() {
        final ExpenseViews.CurrencyForm form = new ExpenseViews.CurrencyForm();
        form.setCode("EUR");
        form.setRate(0.83);
        form.setExisting(true);
        return form;
    }

    private static RoomBlock roomBlock() {
        return RoomBlock.builder().id(RoomBlock.Id.from("block-1"))
                .accommodationId(Accommodation.Id.from("acc-pansion")).roomIds(List.of("room-114"))
                .start(AT.toLocalDate()).end(AT.toLocalDate().plusDays(3)).reason("another group")
                .createdBy(ADA).created(AT).build();
    }

    private static Reservation reservation() {
        return Reservation.builder().id(Reservation.Id.from("res-1")).tripId("trip-rome")
                .offerId(ReservationOffer.Id.from("offer-double")).accommodationId(Accommodation.Id.from("acc-pansion"))
                .occupants(List.of(ADA, BOB)).start(AT).end(AT.plusDays(3)).roomId("room-114").notes("late arrival")
                .priceConcession(concession()).createdBy(ADA).created(AT).build();
    }

    private static Family family() {
        return Family.builder().id(Family.Id.from("family-1")).memberIds(List.of(ADA, BOB)).managerIds(List.of(ADA))
                .build();
    }

    private static ContentInstance contentInstance() {
        return new ContentInstance("content-1", "home.events", "Title", "template-1", 3,
                new HashMap<>(Map.of("a", "v")), AT, 2, 1, AT, "person-ada", null, null, true, Boolean.FALSE);
    }

    private static ContentTemplate contentTemplate() {
        final ContentTemplate template = new ContentTemplate("template-1", 3, "Name", "Desc", "<p>{{a}}</p>",
                List.of(new Placeholder("a", Placeholder.Type.RICH_TEXT, "A", "hint", true)), AT, "person-ada");
        template.setTags(List.of("hero", "banner"));
        template.setChildOnly(true);
        template.setFullWidth(true);
        return template;
    }

    private static MediaItem mediaItem() {
        return new MediaItem("media-1", "downloads/x.pdf", "T", "D", "application/pdf", 5L, "home-docs", 0, AT,
                "person-ada", null, Boolean.FALSE);
    }

    private static Payment payment() {
        final Payment payment = Payment.builder().tripId("trip-rome").orgId("org-acme").payerId(ADA)
                .processorConfigId("cfg-1").processorType(ProcessorType.PAYPAL)
                .allocations(List.of(new Payment.Allocation(BOB, 47500L))).donationCents(100000L)
                .feesPaidBy(FeesPaidBy.PAYER).creditFeeCents(7500L).donationFeeCents(5000L).totalChargedCents(250000L)
                .sandbox(true).orderRef("ORDER-1").captureId("CAP-1").capturedGrossCents(250000L)
                .actualFeeCents(12500L).status(Payment.Status.CAPTURED).createdAt(AT).capturedAt(AT.plusMinutes(5))
                .txIds(List.of("t1", "t2")).build();
        payment.setAllowedMethodTypes(List.of("card", "us_bank_account"));
        return payment;
    }

    private static TodoItem todoItem() {
        return TodoItem.builder().tripId("trip-rome").dataId(DataId.from("todo-1")).description("Pack").build();
    }

    private static ChatPage chatPage() {
        return new ChatPage(List.of(), Map.of(), ChatMessage.Id.of(1_700_000_000_000L), 3L, 7L, false, false,
                Map.of(), WHEN);
    }

    private static ChatCommands.ChatSummary chatSummary() {
        final ChatChannel channel = new ChatChannel(ChatChannel.Id.forTrip("trip-rome"), "trip-rome",
                ChatChannel.Kind.TRIP, "Rome 2027", null, null, null, WHEN, "person-ada", null, null);
        return new ChatCommands.ChatSummary(channel, "Rome 2027", WHEN.toEpochMilli(), true, false, 3);
    }

    private static PrivacyView privacyView() {
        return PrivacyView.of(person(), person(), false);
    }

    private static PickupLocation pickupLocation() {
        return PickupLocation.builder().id("PKCFPW0001").name("Welcome Desk").address("100 Example Street")
                .instructions("Sundays").jurisdictionLabel("Texas state and local sales tax").ratePpm(82_500)
                .levels(List.of(new TaxLevel("State", 62_500), new TaxLevel("Local", 20_000)))
                .taxableOverrides(Map.of(TaxCategory.FOOD, Boolean.FALSE)).build();
    }

    private static StoreSettings storeSettings() {
        final StoreSettings settings = StoreSettings.builder().orgId("org-acme").enabled(true).name("Acme Store")
                .timeZone("America/Chicago")
                .categories(List.of("Apparel")).collectsTax(true).taxMode(TaxMode.MANUAL)
                .pickupLocations(List.of(pickupLocation())).notifyEmails(List.of("store@acme.example"))
                .updatedBy(ADA).updated(AT).version(2L).build();
        // Setter-populated, like Payment.checkout: who the seller is.
        settings.setSellerAddress("200 Sample Avenue\nRiverton, OR 97000");
        settings.setSellerEmail("orders@acme.example");
        settings.setSellerPhone("555-0100");
        return settings;
    }

    private static ProductOption productOption() {
        return ProductOption.builder().name("Color").values(List.of("Navy", "Heather Gray"))
                .swatches(Map.of("Navy", "#1f2a44")).build();
    }

    private static StoreVariant storeVariant() {
        return StoreVariant.builder().variantId("VHDY000001").optionValues(List.of("M", "Navy")).priceCents(4200L)
                .compareAtCents(4800L).sku("HOODIE-M-NVY").weightGrams(450).pictureIndex(0).active(false).build();
    }

    private static StoreProduct storeProduct() {
        return StoreProduct.builder().orgId("org-acme").productId("PRDHDY0001").title("Pilgrim Hoodie")
                .descriptionHtml("<p>Warm.</p>")
                .pictures(List.of(
                        new TripPicture("storePictures/org-acme/PRDHDY0001/1", "Hoodie", 1920, 1920, "#1f2a44")))
                .status(ProductStatus.ACTIVE).kind(ProductKind.PHYSICAL).category("Apparel").tags(List.of("hoodie"))
                .taxCategory(TaxCategory.CLOTHING).options(List.of(productOption()))
                .variants(List.of(storeVariant())).availableUntil(AT.plusDays(90)).maxPerOrder(10).featured(true)
                .sortOrder(1).pickupNote("At the airport")
                .finalSale(true).tripIds(List.of("trip-rome")).visibility(ProductVisibility.TRAVELERS)
                .firstActiveAt(AT).createdBy(ADA).created(AT).updated(AT).version(3L).build();
    }

    private static OrderLine orderLine() {
        return OrderLine.builder().productId("PRDHDY0001").variantId("VHDY000001").title("Pilgrim Hoodie")
                .options(Map.of("Size", "M")).sku("HOODIE-M-NVY").category("Apparel").unitCents(4200L).quantity(2)
                .taxCategory(TaxCategory.CLOTHING).taxableCents(8400L).ratePpm(82_500).taxCents(693L).finalSale(true)
                .tripIds(List.of("trip-rome")).pickupNote("At the airport").build();
    }

    private static OrderAcceptance orderAcceptance() {
        return OrderAcceptance.builder().termsDocId("doc-terms").termsVersion(2).termsSha256("aa11")
                .refundDocId("doc-refund").refundVersion(1).refundSha256("bb22").acceptedAt(AT).ip("203.0.113.7")
                .userAgent("Test/1.0").build();
    }

    private static PendingOrder pendingOrder() {
        return PendingOrder.builder().orderId("20260902120000-pay-1").orderNumber("0902-7K3Q")
                .lines(List.of(orderLine())).pickup(PickupSnapshot.of(pickupLocation())).subtotalCents(8400L)
                .taxCents(693L).totalCents(9093L).taxMode(TaxMode.MANUAL).acceptance(orderAcceptance()).createdAt(AT)
                .build();
    }

    private static StoreOrder storeOrder() {
        final StoreOrder order = StoreOrder.builder().orderId("20260902120000-pay-1").orderNumber("0902-7K3Q")
                .paymentId("pay-1").orgId("org-acme").buyerId(ADA).buyerName("Ada Lovelace")
                .buyerEmail("ada@example.com").sellerName("Acme Inc")
                .sellerAddress("200 Sample Avenue\nRiverton, OR 97000").sellerEmail("orders@acme.example")
                .lines(List.of(orderLine()))
                .pickup(PickupSnapshot.of(pickupLocation())).subtotalCents(8400L).taxCents(693L).totalCents(9093L)
                .taxMode(TaxMode.MANUAL).acceptance(orderAcceptance()).status(OrderStatus.PICKED_UP)
                .readyAt(AT.plusDays(1)).pickedUpAt(AT.plusDays(2)).pickedUpBy(BOB).refundedCents(4547L)
                .refundedTaxCents(347L).createdAt(AT).version(4L).build();
        // Setter-populated, like Payment.checkout: the dated refund behind the two cumulative figures.
        order.addRefund(AT.plusDays(3), 4547L, 347L);
        return order;
    }

    // ------------------------------------------------------------------ the generator

    /**
     * Writes every fixture into {@link #FIXTURE_DIR} when {@code -Dserialization.regenerate=true}; a no-op
     * otherwise. Runs before the reads so one invocation both regenerates and verifies.
     */
    @BeforeClass
    public void regenerateIfAsked() throws IOException {
        if (Boolean.getBoolean(REGENERATE_PROPERTY)) {
            writeAll(FIXTURE_DIR);
        }
    }

    static void writeAll(final Path dir) throws IOException {
        Files.createDirectories(dir);
        for (final Fixture<?> fixture : FIXTURES) {
            try (OutputStream file = Files.newOutputStream(dir.resolve(fixture.fileName()));
                    ObjectOutputStream out = new ObjectOutputStream(file)) {
                out.writeObject(fixture.factory().get());
            }
        }
    }

    static Object read(final Path file) throws IOException, ClassNotFoundException {
        try (InputStream in = Files.newInputStream(file); ObjectInputStream objects = new ObjectInputStream(in)) {
            return objects.readObject();
        }
    }

    // ------------------------------------------------------------------ the tests

    @DataProvider
    public Object[][] fixtures() {
        final Object[][] rows = new Object[FIXTURES.size()][];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = new Object[] {FIXTURES.get(i)};
        }
        return rows;
    }

    @Test(dataProvider = "fixtures")
    public void aStreamWrittenByAnEarlierBuildStillReads(final Fixture<?> fixture) throws Exception {
        final Path file = FIXTURE_DIR.resolve(fixture.fileName());
        Assert.assertTrue(Files.isRegularFile(file),
                "No fixture for " + fixture + " at " + file + ". Generate it with: " + REGENERATE_COMMAND);
        final Object revived;
        try {
            revived = read(file);
        } catch (final IOException | ClassNotFoundException | RuntimeException e) {
            throw new AssertionError(fixture + ": a stream written by an earlier build no longer reads ("
                    + e + "). " + RULE, e);
        }
        Assert.assertNotNull(revived, fixture + " read back as null");
        Assert.assertEquals(revived.getClass(), fixture.type(), fixture + " read back as the wrong type");
        final Object expected = fixture.identityOf(fixture.factory().get());
        Assert.assertNotNull(expected, fixture + ": the factory must set the identity field");
        Assert.assertEquals(fixture.identityOf(revived), expected,
                fixture + ": the stream deserialized but its identity fields read back wrong. " + RULE);
    }

    @Test
    public void fixtureFileNamesAreUnique() {
        final Set<String> names = new HashSet<>();
        for (final Fixture<?> fixture : FIXTURES) {
            Assert.assertTrue(names.add(fixture.fileName()), "Two fixtures would share " + fixture.fileName());
        }
    }

    /** The generator is the other half of the contract; a broken one would silently orphan every fixture. */
    @Test
    public void theGeneratorWritesEveryFixtureAndEachReadsBack() throws Exception {
        final Path dir = Files.createTempDirectory("serialized");
        try {
            writeAll(dir);
            for (final Fixture<?> fixture : FIXTURES) {
                final Path file = dir.resolve(fixture.fileName());
                Assert.assertTrue(Files.size(file) > 0, fixture + " was not written");
                Assert.assertEquals(fixture.identityOf(read(file)), fixture.identityOf(fixture.factory().get()));
            }
        } finally {
            try (Stream<Path> files = Files.walk(dir)) {
                files.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
    }

    @Test
    public void theRuleNamesBothOutcomesAndTheCommand() {
        Assert.assertTrue(RULE.contains("keep the serialVersionUID"));
        Assert.assertTrue(RULE.contains("bump the class's serialVersionUID AND regenerate"));
        Assert.assertTrue(RULE.contains("SessionRecoveryFilter"));
        Assert.assertTrue(RULE.contains("-D" + REGENERATE_PROPERTY + "=true"));
    }
}

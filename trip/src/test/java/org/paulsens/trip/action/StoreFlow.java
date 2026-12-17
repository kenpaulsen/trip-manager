package org.paulsens.trip.action;

import jakarta.faces.application.FacesMessage;
import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.FakeStore;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.store.OrderAcceptance;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.pay.PaymentMailer;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PaymentProcessors;
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.pay.StoreMailer;
import org.paulsens.trip.store.CartCodec;
import org.paulsens.trip.store.CartLine;

/**
 * The store's money path wired for one caller, for the tests that drive a cart through the FAKE processor
 * (docs/store.md): the three beans that build each other lazily in production ({@code StoreCheckoutCommands},
 * {@code PaymentCommands}, {@code StoreOrders}) over the real local store, with the real {@code StoreMailer} on a
 * {@code MailCommands} whose one {@code send} is captured (local mode sends nothing anyway). The caller holds
 * whatever privilege rows the store has for them, so Ken (user2) is CFPW's Store Admin here as on the pages.
 *
 * <p>The clock is the test's to move ({@link #at}): the order id, the acceptance and each dated refund entry read it.
 */
public final class StoreFlow {
    /** The checkout page's address as the page hands it to {@code begin}. */
    public static final String PAGE_URL = "http://localhost/store/checkout.jsf";
    /** The seeded cart of the golden order: 2 hoodies (M, Navy), a rosary and a journal. $116.95 + $9.65 tax. */
    public static final List<CartLine> GOLDEN_CART = List.of(new CartLine(FakeStore.HOODIE_M_NAVY_VARIANT_ID, 2),
            new CartLine(FakeStore.ROSARY_VARIANT_ID, 1), new CartLine(FakeStore.JOURNAL_VARIANT_ID, 1));
    public static final long GOLDEN_SUBTOTAL = 11695L;
    public static final long GOLDEN_TAX = 965L;
    public static final long GOLDEN_TOTAL = 12660L;
    /** Where and what the buyer's assent came from, on every request this fixture stands in for. */
    public static final String REMOTE_ADDR = "203.0.113.9";
    public static final String USER_AGENT = "StoreFlowTest/1.0";

    private final Person buyer;
    private final Supplier<Caller> callerSource;
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
    private final MailCommands mail;
    private final PaymentMailer tripMailer = Mockito.mock(PaymentMailer.class);
    private final AuditCommands audit = Mockito.spy(new AuditCommands());
    private final PaymentCommands payments;
    private final StoreOrders orders;
    private final StoreCheckoutCommands checkout;

    private StoreFlow(final Person buyer, final Supplier<Caller> callerSource,
            final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors,
            final PaymentRecorder recorder, final MailCommands mail, final StoreOrders ordersOverride) {
        this.buyer = buyer;
        this.callerSource = callerSource;
        this.mail = mail;
        final StoreAccess access = new StoreAccess(callerSource);
        final StoreMailer mailer = new StoreMailer(mail, StoreFlow::personOf);
        final StoreOrders[] hooks = new StoreOrders[1];
        this.payments = new PaymentCommands(callerSource, new OrgCommands(callerSource), audit, recorder, processors,
                () -> tripMailer, () -> new CheckoutCommands(callerSource), () -> hooks[0]);
        final StoreOrders real = new StoreOrders(callerSource, access, () -> payments, () -> mailer, this::nowUtc);
        this.orders = real;
        hooks[0] = ordersOverride == null ? real : ordersOverride;
        this.checkout = new StoreCheckoutCommands(callerSource, access, () -> payments, () -> hooks[0],
                () -> new WaiverCommands(callerSource), now::get);
    }

    /** The flow for a stored person, through the REDIRECT fake (CFPW's seeded default processor). */
    public static StoreFlow of(final Person buyer) {
        return of(buyer, PaymentProcessors::forConfig);
    }

    /** The flow for a stored person through the processors handed in (the INLINE fake, a mock). */
    public static StoreFlow of(final Person buyer,
            final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors) {
        return of(buyer, processors, new PaymentRecorder());
    }

    /** The flow with the ledger recorder handed in too: a test's seam into the middle of a record. */
    public static StoreFlow of(final Person buyer,
            final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors,
            final PaymentRecorder recorder) {
        return new StoreFlow(buyer, () -> TenancyFixtures.callerFor(buyer), processors, recorder, capturingMail(),
                null);
    }

    /** The flow for a caller built by the test (a site administrator, nobody signed in). */
    public static StoreFlow as(final Person buyer, final Supplier<Caller> callerSource) {
        return new StoreFlow(buyer, callerSource, PaymentProcessors::forConfig, new PaymentRecorder(),
                capturingMail(), null);
    }

    /**
     * Another caller's beans over THIS flow's mail and nothing else shared: the webhook (the system caller), an
     * administrator's Finish, a second task racing the first. One mail capture, so "exactly one confirmation"
     * counts every door.
     */
    public StoreFlow door(final Supplier<Caller> otherCaller,
            final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors,
            final PaymentRecorder recorder) {
        return new StoreFlow(buyer, otherCaller, processors, recorder, mail, null);
    }

    /** This flow's caller and mail with the order hooks replaced: for counting the calls the pipeline makes. */
    public StoreFlow withHooks(final StoreOrders hooks,
            final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors) {
        return new StoreFlow(buyer, callerSource, processors, new PaymentRecorder(), mail, hooks);
    }

    /**
     * Ken (user2) as he signs in NOW, CFPW's Store Admin. The grant is made here: the seed grants it once, to the
     * Ken of that moment, and every test class that calls {@code FakeData.initFakeData} mints the personas anew
     * (the org-scoped seed grants are not repeated on a re-seed), so in a suite run the seeded grant is on a row
     * nobody signs in as. Idempotent.
     */
    public static Person ken() {
        // From the seed's own list, not by address: the address index is written behind a save, and right after
        // a re-seed it may still name the Ken before this one.
        final Person ken = FakeData.getFakePeople().stream()
                .filter(person -> "user2@example.com".equals(person.getEmail())).findFirst().orElseThrow();
        if (!TenancyFixtures.asSiteAdmin().grantOrgPrivilege(FakeData.CFPW_ORG_ID, ken.getId(),
                PrivilegeCommands.STORE_ADMIN)) {
            throw new IllegalStateException("Ken could not be made CFPW's Store Admin");
        }
        return ken;
    }

    /**
     * A real {@code MailCommands} whose sends go nowhere and are there to be verified. A background send runs
     * inline, so a test that counts sends ("exactly one confirmation") counts them when the call returns.
     */
    public static MailCommands capturingMail() {
        final MailCommands mail = Mockito.spy(new MailCommands());
        Mockito.doReturn(null).when(mail).send(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any());
        Mockito.doAnswer(StoreFlow::runInline).when(mail).later(ArgumentMatchers.any(), ArgumentMatchers.any());
        return mail;
    }

    private static Thread runInline(final InvocationOnMock call) {
        call.<Runnable>getArgument(1).run();
        return Thread.currentThread();
    }

    private static Person personOf(final Person.Id personId) {
        return personId == null ? null : DAO.getInstance().getPerson(personId, Cached.YES).orElse(null);
    }

    // ------------------------------------------------------------------ the parts

    public Person buyer() {
        return buyer;
    }

    public PaymentCommands payments() {
        return payments;
    }

    public StoreOrders orders() {
        return orders;
    }

    public StoreCheckoutCommands checkout() {
        return checkout;
    }

    public MailCommands mail() {
        return mail;
    }

    /** The trip payments' mailer: an order never goes through it. */
    public PaymentMailer tripMailer() {
        return tripMailer;
    }

    public AuditCommands audit() {
        return audit;
    }

    /** Moves this flow's clock: what "now" is to checkout and to the order's refund entries. */
    public StoreFlow at(final LocalDateTime utc) {
        now.set(utc.toInstant(ZoneOffset.UTC));
        return this;
    }

    public LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(now.get(), ZoneOffset.UTC);
    }

    // ------------------------------------------------------------------ driving a checkout

    /** The buyer's assent to CFPW's policies as published now, from the fixture's address and browser. */
    public OrderAcceptance accepted(final String orgId) {
        return checkout.acceptanceFor(orgId, REMOTE_ADDR, USER_AGENT);
    }

    /** Starts a checkout of {@code lines} at {@code orgId}'s only pickup location, outside any page request. */
    public PaymentCommands.Start start(final String orgId, final List<CartLine> lines, final long expectedCents) {
        return checkout.start(orgId, lines, null, expectedCents, accepted(orgId), false, PAGE_URL);
    }

    /** Starts and completes the golden cart at CFPW; answers the recorded payment's id. */
    public String buyGolden() {
        final PaymentCommands.Start started = start(FakeData.CFPW_ORG_ID, GOLDEN_CART, GOLDEN_TOTAL);
        if (started == null) {
            throw new IllegalStateException("The golden cart did not start");
        }
        final String status = checkout.complete(FakeData.CFPW_ORG_ID, started.getPaymentId(), null).getStatus();
        if (!"recorded".equals(status)) {
            throw new IllegalStateException("The golden cart was not recorded: " + status);
        }
        return started.getPaymentId();
    }

    public Payment payment(final String paymentId) {
        return DAO.getInstance().getPayment(paymentId).orElseThrow();
    }

    /** The order a recorded payment wrote, read fresh; null when there is none. */
    public StoreOrder orderOf(final String paymentId) {
        final Payment payment = payment(paymentId);
        return DAO.getInstance().getStoreOrder(payment.getOrgId(), payment.getOrder().getOrderId()).orElse(null);
    }

    /** The buyer's live ledger rows that belong to this payment, in id order. */
    public List<Transaction> rowsOf(final String paymentId) {
        return rowsOf(buyer.getId(), paymentId);
    }

    public static List<Transaction> rowsOf(final Person.Id personId, final String paymentId) {
        return new TransactionsCommands().getTransactions(personId).stream()
                .filter(tx -> tx.getTxId().startsWith(paymentId))
                .sorted(Comparator.comparing(Transaction::getTxId))
                .toList();
    }

    // ------------------------------------------------------------------ what was mailed

    /** One captured send. */
    public record Sent(String from, String to, String bcc, String replyTo, String subject, String body) {
    }

    /** Every mail this flow (and its other doors) sent so far, in order. */
    public List<Sent> sent() {
        return sentThrough(mail);
    }

    /** Every mail sent through a {@link #capturingMail()} so far, in order. */
    public static List<Sent> sentThrough(final MailCommands mail) {
        final ArgumentCaptor<String> from = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> to = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> bcc = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> replyTo = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        Mockito.verify(mail, Mockito.atLeast(0)).send(from.capture(), to.capture(), bcc.capture(),
                replyTo.capture(), subject.capture(), body.capture(), ArgumentMatchers.any());
        final List<Sent> all = new ArrayList<>();
        for (int index = 0; index < to.getAllValues().size(); index++) {
            all.add(new Sent(from.getAllValues().get(index), to.getAllValues().get(index),
                    bcc.getAllValues().get(index), replyTo.getAllValues().get(index),
                    subject.getAllValues().get(index), body.getAllValues().get(index)));
        }
        return all;
    }

    /** The mails sent to one address. */
    public List<Sent> sentTo(final String address) {
        return sent().stream().filter(mailed -> address.equals(mailed.to())).toList();
    }

    // ------------------------------------------------------------------ a page request with a cart cookie

    /**
     * One page request, as the cart cookie's reader and writer see it: the cookie the browser sent, the response
     * the next one is written to, the request map the per-request memos live in, and the growl. The smallest
     * Faces seam {@code StoreCartCookies} works against. Close it: the context is thread-bound.
     */
    public static final class PageRequest implements AutoCloseable {
        private final Map<String, Object> requestMap = new HashMap<>();
        private final Map<String, Object> cookies = new HashMap<>();
        private final List<Cookie> written = new ArrayList<>();
        private final FacesContext ctx = Mockito.mock(FacesContext.class);
        private final HttpServletResponse response = Mockito.mock(HttpServletResponse.class);

        private PageRequest() {
            final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
            Mockito.when(request.getRemoteAddr()).thenReturn(REMOTE_ADDR);
            Mockito.when(request.getHeader("User-Agent")).thenReturn(USER_AGENT);
            Mockito.doAnswer(call -> written.add(call.getArgument(0))).when(response)
                    .addCookie(ArgumentMatchers.any());
            final ExternalContext external = Mockito.mock(ExternalContext.class);
            Mockito.when(external.getRequestMap()).thenReturn(requestMap);
            Mockito.when(external.getRequestCookieMap()).thenReturn(cookies);
            Mockito.when(external.getRequest()).thenReturn(request);
            Mockito.when(external.getResponse()).thenReturn(response);
            Mockito.when(ctx.getExternalContext()).thenReturn(external);
            TestFaces.install(ctx);
        }

        /** A request whose browser holds no cart. */
        public static PageRequest open() {
            return new PageRequest();
        }

        /** A request whose browser sent {@code lines} as {@code orgId}'s cart cookie. */
        public static PageRequest withCart(final String orgId, final List<CartLine> lines) {
            final PageRequest request = new PageRequest();
            final String name = CartCodec.cookieName(orgId);
            request.cookies.put(name, new Cookie(name, CartCodec.format(lines)));
            return request;
        }

        /** The response is already on its way: nothing more can be written to it. */
        public PageRequest committed() {
            Mockito.when(response.isCommitted()).thenReturn(true);
            return this;
        }

        /** The cart as the rest of this request reads it: what was written, else what the browser sent. */
        public List<CartLine> cart(final String orgId) {
            return StoreCartCookies.lines(orgId);
        }

        /** The Set-Cookie headers this request answered, in order. */
        public List<Cookie> written() {
            return written;
        }

        /** The growl: each message's one line (the summary). */
        public List<String> growls() {
            final ArgumentCaptor<FacesMessage> messages = ArgumentCaptor.forClass(FacesMessage.class);
            Mockito.verify(ctx, Mockito.atLeast(0)).addMessage(ArgumentMatchers.any(), messages.capture());
            return messages.getAllValues().stream().map(FacesMessage::getSummary).toList();
        }

        @Override
        public void close() {
            TestFaces.clear();
        }
    }
}

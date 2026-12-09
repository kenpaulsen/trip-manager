package org.paulsens.trip.action;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.FakeStore;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.store.CartCodec;
import org.paulsens.trip.store.CartLine;
import org.paulsens.trip.store.QuoteNotice;
import org.paulsens.trip.store.QuoteProblem;
import org.paulsens.trip.store.QuoteProblem.Code;
import org.paulsens.trip.store.TaxResult;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertTrue;

/**
 * The cart's words ({@code docs/store.md}, {@code StoreCartCommands}; {@code docs/i18n.md}): every problem,
 * notice and exempt reason a quote can carry has its own whole sentence in English, Spanish and Croatian, never
 * a raw key and never English standing in for a translation; and a count takes the plural form its language
 * needs, Croatian's three included.
 */
public class StoreCartWordsTest {

    private static final String CFPW = FakeData.CFPW_ORG_ID;
    private static final String ROSARY = FakeStore.ROSARY_VARIANT_ID;
    private static final String JOURNAL = FakeStore.JOURNAL_VARIANT_ID;
    private static final Locale ES = Language.Spanish.getLocale();
    private static final Locale HR = Language.Croatian.getLocale();
    private static final SiteContext SITE = SiteContext.shared("localhost");
    private static final String A_MORNING = "2027-02-15T09:00";
    private static final String END_OF_A_DAY = "2027-03-01T23:59";

    private final StoreCartCommands cart = CartShop.cartOf(CartShop.anonymous());

    @BeforeClass
    public void seedTheStores() {
        FakeData.addFakeData();
    }

    @Test
    public void everyProblemHasItsEnglishSentence() {
        final Map<Code, String> english = new EnumMap<>(Code.class);
        english.put(Code.UNKNOWN_ITEM, "This item is no longer in the store.");
        english.put(Code.NOT_FOR_SALE, "This item is no longer for sale.");
        english.put(Code.VARIANT_UNAVAILABLE, "This option is not available.");
        english.put(Code.NOT_VISIBLE, "This item is only for people who are signed in or for the travelers of a trip.");
        english.put(Code.NOT_OPEN_YET, "Ordering opens Feb 15, 2027 9:00 AM.");
        english.put(Code.ORDERING_CLOSED, "Ordering closed Feb 15, 2027 9:00 AM.");
        english.put(Code.BELOW_MINIMUM, "The minimum order of this item is 3.");
        english.put(Code.ABOVE_MAXIMUM, "The most you can order of this item is 3.");
        english.put(Code.OUT_OF_STOCK, "Only 3 are left.");
        english.put(Code.EMPTY_CART, "Your cart is empty.");
        english.put(Code.STORE_CLOSED, "This store is not taking orders right now.");
        english.put(Code.NO_PICKUP_LOCATION,
                "This store has no pickup location right now, so orders cannot be placed.");
        english.put(Code.PICKUP_UNAVAILABLE, "That pickup location is no longer available. Choose another.");
        for (final Code code : Code.values()) {
            assertEquals(cart.problemText(problem(code)), english.get(code), code.name());
            assertEquals(StoreCartCommands.problemTextIn(Locale.ENGLISH, problem(code)), english.get(code));
        }
    }

    /** Iterates the enum, so a new code without its line in all three bundles fails here. */
    @Test
    public void everyProblemIsASentenceOfItsOwnInEveryLanguage() {
        for (final Code code : Code.values()) {
            final String english = StoreCartCommands.problemTextIn(Locale.ENGLISH, problem(code));
            for (final Language language : Language.values()) {
                final String text = StoreCartCommands.problemTextIn(language.getLocale(), problem(code));
                assertWorded(text, code + " in " + language);
                assertEquals(inLanguage(language.getLocale(), bean -> bean.problemText(problem(code))), text,
                        "the bean answers in the language of the request");
                if (language != Language.English) {
                    assertNotEquals(text, english, code + " is still English in " + language);
                }
            }
        }
    }

    @Test
    public void everyNoticeIsWordedInEveryLanguage() {
        for (final QuoteNotice.Code code : QuoteNotice.Code.values()) {
            final String english = cart.noticeText(notice(code));
            for (final Language language : Language.values()) {
                final String text = inLanguage(language.getLocale(), bean -> bean.noticeText(notice(code)));
                assertWorded(text, code + " in " + language);
                if (code == QuoteNotice.Code.PICKUP_NOTE) {
                    assertEquals(text, "Handed out at the airport", "the organization's own words, never translated");
                } else if (language != Language.English) {
                    assertNotEquals(text, english, code + " is still English in " + language);
                }
            }
        }
        assertEquals(cart.noticeText(QuoteNotice.of(QuoteNotice.Code.ORDER_BY, END_OF_A_DAY)),
                "Order by March 1, 2027.", "a window that closes at the end of a day is named by the day");
        assertEquals(cart.noticeText(QuoteNotice.of(QuoteNotice.Code.ORDER_BY, A_MORNING)),
                "Order by Feb 15, 2027 9:00 AM.");
        assertEquals(cart.noticeText(QuoteNotice.of(QuoteNotice.Code.ORDER_BY, "Friday")), "Order by Friday.",
                "text that is no date is shown as it is");
        assertEquals(cart.noticeText(QuoteNotice.of(QuoteNotice.Code.FINAL_SALE)),
                "Final sale: no returns or exchanges.");
        assertEquals(cart.noticeText(QuoteNotice.of(QuoteNotice.Code.TRIP_GEAR)), "Trip gear");
        assertEquals(cart.noticeText(QuoteNotice.of(QuoteNotice.Code.LOW_STOCK, 2)), "Only 2 left");
        assertEquals(cart.noticeText(QuoteNotice.of(QuoteNotice.Code.PICKUP_NOTE)), "", "a note nobody wrote");
    }

    /** The reasons are {@code TaxResult}'s string constants: read off the class, so a new one is asked for too. */
    @Test
    public void everyExemptReasonIsASentenceInEveryLanguage() throws IllegalAccessException {
        final List<String> reasons = exemptReasons();
        assertEquals(Set.copyOf(reasons), Set.of(TaxResult.NOT_COLLECTED, TaxResult.NO_DESTINATION,
                TaxResult.CATEGORY_EXEMPT, TaxResult.NON_TAXABLE));
        for (final String reason : reasons) {
            final String english = cart.exemptText(reason);
            for (final Language language : Language.values()) {
                final String text = inLanguage(language.getLocale(), bean -> bean.exemptText(reason));
                assertWorded(text, reason + " in " + language);
                if (language != Language.English) {
                    assertNotEquals(text, english, reason + " is still English in " + language);
                }
            }
        }
        assertEquals(cart.exemptText(TaxResult.NOT_COLLECTED), "This store does not collect sales tax.");
        assertEquals(cart.exemptText(TaxResult.NO_DESTINATION), "Tax is worked out once you choose a pickup location.");
        assertEquals(cart.exemptText(TaxResult.CATEGORY_EXEMPT), "Not taxed at this pickup location.");
        assertEquals(cart.exemptText(TaxResult.NON_TAXABLE), "Not taxable.");
    }

    @Test
    public void nothingToSayIsSaidAsNothingNeverAsAKey() {
        assertEquals(cart.problemText(null), "");
        assertEquals(StoreCartCommands.problemTextIn(HR, null), "");
        assertEquals(cart.problemText(new QuoteProblem(null, "3")), "");
        assertEquals(cart.noticeText(null), "");
        assertEquals(cart.noticeText(new QuoteNotice(null, "3")), "");
        assertEquals(cart.exemptText(null), "");
        assertEquals(cart.exemptText(""), "");
        assertEquals(cart.exemptText("A_REASON_FROM_A_LATER_BUILD"), "", "a stored line may hold a later build's code");
    }

    @Test
    public void aCountThatIsNoNumberReadsAsNone() {
        assertEquals(cart.problemText(QuoteProblem.of(Code.OUT_OF_STOCK)), "This item is sold out.");
        assertEquals(cart.problemText(QuoteProblem.of(Code.OUT_OF_STOCK, "many")), "This item is sold out.");
        assertEquals(cart.problemText(QuoteProblem.of(Code.OUT_OF_STOCK, 0)), "This item is sold out.");
        assertEquals(cart.problemText(QuoteProblem.of(Code.OUT_OF_STOCK, 1)), "Only 1 is left.");
        assertEquals(cart.problemText(QuoteProblem.of(Code.OUT_OF_STOCK, " 4 ")), "Only 4 are left.");
        assertEquals(cart.problemText(QuoteProblem.of(Code.NOT_OPEN_YET)), "Ordering opens .");
        assertEquals(cart.problemText(QuoteProblem.of(Code.ORDERING_CLOSED, END_OF_A_DAY)),
                "Ordering closed March 1, 2027.");
    }

    /** Croatian has three forms: 1 (and 21), 2 to 4 (and 22), and everything else (5, and 11 to 14). */
    @Test
    public void croatianCountsWhatIsLeftInItsThreeForms() {
        assertEquals(leftInCroatian(0), "Ovaj je artikl rasprodan.");
        assertEquals(leftInCroatian(1), "Preostao je samo 1.");
        for (final int few : new int[] {2, 3, 4, 22}) {
            assertEquals(leftInCroatian(few), "Preostala su samo " + few + ".");
        }
        for (final int many : new int[] {5, 11, 12, 14, 20}) {
            assertEquals(leftInCroatian(many), "Preostalo je samo " + many + ".");
        }
        assertEquals(leftInCroatian(21), "Preostao je samo 21.");
        assertEquals(inLanguage(HR, bean -> bean.noticeText(QuoteNotice.of(QuoteNotice.Code.LOW_STOCK, 1))),
                "Preostao je samo 1");
        assertEquals(inLanguage(HR, bean -> bean.noticeText(QuoteNotice.of(QuoteNotice.Code.LOW_STOCK, 3))),
                "Preostala su samo 3");
        assertEquals(inLanguage(HR, bean -> bean.noticeText(QuoteNotice.of(QuoteNotice.Code.LOW_STOCK, 5))),
                "Preostalo je samo 5");
        assertEquals(inLanguage(ES, bean -> bean.problemText(QuoteProblem.of(Code.OUT_OF_STOCK, 1))), "Solo queda 1.");
        assertEquals(inLanguage(ES, bean -> bean.problemText(QuoteProblem.of(Code.OUT_OF_STOCK, 2))),
                "Solo quedan 2.");
    }

    /** What a command says, in the reader's language: 1 artikl, 2 to 4 artikla, 5 artikala. */
    @Test
    public void croatianCountsTheCartInItsThreeForms() {
        assertEquals(saidIn(HR, "", bean -> bean.add(CFPW, ROSARY, 1)),
                "Olive Wood Rosary: dodano. Košarica: 1 artikl.");
        for (final int few : new int[] {2, 3, 4}) {
            assertEquals(saidIn(HR, "", bean -> bean.add(CFPW, ROSARY, few)),
                    "Olive Wood Rosary: dodano " + few + ". Košarica: " + few + " artikla.");
        }
        assertEquals(saidIn(HR, "", bean -> bean.add(CFPW, ROSARY, 5)),
                "Olive Wood Rosary: dodano 5. Košarica: 5 artikala.");
        assertEquals(saidIn(HR, "v1|VRSY000001:20", bean -> bean.add(CFPW, JOURNAL, 1)),
                "Trip Journal: dodano. Košarica: 21 artikl.");
        assertEquals(saidIn(HR, "v1|VJRN000001:1", bean -> bean.remove(CFPW, JOURNAL)),
                "Trip Journal: uklonjeno iz košarice. Vaša je košarica prazna.");
        assertEquals(saidIn(HR, "v1|VJRN000001:1|VRSY000001:3", bean -> bean.remove(CFPW, JOURNAL)),
                "Trip Journal: uklonjeno iz košarice. Košarica: 3 artikla.");
        assertEquals(saidIn(HR, "v1|VRSY000001:2", bean -> bean.setQty(CFPW, ROSARY, 12)),
                "Olive Wood Rosary: količina 12. Košarica: 12 artikala.");
    }

    @Test
    public void croatianCountsTheUnavailableLinesInItsThreeForms() {
        assertEquals(saidIn(HR, stale(1), bean -> bean.removeUnavailable(CFPW)),
                "Uklonjen je 1 nedostupan artikl. Košarica: 1 artikl.");
        assertEquals(saidIn(HR, stale(2), bean -> bean.removeUnavailable(CFPW)),
                "Uklonjena su 2 nedostupna artikla. Košarica: 1 artikl.");
        assertEquals(saidIn(HR, stale(5), bean -> bean.removeUnavailable(CFPW)),
                "Uklonjeno je 5 nedostupnih artikala. Košarica: 1 artikl.");
        assertEquals(saidIn(HR, "v1|VRSY000001:1", bean -> bean.removeUnavailable(CFPW)),
                "Sve što je u vašoj košarici može se naručiti.");
    }

    @Test
    public void spanishSaysWhatACommandDid() {
        assertEquals(saidIn(ES, "", bean -> bean.add(CFPW, ROSARY, 1)),
                "Olive Wood Rosary: se agregó. Carrito: 1 artículo.");
        assertEquals(saidIn(ES, "", bean -> bean.add(CFPW, ROSARY, 2)),
                "Olive Wood Rosary: se agregaron 2. Carrito: 2 artículos.");
        assertEquals(saidIn(ES, stale(2), bean -> bean.removeUnavailable(CFPW)),
                "Se quitaron 2 artículos no disponibles. Carrito: 1 artículo.");
        assertEquals(saidIn(ES, "v1|VRSY000001:1", bean -> bean.clear(CFPW)), "Tu carrito está vacío.");
    }

    // ------------------------------------------------------------------ helpers

    /** A problem of {@code code} carrying the kind of detail the quote gives it. */
    private static QuoteProblem problem(final Code code) {
        return switch (code) {
            case NOT_OPEN_YET, ORDERING_CLOSED -> QuoteProblem.of(code, A_MORNING);
            case BELOW_MINIMUM, ABOVE_MAXIMUM, OUT_OF_STOCK -> QuoteProblem.of(code, 3);
            default -> QuoteProblem.of(code);
        };
    }

    private static QuoteNotice notice(final QuoteNotice.Code code) {
        return switch (code) {
            case ORDER_BY -> QuoteNotice.of(code, A_MORNING);
            case LOW_STOCK -> QuoteNotice.of(code, 3);
            case PICKUP_NOTE -> QuoteNotice.of(code, "Handed out at the airport");
            default -> QuoteNotice.of(code);
        };
    }

    private static List<String> exemptReasons() throws IllegalAccessException {
        final List<String> reasons = new ArrayList<>();
        for (final Field field : TaxResult.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == String.class) {
                reasons.add((String) field.get(null));
            }
        }
        return reasons;
    }

    /** A sentence somebody wrote: not blank, no raw key, no unfilled placeholder. */
    private static void assertWorded(final String text, final String what) {
        assertFalse(text == null || text.isBlank(), what + " says nothing");
        assertFalse(text.contains("???") || text.contains("feedback."), what + " answers a raw key: " + text);
        assertFalse(text.contains("{") || text.contains("}"), what + " left a placeholder unfilled: " + text);
    }

    /** What the bean answers to a request whose reader's language is {@code locale}. */
    private String inLanguage(final Locale locale, final Function<StoreCartCommands, String> ask) {
        return TenancyFixtures.onSite(SITE, locale, () -> ask.apply(cart));
    }

    private String leftInCroatian(final int left) {
        return inLanguage(HR, bean -> bean.problemText(QuoteProblem.of(Code.OUT_OF_STOCK, left)));
    }

    /**
     * The last sentence a command says to a reader of {@code locale}, on a request whose browser holds
     * {@code held} as CFPW's cart ("" for none). The command must succeed.
     */
    private String saidIn(final Locale locale, final String held, final Predicate<StoreCartCommands> command) {
        try (CartRequest request = held.isEmpty() ? CartRequest.open() : CartRequest.sending(CFPW, held)) {
            assertTrue(TenancyFixtures.onSite(SITE, locale, () -> command.test(cart)));
            final List<String> said = request.said();
            return said.get(said.size() - 1);
        }
    }

    /** A cart of one rosary and {@code count} lines no store sells. */
    private static String stale(final int count) {
        final List<CartLine> lines = new ArrayList<>();
        lines.add(new CartLine(ROSARY, 1));
        for (int i = 0; i < count; i++) {
            lines.add(new CartLine("VZZ000000" + i, 1));
        }
        return CartCodec.format(lines);
    }
}

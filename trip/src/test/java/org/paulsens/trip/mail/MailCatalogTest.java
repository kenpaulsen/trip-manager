package org.paulsens.trip.mail;

import java.util.List;
import java.util.Locale;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.i18n.Text;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/** The trip's automatic emails, declared once ({@code docs/content-templates.md}, "The mail catalog"). */
public class MailCatalogTest {
    @Test
    public void aTripHasTheEmailsItsCheckoutAndPaymentsCallFor() {
        assertEquals(MailCatalog.forTrip(false, false),
                List.of(MailCatalog.REGISTRATION_RECEIVED, MailCatalog.REGISTRATION_APPROVED));
        assertEquals(MailCatalog.forTrip(true, false), List.of(MailCatalog.REGISTRATION_RECEIVED,
                MailCatalog.REGISTRATION_APPROVED, MailCatalog.CHECKOUT_CONFIRMATION));
        assertEquals(MailCatalog.forTrip(true, true), List.of(MailCatalog.values()), "in the order declared");
        assertFalse(MailCatalog.forTrip(false, true).contains(MailCatalog.CHECKOUT_CONFIRMATION));
        assertTrue(MailCatalog.forTrip(false, true).contains(MailCatalog.BANK_VERIFY));
    }

    /** Every entry is a shipped email with a name and a "when" in each language the site speaks. */
    @Test
    public void everyEntryIsAShippedEmailWithItsWords() {
        for (final MailCatalog entry : MailCatalog.values()) {
            assertTrue(StarterTemplates.IDS.contains(entry.templateId()), entry.templateId());
            for (final Locale locale : List.of(Locale.ENGLISH, Locale.forLanguageTag("es"),
                    Locale.forLanguageTag("hr"))) {
                assertFalse(Text.forLocale(locale, entry.nameKey()).startsWith("???"), entry + " " + locale);
                assertFalse(Text.forLocale(locale, entry.whenKey()).startsWith("???"), entry + " " + locale);
            }
        }
        assertEquals(Text.forLocale(Locale.ENGLISH, MailCatalog.BANK_VERIFY.nameKey()), "Confirm your bank account");
    }
}

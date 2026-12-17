package org.paulsens.trip.mail;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.paulsens.trip.content.NoticeStarters;
import org.paulsens.trip.content.PageVersions;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.TemplateKind;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/** Every email the system sends, declared once ({@code docs/content-templates.md}, "The mail catalog"). */
public class MailCatalogTest {
    @Test
    public void aTripHasTheEmailsItsCheckoutAndPaymentsCallFor() {
        assertEquals(MailCatalog.forTrip(false, false),
                List.of(MailCatalog.REGISTRATION_RECEIVED, MailCatalog.REGISTRATION_APPROVED));
        assertEquals(MailCatalog.forTrip(true, false), List.of(MailCatalog.REGISTRATION_RECEIVED,
                MailCatalog.REGISTRATION_APPROVED, MailCatalog.CHECKOUT_CONFIRMATION));
        assertEquals(MailCatalog.forTrip(true, true), List.of(MailCatalog.REGISTRATION_RECEIVED,
                MailCatalog.REGISTRATION_APPROVED, MailCatalog.CHECKOUT_CONFIRMATION,
                MailCatalog.PAYMENT_CONFIRMATION, MailCatalog.PAYMENT_FAILED, MailCatalog.BANK_VERIFY),
                "in the order declared, and nothing the trip does not send on its own");
        assertFalse(MailCatalog.forTrip(false, true).contains(MailCatalog.CHECKOUT_CONFIRMATION));
        assertTrue(MailCatalog.forTrip(false, true).contains(MailCatalog.BANK_VERIFY));
    }

    /**
     * Every entry has a name and a "when" in each language the site speaks, and an editable one is a shipped
     * email; one the code builds has no template (the journey lists it read only).
     */
    @Test
    public void everyEntryHasItsWordsAndAnEditableOneIsAShippedEmail() {
        for (final MailCatalog entry : MailCatalog.values()) {
            if (entry.isEditable()) {
                assertTrue(StarterTemplates.IDS.contains(entry.templateId()), entry.templateId());
            }
            for (final Locale locale : List.of(Locale.ENGLISH, Locale.forLanguageTag("es"),
                    Locale.forLanguageTag("hr"))) {
                assertFalse(Text.forLocale(locale, entry.nameKey()).startsWith("???"), entry + " " + locale);
                assertFalse(Text.forLocale(locale, entry.whenKey()).startsWith("???"), entry + " " + locale);
            }
        }
        assertEquals(Text.forLocale(Locale.ENGLISH, MailCatalog.BANK_VERIFY.nameKey()), "Confirm your bank account");
    }

    /**
     * The sign-in code is the code's own, never offered for editing: a wrong word there locks people out. Every other
     * email is editable since phase 6, the office notices and the chat's mail included.
     */
    @Test
    public void onlyTheSignInCodeIsNotEditable() {
        final List<MailCatalog> fixed = Arrays.stream(MailCatalog.values()).filter(e -> !e.isEditable()).toList();
        assertEquals(fixed, List.of(MailCatalog.SIGN_IN_CODE));
        assertNull(MailCatalog.SIGN_IN_CODE.templateId());
        for (final MailCatalog entry : List.of(MailCatalog.CHAT_MENTION, MailCatalog.CHAT_PHOTO,
                MailCatalog.CHAT_DIGEST, MailCatalog.ACCOUNT_CREATED_NOTICE, MailCatalog.ACCOUNT_DELETED_NOTICE)) {
            assertTrue(entry.isEditable(), entry.name());
            assertTrue(NoticeStarters.IDS.contains(entry.templateId()), entry.name());
        }
    }

    /** No two entries claim one email, and every shipped email that is sent is in the catalog. */
    @Test
    public void eachEmailIsDeclaredOnce() {
        final List<String> ids = Arrays.stream(MailCatalog.values()).map(MailCatalog::templateId)
                .filter(id -> id != null).toList();
        assertEquals(ids.stream().distinct().count(), ids.size(), ids.toString());
        final List<String> shipped = StarterTemplates.all().stream()
                .filter(template -> template.getKind() == TemplateKind.MAIL).map(ContentTemplate::getId)
                .filter(id -> PageVersions.languageOf(id).isEmpty()).toList();
        assertFalse(shipped.isEmpty());
        for (final String id : shipped) {
            assertTrue(MailCatalog.forTemplate(id) != null, id + " is a shipped email with no stop on the journey");
        }
        assertNull(MailCatalog.forTemplate(null));
        assertNull(MailCatalog.forTemplate("no-such-email"));
    }

    @Test
    public void entriesSitAtTheirStopInTheirLane() {
        assertEquals(MailCatalog.ORG_INVITE.stage(), MailCatalog.Stage.INVITE);
        assertEquals(MailCatalog.STORE_ORDER_CONFIRMATION.lane(), MailCatalog.Lane.TRAVELER);
        assertEquals(MailCatalog.STORE_ORDER_NOTICE.lane(), MailCatalog.Lane.OFFICE);
        assertEquals(MailCatalog.SUPPORT_REQUEST.lane(), MailCatalog.Lane.SUPPORT, "a site setting addresses it");
        assertEquals(MailCatalog.ACCOUNT_CREATED_NOTICE.lane(), MailCatalog.Lane.SUPPORT);
        assertEquals(MailCatalog.ACCOUNT_DELETED_NOTICE.lane(), MailCatalog.Lane.OFFICE, "the organization's own");
        assertEquals(MailCatalog.BALANCE_DUE.stage(), MailCatalog.Stage.READY);
        assertEquals(MailCatalog.CHAT_DIGEST.stage(), MailCatalog.Stage.CHAT);
    }
}

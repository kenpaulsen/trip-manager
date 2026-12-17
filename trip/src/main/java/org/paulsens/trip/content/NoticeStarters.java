package org.paulsens.trip.content;

import java.util.List;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.TemplateKind;

/**
 * The starters of the emails the code used to write alone: the office notices and the chat's mail
 * ({@code docs/content-templates.md}, "Notices and chat mail"). Each English starter holds exactly the words its
 * sender writes today, field for field, so installing it changes nothing a reader sees; the sender keeps those words
 * as its own fallback ({@code mail/EditableMail}).
 *
 * <p>A sentence the code varies (whose mention it is, a reply or a photo, with or without a date) stays the
 * sender's and reaches the template as ONE field, already in the reader's language; so does a part that repeats (the
 * chat messages, a list of travelers, the tables of a deletion notice). Only the words around them are the
 * template's. The chat emails are therefore all fields: their sentences change with every variant.
 *
 * <p>The Spanish and Croatian versions are written from the same sentences of the {@code mail} bundles; the
 * owner approved them on 2026-12-17, so the Templates page's Install button and local mode's seed carry them.
 */
public final class NoticeStarters {

    public static final String ACCOUNT_CREATED_NOTICE_ID = "account-created-notice";
    public static final String NEW_REGISTRATION_NOTICE_ID = "new-registration-notice";
    public static final String REGISTRATION_REMOVED_NOTICE_ID = "registration-removed-notice";
    public static final String EXPENSE_REPORT_ID = "expense-report-mail";
    public static final String CHAT_MENTION_ID = "chat-mention-mail";
    public static final String CHAT_PHOTO_ID = "chat-photo-mail";
    public static final String CHAT_DIGEST_ID = "chat-digest-mail";
    public static final String CONTENT_REPORT_ID = "content-report-notice";
    public static final String STORE_ORDER_NOTICE_ID = "store-order-notice";
    public static final String ACCOUNT_DELETED_NOTICE_ID = "account-deleted-notice";

    /** Their ids, in the order {@link #all()} lists them. */
    public static final List<String> IDS = List.of(ACCOUNT_CREATED_NOTICE_ID, NEW_REGISTRATION_NOTICE_ID,
            REGISTRATION_REMOVED_NOTICE_ID, EXPENSE_REPORT_ID, CHAT_MENTION_ID, CHAT_PHOTO_ID, CHAT_DIGEST_ID,
            CONTENT_REPORT_ID, STORE_ORDER_NOTICE_ID, ACCOUNT_DELETED_NOTICE_ID);

    /** The subject every chat email takes: the sender words it per reason and per reader. */
    private static final String CHAT_SUBJECT = "{{subjectLine}}";

    /** The mention and photo emails' shape: the sender's sentence, the message, the link, why it came. */
    private static final String CHAT_BODY = """
            <p>{{lead}}</p>

            {{snippetBlock}}

            <p><a href="{{chatUrl}}">{{linkLabel}}</a></p>

            <hr style="border:none;border-top:1px solid #ddd;margin-top:1.5rem;" />
            <p style="font-size:0.85em;color:#666;">{{footerNote}}</p>
            """;

    private static final String DIGEST_BODY = """
            <p>{{lead}}</p>

            <p style="color:#666;">{{countLine}}</p>

            {{messageBlock}}

            <p><a href="{{chatUrl}}">{{linkLabel}}</a></p>

            <hr style="border:none;border-top:1px solid #ddd;margin-top:1.5rem;" />
            <p style="font-size:0.85em;color:#666;">{{footerNote}}</p>
            """;

    private NoticeStarters() {
    }

    /** The English starters, in {@link #IDS}' order. */
    public static List<ContentTemplate> all() {
        return List.of(
                mail(ACCOUNT_CREATED_NOTICE_ID, "New Account Created",
                        "Sent to the site's account notice address when someone creates an account, on the site or "
                                + "in the app. Fields: personName, personEmail, createdWhere (where they signed up).",
                        "{{personName}} ({{personEmail}}) created a new account {{createdWhere}}."),
                mail(NEW_REGISTRATION_NOTICE_ID, "New Registration - {{tripTitle}}",
                        "Sent to the trip's registration notice address when someone registers. Fields: tripTitle, "
                                + "travelerLines (one line per traveler registered).",
                        "New registration for '{{tripTitle}}':\n{{travelerLines}}"),
                mail(REGISTRATION_REMOVED_NOTICE_ID, "Registration Canceled - {{tripTitle}}",
                        "Sent to the trip's registration notice address when someone is removed from the trip. "
                                + "Fields: travelerName, tripTitle.",
                        "{{travelerName}} was removed from '{{tripTitle}}'."),
                mail(EXPENSE_REPORT_ID, "Expense report: {{tripTitle}} {{submittedByNote}}",
                        "Sent to the organization's treasurer with the trip's expense report attached. Fields: "
                                + "tripTitle, submittedBy, submittedByNote, tripDatesNote, totalsBlock, "
                                + "instructionsBlock, attachmentNote.",
                        "<p>{{submittedBy}} submitted the expense report for <b>{{tripTitle}}</b>{{tripDatesNote}}."
                                + "</p>{{totalsBlock}}{{instructionsBlock}}<p>{{attachmentNote}}</p>"),
                mail(CHAT_MENTION_ID, CHAT_SUBJECT,
                        "Sent when someone names a traveler in the trip chat, replies to them, or announces to the "
                                + "whole chat. Fields: subjectLine, lead, snippetBlock (the message), chatUrl, "
                                + "linkLabel, footerNote.",
                        CHAT_BODY),
                mail(CHAT_PHOTO_ID, CHAT_SUBJECT,
                        "Sent when someone comments on a traveler's photo or names them on one. Fields: "
                                + "subjectLine, lead, snippetBlock (the comment), chatUrl, linkLabel, footerNote.",
                        CHAT_BODY),
                mail(CHAT_DIGEST_ID, CHAT_SUBJECT,
                        "The trip chat's daily summary. Fields: subjectLine, lead, countLine, messageBlock (the "
                                + "day's messages), chatUrl, linkLabel, footerNote.",
                        DIGEST_BODY),
                mail(CONTENT_REPORT_ID, "Content report: {{tripTitle}}",
                        "Sent to the content report address when someone reports a chat message or photo. Fields: "
                                + "tripTitle, reportTable (what was reported, by whom, and why).",
                        "<p>Someone reported content in the trip chat and asked for it to be reviewed. Please look "
                                + "at it and act (delete, mute or remove) within 24 hours.</p>{{reportTable}}<p>Open "
                                + "the trip's chat page as a chat manager to delete the content, mute the author or "
                                + "remove them from the chat. This report is also in the audit trail.</p>"),
                mail(STORE_ORDER_NOTICE_ID, "New store order {{orderNumber}} - {{sellerName}}",
                        "Sent to the store's notify list when an order is paid. Fields: buyerName, buyerEmail, "
                                + "orderNumber, totalPaid, sellerName, itemsBlock, pickupNote, ordersUrl.",
                        "<p><b>{{buyerName}}</b> ({{buyerEmail}}) placed order <b>{{orderNumber}}</b> for "
                                + "<b>{{totalPaid}}</b>.</p>{{itemsBlock}}{{pickupNote}}<p><a href=\"{{ordersUrl}}\">"
                                + "Open the store orders</a></p>"),
                mail(ACCOUNT_DELETED_NOTICE_ID, "Account deleted: {{personName}} ({{personEmail}})",
                        "Sent to each organization a person leaves when they delete their account. Fields: "
                                + "personName, personEmail, personId, deletedOn, coversOrgNote, dependentsNote, "
                                + "historyBlock (their trips and transactions with the organization).",
                        "<p><b>{{personName}}</b> ({{personEmail}}, id {{personId}}) deleted their account on "
                                + "{{deletedOn}} from the UniteTrip app. {{coversOrgNote}}</p>{{dependentsNote}}"
                                + "{{historyBlock}}<p>Their profile is now anonymized (\"Deleted Account\"); the "
                                + "transaction rows above stay in the system under the same id for the "
                                + "organization's accounting. Their registrations, login, messages, photos and "
                                + "comments are gone and cannot be restored.</p>"));
    }

    /** The Spanish and Croatian versions, approved by the owner and installed with the English starters. */
    static List<StarterTranslations.Version> versions() {
        return List.of(
                es(ACCOUNT_CREATED_NOTICE_ID, "Nueva cuenta creada",
                        "{{personName}} ({{personEmail}}) creó una cuenta nueva {{createdWhere}}."),
                hr(ACCOUNT_CREATED_NOTICE_ID, "Novi račun stvoren",
                        "{{personName}} ({{personEmail}}): stvoren novi račun {{createdWhere}}."),
                es(NEW_REGISTRATION_NOTICE_ID, "Nueva inscripción - {{tripTitle}}",
                        "Nueva inscripción en '{{tripTitle}}':\n{{travelerLines}}"),
                hr(NEW_REGISTRATION_NOTICE_ID, "Nova prijava - {{tripTitle}}",
                        "Nova prijava za '{{tripTitle}}':\n{{travelerLines}}"),
                es(REGISTRATION_REMOVED_NOTICE_ID, "Inscripción cancelada - {{tripTitle}}",
                        "{{travelerName}} fue retirado/a de '{{tripTitle}}'."),
                hr(REGISTRATION_REMOVED_NOTICE_ID, "Prijava otkazana - {{tripTitle}}",
                        "{{travelerName}}: uklonjen/a s putovanja '{{tripTitle}}'."),
                es(EXPENSE_REPORT_ID, "Informe de gastos: {{tripTitle}} {{submittedByNote}}",
                        "<p>{{submittedBy}} envió el informe de gastos de <b>{{tripTitle}}</b>{{tripDatesNote}}.</p>"
                                + "{{totalsBlock}}{{instructionsBlock}}<p>{{attachmentNote}}</p>"),
                hr(EXPENSE_REPORT_ID, "Izvješće o troškovima: {{tripTitle}} {{submittedByNote}}",
                        "<p>{{submittedBy}} je predao/la izvješće o troškovima za <b>{{tripTitle}}</b>"
                                + "{{tripDatesNote}}.</p>{{totalsBlock}}{{instructionsBlock}}"
                                + "<p>{{attachmentNote}}</p>"),
                es(CHAT_MENTION_ID, CHAT_SUBJECT, CHAT_BODY),
                hr(CHAT_MENTION_ID, CHAT_SUBJECT, CHAT_BODY),
                es(CHAT_PHOTO_ID, CHAT_SUBJECT, CHAT_BODY),
                hr(CHAT_PHOTO_ID, CHAT_SUBJECT, CHAT_BODY),
                es(CHAT_DIGEST_ID, CHAT_SUBJECT, DIGEST_BODY),
                hr(CHAT_DIGEST_ID, CHAT_SUBJECT, DIGEST_BODY),
                es(CONTENT_REPORT_ID, "Reporte de contenido: {{tripTitle}}",
                        "<p>Alguien reportó contenido en el chat del viaje y pidió que se revise. Revísalo y actúa "
                                + "(eliminar, silenciar o quitar) dentro de 24 horas.</p>{{reportTable}}<p>Abre la "
                                + "página del chat del viaje como administrador del chat para eliminar el contenido, "
                                + "silenciar al autor o quitarlo del chat. Este reporte también está en el registro "
                                + "de auditoría.</p>"),
                hr(CONTENT_REPORT_ID, "Prijava sadržaja: {{tripTitle}}",
                        "<p>Netko je prijavio sadržaj u chatu putovanja i zatražio da se pregleda. Pogledajte ga i "
                                + "postupite (izbrišite, utišajte ili uklonite) u roku od 24 sata.</p>{{reportTable}}"
                                + "<p>Otvorite stranicu chata putovanja kao upravitelj chata da izbrišete sadržaj, "
                                + "utišate autora ili ga uklonite iz chata. Ova prijava je i u revizijskom tragu."
                                + "</p>"),
                es(STORE_ORDER_NOTICE_ID, "Nuevo pedido {{orderNumber}} de la tienda - {{sellerName}}",
                        "<p><b>{{buyerName}}</b> ({{buyerEmail}}) hizo el pedido <b>{{orderNumber}}</b> por "
                                + "<b>{{totalPaid}}</b>.</p>{{itemsBlock}}{{pickupNote}}<p><a href=\"{{ordersUrl}}\">"
                                + "Abrir los pedidos de la tienda</a></p>"),
                hr(STORE_ORDER_NOTICE_ID, "Nova narudžba {{orderNumber}} iz trgovine - {{sellerName}}",
                        "<p>Nova narudžba <b>{{orderNumber}}</b> u iznosu od <b>{{totalPaid}}</b>: "
                                + "<b>{{buyerName}}</b> ({{buyerEmail}}).</p>{{itemsBlock}}{{pickupNote}}"
                                + "<p><a href=\"{{ordersUrl}}\">Otvorite narudžbe trgovine</a></p>"),
                es(ACCOUNT_DELETED_NOTICE_ID, "Cuenta eliminada: {{personName}} ({{personEmail}})",
                        "<p><b>{{personName}}</b> ({{personEmail}}, id {{personId}}) eliminó su cuenta el "
                                + "{{deletedOn}} desde la app UniteTrip. {{coversOrgNote}}</p>{{dependentsNote}}"
                                + "{{historyBlock}}<p>Su perfil ahora está anonimizado (\"Cuenta eliminada\"); las "
                                + "transacciones de arriba permanecen en el sistema con el mismo id para la "
                                + "contabilidad de la organización. Sus inscripciones, acceso, mensajes, fotos y "
                                + "comentarios se eliminaron y no se pueden restaurar.</p>"),
                hr(ACCOUNT_DELETED_NOTICE_ID, "Račun izbrisan: {{personName}} ({{personEmail}})",
                        "<p><b>{{personName}}</b> ({{personEmail}}, id {{personId}}): račun izbrisan {{deletedOn}} "
                                + "iz aplikacije UniteTrip. {{coversOrgNote}}</p>{{dependentsNote}}{{historyBlock}}"
                                + "<p>Profil je sada anonimiziran (\"Izbrisani račun\"); gornje transakcije ostaju u "
                                + "sustavu pod istim id-om radi računovodstva organizacije. Prijave, pristup, "
                                + "poruke, fotografije i komentari su izbrisani i ne mogu se vratiti.</p>"));
    }

    private static StarterTranslations.Version es(final String baseId, final String subject, final String body) {
        return new StarterTranslations.Version(baseId, Language.Spanish, subject, body);
    }

    private static StarterTranslations.Version hr(final String baseId, final String subject, final String body) {
        return new StarterTranslations.Version(baseId, Language.Croatian, subject, body);
    }

    /** A mail starter: the NAME is the subject line, as every MAIL starter's is. */
    private static ContentTemplate mail(final String id, final String subject, final String description,
            final String body) {
        return new ContentTemplate(id, 0, subject, description, body,
                List.of(), null, null, TemplateKind.MAIL, null, null, null);
    }
}

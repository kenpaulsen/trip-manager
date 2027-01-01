package org.paulsens.trip.action;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.faces.application.ViewHandler;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import org.mockito.Mockito;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.jsf.TripViewHandler;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripKind;
import org.testng.Assert;
import org.testng.annotations.Test;

/** {@link TextCommands} ({@code #{text}}) and {@link TripViewHandler}: both read the REQUEST's language. */
public class TextCommandsTest {

    private final TextCommands text = new TextCommands();

    @Test
    public void offARequestEverythingIsEnglish() {
        Assert.assertEquals(text.getLanguageTag(), "en");
        Assert.assertEquals(text.getLanguage(), Language.English);
        Assert.assertEquals(text.format("testwords.greeting", "Lucy"), "Hello, Lucy");
        Assert.assertEquals(text.date(LocalDateTime.of(2026, 9, 3, 15, 5)), "Sep 3, 2026");
        Assert.assertEquals(text.number(1234), "1,234");
        Assert.assertEquals(text.getOffered(), List.of(Language.English), "the shipped default");
        Assert.assertFalse(text.isChoice(), "one language: no switcher");
    }

    @Test
    public void aSentenceAboutOneTripIsWordedForItsKind() {
        final Trip conference = Trip.builder().title("Kind words").kind(TripKind.CONFERENCE).build();
        final Trip pilgrimage = Trip.builder().title("Kind words").build();
        Assert.assertEquals(text.forTrip(conference, "testwords.onThisTrip"), "At this conference");
        Assert.assertEquals(text.forTrip(pilgrimage, "testwords.onThisTrip"), "On this trip",
                "a trip with no kind is a pilgrimage");
        Assert.assertEquals(text.forTrip(null, "testwords.onThisTrip"), "On this trip",
                "a page whose trip did not resolve says what msg[...] would");
        Assert.assertEquals(text.forTrip(conference, "testwords.goes", "Lucy"), "Lucy is at this conference");
        Assert.assertEquals(text.forTrip(conference, "testwords.greeting", "Lucy"), "Hello, Lucy",
                "a key with one wording is read as it is");
        Assert.assertEquals(text.forTrip(conference, null), "",
                "a key a bean did not answer prints nothing, as msg[null] did");
        Assert.assertEquals(text.forTrip(conference, ""), "", "and EL hands that null over as an empty string");
        final RequestContext spanish = RequestContext.system().withLocale(Language.Spanish.getLocale());
        Assert.assertEquals(ScopedValue.where(RequestContext.SCOPE, spanish)
                .call(() -> text.forTrip(conference, "testwords.goes", "Lucy")), "Lucy está en esta conferencia");
    }

    /** A sentence with markup is worded for the kind the same way, and still escapes every argument. */
    @Test
    public void aSentenceWithMarkupAboutOneTripIsWordedAndEscaped() {
        final Trip conference = Trip.builder().title("Kind words").kind(TripKind.CONFERENCE).build();
        Assert.assertEquals(text.htmlForTrip(conference, "testwords.goes", "<b>Lucy</b>"),
                "&lt;b&gt;Lucy&lt;/b&gt; is at this conference");
        Assert.assertEquals(text.htmlForTrip(Trip.builder().title("Kind words").build(), "testwords.goes", "L&L"),
                "L&amp;L is on this trip");
        Assert.assertEquals(text.htmlForTrip(null, "testwords.goes", "Lucy"), "Lucy is on this trip");
        Assert.assertEquals(text.htmlForTrip(conference, "testwords.greeting", "Lucy"), "Hello, Lucy");
    }

    /** A page's notice to the office about a conference is worded for it; with no trip it reads the key. */
    @Test
    public void anOfficeNoticeAboutAConferenceIsWordedForIt() {
        final String office = "nobody-" + System.nanoTime() + "@example.org";
        final Trip conference = Trip.builder().title("Kind words").kind(TripKind.CONFERENCE).build();
        Assert.assertEquals(text.forStaff(office, conference, "testwords.goes", "Lucy"),
                "Lucy is at this conference");
        Assert.assertEquals(text.forStaff(office, Trip.builder().title("Kind words").build(), "testwords.goes",
                "Lucy"), "Lucy is on this trip");
        Assert.assertEquals(text.forStaff(office, null, "testwords.goes", "Lucy"), "Lucy is on this trip");
    }

    @Test
    public void aSavedLanguageThisSiteLacksStaysInTheProfileMenu() {
        Assert.assertEquals(text.offeredWith("hr"), List.of(Language.English, Language.Croatian),
                "a choice made on another organization's site is shown, so a save here keeps it");
        Assert.assertEquals(text.offeredWith("en"), List.of(Language.English), "an offered one is not repeated");
        Assert.assertEquals(text.offeredWith(null), List.of(Language.English));
        Assert.assertEquals(text.offeredWith("xx"), List.of(Language.English));
    }

    @Test
    public void onARequestTheBeanAndTheViewFollowItsLanguage() {
        final RequestContext croatian = RequestContext.system().withLocale(Language.Croatian.getLocale());
        ScopedValue.where(RequestContext.SCOPE, croatian).run(this::assertCroatian);
    }

    private void assertCroatian() {
        final LocalDateTime when = LocalDateTime.of(2026, 9, 3, 15, 5);
        Assert.assertEquals(text.getLanguageTag(), "hr");
        Assert.assertEquals(text.getLanguage(), Language.Croatian);
        Assert.assertEquals(text.format("testwords.days", 3), "3 dana");
        Assert.assertEquals(text.time(when), "15:05");
        Assert.assertTrue(text.dateTime(when).contains("15:05"));
        Assert.assertTrue(text.longDate(when).contains("2026"));
        Assert.assertEquals(text.number(1234), "1.234");
        final TripViewHandler handler = new TripViewHandler(Mockito.mock(ViewHandler.class));
        Assert.assertEquals(handler.calculateLocale(null), Locale.forLanguageTag("hr"));
    }

    @Test
    public void aPagePatternIsEnglishAsBeforeAndTheReadersOwnElsewhere() {
        Assert.assertEquals(text.datePattern("yMMMd"), "MMM d, yyyy");
        Assert.assertEquals(text.datePattern("yMMdd"), "MM/dd/yyyy");
        Assert.assertEquals(text.datePatternOr("MMMdjm", "MMM d h:mm a"), "MMM d h:mm a");
        Assert.assertEquals(text.getHourFormat(), "12");
        Assert.assertEquals(text.getTimePickerPattern(), "hh:mm a");
        final RequestContext spanish = RequestContext.system().withLocale(Language.Spanish.getLocale());
        ScopedValue.where(RequestContext.SCOPE, spanish).run(this::assertSpanishPatterns);
    }

    private void assertSpanishPatterns() {
        Assert.assertEquals(text.datePattern("yMMMd"), "d MMM yyyy");
        Assert.assertEquals(text.datePattern("yMMdd"), "dd/MM/yyyy");
        Assert.assertEquals(text.datePatternOr("MMMdjm", "MMM d h:mm a"), "d MMM, H:mm");
        Assert.assertEquals(text.getHourFormat(), "24");
        Assert.assertEquals(text.getTimePickerPattern(), "HH:mm");
    }

    @Test
    public void theSwitchLinkIsThisPageWithOnlyItsLanguageChanged() {
        Assert.assertEquals(text.switchUrl("/index.jsf", null, "es"), "/index.jsf?lang=es");
        Assert.assertEquals(text.switchUrl("/trip/tripDetails.jsf", "trip=abc&lang=hr&edit=true", "es"),
                "/trip/tripDetails.jsf?trip=abc&edit=true&lang=es", "the old choice is replaced, the rest kept");
        Assert.assertEquals(text.switchUrl("/page.jsf", "lang=en", "hr"), "/page.jsf?lang=hr");
        Assert.assertEquals(text.switchUrl("/page.jsf", "mylang=1", "hr"), "/page.jsf?mylang=1&lang=hr");
        Assert.assertEquals(text.switchUrl("//evil.example/index.jsf", null, "es"), "/?lang=es",
                "a protocol-relative request URI never becomes a link to another host");
        Assert.assertEquals(text.switchUrl("/\\evil.example/x", "a=1", "es"), "/?a=1&lang=es");
    }

    @Test
    public void aMarkupMessageEscapesItsArgumentsAndAMissingArgumentPrintsNothing() {
        Assert.assertEquals(text.html("testwords.greeting", "<b>Lucy</b> & \"Co\" 's"),
                "Hello, &lt;b&gt;Lucy&lt;/b&gt; &amp; &quot;Co&quot; &#39;s");
        Assert.assertEquals(text.html("testwords.days", 3), "3 days", "a number still drives the plural");
        Assert.assertEquals(text.html("testwords.greeting", (Object) null), "Hello, ");
        Assert.assertEquals(text.format("testwords.greeting", (Object) null), "Hello, ",
                "never the word null: the concatenation this replaced printed nothing");
    }

    @Test
    public void aScriptReadsTheSharedWordsInItsReadersLanguage() throws Exception {
        final JsonNode english = new ObjectMapper().readTree(TextCommands.scriptJson(Locale.ENGLISH));
        Assert.assertEquals(english.get("common.cancel").asText(), "Cancel");
        Assert.assertEquals(english.get("common.ok").asText(), "OK");
        final JsonNode spanish = new ObjectMapper().readTree(TextCommands.scriptJson(Language.Spanish.getLocale()));
        Assert.assertEquals(spanish.get("common.cancel").asText(), "Cancelar");
        Assert.assertNull(english.get("testwords.greeting"), "another bundle's words are not the scripts'");
    }

    @Test
    public void thePageLoadsItsWordsFromAnAddressThatNamesThem() {
        final String url = text.getScriptMessagesUrl();
        Assert.assertSame(text.getScriptMessagesUrl(), url, "built once per language");
        final String hash = TextCommands.scriptHash(TextCommands.script(Locale.ENGLISH));
        Assert.assertEquals(url, TextCommands.SCRIPT_PATH + "?l=en&v=" + hash);
        Assert.assertEquals(hash.length(), 12);
        Assert.assertNotEquals(TextCommands.scriptFor(Language.Spanish.getLocale()).url(), url,
                "another language, another address");
        final String script = TextCommands.script(Locale.ENGLISH);
        Assert.assertTrue(script.startsWith("window.TripText = (function (messages) {"));
        Assert.assertTrue(script.endsWith("})(" + TextCommands.scriptJson(Locale.ENGLISH) + ");\n"));
        Assert.assertTrue(script.contains("text.replace(/\\{(\\d+)\\}/g"), "the regex survives the text block");
        Assert.assertTrue(script.contains("return { get: get, plural: plural, forKind: forKind };"),
                "a script words a sentence for the trip's kind through TripText.forKind");
    }

    /** The page's address and the servlet's answer read one entry, built once: neither rebuilds nor rehashes. */
    @Test
    public void eachLanguagesScriptIsBuiltAndHashedOnce() {
        final TextCommands.Script spanish = TextCommands.scriptFor(Language.Spanish.getLocale());
        Assert.assertSame(TextCommands.scriptFor(Language.Spanish.getLocale()), spanish);
        Assert.assertEquals(spanish.text(), TextCommands.script(Language.Spanish.getLocale()));
        Assert.assertEquals(spanish.hash(), TextCommands.scriptHash(spanish.text()));
        Assert.assertEquals(spanish.url(), TextCommands.SCRIPT_PATH + "?l=es&v=" + spanish.hash());
    }

    @Test
    public void noMessageCanBreakOutOfTheScriptElement() throws Exception {
        final String hostile = "</script><!-- \"quoted\" & 'single'\u2028\u2029\n\\ \u0001";
        final String written = TextCommands.scriptString(hostile);
        final String inside = written.substring(1, written.length() - 1);
        Assert.assertFalse(inside.matches("(?s).*[<>&\"'\u2028\u2029\n\u0001].*"),
                "nothing the HTML parser or the string literal reads is left raw: " + written);
        Assert.assertEquals(new ObjectMapper().readTree(written).asText(), hostile, "and it is still the same text");
    }

    @Test
    public void aContextNeverCarriesANullLanguage() {
        Assert.assertEquals(RequestContext.system().locale(), Locale.ENGLISH);
        Assert.assertEquals(RequestContext.system().withLocale(null).locale(), Locale.ENGLISH);
        Assert.assertEquals(RequestContext.currentLocale(), Locale.ENGLISH);
    }
}

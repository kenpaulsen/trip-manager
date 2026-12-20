package org.paulsens.trip.translate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Placeholder;
import org.testng.Assert;
import org.testng.annotations.Test;

/** One row's translation: what it sends, and what of an answer reaches the row. */
public class PageTranslationTest {

    private static final Placeholder BODY = new Placeholder("body", Placeholder.Type.RICH_TEXT, "Content", null,
            false);
    private static final Placeholder CAPTION = new Placeholder("caption", Placeholder.Type.TEXT, "Caption", null,
            false);
    private static final List<Placeholder> FIELDS = List.of(BODY, CAPTION);

    private static ContentInstance row(final String id, final String title, final Map<String, String> values) {
        return new ContentInstance(id, "page:shared:pt", title, "tpl", 1, new HashMap<>(values), null, 0, 0, null,
                null);
    }

    private static ContentInstance source() {
        return row("src", "About us", Map.of("body", "<p>We <b>travel</b></p>", "caption", "A group photo",
                "picture", "https://x.test/p.jpg"));
    }

    @Test
    public void aRowSendsItsTitleAndItsWords() {
        final List<TranslationItem> items = PageTranslation.itemsFor(source(), FIELDS);
        Assert.assertEquals(items, List.of(
                new TranslationItem("src|title", "About us", TextKind.PLAIN),
                new TranslationItem("src|value|body", "<p>We <b>travel</b></p>", TextKind.HTML),
                new TranslationItem("src|value|caption", "A group photo", TextKind.PLAIN)));
        Assert.assertEquals(PageTranslation.itemsFor(row("x", "", Map.of("caption", "2027")), FIELDS), List.of(),
                "nothing with no words");
    }

    @Test
    public void aGoodAnswerIsWrittenAndLinked() {
        final ContentInstance source = source();
        final ContentInstance target = row("tgt", "old", source.getValues());
        final List<String> kept = PageTranslation.apply(source, target, FIELDS, Map.of(
                "src|title", " Sobre nosotros ",
                "src|value|body", "<p><b>Viajamos</b></p>",
                "src|value|caption", "Una foto del grupo"));
        Assert.assertEquals(kept, List.of());
        Assert.assertEquals(target.getTitle(), "Sobre nosotros");
        Assert.assertEquals(target.getValues().get("body"), "<b>Viajamos</b>",
                "cleaned as a save cleans it: the lone paragraph is unwrapped");
        Assert.assertEquals(target.getValues().get("caption"), "Una foto del grupo");
        Assert.assertEquals(target.getValues().get("picture"), "https://x.test/p.jpg", "a setting is copied");
        Assert.assertEquals(target.getSourceId(), "src");
        Assert.assertEquals(target.getSourceHash(), PageTranslation.sourceHash(source));
        Assert.assertFalse(PageTranslation.correctedByHand(target, FIELDS));
        target.getValues().put("caption", "Una foto de todos");
        Assert.assertTrue(PageTranslation.correctedByHand(target, FIELDS), "a person changed the words");
    }

    @Test
    public void aBadAnswerKeepsTheSourceText() {
        final ContentInstance source = source();
        final ContentInstance target = row("tgt", "old", source.getValues());
        final List<String> kept = PageTranslation.apply(source, target, FIELDS, Map.of(
                "src|value|body", "<p>Viajamos</p><script>x()</script>",
                "src|value|caption", " "));
        Assert.assertEquals(kept, List.of(PageTranslation.TITLE_FIELD, "body", "caption"));
        Assert.assertNull(target.getSourceHash(), "a row with a field left over stays offered for an update");
        Assert.assertEquals(target.getTitle(), "About us");
        Assert.assertEquals(target.getValues().get("body"), "<p>We <b>travel</b></p>");
        Assert.assertEquals(target.getValues().get("caption"), "A group photo");
    }

    @Test
    public void nothingTheCleanerWouldRemoveIsStoredSilently() {
        Assert.assertNull(PageTranslation.checked("<p onclick=\"a()\">Hi</p>", "<p onclick=\"a()\">Hola</p>",
                TextKind.HTML, false), "same shape, but the allowlist would strip it");
        Assert.assertEquals(PageTranslation.checked("<b>Hi</b>", "<b>Hola</b>", TextKind.HTML, true), "<b>Hola</b>");
        Assert.assertNull(PageTranslation.checked("<b onclick=\"a()\">Hi</b>", "<b onclick=\"a()\">Hola</b>",
                TextKind.HTML, true));
        Assert.assertNull(PageTranslation.checked("<p>Hi</p>", "<p>Hola</i></p>", TextKind.HTML, false),
                "a structure the page checker refuses");
        Assert.assertNull(PageTranslation.checked("Hi", null, TextKind.PLAIN, false));
    }

    @Test
    public void theSourceHashFollowsEverythingButOrder() {
        final ContentInstance a = row("a", "T", Map.of("x", "1", "y", "2"));
        final ContentInstance b = row("b", "T", Map.of("y", "2", "x", "1"));
        Assert.assertEquals(PageTranslation.sourceHash(a), PageTranslation.sourceHash(b));
        b.getValues().put("y", "3");
        Assert.assertNotEquals(PageTranslation.sourceHash(a), PageTranslation.sourceHash(b));
        Assert.assertEquals(PageTranslation.sourceHash(a).length(), 16);
    }

    @Test
    public void aPlainLinkRecordsTheWordsAsCopied() {
        final ContentInstance copy = row("c", "Sobre nosotros", Map.of("body", "<p>Viajamos</p>"));
        copy.setMachineHash("stale");
        PageTranslation.link(copy, source(), FIELDS);
        Assert.assertEquals(copy.getSourceId(), "src");
        Assert.assertFalse(PageTranslation.correctedByHand(copy, FIELDS));
        copy.getValues().put("body", "<p>Viajamos juntos</p>");
        Assert.assertTrue(PageTranslation.correctedByHand(copy, FIELDS), "words rewritten after the copy");
    }

    @Test
    public void aFieldTheTemplateGainsLaterIsNotAHandCorrection() {
        final ContentInstance source = source();
        final ContentInstance target = row("tgt", "old", source.getValues());
        PageTranslation.apply(source, target, FIELDS, Map.of("src|title", "Sobre nosotros",
                "src|value|body", "<p><b>Viajamos</b></p>", "src|value|caption", "Una foto del grupo"));
        final Placeholder subtitle = new Placeholder("subtitle", Placeholder.Type.TEXT, "Subtitle", null, false);
        final List<Placeholder> today = List.of(BODY, subtitle, CAPTION);
        Assert.assertFalse(PageTranslation.correctedByHand(target, today), "a new, empty field is neutral");
        target.getValues().put("subtitle", "");
        Assert.assertFalse(PageTranslation.correctedByHand(target, today), "an empty string is as good as absent");
        target.getValues().put("subtitle", "Desde 1990");
        Assert.assertTrue(PageTranslation.correctedByHand(target, today), "a person filled the new field");
    }

    @Test
    public void aWordChangeStillReadsAsCorrectedUnderANewFieldList() {
        final ContentInstance copy = row("c", "Sobre nosotros", Map.of("body", "<p>Viajamos</p>"));
        PageTranslation.link(copy, source(), FIELDS);
        final Placeholder subtitle = new Placeholder("subtitle", Placeholder.Type.TEXT, "Subtitle", null, false);
        final List<Placeholder> today = List.of(BODY, CAPTION, subtitle);
        Assert.assertFalse(PageTranslation.correctedByHand(copy, today), "the empty caption and subtitle are neutral");
        copy.getValues().put("body", "<p>Viajamos juntos</p>");
        Assert.assertTrue(PageTranslation.correctedByHand(copy, today), "a person changed the words");
    }

    @Test
    public void aRowHashedWithItsEmptyFieldsStillMatches() {
        final ContentInstance copy = row("c", "Sobre nosotros", Map.of("body", "<p>Viajamos</p>"));
        // The form rows were written in before empty fields were left out.
        copy.setMachineHash(PageTranslation.hash("Sobre nosotros\u0000body=<p>Viajamos</p>\u0000caption=null"));
        Assert.assertFalse(PageTranslation.correctedByHand(copy, FIELDS));
        copy.getValues().put("body", "<p>Viajamos juntos</p>");
        Assert.assertTrue(PageTranslation.correctedByHand(copy, FIELDS));
    }

    @Test
    public void aPlainTitleMayNotBringMarkup() {
        Assert.assertNull(PageTranslation.checked("Hi", "<b>Hola</b>", TextKind.PLAIN, true));
        Assert.assertEquals(PageTranslation.checked("Hi", " Hola ", TextKind.PLAIN, true), "Hola");
        Assert.assertEquals(PageTranslation.checked("a < b", "a < b", TextKind.PLAIN, false), "a < b",
                "a plain value is stored raw and escaped when drawn");
    }
}

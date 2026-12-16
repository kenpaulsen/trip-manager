package org.paulsens.trip.translate;

import java.util.List;
import java.util.Map;
import org.paulsens.trip.model.Language;
import org.testng.Assert;
import org.testng.annotations.Test;

/** Local mode's engine: predictable, markup untouched. */
public class FakeTranslatorTest {

    @Test
    public void marksEveryRunOfWordsAndNothingElse() {
        final Map<String, String> answer = new FakeTranslator().translate(new TranslationRequest(Language.English,
                Language.Spanish, List.of(new TranslationItem("a", "About us", TextKind.PLAIN),
                        new TranslationItem("b", "<p>Hello <b>there</b></p><p> </p>", TextKind.HTML))));
        Assert.assertEquals(answer.get("a"), "[es] About us");
        Assert.assertEquals(answer.get("b"), "<p>[es] Hello <b>[es] there</b></p><p> </p>");
        Assert.assertTrue(MarkupShape.matches("<p>Hello <b>there</b></p><p> </p>", answer.get("b")));
        Assert.assertTrue(new FakeTranslator().isAvailable());
    }

    @Test
    public void aRequestCountsItsCharacters() {
        Assert.assertEquals(new TranslationRequest(null, Language.Croatian,
                List.of(new TranslationItem("a", "abc", TextKind.PLAIN),
                        new TranslationItem("b", "<p>d</p>", TextKind.HTML))).characters(), 11);
    }

    @Test
    public void aConfiguredDelaySlowsEachCallAndAnInterruptEndsIt() {
        final TranslationRequest request = new TranslationRequest(Language.English, Language.Spanish,
                List.of(new TranslationItem("a", "Hi", TextKind.PLAIN)));
        System.setProperty(FakeTranslator.DELAY_PROPERTY, "60");
        try {
            final long start = System.nanoTime();
            Assert.assertEquals(new FakeTranslator().translate(request).get("a"), "[es] Hi");
            Assert.assertTrue(System.nanoTime() - start >= 50_000_000L, "it waited");
            Thread.currentThread().interrupt();
            Assert.assertEquals(new FakeTranslator().translate(request).get("a"), "[es] Hi", "still answers");
            Assert.assertTrue(Thread.interrupted(), "the interrupt is passed on");
        } finally {
            System.clearProperty(FakeTranslator.DELAY_PROPERTY);
        }
    }
}

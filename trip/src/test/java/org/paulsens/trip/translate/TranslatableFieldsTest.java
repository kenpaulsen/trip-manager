package org.paulsens.trip.translate;

import java.util.List;
import org.paulsens.trip.content.MetricGraphType;
import org.paulsens.trip.content.ProgrammaticContentTemplate;
import org.paulsens.trip.content.ProgrammaticTypes;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Placeholder;
import org.testng.Assert;
import org.testng.annotations.Test;

/** Which fields a page's translation sends: decided by rule, never by the engine. */
public class TranslatableFieldsTest {

    private static Placeholder ph(final String name, final Placeholder.Type type) {
        return new Placeholder(name, type, name, null, false);
    }

    private static List<String> names(final List<Placeholder> fields) {
        return fields.stream().map(Placeholder::getName).toList();
    }

    @Test
    public void eachTypeHasItsDefault() {
        Assert.assertTrue(ph("a", Placeholder.Type.RICH_TEXT).isTranslatable());
        Assert.assertTrue(ph("a", Placeholder.Type.TEXT).isTranslatable());
        for (final Placeholder.Type type : List.of(Placeholder.Type.IMAGE_URL, Placeholder.Type.VIDEO_URL,
                Placeholder.Type.URL, Placeholder.Type.CHOICE, Placeholder.Type.MULTI_CHOICE,
                Placeholder.Type.PERSON)) {
            Assert.assertFalse(ph("a", type).isTranslatable(), type + " is a reference, never words");
        }
        final Placeholder length = new Placeholder("w", Placeholder.Type.TEXT, "W", null, false, null, null,
                Placeholder.FORMAT_CSS_LENGTH);
        Assert.assertFalse(length.isTranslatable(), "a length is never words");
        Assert.assertFalse(ph("a", Placeholder.Type.TEXT).notTranslated().isTranslatable());
        final Placeholder chosen = new Placeholder("u", Placeholder.Type.URL, "U", null, false, null, null, null,
                true);
        Assert.assertFalse(chosen.isTranslatable(), "a link stays a link whatever was chosen");
        Assert.assertEquals(chosen.copy().getTranslate(), Boolean.TRUE, "a copy keeps the choice");
    }

    @Test
    public void aTokenOnlyWrittenIntoMarkupIsNotSent() {
        final ContentTemplate band = new ContentTemplate("tf-band", 1, "Band", null,
                "<section class=\"band band-{{tone}}\" style=\"height:{{height}}\">"
                        + "<img src=\"{{pic}}\" alt=\"{{alt}}\" title=\"{{alt}}\"><h2>{{heading}}</h2>"
                        + "<a href=\"{{link}}\" aria-label=\"{{label}}\">{{label}}</a>"
                        + "<div data-x=\"{{both}}\">{{both}}</div><span id=\"{{anchor}}\"></span>{{body}}</section>",
                List.of(ph("tone", Placeholder.Type.TEXT), ph("height", Placeholder.Type.TEXT),
                        ph("pic", Placeholder.Type.IMAGE_URL), ph("alt", Placeholder.Type.TEXT),
                        ph("heading", Placeholder.Type.TEXT), ph("link", Placeholder.Type.URL),
                        ph("label", Placeholder.Type.TEXT), ph("both", Placeholder.Type.TEXT),
                        ph("anchor", Placeholder.Type.TEXT), ph("body", Placeholder.Type.RICH_TEXT),
                        ph("unused", Placeholder.Type.TEXT)),
                null, null);
        Assert.assertEquals(names(TranslatableFields.of(band)),
                List.of("alt", "heading", "label", "both", "body", "unused"));
        Assert.assertEquals(TranslatableFields.of(null), List.of());
    }

    @Test
    public void anAuthorsChoiceWinsOverWhereTheTokenSits() {
        final ContentTemplate tpl = new ContentTemplate("tf-choice", 1, "Choice", null,
                "<div class=\"{{cls}}\">{{text}}</div>",
                List.of(new Placeholder("cls", Placeholder.Type.TEXT, "Cls", null, false, null, null, null, true),
                        ph("text", Placeholder.Type.TEXT).notTranslated()),
                null, null);
        Assert.assertEquals(names(TranslatableFields.of(tpl)), List.of("cls"));
    }

    @Test
    public void aProgrammaticTypesSettingsAreNeverSent() {
        Assert.assertEquals(translatable("PersonType"), List.of("role", "subtitle", "bio"));
        Assert.assertEquals(translatable("PhotoAlbumsType"), List.of());
        Assert.assertEquals(translatable("PilgrimagesType"), List.of());
        Assert.assertEquals(translatable("TripPicturesType"), List.of());
        Assert.assertEquals(translatable("MetricGraphType"), List.of(MetricGraphType.PROP_DESCRIPTION));
    }

    private static List<String> translatable(final String typeClass) {
        final ProgrammaticContentTemplate type = ProgrammaticTypes.ALL.stream()
                .filter(candidate -> candidate.getClass().getSimpleName().equals(typeClass)).findFirst().orElseThrow();
        return type.getProperties().stream().filter(Placeholder::isTranslatable).map(Placeholder::getName).toList();
    }

    @Test
    public void onlyWordsAreWorthSending() {
        Assert.assertTrue(TranslatableFields.worthSending("Welcome home", TextKind.PLAIN));
        Assert.assertTrue(TranslatableFields.worthSending("<p>Hello <b>there</b></p>", TextKind.HTML));
        Assert.assertFalse(TranslatableFields.worthSending(null, TextKind.PLAIN));
        Assert.assertFalse(TranslatableFields.worthSending("  ", TextKind.PLAIN));
        Assert.assertFalse(TranslatableFields.worthSending("2027", TextKind.PLAIN));
        Assert.assertFalse(TranslatableFields.worthSending("+1 (555) 010-0100", TextKind.PLAIN));
        Assert.assertFalse(TranslatableFields.worthSending("https://example.com/a", TextKind.PLAIN));
        Assert.assertFalse(TranslatableFields.worthSending("/p/about", TextKind.PLAIN));
        Assert.assertFalse(TranslatableFields.worthSending("someone@example.com", TextKind.PLAIN));
        Assert.assertFalse(TranslatableFields.worthSending("40px", TextKind.PLAIN));
        Assert.assertFalse(TranslatableFields.worthSending("<p><img src=\"https://x.test/a.png\"></p>",
                TextKind.HTML));
    }

    @Test
    public void aTitleWithMarkupIsSentAsHtml() {
        Assert.assertEquals(TranslatableFields.titleKind("<b>Hi</b>"), TextKind.HTML);
        Assert.assertEquals(TranslatableFields.titleKind("Hi"), TextKind.PLAIN);
        Assert.assertEquals(TranslatableFields.kindOf(ph("b", Placeholder.Type.RICH_TEXT)), TextKind.HTML);
        Assert.assertEquals(TranslatableFields.kindOf(ph("b", Placeholder.Type.TEXT)), TextKind.PLAIN);
    }

    @Test
    public void aBodyThatNeverNamesTheTokenLeavesItToThePrompt() {
        Assert.assertTrue(TranslatableFields.readByReaders(null, "x"));
        Assert.assertTrue(TranslatableFields.readByReaders("<p>nothing</p>", "x"));
        Assert.assertTrue(TranslatableFields.readByReaders("<p>{{x}}</p>", ""));
        Assert.assertTrue(TranslatableFields.readByReaders("a > {{x}}", "x"), "a stray > is not a tag");
    }
}

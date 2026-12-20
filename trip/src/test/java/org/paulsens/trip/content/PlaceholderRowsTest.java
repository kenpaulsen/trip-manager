package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.List;
import org.paulsens.trip.action.TemplateCommands;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.TemplateKind;
import org.testng.Assert;
import org.testng.annotations.Test;

public class PlaceholderRowsTest {

    private static final String BODY = "<section class=\"band-{{tone}}\"><h2>{{heading}}</h2>{{eyebrow}}"
            + "<a href=\"{{buttonUrl}}\">{{buttonText}}</a></section>";

    private static ContentTemplate cta() {
        final List<Placeholder> rows = new ArrayList<>(List.of(
                new Placeholder("heading", Placeholder.Type.TEXT, "Heading", null, true),
                new Placeholder("buttonText", Placeholder.Type.TEXT, "Button text", null, true),
                new Placeholder("buttonUrl", Placeholder.Type.URL, "Button link", null, true),
                new Placeholder("tone", Placeholder.Type.CHOICE, "Background", null, false, null,
                        List.of("light", "dark"), null)));
        return new ContentTemplate("band-cta", 1, "Call to action", "", BODY, rows, null, null);
    }

    private static List<String> names(final ContentTemplate template) {
        return template.getPlaceholders().stream().map(Placeholder::getName).toList();
    }

    @Test
    public void anIndexFromThePageIsReadLeniently() {
        Assert.assertEquals(PlaceholderRows.index(3), 3);
        Assert.assertEquals(PlaceholderRows.index(" 2 "), 2);
        Assert.assertEquals(PlaceholderRows.index(null), PlaceholderRows.NONE);
        Assert.assertEquals(PlaceholderRows.index(""), PlaceholderRows.NONE);
        Assert.assertEquals(PlaceholderRows.index("x"), PlaceholderRows.NONE);
        Assert.assertEquals(PlaceholderRows.index(-7), PlaceholderRows.NONE);
    }

    /** The draw number every key below is baked from, as the hidden field beside the list posts it. */
    private static final String DRAW = "4";

    /** The key a row's Move and Remove carry when rendered in draw {@link #DRAW}. */
    private static String key(final int row) {
        return row + ":" + DRAW;
    }

    @Test
    public void aMovedRowTakesItsOpenStateWithIt() {
        final ContentTemplate template = cta();
        Assert.assertEquals(PlaceholderRows.move(template, key(1), DRAW, -1, 1), 0, "the open row moved up");
        Assert.assertEquals(names(template), List.of("buttonText", "heading", "buttonUrl", "tone"));
        Assert.assertEquals(PlaceholderRows.move(template, key(1), DRAW, 1, 2), 1, "the open row was the neighbor");
        Assert.assertEquals(names(template), List.of("buttonText", "buttonUrl", "heading", "tone"));
        Assert.assertEquals(PlaceholderRows.move(template, key(0), DRAW, 1, 3), 3, "another row open: it stays");
        Assert.assertEquals(PlaceholderRows.move(template, key(0), DRAW, -1, 3), 3, "nothing above the first");
        Assert.assertEquals(PlaceholderRows.move(template, key(3), DRAW, 1, null), PlaceholderRows.NONE,
                "nothing below");
        Assert.assertEquals(PlaceholderRows.move(null, key(0), DRAW, 1, 0), 0);
        Assert.assertEquals(names(template), List.of("buttonUrl", "buttonText", "heading", "tone"));
    }

    @Test
    public void aRemovedRowComesBackWhereItWasWithEverySetting() {
        final ContentTemplate template = cta();
        final String removed = PlaceholderRows.remove(template, key(3), DRAW);
        Assert.assertEquals(names(template), List.of("heading", "buttonText", "buttonUrl"));
        Assert.assertEquals(PlaceholderRows.removedName(removed), "tone");
        Assert.assertEquals(PlaceholderRows.restore(template, removed), 3);
        final Placeholder back = template.getPlaceholders().get(3);
        Assert.assertEquals(back.getOptions(), List.of("light", "dark"));
        Assert.assertEquals(back.getType(), Placeholder.Type.CHOICE);

        PlaceholderRows.remove(template, key(0), DRAW);
        final String last = PlaceholderRows.remove(template, key(2), DRAW);
        PlaceholderRows.remove(template, key(0), DRAW);
        Assert.assertEquals(PlaceholderRows.restore(template, last), 1, "its old place is past the end: the end");
        Assert.assertNull(PlaceholderRows.remove(template, key(9), DRAW));
        Assert.assertNull(PlaceholderRows.remove(null, key(0), DRAW));
        Assert.assertEquals(PlaceholderRows.restore(template, null), PlaceholderRows.NONE);
        Assert.assertEquals(PlaceholderRows.restore(template, "not json"), PlaceholderRows.NONE);
        Assert.assertEquals(PlaceholderRows.removedName("{}"), "");
    }

    /**
     * A double click sends two requests baked from the same render; the second is sent after the first one's redraw,
     * so it posts the draw number the first advanced to.
     */
    @Test
    public void aSecondIdenticalRemoveNeverTakesTheRowThatSlidIntoItsPlace() {
        final ContentTemplate template = cta();
        Assert.assertEquals(PlaceholderRows.removedName(PlaceholderRows.remove(template, key(1), DRAW)), "buttonText");
        final int redrawn = PlaceholderRows.nextDraw(DRAW);
        Assert.assertNull(PlaceholderRows.remove(template, key(1), redrawn), "the second request is refused");
        Assert.assertEquals(names(template), List.of("heading", "buttonUrl", "tone"), "buttonUrl slid up and stays");
    }

    @Test
    public void aSecondIdenticalMoveOfARowRenamedSinceTheRenderMovesItOnce() {
        // A new row's buttons keep the blank name it was drawn with: its name field redraws only the summary line.
        final ContentTemplate template = cta();
        template.getPlaceholders().get(1).setName("x");
        Assert.assertEquals(PlaceholderRows.move(template, key(1), DRAW, 1, PlaceholderRows.NONE),
                PlaceholderRows.NONE);
        final int redrawn = PlaceholderRows.nextDraw(DRAW);
        Assert.assertFalse(PlaceholderRows.isRow(template, key(1), redrawn));
        PlaceholderRows.move(template, key(1), redrawn, 1, PlaceholderRows.NONE);
        Assert.assertEquals(names(template), List.of("heading", "buttonUrl", "x", "tone"), "moved once");
    }

    @Test
    public void rowsThatShareABlankNameAreStillTold() {
        final ContentTemplate template = cta();
        PlaceholderRows.add(template);
        PlaceholderRows.add(template);
        template.getPlaceholders().get(5).setLabel("second");
        Assert.assertNotNull(PlaceholderRows.remove(template, key(4), DRAW));
        Assert.assertNull(PlaceholderRows.remove(template, key(4), PlaceholderRows.nextDraw(DRAW)));
        Assert.assertEquals(template.getPlaceholders().get(4).getLabel(), "second");
    }

    @Test
    public void theDrawNumberStartsBlankAndOnlyGoesUp() {
        Assert.assertEquals(PlaceholderRows.nextDraw(null), 1);
        Assert.assertEquals(PlaceholderRows.nextDraw(""), 1);
        Assert.assertEquals(PlaceholderRows.nextDraw("1"), 2);
        Assert.assertEquals(PlaceholderRows.nextDraw(7), 8);
        final ContentTemplate template = cta();
        Assert.assertTrue(PlaceholderRows.isRow(template, "0:", ""), "the dialog's first draw has no number yet");
        Assert.assertTrue(PlaceholderRows.isRow(template, "0:", null));
        Assert.assertFalse(PlaceholderRows.isRow(template, "0:", "1"));
    }

    @Test
    public void aKeyThatIsNotOneNamesNoRow() {
        final ContentTemplate template = cta();
        Assert.assertFalse(PlaceholderRows.isRow(template, null, DRAW));
        Assert.assertFalse(PlaceholderRows.isRow(template, "", DRAW));
        Assert.assertFalse(PlaceholderRows.isRow(template, "1", DRAW));
        Assert.assertFalse(PlaceholderRows.isRow(template, "x:4", DRAW));
        Assert.assertFalse(PlaceholderRows.isRow(template, "-1:4", DRAW));
        Assert.assertFalse(PlaceholderRows.isRow(template, "4:4", DRAW), "past the last row");
        Assert.assertFalse(PlaceholderRows.isRow(template, "0:3", DRAW), "drawn before the list was redrawn");
        Assert.assertFalse(PlaceholderRows.isRow(null, "0:4", DRAW));
        Assert.assertTrue(PlaceholderRows.isRow(template, "3:4", DRAW));
    }

    @Test
    public void aNewRowIsAddedLastAndBlank() {
        final ContentTemplate template = cta();
        Assert.assertEquals(PlaceholderRows.add(template), 4);
        Assert.assertEquals(template.getPlaceholders().get(4).getName(), "");
        Assert.assertEquals(PlaceholderRows.add(null), PlaceholderRows.NONE);
        Assert.assertEquals(new TemplateCommands().addPlaceholder(template), 5, "the bean answers the same");
    }

    @Test
    public void theBodysTokensWithoutAPlaceholderAreNamedInOrder() {
        final ContentTemplate template = cta();
        Assert.assertEquals(PlaceholderRows.undeclared(template), List.of("eyebrow"));
        Assert.assertEquals(PlaceholderRows.undeclared(null), List.of());
        template.setKind(TemplateKind.CONTAINER);
        template.setBody("<ul>{{children:start}}<li>{{child}}</li>{{children:end}}</ul>{{more}}");
        Assert.assertEquals(PlaceholderRows.undeclared(template), List.of("more"), "a group's own words only");
    }

    @Test
    public void eachSummaryLineFlagsWhatIsWrongWithItsRow() {
        final ContentTemplate template = cta();
        final List<Placeholder> rows = template.getPlaceholders();
        Assert.assertEquals(PlaceholderRows.notes(template, rows.get(0)), List.of());
        rows.add(new Placeholder("", Placeholder.Type.TEXT, "", null, false));
        rows.add(new Placeholder("two words", Placeholder.Type.TEXT, "", null, false));
        rows.add(new Placeholder("heading", Placeholder.Type.TEXT, "", null, false));
        rows.add(new Placeholder("footnote", Placeholder.Type.CHOICE, "", null, false));
        Assert.assertEquals(keys(template, rows.get(4)), List.of("content.template.note.noName"));
        Assert.assertEquals(keys(template, rows.get(5)), List.of("content.template.note.badName"));
        Assert.assertEquals(keys(template, rows.get(6)), List.of("content.template.note.twice"));
        Assert.assertEquals(keys(template, rows.get(7)),
                List.of("content.template.note.notInBody", "content.template.note.noChoices"));
        Assert.assertTrue(PlaceholderRows.notes(template, rows.get(4)).get(0).problem());
        Assert.assertFalse(PlaceholderRows.notes(template, rows.get(7)).get(0).problem(), "a warning, not a problem");
        Assert.assertEquals(PlaceholderRows.notes(null, rows.get(0)), List.of());
        Assert.assertEquals(PlaceholderRows.notes(template, null), List.of());
    }

    @Test
    public void everyTypeHasAPlainNameKey() {
        Assert.assertEquals(PlaceholderRows.typeKey(Placeholder.Type.TEXT), "content.template.type.text");
        Assert.assertEquals(PlaceholderRows.typeKey(Placeholder.Type.MULTI_CHOICE),
                "content.template.type.multiChoice");
        Assert.assertEquals(PlaceholderRows.typeKey(null), "content.template.type.text");
        Assert.assertEquals(new TemplateCommands().placeholderTypeKey(Placeholder.Type.IMAGE_URL),
                "content.template.type.imageUrl");
    }

    @Test
    public void theBeanHandsEveryActionToTheRows() {
        final TemplateCommands bean = new TemplateCommands();
        final ContentTemplate template = cta();
        Assert.assertEquals(bean.placeholderRow(""), PlaceholderRows.NONE, "blank is no row, never the first");
        Assert.assertEquals(bean.movePlaceholder(template, "1:", "", -1, 1), 0);
        Assert.assertEquals(bean.nextPlaceholderDraw(""), 1);
        Assert.assertTrue(bean.isPlaceholderRow(template, "0:1", 1));
        final String removed = bean.removePlaceholder(template, "0:1", "1");
        Assert.assertEquals(bean.removedPlaceholderName(removed), "buttonText");
        Assert.assertEquals(bean.restorePlaceholder(template, removed), 0);
        Assert.assertEquals(bean.undeclaredTokens(template), List.of("eyebrow"));
        Assert.assertEquals(bean.placeholderNotes(template, template.getPlaceholders().get(0)), List.of());
    }

    private static List<String> keys(final ContentTemplate template, final Placeholder placeholder) {
        return PlaceholderRows.notes(template, placeholder).stream().map(PlaceholderRows.Note::key).toList();
    }
}

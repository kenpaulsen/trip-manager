package org.paulsens.trip.translate;

import org.testng.Assert;
import org.testng.annotations.Test;

/** A translation keeps its source's markup, though not necessarily its order. */
public class MarkupShapeTest {

    @Test
    public void wordsMayChangeAndInlineTagsMayMove() {
        Assert.assertTrue(MarkupShape.matches("<p>The <b>red</b> house</p>", "<p>La casa <b>roja</b></p>"));
        Assert.assertTrue(MarkupShape.matches("<p><b>Hello</b> <i>you</i></p>", "<p><i>tú</i> <b>Hola</b></p>"));
        Assert.assertTrue(MarkupShape.matches("<img src=\"a.png\" alt=\"A dog\">",
                "<img alt=\"Un perro\" src=\"a.png\">"));
        Assert.assertTrue(MarkupShape.matches("plain", "simple"));
        Assert.assertTrue(MarkupShape.matches(null, null));
    }

    @Test
    public void markupThatChangedFails() {
        Assert.assertFalse(MarkupShape.matches("<a href=\"/p/about\">About</a>", "<a href=\"/p/acerca\">Acerca</a>"),
                "a link's address is never translated");
        Assert.assertFalse(MarkupShape.matches("<img src=\"a.png\">", "<img src=\"b.png\">"));
        Assert.assertFalse(MarkupShape.matches("<p>One</p><p>Two</p>", "<p>Uno Dos</p>"), "a dropped paragraph");
        Assert.assertFalse(MarkupShape.matches("<p>One</p>", "<p class=\"x\">Uno</p>"), "an invented attribute");
        Assert.assertFalse(MarkupShape.matches("<p>One</p>", "<p>Uno</p><script>x()</script>"));
        Assert.assertFalse(MarkupShape.matches("<p class=\"lead\">One</p>", "<p class=\"principal\">Uno</p>"),
                "every attribute's value is kept, not only links and pictures");
        Assert.assertFalse(MarkupShape.matches("<span style=\"color:red\">One</span>",
                "<span style=\"color:rojo\">Uno</span>"));
        Assert.assertFalse(MarkupShape.matches("<p>One</p>", null));
        Assert.assertFalse(MarkupShape.matches(null, "<p>Uno</p>"));
    }
}

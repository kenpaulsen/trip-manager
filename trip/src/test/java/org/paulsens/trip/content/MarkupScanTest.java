package org.paulsens.trip.content;

import java.util.List;
import java.util.stream.Collectors;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The strict, in-order reading of a body ({@link MarkupScan}) the script check places every placeholder by: what
 * counts as a tag, a comment, text-only content, and what is none of them.
 */
public class MarkupScanTest {

    /**
     * Each piece as its kind's first letter (RAW_TEXT is W, BROKEN is X), lower case under svg, math or select;
     * the tag that opens or closes one of those is read before it takes effect.
     */
    private static String kinds(final String body) {
        return MarkupScan.of(body).pieces().stream().map(MarkupScanTest::letter).collect(Collectors.joining());
    }

    private static String letter(final MarkupScan.Piece piece) {
        final String letter = switch (piece.kind()) {
            case TEXT -> "T";
            case START_TAG -> "S";
            case END_TAG -> "E";
            case COMMENT -> "C";
            case RAW_TEXT -> "W";
            case DOCTYPE -> "D";
            case BROKEN -> "X";
        };
        return piece.foreign() ? letter.toLowerCase() : letter;
    }

    @Test
    public void thePiecesCoverTheBodyInOrderWithNoneEmpty() {
        for (final String body : List.of("", "plain", "<p>a</p>", "a < b", "<p", "<!-- x", "<textarea>",
                "<a href=\"x\"title=\"y\">z</a><!-- c --><style>.a{}</style><svg><g/></svg></p >")) {
            int at = 0;
            for (final MarkupScan.Piece piece : MarkupScan.of(body).pieces()) {
                Assert.assertEquals(piece.start(), at, body);
                Assert.assertTrue(piece.end() > piece.start(), body);
                at = piece.end();
            }
            Assert.assertEquals(at, body.length(), body);
        }
        Assert.assertTrue(MarkupScan.of(null).pieces().isEmpty());
    }

    @Test
    public void wellFormedMarkupIsTagsTextAndComments() {
        Assert.assertEquals(kinds("<p class=\"a\" id='b' hidden data-n=4>x</p>"), "STE");
        Assert.assertEquals(kinds("a<br/>b<img src=\"x\" />c<hr >d"), "TSTSTST");
        Assert.assertEquals(kinds("<!-- a > b --><!----><!--><!--->x<!-- a --!>y"), "CCCCTCT");
        Assert.assertEquals(kinds("<!--!>a-->b<!---!>c-->d<!----!>e"), "CTCTCT",
                "the bang ending takes two dashes of its own: <!--!> is a comment still open");
        Assert.assertEquals(kinds("<!-- <!--> a --> <!-- <!--!>b"), "CTCT", "a second opening lends its dashes");
        Assert.assertEquals(kinds("<!DOCTYPE html><html><body>x</body></html>"), "DSSTEE");
        Assert.assertEquals(kinds("<a href=/x?a=1&b=2 target=_blank>x</a>"), "STE", "a bare value may hold =");
        Assert.assertEquals(kinds("<p title=\"<!-- > <b>\">x</p>"), "STE", "a quoted value holds anything");
        Assert.assertEquals(kinds("<p\n  class = \"a\"\n>x</P >"), "STE");
        Assert.assertEquals(kinds("<o:p>x</o:p><my-el a>y</my-el>"), "STESTE");
        Assert.assertFalse(MarkupScan.of("<p class=\"a\">x</p><!-- c -->").broken());
    }

    @Test
    public void whatIsNotWrittenWholeIsBroken() {
        Assert.assertEquals(kinds("1 < 2"), "TXT", "a < that starts nothing is a piece by itself");
        Assert.assertEquals(kinds("a <"), "TX");
        Assert.assertEquals(kinds("<p>x</p><b"), "STEX", "a tag the body never finishes");
        Assert.assertEquals(kinds("<a href=\"x\"title=\"y\">z"), "XT", "no space between attributes");
        Assert.assertEquals(kinds("<a \"b\">z"), "XT", "a quote in a name");
        Assert.assertEquals(kinds("<a b=>z"), "XT", "an equals sign and no value");
        Assert.assertEquals(kinds("<a b=\"c>z"), "X", "a quote never closed");
        Assert.assertEquals(kinds("<a b= "), "X");
        Assert.assertEquals(kinds("<a b=c\"d>z"), "XT", "a quote in a bare value");
        Assert.assertEquals(kinds("<a b=c`d>z"), "XT");
        Assert.assertEquals(kinds("<a / b>z"), "XT", "a slash anywhere but the end");
        Assert.assertEquals(kinds("x</p a>y"), "TXT", "an end tag holds its name and nothing else");
        Assert.assertEquals(kinds("x</>y</ p>z<?php ?>w"), "TXTXTXT");
        Assert.assertEquals(kinds("x<!-y- >z<![CDATA[ a ]]>w<!x"), "TXTXTX");
        Assert.assertEquals(kinds("x<!-- never closed"), "TX");
        Assert.assertEquals(kinds("<!doctype html <p>>x"), "XT", "a doctype with a < inside");
        Assert.assertEquals(kinds("<!doctype html"), "X");
        Assert.assertTrue(MarkupScan.of("<p>1 < 2</p>").broken());
    }

    @Test
    public void textOnlyContentRunsToItsOwnEndTag() {
        Assert.assertEquals(kinds("<textarea><p>x</p></textarea>y"), "SWET");
        Assert.assertEquals(kinds("<TITLE>a</b></title >y"), "SWET", "another element's end tag is content");
        Assert.assertEquals(kinds("<style></style><style/>.a{}</style>"), "SESWE", "a style tag never closes itself");
        Assert.assertEquals(kinds("<title>a</titles></title>"), "SWE", "a longer name is no end");
        // A browser lowers ASCII capitals and nothing else: a dotless i is no i, a long s no s.
        Assert.assertEquals(kinds("<title>a</t\u0131tle>b</TITLE>c"), "SWET");
        Assert.assertEquals(kinds("<STYLE>a</\u017ftyle>b</sTyLe>"), "SWE");
        Assert.assertEquals(kinds("<iframe>a</\u0131frame></IFRAME>"), "SWE");
        Assert.assertEquals(kinds("<title>a</title"), "SWX", "an end tag the body never finishes");
        Assert.assertEquals(kinds("<p>x</p><textarea>never closed"), "STEX");
        Assert.assertEquals(kinds("<p>x</p><textarea>"), "STEX", "with nothing after it the tag is the broken piece");
        Assert.assertEquals(kinds("<plaintext>x</plaintext>"), "X", "plaintext never ends");
        Assert.assertEquals(kinds("<title>a</title x>"), "SWX", "an end tag with more than its name");
        final List<MarkupScan.Piece> plain = MarkupScan.of("<title>a b</title><xmp>a < b</xmp>").pieces();
        Assert.assertTrue(plain.get(1).plain());
        Assert.assertFalse(plain.get(4).plain(), "content that holds a <");
    }

    @Test
    public void svgMathAndSelectAreFollowedByName() {
        Assert.assertEquals(kinds("a<svg><g>b</g></svg>c"), "TSsteeT");
        Assert.assertEquals(kinds("<svg class=\"i\"/>a<math/>b"), "STST", "svg and math close themselves");
        Assert.assertEquals(kinds("<select/>a</select>b"), "SteT", "a select does not");
        Assert.assertEquals(kinds("<svg><select></svg>a</select></svg>b"), "SseteeT",
                "an end tag closes only the innermost, so a stray one leaves the reading under svg");
        Assert.assertEquals(kinds("<MATH><mi>x</mi></Math>y"), "SsteeT");
        Assert.assertEquals(kinds("<svg>a</s\u212Avg>b</SVG>c"), "SteteT", "a kelvin sign is no k: the svg stays open");
        Assert.assertEquals(MarkupScan.lower("A\u0130Z\u212A-b"), "a\u0130z\u212A-b");
        Assert.assertEquals(kinds("<svg><title>a</title></svg>"), "Sswee");
    }

    @Test
    public void quotedValuesAreGivenWithoutTheirQuotes() {
        final String body = "<a href=\"/x\" title='y z' n=4 b><i q=\"\">";
        final List<String> values = MarkupScan.of(body).values().stream()
                .map(span -> body.substring(span[0], span[1])).toList();
        Assert.assertEquals(values, List.of("/x", "y z", ""));
        Assert.assertTrue(MarkupScan.of("<a href=\"x\"title=\"y\">").values().isEmpty(), "none from a broken tag");
    }

    @Test
    public void whatEndsIsHiddenAndWhatDoesNotIsNot() {
        final String body = "a<!-- b -->c<textarea>d</textarea>e<p title=\"<!--\">f</p><!-- g";
        final MarkupScan.Spans hidden = MarkupScan.of(body).hidden();
        Assert.assertTrue(hidden.covers(body.indexOf('b')));
        Assert.assertTrue(hidden.covers(body.indexOf('d')), "the very start of text-only content");
        for (final char outside : "acefg".toCharArray()) {
            Assert.assertFalse(hidden.covers(body.indexOf(outside)), String.valueOf(outside));
        }
    }

    @Test
    public void everyOpeningCountsWhereverItStands() {
        final String body = "<p title=\"<!--\">a</p>b-->c<!-- <style> -->d</style>e<![CDATA[f]]>g<xmp>h";
        final MarkupScan.Spans every = MarkupScan.everyOpening(body);
        for (final char inside : "abdfh".toCharArray()) {
            Assert.assertTrue(every.covers(body.indexOf(inside)), String.valueOf(inside));
        }
        for (final char outside : "ceg".toCharArray()) {
            Assert.assertFalse(every.covers(body.indexOf(outside)), String.valueOf(outside));
        }
        Assert.assertTrue(every.covers(body.length() + 5), "an opening the body never ends has no end");
        Assert.assertFalse(MarkupScan.everyOpening("<p>plain</p>").covers(3));
        Assert.assertFalse(MarkupScan.everyOpening("<!---->x").covers(0), "not at an opening's first character");
    }
}

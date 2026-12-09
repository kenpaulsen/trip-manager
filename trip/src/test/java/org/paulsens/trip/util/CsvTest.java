package org.paulsens.trip.util;

import java.util.Arrays;
import java.util.List;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;

/**
 * CSV as RFC 4180 writes it, and the one guard a spreadsheet needs: text somebody typed must never be run as a
 * formula. The ledger migration's files and the store's report exports both write through here.
 */
public class CsvTest {

    @Test
    public void aPlainCellIsWrittenAsItIs() {
        assertEquals(Csv.line(List.of("order", "20261209033007-pay-123", "126.60", "-9.65", "2026-12-09")),
                "order,20261209033007-pay-123,126.60,-9.65,2026-12-09");
        assertEquals(Csv.line(List.of("one")), "one");
        assertEquals(Csv.line(List.of()), "");
        assertEquals(Csv.line(List.of("it's", "a b", "semi;colon", "tab\there")), "it's,a b,semi;colon,tab\there",
                "only a comma, a quote, a line break and edge spaces need quoting");
    }

    @Test
    public void aCellHoldingACommaAQuoteOrALineBreakIsQuoted() {
        assertEquals(Csv.line(List.of("Hoodie, Navy", "plain")), "\"Hoodie, Navy\",plain");
        assertEquals(Csv.line(List.of("two\nlines")), "\"two\nlines\"");
        assertEquals(Csv.line(List.of("two\r\nlines")), "\"two\r\nlines\"");
        assertEquals(Csv.line(List.of("carriage\rreturn")), "\"carriage\rreturn\"");
    }

    @Test
    public void aQuoteInsideACellIsDoubled() {
        assertEquals(Csv.line(List.of("the \"Pilgrim\" hoodie")), "\"the \"\"Pilgrim\"\" hoodie\"");
        assertEquals(Csv.line(List.of("\"")), "\"\"\"\"");
        assertEquals(Csv.line(List.of("a \"b\", c")), "\"a \"\"b\"\", c\"");
    }

    /** A reader that trims would lose them, so a cell with a space at either edge is quoted. */
    @Test
    public void edgeSpacesAreKeptByQuoting() {
        assertEquals(Csv.line(List.of(" lead", "trail ", "in side")), "\" lead\",\"trail \",in side");
        assertEquals(Csv.line(List.of(" ")), "\" \"");
        assertEquals(Csv.line(List.of("\tlead")), "\"\tlead\"");
    }

    @Test
    public void aMissingCellIsAnEmptyOne() {
        assertEquals(Csv.line(Arrays.asList("a", null, "", "d")), "a,,,d");
        assertEquals(Csv.line(Arrays.asList(null, null)), ",");
    }

    @Test
    public void everyRecordOfADocumentEndsInCrLf() {
        assertEquals(Csv.CRLF, "\r\n");
        assertEquals(Csv.document(List.of(List.of("Order", "Total"), List.of("1208-ADCW", "126.60"))),
                "Order,Total\r\n1208-ADCW,126.60\r\n");
        assertEquals(Csv.document(List.of()), "");
        assertEquals(Csv.document(List.of(List.of("note"), List.of("line one\nline two"))),
                "note\r\n\"line one\nline two\"\r\n", "a line break inside a cell stays the cell's own");
    }

    /** A spreadsheet evaluates a cell that starts like a formula; a leading apostrophe makes it text. */
    @Test
    public void typedTextThatStartsLikeAFormulaGetsAnApostrophe() {
        assertEquals(Csv.typed("=HYPERLINK(\"http://evil.example\",\"Click\")"),
                "'=HYPERLINK(\"http://evil.example\",\"Click\")");
        assertEquals(Csv.typed("=1+1"), "'=1+1");
        assertEquals(Csv.typed("+1+1"), "'+1+1");
        assertEquals(Csv.typed("-1+1"), "'-1+1");
        assertEquals(Csv.typed("@SUM(A1:A9)"), "'@SUM(A1:A9)");
        assertEquals(Csv.typed("\t=1+1"), "'\t=1+1");
        assertEquals(Csv.typed("\r=1+1"), "'\r=1+1");
        assertEquals(Csv.typed("="), "'=");
    }

    @Test
    public void typedTextThatIsOnlyTextIsLeftAlone() {
        assertEquals(Csv.typed("Pilgrim Hoodie"), "Pilgrim Hoodie");
        assertEquals(Csv.typed("a=b"), "a=b", "only the FIRST character starts a formula");
        assertEquals(Csv.typed("1-2"), "1-2");
        assertEquals(Csv.typed("user@example.com"), "user@example.com");
        assertEquals(Csv.typed("'quoted"), "'quoted");
        assertEquals(Csv.typed(""), "");
        assertEquals(Csv.typed(null), "");
    }

    /** The guard and the quoting stack: a formula-looking name with a comma is apostrophized, then quoted. */
    @Test
    public void aTypedCellIsGuardedThenQuoted() {
        assertEquals(Csv.line(List.of(Csv.typed("=SUM(A1,A2)"), "-9.65")), "\"'=SUM(A1,A2)\",-9.65",
                "the computed amount keeps its sign: it is a number, not typed text");
        assertEquals(Csv.line(List.of(Csv.typed("+\"x\""))), "\"'+\"\"x\"\"\"");
    }
}

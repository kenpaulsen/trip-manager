package org.paulsens.trip.migrate;

import java.util.List;
import org.paulsens.trip.util.Csv;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;

/**
 * The ledger migration's CSV after its writing half moved to the shared {@link Csv}: it writes exactly what
 * {@code Csv} writes, and still reads back every cell it wrote.
 */
public class LedgerCsvTest {

    private static final List<List<String>> AWKWARD = List.of(
            List.of("id", "name", "note"),
            List.of("p-1", "Hoodie, Navy", "the \"Pilgrim\" one"),
            List.of("p-2", " edge spaces ", "two\nlines"),
            List.of("p-3", "", "'=SUM(A1,A2)"),
            List.of("p-4", "-12.50", "café"));

    @Test
    public void itWritesWhatTheSharedCsvWrites() {
        for (final List<String> record : AWKWARD) {
            assertEquals(LedgerCsv.line(record), Csv.line(record));
        }
        assertEquals(LedgerCsv.line(List.of("p-1", "Hoodie, Navy", "say \"hi\"")),
                "p-1,\"Hoodie, Navy\",\"say \"\"hi\"\"\"");
        assertEquals(LedgerCsv.typed("=1+1"), "'=1+1");
        assertEquals(LedgerCsv.typed("@cmd"), "'@cmd");
        assertEquals(LedgerCsv.typed("Trip deposit"), "Trip deposit");
        assertEquals(LedgerCsv.typed(null), "");
    }

    @Test
    public void whatItWritesItReadsBack() {
        assertEquals(LedgerCsv.parse(Csv.document(AWKWARD)), AWKWARD);
        final StringBuilder byLine = new StringBuilder();
        AWKWARD.forEach(record -> byLine.append(LedgerCsv.line(record)).append('\n'));
        assertEquals(LedgerCsv.parse(byLine.toString()), AWKWARD, "with a spreadsheet's bare line feeds too");
    }

    @Test
    public void aSpreadsheetsByteOrderMarkAndMissingLastLineEndAreTolerated() {
        assertEquals(LedgerCsv.parse("﻿id,name\r\np-1,\"Hoodie, Navy\""),
                List.of(List.of("id", "name"), List.of("p-1", "Hoodie, Navy")));
        assertEquals(LedgerCsv.parse(""), List.of());
        assertEquals(LedgerCsv.parse("a,,\r\n\r\n,b\r\n"), List.of(List.of("a", "", ""), List.of("", "b")),
                "an empty line is no record; empty cells are cells");
    }
}

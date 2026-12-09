package org.paulsens.trip.util;

import java.util.ArrayList;
import java.util.List;
import org.testng.Assert;

/**
 * Reads an RFC 4180 file's text back into its cells, for a test of something that WRITES one: a strict reader, so
 * what it accepts is what a spreadsheet and an accountant's import accept. It fails the test on a record that does
 * not end in CRLF and on a quote that is not closed.
 */
public final class CsvText {

    private CsvText() {
    }

    /** Every record of {@code csv}, each a list of its cells with the quoting undone. */
    public static List<List<String>> records(final String csv) {
        final List<List<String>> records = new ArrayList<>();
        List<String> record = new ArrayList<>();
        final StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        int at = 0;
        while (at < csv.length()) {
            final char next = csv.charAt(at);
            if (quoted) {
                if (next == '"' && at + 1 < csv.length() && csv.charAt(at + 1) == '"') {
                    cell.append('"');
                    at++;
                } else if (next == '"') {
                    quoted = false;
                } else {
                    cell.append(next);
                }
            } else if (next == '"') {
                quoted = true;
            } else if (next == ',') {
                record.add(cell.toString());
                cell.setLength(0);
            } else if (next == '\r') {
                Assert.assertTrue(at + 1 < csv.length() && csv.charAt(at + 1) == '\n', "a record ends in CRLF");
                record.add(cell.toString());
                cell.setLength(0);
                records.add(record);
                record = new ArrayList<>();
                at++;
            } else {
                Assert.assertNotEquals(next, '\n', "a bare line feed outside a quoted cell");
                cell.append(next);
            }
            at++;
        }
        Assert.assertFalse(quoted, "an open quote at the end of the file");
        Assert.assertTrue(record.isEmpty() && cell.length() == 0, "the last record must end in CRLF");
        return records;
    }

    /** The record whose first cell is {@code first}; fails when there is none or more than one. */
    public static List<String> recordStarting(final String csv, final String first) {
        final List<List<String>> found = records(csv).stream().filter(row -> first.equals(row.get(0))).toList();
        Assert.assertEquals(found.size(), 1, "records starting with " + first);
        return found.get(0);
    }
}

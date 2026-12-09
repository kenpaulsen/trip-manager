package org.paulsens.trip.util;

import java.util.List;

/**
 * Writing CSV text (RFC 4180), spelled once: a cell holding a comma, a quote, a line break or edge spaces is
 * quoted, a quote inside it doubled. The ledger migration's files and the store's report exports both write
 * through here, so one file can never quote differently from another.
 *
 * <p>Two kinds of cell, and the caller says which. A cell the code COMPUTED (an id, an amount, a date) is written
 * as it is. A cell somebody TYPED (a name, a category, a note) goes through {@link #typed} first, because a
 * spreadsheet runs a typed cell that starts like a formula.
 */
public final class Csv {

    /** The record separator RFC 4180 names, and the one a spreadsheet on any system reads. */
    public static final String CRLF = "\r\n";

    private Csv() {
    }

    /** One record, without its line end. */
    public static String line(final List<String> cells) {
        return String.join(",", cells.stream().map(Csv::cell).toList());
    }

    /** Every record, each ended by {@link #CRLF}: a whole file's text. */
    public static String document(final List<List<String>> records) {
        final StringBuilder text = new StringBuilder();
        for (final List<String> record : records) {
            text.append(line(record)).append(CRLF);
        }
        return text.toString();
    }

    private static String cell(final String value) {
        final String text = value == null ? "" : value;
        final boolean quote = text.contains(",") || text.contains("\"") || text.contains("\n")
                || text.contains("\r") || !text.equals(text.strip());
        return quote ? "\"" + text.replace("\"", "\"\"") + "\"" : text;
    }

    /**
     * Text somebody TYPED (a name, a category, a note), made safe to open in a spreadsheet: one starting with
     * {@code = + - @}, a tab or a carriage return would be evaluated as a formula, so it gets a leading
     * apostrophe. Never applied to a cell the code computes or reads back (ids, amounts, dates): a negative
     * amount must stay a number.
     */
    public static String typed(final String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        return "=+-@\t\r".indexOf(value.charAt(0)) >= 0 ? "'" + value : value;
    }
}

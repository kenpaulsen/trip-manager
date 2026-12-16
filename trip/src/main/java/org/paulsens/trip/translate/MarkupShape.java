package org.paulsens.trip.translate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Attribute;
import org.jsoup.nodes.Element;

/**
 * Whether a translated HTML fragment still has its source's markup. Compared: how many of each tag, with the same
 * attributes and every attribute's value exactly (a link, a picture, a class, a style). Not compared: the order of
 * the elements (an inline tag moves with the words when word order changes) and the value of the attributes that
 * hold words ({@code alt}, {@code title}, {@code aria-label}, {@code placeholder}), which is translated. Anything
 * else (a dropped link, an invented attribute, a changed address) fails, and the caller keeps the source text for
 * that field.
 */
public final class MarkupShape {

    private MarkupShape() {
    }

    /** Whether {@code translated} has the same markup as {@code source}. */
    public static boolean matches(final String source, final String translated) {
        if (source == null || translated == null) {
            return source == null && translated == null;
        }
        return signature(source).equals(signature(translated));
    }

    /** One line per element (tag, its sorted attribute names, its href and src), sorted so order is free. */
    static List<String> signature(final String html) {
        final List<String> lines = new ArrayList<>();
        for (final Element element : Jsoup.parseBodyFragment(html).body().getAllElements()) {
            if (element.tagName().equals("body")) {
                continue;
            }
            final List<String> attributes = new ArrayList<>();
            for (final Attribute attribute : element.attributes()) {
                final String name = attribute.getKey().toLowerCase(Locale.ROOT);
                attributes.add(TranslatableFields.WORD_ATTRIBUTES.contains(name) ? name
                        : name + "=" + attribute.getValue());
            }
            Collections.sort(attributes);
            lines.add(element.tagName() + attributes);
        }
        Collections.sort(lines);
        return lines;
    }
}

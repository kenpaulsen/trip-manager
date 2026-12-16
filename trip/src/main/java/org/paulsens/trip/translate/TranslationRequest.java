package org.paulsens.trip.translate;

import java.util.List;
import org.paulsens.trip.model.Language;

/**
 * Everything one call to a {@link PageTranslator} needs, and nothing more: no page key, organization, person or id
 * leaves the server with it, only the words and markup being translated.
 *
 * @param source the language the items are written in, or null when nobody knows (an "original page" whose
 *               language the site no longer records: the engine then detects it)
 * @param target the language wanted
 * @param items  the pieces, in page order
 */
public record TranslationRequest(Language source, Language target, List<TranslationItem> items) {

    public TranslationRequest {
        items = List.copyOf(items);
    }

    /** How many characters this request sends, the unit every allowance is counted in. */
    public int characters() {
        return items.stream().mapToInt(item -> item.text().length()).sum();
    }
}

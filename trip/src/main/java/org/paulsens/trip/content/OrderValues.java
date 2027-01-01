package org.paulsens.trip.content;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Placeholder;

/**
 * The editor's view of a section's {@link Placeholder.Type#ORDER} prompts: a map from a prompt's name to ALL of
 * its choices in order, for the list an author drags. The order is stored in the section's one string value,
 * comma-separated ({@link ContentInstance#getListValues()}), so nothing new rides the stored row.
 *
 * <p>A read answers every choice the provider offers now: the stored ones first, in their stored order, then any
 * the stored order does not name (an organization that joined since), as offered. A stored value that is no
 * longer offered is left out of the list. A write takes only offered values from the browser: the order comes
 * back from there, and a value nobody offered is nobody's choice.
 *
 * <p>A stored value that is no longer offered KEEPS ITS PLACE through a write ({@link #keepingHeld}): the author
 * cannot see it to move it, and the choice may come back (an organization that shares again), as a pick that is
 * no longer offered is kept for the same reason ({@code PartnerPickChoices}). Dropped, it would come back last
 * after any unrelated save of the section.
 *
 * <p>Built per call and never held: the page binds {@code #{content.orderValues(editContent)[ph.name]}}, and both
 * the read and the write go straight through to the section being edited.
 */
public final class OrderValues extends AbstractMap<String, Object> {

    private final ContentInstance instance;
    private final Function<String, List<ProgrammaticContentTemplate.Choice>> choices;

    /**
     * @param instance the section being edited; null reads as no choices and ignores a write
     * @param choices  a prompt's choices by its name, as the editor offers them now
     */
    public OrderValues(final ContentInstance instance,
            final Function<String, List<ProgrammaticContentTemplate.Choice>> choices) {
        this.instance = instance;
        this.choices = choices;
    }

    @Override
    public List<String> get(final Object key) {
        if (instance == null || key == null) {
            return List.of();
        }
        final List<String> offered = offered(key.toString());
        return inOrder(ContentInstance.splitList(instance.getValues().get(key.toString())), offered);
    }

    @Override
    public Object put(final String key, final Object items) {
        if (instance == null || key == null) {
            return List.of();
        }
        final List<String> offered = offered(key);
        final List<String> stored = ContentInstance.splitList(instance.getValues().get(key));
        instance.getListValues().put(key,
                keepingHeld(stored, inOrder(ContentInstance.pickedItems(items), offered), offered));
        return inOrder(stored, offered);
    }

    /** The label of one choice of the prompt {@code key}, for its row in the list; the value itself when unknown. */
    public String labelOf(final String key, final String value) {
        return choices.apply(key).stream()
                .filter(choice -> choice.value().equals(value))
                .map(ProgrammaticContentTemplate.Choice::label)
                .findFirst().orElse(value);
    }

    /** Nothing iterates this view: it is read and written one prompt at a time, by name. */
    @Override
    public Set<Map.Entry<String, Object>> entrySet() {
        return Set.of();
    }

    private List<String> offered(final String key) {
        return choices.apply(key).stream().map(ProgrammaticContentTemplate.Choice::value).toList();
    }

    /**
     * {@code ordered} (offered values, in the order just given) with each of {@code stored} that is no longer
     * offered kept where it stood: the stored list is walked, a held value stays, and each offered one's place is
     * taken by the next of {@code ordered}; whatever of {@code ordered} is left follows.
     */
    static List<String> keepingHeld(final List<String> stored, final List<String> ordered,
            final List<String> offered) {
        final Iterator<String> next = ordered.iterator();
        final List<String> kept = new ArrayList<>();
        for (final String value : stored) {
            if (offered.contains(value)) {
                if (next.hasNext()) {
                    kept.add(next.next());
                }
            } else if (!kept.contains(value)) {
                kept.add(value);
            }
        }
        next.forEachRemaining(kept::add);
        return kept;
    }

    /** Each of {@code first} that is offered, in its order, then the offered values it does not name. */
    static List<String> inOrder(final List<String> first, final List<String> offered) {
        final List<String> ordered = new ArrayList<>();
        first.stream().filter(offered::contains).filter(value -> !ordered.contains(value)).forEach(ordered::add);
        offered.stream().filter(value -> !ordered.contains(value)).forEach(ordered::add);
        return ordered;
    }
}

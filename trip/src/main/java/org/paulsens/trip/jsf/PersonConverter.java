package org.paulsens.trip.jsf;

import jakarta.faces.component.UIComponent;
import jakarta.faces.context.FacesContext;
import jakarta.faces.convert.Converter;
import jakarta.faces.convert.FacesConverter;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Person;

@Slf4j
@FacesConverter("person")
public class PersonConverter implements Converter {
    @Override
    public Object getAsObject(final FacesContext ctx, final UIComponent comp, final String value) {
        final Person person = DAO.getInstance().getPerson(Person.Id.from(value), Cached.YES)
                .orElse(null);
        if (person == null) {
            log.warn("Unable to find person: {}", value);
        }
        return person;
    }

    @Override
    public String getAsString(final FacesContext ctx, final UIComponent comp, final Object value) {
        if (value instanceof Person) {
            return ((Person) value).getId().getValue();
        } else if (value instanceof Person.Id) {
            return ((Person.Id) value).getValue();
        } else if (value instanceof String) {
            return (String) value;
        }
        log.warn("Unable to convert {} of type {} to a Person.", value,
                value == null ? "null" : value.getClass().getName());
        return null;
    }
}

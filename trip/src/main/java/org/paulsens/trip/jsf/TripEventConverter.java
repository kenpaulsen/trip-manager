package org.paulsens.trip.jsf;

import jakarta.faces.component.UIComponent;
import jakarta.faces.context.FacesContext;
import jakarta.faces.convert.Converter;
import jakarta.faces.convert.FacesConverter;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.TripEvent;

@FacesConverter("tripEvent")
public class TripEventConverter implements Converter<TripEvent> {
    @Override
    public TripEvent getAsObject(final FacesContext ctx, final UIComponent comp, final String value) {
        return DAO.getInstance().getTripEvent(value, Cached.YES);
    }

    @Override
    public String getAsString(final FacesContext ctx, final UIComponent comp, final TripEvent value) {
        return value.getId();
    }
}

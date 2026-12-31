package org.paulsens.trip.api;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.PrivilegeCommands;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;

/**
 * Who is allowed to do what.
 *
 * <p>This resource grants access, which makes its own audit trail the one that matters most: every other
 * record answers "who did this", and these answer "who was able to". {@code savePrivilege} is called through
 * its {@code AuditActor} overload so a grant made over the API is attributed to a person rather than to nobody.
 *
 * <p>A site administrator's, every route: whoever edits these rows can grant themselves anything, so no
 * privilege opens them. A row is created, and a holder added, only under a name this build knows at that scope
 * ({@link PrivilegeCommands#isKnown}); a stored row of any other name can still be read, emptied and revoked.
 */
@Slf4j
@Path("privileges")
@TripApi
public class PrivilegesResource extends BaseResource {

    private static final String V1 = ApiMediaTypes.PRIVILEGES_V1;

    @Override
    protected String versionedType() {
        return V1;
    }

    /** Global privileges, or a trip's if {@code trip} is given. */
    @GET
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response list(@QueryParam("trip") final String tripId) {
        if (!privileges().isSiteAdmin()) {
            return error(403, ApiErrors.FORBIDDEN, Text.get("api.privileges.adminRequired"));
        }
        final PrivilegeCommands commands = Beans.get(PrivilegeCommands.class);
        final List<Privilege> found = (tripId == null || tripId.isBlank())
                ? commands.getGlobalPrivileges() : commands.getTripPrivileges(tripId);
        return ok(found.stream().map(PrivilegesResource::toDto).toList());
    }

    @GET
    @Path("{name}")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response get(@PathParam("name") final String name, @QueryParam("trip") final String tripId) {
        if (!privileges().isSiteAdmin()) {
            return error(403, ApiErrors.FORBIDDEN, Text.get("api.privileges.adminRequired"));
        }
        final Privilege privilege = Beans.get(PrivilegeCommands.class).getPrivilege(name, tripId);
        if (privilege == null || privilege == Privilege.NONE) {
            return error(404, ApiErrors.NOT_FOUND, Text.get("api.privileges.noSuchPrivilege"));
        }
        return ok(toDto(privilege));
    }

    /** Whether a specific person holds a privilege. The question the pages ask constantly. */
    @GET
    @Path("{name}/holders/{personId}")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response check(
            @PathParam("name") final String name,
            @PathParam("personId") final String personIdParam,
            @QueryParam("trip") final String tripId) {
        if (!privileges().isSiteAdmin()) {
            return error(403, ApiErrors.FORBIDDEN, Text.get("api.privileges.adminRequired"));
        }
        // "held" is the ROW: an editor of rows must see a grant that is inert, or carried by a stronger one.
        final boolean held = Beans.get(PrivilegeCommands.class)
                .holds(name, tripId, Person.Id.from(personIdParam));
        return ok(Map.of("name", name, "personId", personIdParam, "held", held));
    }

    /** Creates a privilege, or replaces its membership wholesale. */
    @PUT
    @Path("{name}")
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response save(
            @PathParam("name") final String name,
            @HeaderParam(CSRF_HEADER) final String csrf,
            @QueryParam("trip") final String tripId,
            final PrivilegeBody body) {
        final Response refusal = refusalToGrant(csrf, name, tripId);
        if (refusal != null) {
            return refusal;
        }
        final PrivilegeCommands commands = Beans.get(PrivilegeCommands.class);
        final String description = (body == null || body.description() == null)
                ? commands.getOrCreate(name, tripId, "").getDescription() : body.description();
        final List<Person.Id> people = (body == null || body.people() == null)
                ? List.of() : body.people().stream().map(Person.Id::from).toList();
        final Privilege privilege = commands.createPrivilege(name, description, tripId, people);
        // The actor-taking overload: the no-arg one resolves through FacesContext and would record every grant
        // made over this API as having no actor at all.
        if (!commands.savePrivilege(privilege, actor())) {
            return error(500, ApiErrors.STORE_FAILED, Text.get("api.privileges.notSaved"));
        }
        return ok(toDto(privilege));
    }

    /** Grants a privilege to one person, leaving the rest of the membership alone. */
    @POST
    @Path("{name}/holders/{personId}")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response add(
            @PathParam("name") final String name,
            @PathParam("personId") final String personIdParam,
            @HeaderParam(CSRF_HEADER) final String csrf,
            @QueryParam("trip") final String tripId) {
        final Response refusal = refusalToGrant(csrf, name, tripId);
        if (refusal != null) {
            return refusal;
        }
        final PrivilegeCommands commands = Beans.get(PrivilegeCommands.class);
        // Existence is checked FIRST because add() answers false for two opposite reasons: "already held"
        // (the caller's intent is satisfied) and "no such privilege" (the grant silently did not happen).
        // Before this check, a grant against a privilege nobody created reported {"alreadyHeld": true}.
        if (commands.getPrivilege(name, tripId).getId().isEmpty()) {
            return error(404, ApiErrors.NOT_FOUND, tripId == null || tripId.isBlank()
                    ? Text.get("api.privileges.noneNamed", name)
                    : Text.get("api.privileges.noneNamedForTrip", name));
        }
        // Asked before add() for the same reason: a grant the scope's organization may not make would be a row
        // that does nothing, and add()'s false would read as "already held".
        if (commands.isInert(name, tripId)) {
            return error(409, ApiErrors.CONFLICT, Text.get("api.privileges.notOffered", name));
        }
        final boolean added = commands.add(name, tripId, Person.Id.from(personIdParam));
        return ok(Map.of("granted", added, "alreadyHeld", !added));
    }

    @DELETE
    @Path("{name}/holders/{personId}")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response remove(
            @PathParam("name") final String name,
            @PathParam("personId") final String personIdParam,
            @HeaderParam(CSRF_HEADER) final String csrf,
            @QueryParam("trip") final String tripId) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        if (!privileges().isSiteAdmin()) {
            return error(403, ApiErrors.FORBIDDEN, Text.get("api.privileges.adminRequired"));
        }
        final boolean removed = Beans.get(PrivilegeCommands.class)
                .remove(name, tripId, Person.Id.from(personIdParam));
        return ok(Map.of("revoked", removed, "didNotHold", !removed));
    }

    /**
     * Why this caller may not create a row or add a holder under {@code name} at this scope, or null: the CSRF
     * header, a site administrator, and a name known at that scope, in that order.
     */
    private Response refusalToGrant(final String csrf, final String name, final String scopeId) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        if (!privileges().isSiteAdmin()) {
            return error(403, ApiErrors.FORBIDDEN, Text.get("api.privileges.adminRequired"));
        }
        if (!PrivilegeCommands.isKnown(name, scopeId)) {
            return error(422, ApiErrors.VALIDATION_FAILED, Text.get("api.privileges.unknownName", name));
        }
        return null;
    }

    /** A privilege and its membership. */
    public record PrivilegeBody(String description, List<String> people) {
    }

    private static Map<String, Object> toDto(final Privilege privilege) {
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", privilege.getId());
        result.put("description", privilege.getDescription());
        result.put("people", privilege.getPeople().stream().map(Person.Id::getValue).toList());
        return result;
    }
}

package org.paulsens.trip.api;

import jakarta.ws.rs.Consumes;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.action.WaiverCommands;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.WaiverDocument;
import org.paulsens.trip.model.WaiverVersion;

/**
 * An organization's document library (its admins and Documents Admins), a THIN wrapper over
 * {@link WaiverCommands}: list, read a version, create, publish the next version, retire. Who may read or change a
 * document is decided per KIND by {@link WaiverCommands#canManage(String, AdminDocKind)}, inside every command:
 * the store's two policies (STORE_TERMS, STORE_REFUND) also admit the store's managers, and do not exist over this
 * API for an organization whose store is not available. There is no delete and
 * no edit-in-place -- every change of title or text is a new version, because signatures name versions. Every
 * document carries its {@code kind} (TRIP, or a policy page's addition: PRIVACY, TERMS, SUPPORT). See
 * {@code docs/waivers.md}.
 */
@Path("orgs/{orgId}/waivers")
@TripApi
public class OrgWaiversResource extends BaseResource {

    private static final String V1 = ApiMediaTypes.WAIVERS_V1;

    @Override
    protected String versionedType() {
        return V1;
    }

    /** Seam: the bean bound to THIS caller; tests substitute. */
    protected WaiverCommands waivers() {
        return new WaiverCommands(this::caller);
    }

    /**
     * {@code [{id, title, kind, retired, currentVersion, versions:[{number, title, publishedAt, publishedBy,
     * note}]}]}.
     */
    @GET
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response list(@PathParam("orgId") final String orgId) {
        final WaiverCommands waivers = waivers();
        if (!waivers.canManageSome(orgId)) {
            return error(403, ApiErrors.FORBIDDEN, Text.get("api.orgWaivers.adminRequired"));
        }
        final List<Map<String, Object>> out = new ArrayList<>();
        for (final WaiverDocument doc : waivers.documents(orgId)) {
            out.add(summary(doc));
        }
        return ok(out);
    }

    /** One document with {@code bodyHtml} of {@code ?version=} (default the newest). */
    @GET
    @Path("{id}")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response get(@PathParam("orgId") final String orgId, @PathParam("id") final String id,
            @QueryParam("version") final Integer version) {
        final WaiverCommands waivers = waivers();
        if (!waivers.canManageSome(orgId)) {
            return error(403, ApiErrors.FORBIDDEN, Text.get("api.orgWaivers.adminRequired"));
        }
        final WaiverDocument doc = waivers.document(orgId, id);
        final WaiverVersion text = (doc == null) ? null
                : (version == null ? doc.getCurrent() : doc.version(version));
        if (text == null) {
            return error(404, ApiErrors.NOT_FOUND, Text.get("api.orgWaivers.noSuchDocument"));
        }
        final Map<String, Object> out = summary(doc);
        out.put("version", text.getNumber());
        out.put("bodyHtml", text.getBodyHtml());
        out.put("sha256", text.getSha256());
        return ok(out);
    }

    /**
     * Body {@code {title, bodyHtml, note?, kind?}} ({@code kind} defaults to TRIP; a policy kind's title is its
     * fixed one, and a second live one of that kind is refused); answers the new document's summary.
     */
    @POST
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response create(@PathParam("orgId") final String orgId, @HeaderParam(CSRF_HEADER) final String csrf,
            final Map<String, Object> body) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        final AdminDocKind kind = AdminDocKind.named(JsonBody.str(body, "kind"));
        if (kind == null) {
            return error(400, ApiErrors.VALIDATION_FAILED, Text.get("api.orgWaivers.unknownKind"));
        }
        return answer(waivers().createDocument(orgId, kind, JsonBody.str(body, "title"),
                JsonBody.str(body, "bodyHtml"), JsonBody.str(body, "note")));
    }

    /** Body {@code {bodyHtml, title?, note?}} ({@code title} defaults to the current one): the next version. */
    @POST
    @Path("{id}/versions")
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response publish(@PathParam("orgId") final String orgId, @PathParam("id") final String id,
            @HeaderParam(CSRF_HEADER) final String csrf, final Map<String, Object> body) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        final WaiverCommands waivers = waivers();
        final WaiverDocument existing = waivers.document(orgId, id);
        final String title = (JsonBody.str(body, "title") != null || existing == null) ? JsonBody.str(body, "title")
                : existing.getTitle();
        return answer(waivers.publishVersion(orgId, id, title, JsonBody.str(body, "bodyHtml"),
                JsonBody.str(body, "note")));
    }

    /** Body {@code {retired}}: hides the document from the trip pickers (or restores it). */
    @PUT
    @Path("{id}")
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response update(@PathParam("orgId") final String orgId, @PathParam("id") final String id,
            @HeaderParam(CSRF_HEADER) final String csrf, final Map<String, Object> body) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        return answer(waivers().setRetired(orgId, id, JsonBody.bool(body, "retired", false)));
    }

    private Response answer(final WaiverCommands.Result result) {
        return switch (result.code()) {
            case WaiverCommands.Result.OK -> ok(summary(result.document()));
            case WaiverCommands.Result.NOT_ALLOWED -> error(403, ApiErrors.FORBIDDEN, result.message());
            case WaiverCommands.Result.NOT_FOUND -> error(404, ApiErrors.NOT_FOUND, result.message());
            case WaiverCommands.Result.CONFLICT -> error(409, ApiErrors.CONFLICT, result.message());
            case WaiverCommands.Result.VALIDATION_FAILED ->
                    error(400, ApiErrors.VALIDATION_FAILED, result.message());
            default -> error(500, ApiErrors.STORE_FAILED, result.message());
        };
    }

    private static Map<String, Object> summary(final WaiverDocument doc) {
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", doc.getId());
        out.put("title", doc.getTitle());
        out.put("kind", doc.getKind().name());
        out.put("retired", doc.isRetired());
        out.put("currentVersion", doc.getCurrentNumber());
        final List<Map<String, Object>> versions = new ArrayList<>();
        for (final WaiverVersion v : doc.getVersions()) {
            final Map<String, Object> row = new LinkedHashMap<>();
            row.put("number", v.getNumber());
            row.put("title", v.getTitle());
            row.put("publishedAt", v.getPublishedAt());
            row.put("publishedBy", v.getPublishedBy() == null ? null : v.getPublishedBy().getValue());
            row.put("note", v.getNote());
            versions.add(row);
        }
        out.put("versions", versions);
        return out;
    }
}

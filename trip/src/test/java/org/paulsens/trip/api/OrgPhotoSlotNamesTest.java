package org.paulsens.trip.api;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.action.ChatAlbumAccess;
import org.paulsens.trip.action.ChatCommands;
import org.paulsens.trip.action.MediaCommands;
import org.paulsens.trip.action.OrgPhotos;
import org.paulsens.trip.action.PersonCommands;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.action.TripCommands;
import org.paulsens.trip.content.ProgrammaticContentTemplate;
import org.paulsens.trip.content.ProgrammaticTypes;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Person;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * The rules for an organization's own photos hold however their slot's name is written ({@link OrgPhotos#isSlot},
 * through {@link MediaCommands#slotName}): the slot listing, the read by id and a File section's picker.
 */
public class OrgPhotoSlotNamesTest extends ResourceTestSupport {

    private static final Person.Id ADMIN = Person.Id.from("slot-names-admin");
    private static final List<String> NAMES =
            List.of(OrgPhotos.SLOT, " " + OrgPhotos.SLOT + " ", "ORG-PHOTOS", "Org-Photos\t");

    private MediaCommands media;
    private MediaResource resource;

    @BeforeMethod
    public void bindBeans() {
        media = bindMock(MediaCommands.class);
        bindMock(PersonCommands.class);
        bindMock(TripCommands.class);
        bind(ChatAlbumAccess.class, new ChatAlbumAccess(ChatCommands::getChatCommands, () -> media));
        resource = resource(new MediaResource());
    }

    @Test
    public void aSlotNameIsThisSlotsHoweverItIsWritten() {
        for (final String name : NAMES) {
            Assert.assertTrue(OrgPhotos.isSlot(name), "[" + name + "]");
        }
    }

    /** An organization's own photos are never listed by slot through this API, a media admin's request included. */
    @Test
    public void anOrganizationsOwnPhotosAreNeverListedBySlotHoweverTheNameIsWritten() {
        for (final String name : NAMES) {
            assertError(resource.inSlot(name), 404, ApiErrors.NOT_FOUND);
        }
        signedInAsSiteAdmin(ADMIN);
        final MediaResource adminResource = resource(new MediaResource());
        for (final String name : NAMES) {
            assertError(adminResource.inSlot(name), 404, ApiErrors.NOT_FOUND);
        }
        Mockito.verify(media, Mockito.never()).getDiscoverableInSlot(ArgumentMatchers.anyString());
        Mockito.verify(media, Mockito.never()).getVisibleInSlot(ArgumentMatchers.anyString(),
                ArgumentMatchers.anyInt());
    }

    /** One of an organization's own photos is not answered by its id to somebody who does not manage it. */
    @Test
    public void anOrganizationsOwnPhotoIsNotReadByItsIdHoweverItsSlotIsWritten() {
        Mockito.when(media.getVisible("o1")).thenReturn(row("o1", UUID.randomUUID().toString(), "Org-Photos"));
        assertError(resource.get("o1"), 404, ApiErrors.NOT_FOUND);
    }

    /** A File section's picker leaves an organization's own photos out. */
    @Test
    public void theFilePickerLeavesAnOrganizationsOwnPhotosOutHoweverTheirSlotIsWritten() {
        final String org = UUID.randomUUID().toString();
        final List<String> ids = List.of("library-" + UUID.randomUUID(), "org-photo-" + UUID.randomUUID());
        Assert.assertTrue(DAO.getInstance().saveMedia(row(ids.get(0), org, "home-docs")));
        Assert.assertTrue(DAO.getInstance().saveMedia(row(ids.get(1), org, "Org-Photos")));
        try {
            final ProgrammaticContentTemplate file = ProgrammaticTypes.byId("file").orElseThrow();
            final Set<String> offered = TenancyFixtures.onSite(TenancyFixtures.siteOf(org),
                    () -> file.choicesFor("mediaId")).stream()
                    .map(ProgrammaticContentTemplate.Choice::value)
                    .collect(Collectors.toSet());
            Assert.assertEquals(ids.stream().filter(offered::contains).toList(), List.of(ids.get(0)),
                    "The library item is offered and the organization's own photo is not");
        } finally {
            ids.forEach(DAO.getInstance()::deleteMedia);
        }
    }

    private static MediaItem row(final String id, final String orgId, final String slot) {
        return new MediaItem(id, "org/" + orgId + "/" + id + ".jpg", id, null, "image/jpeg", 1L, slot, 0,
                LocalDateTime.of(2026, 8, 1, 12, 0), "who@example.com", null, null, orgId);
    }
}

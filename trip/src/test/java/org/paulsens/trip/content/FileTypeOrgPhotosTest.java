package org.paulsens.trip.content;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.paulsens.trip.action.OrgPhotos;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.MediaItem;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * A File section's picker lists an organization's library to whoever may add a section, so it leaves out the
 * organization's own photos, which are offered only by their own dialog to whoever may add them.
 */
public class FileTypeOrgPhotosTest {

    @Test
    public void theFilePickerLeavesAnOrganizationsOwnPhotosOut() {
        final String org = UUID.randomUUID().toString();
        final String document = "library-" + UUID.randomUUID();
        final String photo = "org-photo-" + UUID.randomUUID();
        Assert.assertTrue(DAO.getInstance().saveMedia(row(document, org, "home-docs")));
        Assert.assertTrue(DAO.getInstance().saveMedia(row(photo, org, OrgPhotos.SLOT)));
        try {
            final List<String> offered = TenancyFixtures.onSite(TenancyFixtures.siteOf(org),
                    () -> new FileType().choicesFor(FileType.PROP_MEDIA_ID)).stream()
                    .map(ProgrammaticContentTemplate.Choice::value)
                    .toList();
            Assert.assertTrue(offered.contains(document), "An ordinary library item is offered: " + offered);
            Assert.assertFalse(offered.contains(photo), "One of the organization's own photos is not");
        } finally {
            DAO.getInstance().deleteMedia(document);
            DAO.getInstance().deleteMedia(photo);
        }
    }

    private static MediaItem row(final String id, final String orgId, final String slot) {
        return new MediaItem(id, "org/" + orgId + "/" + id + ".jpg", id, null, "image/jpeg", 1L, slot, 0,
                LocalDateTime.of(2026, 8, 1, 12, 0), "who@example.com", null, null, orgId);
    }
}

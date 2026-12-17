package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.paulsens.trip.action.MediaCommands.TripAlbum;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Trip;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The photo-album cap ({@link MediaCommands#HOME_ALBUM_PHOTO_CAP}): an album shows its first photos and a "See
 * all" link, and opens whole only for the reader who asked for it or followed a link to a photo past the cap.
 */
public class MediaHomeAlbumCapTest {

    private static final int CAP = MediaCommands.HOME_ALBUM_PHOTO_CAP;
    private final MediaCommands media = new MediaCommands();

    private static TripAlbum album(final String tripId, final int photoCount) {
        final List<MediaItem> photos = IntStream.range(0, photoCount)
                .mapToObj(at -> new MediaItem("m" + at, "chat/" + tripId + "/p" + at + ".jpg", "Photo " + at, null,
                        "image/jpeg", 100L, "tripChat-" + tripId, 0, LocalDateTime.now(), "seed", null, null))
                .toList();
        return new TripAlbum(Trip.builder().id(tripId).title("Trip " + tripId).people(new ArrayList<>()).build(),
                photos);
    }

    @Test
    public void aLargeAlbumShowsTheCapInOrderAndCountsTheRest() {
        final TripAlbum big = album("t1", CAP + 30);
        final List<MediaItem> shown = media.homeAlbumPhotos(big, null, null);
        Assert.assertEquals(shown.size(), CAP);
        Assert.assertEquals(shown, big.photos().subList(0, CAP), "the first photos, in the album's own order");
        Assert.assertEquals(media.homeAlbumHidden(big, null, null), 30);
    }

    @Test
    public void anAlbumAtOrUnderTheCapShowsEverythingAndNoLink() {
        Assert.assertEquals(media.homeAlbumPhotos(album("t2", CAP), null, null).size(), CAP);
        Assert.assertEquals(media.homeAlbumHidden(album("t2", CAP), null, null), 0);
        Assert.assertEquals(media.homeAlbumHidden(album("t3", 3), "", ""), 0);
    }

    @Test
    public void askingForTheAlbumOpensItWholeAndOnlyThatOne() {
        final TripAlbum asked = album("t4", CAP + 5);
        final TripAlbum other = album("t5", CAP + 5);
        Assert.assertEquals(media.homeAlbumPhotos(asked, "t4", null).size(), CAP + 5);
        Assert.assertEquals(media.homeAlbumHidden(asked, "t4", null), 0);
        Assert.assertEquals(media.homeAlbumPhotos(other, "t4", null).size(), CAP);
    }

    @Test
    public void aDeepLinkPastTheCapOpensItsAlbumWhole() {
        final TripAlbum album = album("t6", CAP + 5);
        final String pastTheCap = album.photos().get(CAP + 2).getS3Key();
        Assert.assertEquals(media.homeAlbumPhotos(album, null, pastTheCap).size(), CAP + 5);
        Assert.assertEquals(media.homeAlbumPhotos(album, null, "chat/elsewhere/x.jpg").size(), CAP,
                "a photo of another album opens nothing here");
    }

    @Test
    public void seeAllKeepsThePageAndItsParametersAndReplacesAnEarlierChoice() {
        final TripAlbum album = album("t7", CAP + 1);
        Assert.assertEquals(media.homeAlbumSeeAllUrl("/", null, album), "/?album=t7#album-t7");
        Assert.assertEquals(media.homeAlbumSeeAllUrl("/trip/tripPage.jsf", "trip=x&album=old&photo=k&lang=es", album),
                "/trip/tripPage.jsf?trip=x&lang=es&album=t7#album-t7");
        Assert.assertEquals(media.homeAlbumSeeAllUrl("//evil.example/x", "", album), "/?album=t7#album-t7",
                "a protocol-relative request path never becomes the link's host");
        Assert.assertEquals(media.homeAlbumAnchor(album("a b", 1)), "album-a+b");
    }
}

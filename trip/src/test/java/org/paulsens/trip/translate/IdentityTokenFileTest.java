package org.paulsens.trip.translate;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.GetWebIdentityTokenRequest;
import software.amazon.awssdk.services.sts.model.GetWebIdentityTokenResponse;

/** The identity token file: a new token each time, readable by this process only, never half written. */
public class IdentityTokenFileTest {

    @Test
    public void aRefreshReplacesTheTokenAndKeepsItPrivate() throws Exception {
        final Path path = Files.createTempDirectory("tr-token").resolve("identity-token");
        final int[] minted = {0};
        final IdentityTokenFile file = new IdentityTokenFile(() -> "jwt-" + ++minted[0], path);
        Assert.assertEquals(file.path(), path);
        file.refresh();
        file.refresh();
        Assert.assertEquals(Files.readString(path), "jwt-2");
        Assert.assertEquals(PosixFilePermissions.toString(Files.getPosixFilePermissions(path)), "rw-------");
        try (var left = Files.list(path.getParent())) {
            Assert.assertEquals(left.count(), 1L, "no half-written file is left beside it");
        }
    }

    @Test
    public void noTokenIsATranslationFailure() throws Exception {
        final IdentityTokenFile file = new IdentityTokenFile(() -> " ",
                Files.createTempDirectory("tr-blank").resolve("identity-token"));
        Assert.assertThrows(TranslationException.class, file::refresh);
    }

    @Test
    public void theServersOwnFileIsInAPrivateFolderAndMintsNothingInLocalMode() throws Exception {
        final IdentityTokenFile file = IdentityTokenFile.forThisServer();
        Assert.assertEquals(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.path().getParent())),
                "rwx------");
        Assert.assertThrows(TranslationException.class, file::refresh);
    }

    @Test
    public void aTokenComesFromStsAndNeverInLocalMode() {
        final StsClient sts = Mockito.mock(StsClient.class);
        Mockito.when(sts.getWebIdentityToken(Mockito.any(GetWebIdentityTokenRequest.class)))
                .thenReturn(GetWebIdentityTokenResponse.builder().webIdentityToken("jwt-from-sts").build());
        Assert.assertEquals(IdentityTokenFile.mintWith(sts, false), "jwt-from-sts");
        Mockito.verify(sts).getWebIdentityToken(IdentityTokenFile.tokenRequest());
        Assert.assertThrows(TranslationException.class, () -> IdentityTokenFile.mintWith(sts, true));
        Mockito.verifyNoMoreInteractions(sts);
    }

    @Test
    public void aTokenThatCannotBeWrittenSaysSo() throws Exception {
        final Path folder = Files.createTempDirectory("tr-gone");
        final IdentityTokenFile file = new IdentityTokenFile(() -> "jwt", folder.resolve("identity-token"));
        Files.delete(folder);
        Assert.assertThrows(UncheckedIOException.class, file::refresh);
    }

    @Test
    public void aFileIsWrittenInAFolder() {
        Assert.assertThrows(NullPointerException.class, () -> new IdentityTokenFile(() -> "jwt", Path.of("/")));
    }

    @Test
    public void theTokenIsAskedForAnthropicsApiAndNothingElse() {
        final GetWebIdentityTokenRequest request = IdentityTokenFile.tokenRequest();
        Assert.assertEquals(request.audience(), List.of("https://api.anthropic.com"),
                "the one audience the task role's policy allows");
        Assert.assertEquals(request.signingAlgorithm(), "RS256");
        Assert.assertEquals(request.durationSeconds(), Integer.valueOf(900), "at most what the policy allows");
    }
}

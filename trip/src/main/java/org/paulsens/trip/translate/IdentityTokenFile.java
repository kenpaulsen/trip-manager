package org.paulsens.trip.translate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.security.SecretsManagerReader;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.GetWebIdentityTokenRequest;

/**
 * The file the Anthropic SDK reads the server's identity token from ({@link Federation}). The token is the ECS task's
 * own, minted by AWS STS {@code GetWebIdentityToken} for the audience {@value #AUDIENCE}: Anthropic exchanges it for a
 * short-lived access token, so no key is stored anywhere.
 *
 * <p>{@link #refresh} writes a NEW token before every Claude call. The SDK reads the file whenever it exchanges, and an
 * exchanged token is spent: a token carrying a {@code jti} claim is accepted once per issuer, and every token
 * expires ({@value #LIFETIME_SECONDS} s). The Java SDK takes a token or a file, not a function, so a fresh file is
 * how a long-running server stays signed in (Anthropic's AWS guide says the same). A mint costs nothing and takes
 * milliseconds; a translation makes a handful of calls.
 *
 * <p>The token is a credential: the file and its folder are readable by this process's user only, a new token
 * replaces the old one in one atomic move (the SDK never reads half a file), and the token is never logged.
 */
public final class IdentityTokenFile {

    /** What the token is for: Anthropic's API, exactly as the federation rule matches it. */
    static final String AUDIENCE = "https://api.anthropic.com";
    static final String SIGNING_ALGORITHM = "RS256";
    static final int LIFETIME_SECONDS = 900;

    private final Supplier<String> mint;
    private final Path file;
    private final Path folder;
    /**
     * One refresh at a time, so two calls never race their moves. A lock, not {@code synchronized}: it is held across
     * the STS call and the file write, and callers are virtual threads.
     */
    private final ReentrantLock writing = new ReentrantLock();

    /** Test seam: where tokens come from, and the file they go to (in a folder of its own). */
    IdentityTokenFile(final Supplier<String> mint, final Path file) {
        this.mint = mint;
        this.file = file.toAbsolutePath();
        this.folder = Objects.requireNonNull(this.file.getParent(), "the token file needs a folder");
    }

    /** The server's own: STS in the deployment's region, in a fresh owner-only folder. */
    static IdentityTokenFile forThisServer() {
        final StsClient sts = StsClient.builder()
                // GetWebIdentityToken exists only on the REGIONAL STS endpoints, never the global one.
                .region(SecretsManagerReader.resolveRegion())
                .credentialsProvider(DefaultCredentialsProvider.builder().build())
                .build();
        return new IdentityTokenFile(() -> mintWith(sts, LocalMode.isLocal()),
                privateFolder().resolve("identity-token"));
    }

    /** One new token from STS; never in local mode. */
    static String mintWith(final StsClient sts, final boolean local) {
        if (local) {
            // Local mode translates with the fake and never reaches AWS; this is the guard if that ever changes.
            throw new TranslationException("No identity token in local mode");
        }
        return sts.getWebIdentityToken(tokenRequest()).webIdentityToken();
    }

    /** What STS is asked for: the task role's token, for Anthropic's API only, RS256, 15 minutes. */
    static GetWebIdentityTokenRequest tokenRequest() {
        return GetWebIdentityTokenRequest.builder()
                .audience(AUDIENCE)
                .signingAlgorithm(SIGNING_ALGORITHM)
                .durationSeconds(LIFETIME_SECONDS)
                .build();
    }

    private static Path privateFolder() {
        try {
            return Files.createTempDirectory("trip-federation",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (final IOException ex) {
            throw new UncheckedIOException("Unable to make a folder for the translation identity token", ex);
        }
    }

    /** The path the SDK reads. */
    public Path path() {
        return file;
    }

    /** Writes a new token, replacing the one before in a single move. */
    public void refresh() {
        writing.lock();
        try {
            write(mint.get());
        } finally {
            writing.unlock();
        }
    }

    private void write(final String token) {
        if (token == null || token.isBlank()) {
            throw new TranslationException("STS gave no identity token");
        }
        try {
            final Path next = Files.createTempFile(folder, "next", ".jwt",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(next, token, StandardCharsets.US_ASCII);
            Files.move(next, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final IOException ex) {
            throw new UncheckedIOException("Unable to write the translation identity token", ex);
        }
    }
}

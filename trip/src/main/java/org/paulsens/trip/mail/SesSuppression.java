package org.paulsens.trip.mail;

import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.util.Env;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.DeleteSuppressedDestinationRequest;
import software.amazon.awssdk.services.sesv2.model.NotFoundException;

/**
 * The mail service's own account-level suppression list, which drops mail to an address that bounced or complained
 * before our code ever sees the send. "Try again" must take the address off it as well as forgetting our own
 * record, or the next mail is dropped exactly as before ({@code docs/mail-problems.md}).
 */
@FunctionalInterface
public interface SesSuppression {

    /**
     * Takes {@code address} off the suppression list. True when it is now off it (including when it never was on
     * it); false when the mail service could not be asked. Never throws.
     */
    boolean remove(String address);

    /** Locally there is no mail service to ask: every address is free. In a deployment, the real list. */
    static SesSuppression forMode() {
        return LocalMode.isLocal() ? address -> true : Live.create();
    }

    /**
     * The real list, through an SES v2 client on the shared sync http stack. Building the client contacts nothing:
     * credentials and the endpoint are resolved on the first call.
     */
    @Slf4j
    final class Live implements SesSuppression {
        private static final Duration CALL_TIMEOUT = Duration.ofSeconds(15);
        private final SesV2Client client;

        /** Test seam: a mocked client. */
        Live(final SesV2Client client) {
            this.client = client;
        }

        static Live create() {
            return new Live(SesV2Client.builder()
                    .region(Env.awsRegion())
                    .credentialsProvider(DefaultCredentialsProvider.builder().build())
                    .overrideConfiguration(o -> o.apiCallTimeout(CALL_TIMEOUT))
                    .build());
        }

        @Override
        public boolean remove(final String address) {
            try {
                client.deleteSuppressedDestination(DeleteSuppressedDestinationRequest.builder()
                        .emailAddress(address).build());
                return true;
            } catch (final NotFoundException notListed) {
                return true;
            } catch (final RuntimeException ex) {
                log.warn("Could not take {} off the SES suppression list", address, ex);
                return false;
            }
        }
    }
}

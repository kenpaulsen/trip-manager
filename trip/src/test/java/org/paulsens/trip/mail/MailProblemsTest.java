package org.paulsens.trip.mail;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.Person;
import org.testng.Assert;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.DeleteSuppressedDestinationRequest;
import software.amazon.awssdk.services.sesv2.model.NotFoundException;

/** Recording, finding and clearing an address's problem ({@code docs/mail-problems.md}). */
public class MailProblemsTest {

    @Test
    public void aRecordedProblemIsFoundByAnySpellingOfTheAddress() {
        final List<String> unsuppressed = new ArrayList<>();
        final MailProblems problems = new MailProblems(address -> unsuppressed.add(address));
        Assert.assertTrue(problems.record(new MailProblem(" Found.Me@Example.com ", MailProblem.Kind.BOUNCE,
                Instant.now(), "General", "m")));
        Assert.assertTrue(problems.problemFor("Found Me <found.me@example.COM>").isPresent());
        Assert.assertTrue(problems.all().stream().anyMatch(p -> "found.me@example.com".equals(p.address())));
        final Person person = new Person();
        person.setEmail("found.me@example.com");
        Assert.assertTrue(problems.problemFor(person).isPresent());
        Assert.assertTrue(problems.problemFor((Person) null).isEmpty());
        Assert.assertTrue(problems.problemFor(new Person()).isEmpty(), "no address, no problem");
        Assert.assertTrue(problems.problemFor(" ").isEmpty());

        Assert.assertTrue(problems.tryAgain("FOUND.ME@example.com", AuditActor.system()));
        Assert.assertEquals(unsuppressed, List.of("found.me@example.com"), "taken off the mail service's list too");
        Assert.assertTrue(DAO.getInstance().getMailProblem("found.me@example.com", Cached.NO).isEmpty());
    }

    @Test
    public void anUnreachableSuppressionListKeepsTheRecord() {
        final MailProblems problems = new MailProblems(address -> false);
        Assert.assertTrue(problems.record(new MailProblem("stuck@example.com", MailProblem.Kind.COMPLAINT,
                Instant.now(), null, null)));
        try {
            Assert.assertFalse(problems.tryAgain("stuck@example.com", AuditActor.system()));
            Assert.assertTrue(problems.problemFor("stuck@example.com").isPresent(),
                    "kept: the flag and its button stay until the mail service agrees");
            Assert.assertFalse(problems.tryAgain(null, AuditActor.system()));
        } finally {
            MailProblems.getInstance().tryAgain("stuck@example.com", AuditActor.system());
        }
    }

    @Test
    public void anIncompleteProblemIsNotRecorded() {
        final MailProblems problems = MailProblems.getInstance();
        Assert.assertFalse(problems.record(null));
        Assert.assertFalse(problems.record(new MailProblem(null, MailProblem.Kind.BOUNCE, Instant.now(), null, null)));
        Assert.assertFalse(problems.record(new MailProblem("x@example.com", null, Instant.now(), null, null)));
    }

    /** A store that cannot be read or written never stops mail and never throws: it answers "no problem". */
    @Test
    public void aFailingStoreAnswersNoProblemAndThrowsNothing() throws Exception {
        final DAO broken = Mockito.mock(DAO.class);
        Mockito.when(broken.getMailProblem(ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenThrow(new IllegalStateException("no table"));
        Mockito.when(broken.getMailProblems(ArgumentMatchers.any())).thenThrow(new IllegalStateException("no table"));
        Mockito.when(broken.saveMailProblem(ArgumentMatchers.any())).thenThrow(new IllegalStateException("no table"));
        Mockito.doThrow(new IllegalStateException("no table")).when(broken).removeMailProblem(ArgumentMatchers.any());
        final MailProblems problems = new MailProblems(address -> true, () -> broken);

        Assert.assertTrue(problems.problemFor("a@example.com").isEmpty());
        Assert.assertTrue(problems.all().isEmpty());
        Assert.assertFalse(problems.record(new MailProblem("a@example.com", MailProblem.Kind.BOUNCE, Instant.now(),
                null, null)), "the webhook answers 503 and SNS delivers again");
        Assert.assertFalse(problems.tryAgain("a@example.com", AuditActor.system()));
    }

    @Test
    public void locallyTheSuppressionListAlwaysAgrees() {
        Assert.assertTrue(SesSuppression.forMode().remove("anyone@example.com"));
    }

    /** The real list: removed, never listed, and unreachable (which is the one false). */
    @Test
    public void theLiveListAnswersWhetherTheAddressIsNowOff() {
        final SesV2Client ses = Mockito.mock(SesV2Client.class);
        final SesSuppression.Live live = new SesSuppression.Live(ses);
        Assert.assertTrue(live.remove("a@example.com"));
        final ArgumentCaptor<DeleteSuppressedDestinationRequest> req =
                ArgumentCaptor.forClass(DeleteSuppressedDestinationRequest.class);
        Mockito.verify(ses).deleteSuppressedDestination(req.capture());
        Assert.assertEquals(req.getValue().emailAddress(), "a@example.com");

        Mockito.when(ses.deleteSuppressedDestination(ArgumentMatchers.any(DeleteSuppressedDestinationRequest.class)))
                .thenThrow(NotFoundException.builder().message("not listed").build());
        Assert.assertTrue(live.remove("b@example.com"), "never listed is off the list");
        Mockito.reset(ses);
        Mockito.when(ses.deleteSuppressedDestination(ArgumentMatchers.any(DeleteSuppressedDestinationRequest.class)))
                .thenThrow(new IllegalStateException("throttled"));
        Assert.assertFalse(live.remove("c@example.com"));
        Assert.assertNotNull(SesSuppression.Live.create(), "building the client contacts nothing");
    }
}

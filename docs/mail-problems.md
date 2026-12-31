# Delivery problems

When an email cannot reach an address, the mail service (SES) says so. This feature records what it says, stops
sending to that address, and tells the people who can fix it: the person themself, and whoever administers them.

## What counts as a problem

Only PERMANENT problems are recorded:

- a **permanent bounce**: the receiving service says the address does not exist or will never take our mail
  (SES `bounceType` `Permanent`, any subtype, including `OnAccountSuppressionList`: SES itself refused because
  the address bounced or complained before);
- a **complaint**: the owner marked one of our emails as spam.

A temporary bounce (a full mailbox, a slow server) is never recorded: the address works again tomorrow, and a record
would stop its mail for good.

## How a report arrives

SES (a configuration set, `KnownSettings.MAIL_CONFIGURATION_SET`) publishes bounce and complaint events to one SNS
topic, and SNS delivers each to `POST /api/webhooks/ses` (`api/SesWebhookResource`, logic in `mail/MailEvents`). No
Lambda, no queue: the infrastructure is CDK in the private repo, with the deploy order in its
`setup-instructions.txt`, "Delivery problems".

The endpoint answers without a sign-in, so it is deliberately NOT `@TripApi` (like the Stripe webhook) and its
authority is the delivery itself, checked in this order before anything in it is used:

1. **The SNS signature**, verified by the SDK's `SnsMessageManager`, which fetches the signing certificate only from
   the region's own SNS host.
2. **The topic**: it must be exactly the deployment's (`TRIP_MAIL_EVENTS_TOPIC_ARN`). With the variable unset the
   endpoint answers 404: it does not exist there.

A subscription confirmation is completed by visiting its link, and only an `https://sns.<region>.amazonaws.com`
link is ever fetched (the link is inside the signed text, so this is a second lock). What a verified report may do
is narrow: record that an address bounced permanently or complained. It never sends, reads a person, or removes a
record. A record that cannot be stored answers 503, so SNS delivers the report again.

**Locally** there is no SNS: the topic is `MailEvents.LOCAL_TOPIC` and a delivery is read unsigned, so the browser
tests can report a bounce. `LocalMode` alone picks that reader; it defaults to production and is never inferred.

## The table: `mail_problems` (PK `address`)

| Attribute | |
|---|---|
| `address` | the address, bare, trimmed and lower case (`MailProblem.addressOf`): the key |
| `content` | the `model/MailProblem` JSON: `address`, `kind` (`BOUNCE`, `COMPLAINT`), `at`, `detail`, `messageId` |

`detail` is the mail service's own word for it (`General`, `NoEmail`, `abuse`), or absent.

A problem is a fact about an ADDRESS, not about a person, so it is keyed by the address and a later report replaces
an earlier one. `dynamo/MailProblemDAO` keeps the whole (small) table in one cache hash (`CacheKeys.MAIL_PROBLEM_*`),
like airports: every send looks its recipients up there. A script that writes rows clears it with
`DAO.invalidate(CacheScope.MAIL_PROBLEM)`. The table is CDK-declared, with PITR.

## Sending

`MailCommands.send` (and through it every mail merge, notice and digest) and `sendWithAttachment` leave out each
To and Bcc address with a recorded problem, with an `EMAIL` record saying "not sent: the address is not working".
A working Bcc still gets its copy when every To is dead (an organization's payment copy, the operator's copy of a
report), and the send is recorded against the Bcc. When no usable, working recipient is left nothing is sent:
`send` answers a non-null response that callers already read as "nothing to retry" (as for a missing From), and
`MailCommands.notSent` says yes to it and to a refused send's null, for a caller with a fallback (the
account-deletion notice then writes its report to the audit trail, as it also does when its recipient is dead and
only the operator's Bcc copy went out).

- **Never lock anyone out (as far as we can).** Sign-in is by emailed code, so the sign-in code goes through
  `MailCommands.sendEssential`, which is attempted whatever WE recorded. It cannot get past SES's own suppression
  list (below): a listed address needs "Try again" before a code reaches it, from the person on another device or
  from a site admin.
- **A lookup never stops mail by failing.** `mail/MailProblems` answers "no problem" when the store cannot be read
  (a deployment running before its table exists, a cache outage): one more bounce is better than no mail at all.
- Every send names the configuration set once the setting holds one. It is blank by default, because SES refuses a
  send that names a set it does not have.

## SES's own suppression list

The account's suppression list (bounces and complaints) is ON, and SES drops mail to a listed address before our
code ever sees the send. So "Try again" also takes the address off that list (`mail/SesSuppression`,
`ses:DeleteSuppressedDestination`), or the next mail would be dropped exactly as before. If SES cannot be reached,
nothing changes: our record is KEPT, so the flag and its button stay until a press succeeds and the two lists never
disagree. Every outcome is audited, a partial one (off SES's list, our record not cleared) included.

Addresses SES had listed before this feature have no record of ours. Their next send is reported back the same
way and recorded then; nothing needs to be backfilled.

## Who sees it, and who may try again

`action/MailProblemCommands` (`#{mailProblems}`). A problem only ever marks a person the viewer may already see:

- **The person themself**: My email (`account/email.xhtml`) says their address is not getting mail and why, and a
  note on sign-in points there.
- **An organization's Email Admins and People Admins** (`MailProblemCommands.mayList`): the organization's
  Delivery problems list, its own members only (`forOrg`), newest report first. It is one panel with two hosts:
  the Email tab of Organization Settings for the Email Admin (`mayListWithMail`), and the People page for the
  People Admin, who has no tab on the settings page.
- **Where staff pick recipients**, a flag on the person.

"Try again" (`tryAgain`, `mayTryAgain`) is for the person themself and a site admin. For a BOUNCE it is also for
anyone who administers them (`OrgCommands.canAdminPerson`) and an Email Admin of an organization they belong to
(who sees them on its list). A spam COMPLAINT is not the organization's to undo: the person told their mail service
they do not want our mail, and a second complaint counts against the one sending account every organization
depends on, so the organization's staff ask the person to press it. Trying again only lets mail be attempted
again; it changes nothing about the person. It forgets the record and takes the address off SES's list (above).
Changing a person's address needs nothing: the record belongs to the old address. Every record and every "Try
again" is audited (`AuditAction.MAIL_PROBLEM`).

# One-time migration: processor key sets (2026-12)

**Goal:** give every processor config's two credential sets the meaning `pay/KeySet` now gives them
(`docs/payments.md`, "The two key sets"): the TEST set (`sandboxPublicConfig.clientId`, `clientSecretSandbox`,
`webhookSecretSandbox`) always holds test credentials, the LIVE set (`publicConfig.clientId`, `clientSecret`,
`webhookSecret`) live ones only. Before 2026-12 a SANDBOX-mode config's LIVE slot held the test credentials its
travelers paid with, so an admin pasted test keys twice and could not stage live keys. Nothing is renamed, in
DynamoDB or in the secret, so rolling the code back needs no data change UNTIL cleanup. **Cleanup is the point of no
easy return:** it empties the LIVE slot (`publicConfig.clientId` in the config row, `clientSecret` and `webhookSecret`
in the secret), which the previous build reads for a SANDBOX-mode config's travelers, so a rollback after it fails
every such checkout with "not configured" until that slot is restored (the undo, at the end).

**Owner's rules for this migration:** it must never erase another organization's secrets; it is a script, never
admin clicks; and the trip "2027 Jan: Guadalupe" (CFPW, mode SANDBOX) must keep working throughout.

## The tool

`org.paulsens.trip.migrate.ProcessorKeySetsCli` (logic in `ProcessorKeySetsMigration`), run by the private repo's
`scripts/migrate-processor-keysets.sh`, which supplies the built classes, the AWS profile, the region and
`TRIP_PAYMENT_SECRET`, prints the payment secret's AWSCURRENT version id before every write (the restore point), and
after a write invalidates the running app's `org` cache. It runs from `trip/target/ROOT`, so `mvn install` the release
first.

- Config rows are read fresh (no cache) and saved through the DAO's versioned save; the audit trail names the actor
  `processor-key-sets migration`.
- **Every secret write goes through `ProcessorSecrets.put(configId, fields)`**, which merges into a fresh read of the
  whole secret and refuses when that read fails: it can touch only the config it names, so no other organization's
  credentials can be lost. A blank value removes a field.
- Nothing printed or written holds a secret: the plan records each value's `SecretHints` mask (kind and last four)
  and its SHA-256 fingerprint. The plan file does hold the public ids themselves (each config's `publicIds`,
  `live.clientId` and `test.clientId` as planned: what the undo puts back); keep it in its own directory outside the
  repos.

Each config gets a verdict:

| Verdict | When | What happens |
|---|---|---|
| `LIVE_MODE` | mode LIVE | nothing: its LIVE slot is already live credentials |
| `NOTHING` | the LIVE slot is empty, or the type has no credentials (FAKE) | nothing |
| `LIVE_KEYS` | a Stripe config whose LIVE slot already holds a `_live_` key | nothing: the new meaning already |
| `MOVE` | mode SANDBOX and the LIVE slot holds credentials | apply copies, cleanup clears |

PayPal credentials carry no mode marker, so a SANDBOX-mode PayPal config's LIVE slot is judged test credentials by
its mode alone, as the old code used them.

## Commands, in order

1. **`plan --out DIR/plan.json`** reads only. It prints one line per config (organization, label, type, mode,
   verdict, the masks, and any conflict) and writes the snapshot that `cleanup` and `verify` compare against. It never
   overwrites an existing file.
2. **`apply [--prefer ID=live|test,...] [--dry-run]`**, BEFORE the deploy. For each `MOVE` config, each field of
   the TEST set that is empty gets the LIVE slot's value; an equal one is left alone. A field where the two slots
   hold DIFFERENT values is a **conflict**: apply refuses the whole run (exit 2, nothing written) until each such
   config is named. `--prefer ID=live` copies the LIVE slot's value over (the keys travelers pay with today: the
   owner's choice for CFPW); `--prefer ID=test` keeps the TEST slot as it is. It only adds, so the old build, which
   reads the LIVE slot for travelers and the TEST slot for the sandbox switch, keeps working. A second run finds
   everything equal and writes nothing. When a copy replaces a test webhook secret, the line names the replaced
   secret's mask: that is a second Stripe test endpoint on the same URL, which answers 400 from then on until it is
   deleted in Stripe's test dashboard.
3. Deploy the build.
4. **`cleanup --snapshot DIR/plan.json [--prefer ...] [--dry-run]`**, AFTER the deploy, and only once the deploy is
   known good: from here a rollback needs the undo below. On SANDBOX-mode `MOVE` configs it clears a LIVE-slot field
   only when its value is still the one the plan fingerprinted (an admin who pasted something since is never undone)
   AND the TEST slot holds the same value or, for a config named `=test`, a value of its own. A field whose TEST slot
   is empty (an apply write that failed) is never cleared: it is the only copy. A live Stripe key is never cleared.
5. **`verify --snapshot DIR/plan.json`** reports every field that changed since the plan other than the migration's
   own copies and clears (exit 3 on any).

Exit status: 0 done, 1 usage or failure, 2 refused with nothing written, 3 a write failed or verify found a change.

## The window between apply and cleanup

While both slots of a config hold the same webhook secret, `StripeWebhookResource.verify` finds both secrets verify
and takes the event's `livemode` to say which endpoint sent it. Between apply and the deploy, run no sandbox-switch
payments on a migrated config: the old build's webhook check still compares the old way.

## Payments

The migration stamps no payment: an old task re-saving a row would drop a field it does not know. A payment from
before the stamp (`Payment.testKeys` null) is read by the old rule on the config's CURRENT mode, which is right as
long as the mode does not move, so Go live and the way back are refused while such a payment is CREATED or CAPTURED
on that config (`ProcessorSetupCommands.openUnstampedPayments`). Finish or abandon those on the Payments page first.

## Recipe (user-run; from tcsh)

```
mkdir ~/processor-keysets
medjugorje/scripts/migrate-processor-keysets.sh plan --out ~/processor-keysets/plan.json
medjugorje/scripts/migrate-processor-keysets.sh apply --dry-run
medjugorje/scripts/migrate-processor-keysets.sh apply --prefer <cfpwConfigId>=live
medjugorje/scripts/migrate-processor-keysets.sh verify --snapshot ~/processor-keysets/plan.json
# deploy
medjugorje/scripts/migrate-processor-keysets.sh cleanup --snapshot ~/processor-keysets/plan.json --dry-run
medjugorje/scripts/migrate-processor-keysets.sh cleanup --snapshot ~/processor-keysets/plan.json
medjugorje/scripts/migrate-processor-keysets.sh verify --snapshot ~/processor-keysets/plan.json
```

Name `--prefer` only for a config the plan lists with a conflict. After the deploy, a CFPW admin's processor page
should show Test keys and Test webhook Done (with Saved and their last four), Live keys next, Go live locked, mode
Sandbox; after cleanup, the Live keys step is empty with no wrong-mode warning. Then a sandbox-switch payment on the
Guadalupe trip, card 4242 and a test bank account, each answered as a sandbox payment with its webhook accepted.

To undo a run's secret writes: `aws secretsmanager put-secret-value` with the value of the AWSCURRENT version id the
script printed before the run (`get-secret-value --version-id ...`; the script's header has the command). Never
AWSPREVIOUS: every config is its own write, so after two or more it is already part way through the run.

To roll the code back after cleanup, undo the config row too: the secret's undo above restores `clientSecret` and
`webhookSecret`, but cleanup also emptied each cleaned config's `publicConfig.clientId` in its DynamoDB row. Write
the plan file's value (`configs.<configId>.publicIds["live.clientId"]`) back into that one attribute of the row (this
recipe has not been rehearsed: check the row before and after), then invalidate the running app's `org` cache as the
script does after a write. Until both are back, the old build answers "not configured" to that config's travelers.

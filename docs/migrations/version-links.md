# One-time migration: linking old language versions to their sources (2026-12)

**Goal:** the language versions of a page (`{pageKey}@{lang}`, `../i18n.md`, "Language versions of a page") that
an account's own scripts wrote BEFORE automatic translation linked a version's rows to their source offer nothing
per section: no "Update translation" when the original changes, no "Add and translate" for a new section. This
backfill gives each such row the three fields a translation would have written (`ContentInstance.sourceId`,
`sourceHash`, `machineHash`, `../i18n.md`, "Rows remember their source"), so those versions behave like one the app
translated itself.

## Owner's rules

1. **Map only by the ids the scripts gave each row**, never by guessing structure. The account's scripts gave a
   version row a deterministic id derived from its language and its source row's id; the account's own mapper
   (private repo) reads those ids and writes a mapping file. Nothing account-specific (no namespace, no
   organization) is in this repo: the CLI only reads that file.
2. **Skip, and report, any row the app would not honor or that a link would harm** (the verdict table below),
   and with it every other row of its version: a version is linked whole or not at all.
   Above all a row on a TRANSLATED TEMPLATE (its template is not its source's): an update copies the source's
   template onto the row (`PageTranslateCommands.refreshed`), which would put the original's template on the
   version, so such a row stays unlinked.
3. **Top-level sections and group items alike.**
4. **`sourceHash`** is `PageTranslation.sourceHash` of the source as it is now when the mapping says the source is
   still the text that was translated, so the row reads up to date. Otherwise it is the fixed
   `backfill-source-changed`, which no real hash equals (a real one is 16 hex), so the row reads "the original
   changed" and offers its update. Never null: a linked row with no source hash means a job kept a field.
5. **`machineHash`** is `PageTranslation.wordsHash` over the row AS THE SCRIPT WROTE IT, with the field list the app
   itself uses for the row (`PageTranslateCommands.fieldsOf`, made public for this). A row untouched since then
   reads as the machine's words; one someone edited reads as corrected by hand, so an update asks first and
   "Update all" leaves it.
6. **Only those three fields change**, in the row's stored `current`: no version bump, no new `modified`, no
   history entry. Written as text through `dynamo/RawRows`, conditional on the row's exact stored text. A refused
   write is reported, never retried blindly.
7. **Dry run by default**, every file mode 600 in an owner-given directory outside the repos.
8. After a run that wrote, the account's wrapper drops the app's `content` cache.

## The tool

`org.paulsens.trip.migrate.VersionLinkCli` (logic in `VersionLinkMigration`), run by the private repo's
`scripts/translate/link-versions.sh`, which runs the mapper first and hands the CLI its file. It runs from
`trip/target/ROOT`, so `mvn install` first.

- **The mapping** has one entry per version row found: its id, its source's id, the language, the version key, the
  source's page key, whether the source is unchanged since it was translated, the SHA-256 of the source row's
  stored text, and the title and values the script wrote (`written`, with where they came from: the row's own
  version-1 record by the script's stamp, current or history, else rebuilt from the source as it was translated).
  Plus every other row under an `@lang` section of those pages, which maps to nothing.
- **`plan --map FILE --out DIR`** reads the content table once and writes `plan.json` (each row's verdict and, for a
  link, the three values, the SHA-256 of the row's and the source's stored text, the row's template, and whether it
  will read as corrected by hand) and `plan.txt` (the counts and one line per row). It writes nothing in the table.
- **`apply --plan FILE [--yes]`** reads the table again and writes version by version, each WHOLE or not at all.
  Before any row of a version is written, every row of it is checked: its stored text is still the one planned, its
  source's too, and the version holds no row the plan did not judge (one added since). A version that fails a check
  is refused whole, nothing of it written. Every way a write can end after that is in the outcome table below.
  Without `--yes` it only says what it would write. The report, `applied.json` beside the plan (or `applied-2.json`,
  ...), holds each row's text before and after, recorded BEFORE its write, so a write whose answer is lost, or a run
  killed mid-write, is still in it.
- **`rollback --report FILE[,FILE...] [--yes]`** puts back each row's text from before the apply, version by
  version: only while EVERY linked row of the version (its whole tree, not only the rows the reports name) is still
  exactly what a report wrote (so exactly the three fields go, and the rows' own bytes come back). Pass every
  `applied*.json` of the run: an apply finished by a second one leaves its links in two reports. A row a report names
  that is already as it was before (recorded, then refused or put back) is passed over. A version with any other
  linked row (saved since, linked by the app, or in a report not passed) is left as it is and listed, saying whether
  it is linked whole or in part. `rolled-back.json` beside the first report, each row recorded before its write. Dry
  run without `--yes`.

### Every way a write can end

A version's writes either all stay or all go. When one fails, the rows written before it are put back, and so is
the failing row (its put-back is conditional, so it writes nothing unless this run's own write landed); every
put-back is tried whatever the others answer. The table is then read again and the version's real state reported,
because a put-back's answer can be lost too. "Plan and apply again" always finishes a version an apply left in part:
a row already linked to its own mapped source reads `LINKED_BEFORE` and holds nothing back. Each row has its test in
`VersionLinkMigrationTest`.

| # | What happens | The version afterwards | What the run says, and the advice |
|---|---|---|---|
| 1 | every write lands | linked whole | written |
| 2 | a check fails before any write (a row or source moved, a row added) | as before | refused whole; plan and apply again |
| 3 | a write is refused (someone saved the row) | as before (earlier rows put back) | refused, "nothing of it was left changed"; plan and apply again |
| 4 | a write lands but answers false (its answer lost, the SDK's retry refused) | as before (its own put-back undoes it) | as 3, naming the lost answer as a possible cause |
| 5 | a write throws, landed or not | as before | the run stops; the error names the version |
| 6 | the report entry cannot be written (a full disk) | as before (that row never written) | the run stops; the error names the version |
| 7 | a put-back is refused (someone saved that row meanwhile) | in part | names the version and the rows still changed; plan and apply again makes it whole (a rollback refuses it, saying "in part") |
| 8 | a put-back lands but answers false | as before (read back from the table) | as 3 |
| 9 | the store fails for good (credentials expired): writes, put-backs and the read-back throw | possibly in part | the run stops; the error names the version, says its state could not be read, and advises plan and apply again once the store answers |
| 10 | the run dies between two steps (killed) | possibly in part | nothing is printed; the report names every row it may have written; plan and apply again finishes it, or a rollback with EVERY report of the run unlinks it |
| R1 | a rollback finds every linked row of the version as a report wrote it | unlinked whole | rolled back |
| R2 | a rollback finds a linked row no report passed wrote (saved since, added by the app's "Add and translate", in a report not passed) | unchanged | refused, saying linked whole or in part; in part: plan and apply again |
| R3 | a rollback's restore is refused or fails part way | as before the rollback (rows re-linked), by rows 3 to 9 | the same, with the advice: run the rollback again with the same reports |

Exit status: 0 done, 1 usage or failure, 2 a row was refused (changed since it was planned or applied, or saved by
someone while the run wrote).

## Verdicts

| Verdict | When | What happens |
|---|---|---|
| `LINK_CURRENT` | the source is the English that was translated | linked; reads up to date |
| `LINK_CHANGED` | the source changed since it was translated | linked with `backfill-source-changed`; offers its update |
| `SKIP_NO_MAPPING` | a row under a version the mapping names no source for (added by hand) | nothing |
| `SKIP_VERSION_MISSING` | the mapped row is not in the table | nothing |
| `SKIP_UNREADABLE` | the row or its source does not read as a content row | nothing |
| `LINKED_BEFORE` | the row already links to its own mapped source (an earlier apply) | nothing to write; it holds nothing back |
| `SKIP_ALREADY_LINKED` | the row has a `sourceId` (to another source), `sourceHash` or `machineHash` already | nothing |
| `SKIP_VERSION_NOT_ON_PAGE` | the row is not under its version key (moved) | nothing |
| `SKIP_SOURCE_MISSING` | the source row is gone | nothing |
| `SKIP_SOURCE_MOVED` | the source's stored text changed since the mapping was made | nothing; map and plan again |
| `SKIP_SOURCE_NOT_ON_PAGE` | the source is not under the page's own key (`PageVersions.baseOf`) | nothing |
| `SKIP_TEMPLATE_DIFFERS` | the row's template is not its source's (a translated template) | nothing (rule 2) |
| `SKIP_FOLLOWS_OTHER_VERSION` | the version already links rows to another version of its page | nothing |
| `SKIP_SOURCE_CLAIMED` | another row of the same version claims the source (an existing link, or one before it in page order) | nothing |
| `SKIP_WRITTEN_UNKNOWN` | the mapping cannot say what the script wrote | nothing |
| `SKIP_VERSION_PARTLY_UNLINKABLE` | the row could be linked, but another row of its version cannot (any skip above, a row the mapping does not name, a row already linked); the plan names that row and its verdict | nothing: the whole version stays unlinked |

Claims are per version: the Spanish and the Croatian row of one source both link to it.

**Every row of a version or none (owner, 2026-12-26).** A version `{key}@{lang}` (its sections and their group
items) is linked whole or not at all. Once a version follows its page, a source section whose copy stays unlinked
reads as missing there and offers "Add and translate", which would add a second copy (for a translated template, on
the original's template). So one row that cannot be linked holds back its whole version, which then stays as it was
before the backfill: made before links, offering nothing per section.

## Run order (user-run; from tcsh)

```
cd trip && mvn install
mkdir ~/link-versions-plan && chmod 700 ~/link-versions-plan
medjugorje/scripts/translate/link-versions.sh plan  --out ~/link-versions-plan
medjugorje/scripts/translate/link-versions.sh apply --plan ~/link-versions-plan/plan.json
medjugorje/scripts/translate/link-versions.sh apply --plan ~/link-versions-plan/plan.json --apply
```

Read `plan.txt` before the apply: the summary counts the links rebuilt without the script's stamp, those whose
stamp and rebuild disagree, those that will read as corrected by hand, and the rows whose template has no
translatable field (a group, a file list: their machine hash is the title's). An apply that refuses or fails a
version names it with the advice that finishes it (the outcome table above): plan again and apply again.

The CLI resolves a row's template outside any site. Only a row whose saved-against template version has aged out
resolves differently there (`ContentCommands.mayFollow` asks the requesting site); the plan cannot tell such a row
apart, except that one resolving to nothing is counted under "no translatable field".

## Rollback

```
medjugorje/scripts/translate/link-versions.sh rollback --report ~/link-versions-plan/applied.json
medjugorje/scripts/translate/link-versions.sh rollback --report ~/link-versions-plan/applied.json --apply
```

Name every `applied*.json` the run wrote, comma separated (`--report DIR/applied.json,DIR/applied-2.json`). A version
with a linked row the reports did not write (an update, an edit, an "Add and translate" since) is left as it is and
listed: its links are then the app's own, and unlinking the rest would leave it linked in part. Point-in-time
recovery on the `content` table is the second net.

## Status

2026-12-26: built and tested (`VersionLinkMigrationTest`, with a rehearsal on the local store that asks
`PageTranslateCommands` for the states). The production plan was run read-only; nothing has been applied.
It found 268 version rows in 48 versions, every one by its script's stamp and none unmapped: 226 links (210
`LINK_CURRENT`, 16 `LINK_CHANGED`) in 28 versions linked whole, and 20 versions left unlinked whole (38
`SKIP_TEMPLATE_DIFFERS`, 4 `SKIP_VERSION_PARTLY_UNLINKABLE`). The account's breakdown by page is in the private
repo's ops notes.

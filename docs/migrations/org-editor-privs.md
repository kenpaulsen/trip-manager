# One-time migration: org-scoped contentAdmin / mediaAdmin to editor / webdev

**Goal:** move every ORG-scoped `contentAdmin` and `mediaAdmin` grant to the org bases that replaced them
(2026-12): `editor` (Org Editor) and `webdev` (Org Web Dev), with the owner choosing per person; grant the new GLOBAL
`jsWebDev` to whoever the owner names; rewrite the organization allow-lists that offered the old bases; then delete
the old org rows. The GLOBAL `contentAdmin` and `mediaAdmin` rows (the shared site's) are never read or touched.

## The tool

`org.paulsens.trip.migrate.OrgEditorPrivCli` (logic in `OrgEditorPrivMigration`), run by the private repo's
`scripts/migrate-org-editor-privs.sh`, which supplies the built classes, the AWS profile and the region, and after a
write invalidates the running app's `priv` and `org` caches. It runs from `trip/target/ROOT`, so `mvn install` the
release first. Every write goes through the audited commands (`PrivilegeCommands.savePrivilege` and
`deletePrivilege`, `OrgCommands.setGrantablePrivileges`); the trail names the actor `org-editor-privs migration`.

- **plan --out DIR/map.csv** reads only. For every organization, the two point reads `contentAdmin<orgId>` and
  `mediaAdmin<orgId>`; one CSV row per (organization, person) holding either, with columns `orgId, orgName, personId,
  personName, oldGrants, proposed, jsWebDev, changes`. `proposed` defaults to `webdev` for a `contentAdmin` holder
  (they keep templates), else `editor`; `none` for someone who is not a member of the organization (apply grants
  to members only), each of whom the plan also names on the console: cleanup drops their grant.
  `jsWebDev` is blank. `changes` says what the default gains and loses, and what `editor` would lose instead. Beside
  it, `map-allowlists.csv` (`orgId, orgName, currentList, proposedList`) lists each organization whose allow-list is
  explicit and offers an old base: the proposed list drops `contentAdmin` and `mediaAdmin` and adds `editor`,
  `webdev` and `docAdmin` (no duplicates, the order otherwise kept). Plan never overwrites an existing file.
- **apply --mapping map.csv [--allowlists map-allowlists.csv] [--dry-run]** validates everything first and refuses
  the whole run, listing every error, on any one: an unknown organization or person, a granted-to person who is not
  a member of the organization, `proposed` other than `webdev`, `editor` or `none`, `jsWebDev` other than blank or
  `yes`, the same person twice in one organization, a missing column, an allow-list naming a base no allow-list may
  hold, or an allow-list a site admin changed since the plan. Then it adds each person to `editor<orgId>` or
  `webdev<orgId>` (created with its canonical description when missing), to the global `jsWebDev` when that column
  says `yes`, and stores the new allow-lists. Rows may be ADDED for people who held no old grant (a new editor).
  Re-running adds nothing: a row nobody joins is not saved, so the trail gets no empty entries. Apply never removes
  anyone; to undo a grant, use the org's People page.
- **cleanup --mapping map.csv [--dry-run]** deletes every org-scoped `contentAdmin` and `mediaAdmin` row. It is
  refused, naming each person, while anyone on an old row holds neither `editor` nor `webdev` in that organization
  and is not marked `none` in the mapping: deleting the row would take their access away with nothing in its place.

Exit status: 0 done, 1 usage or failure, 2 refused (nothing written), 3 some writes failed (the others were made;
the output says which).

## Order

1. **plan.** The CSVs hold person ids and names: write them to a directory of their own OUTSIDE the repositories
   (the run closes it to its owner and logs into it).
2. **The owner edits the mapping**: `proposed` per row, `jsWebDev=yes` for whoever may save script in templates
   (only someone who can author templates, so normally a `webdev`), and any rows to add.
3. **apply BEFORE the deploy**, with `--dry-run` first. The new rows are inert in the old code, which checks only
   the old names, so nobody's access changes until the release lands; then everyone has their new grant the moment
   it does. One caveat: an allow-list rewritten now stops the OLD code's org admins from granting the old names for
   the rest of the window. If that matters, leave `--allowlists` off now and run apply again with it right after
   the deploy (re-running is safe).
4. **Deploy** the release that reads `editor`, `webdev`, `docAdmin` and `jsWebDev`.
5. **Verify**: `apply --dry-run` with the same files prints only `unchanged` lines; a migrated editor and web dev
   each open their organization's site in edit mode and see what `changes` promised; `cleanup --dry-run` lists the
   rows it would delete and refuses nobody.
6. **cleanup**. Until then the old org rows grant nothing in the new code, so there is no hurry, but they clutter
   the privilege editor and the trail.

## Left out on purpose

- An organization whose explicit allow-list offered neither old base is not rewritten: it was not allowed site
  editing before, and its admins still cannot grant `editor`, `webdev` or `docAdmin` until a site admin adds them.
- Old rows scoped to an organization that no longer exists are not found (only existing organizations are read);
  delete any in the privilege editor.

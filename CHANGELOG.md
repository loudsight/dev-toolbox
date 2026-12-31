# Changelog

Per-release changes that need action in a repository using syn or the ai-dev-kit. How to upgrade: the README section
"Upgrading a repository to a newer ai-dev-kit / syn release".

## 0.0.9

- **syn builds on `com.loudsight:parent` 0.3.0-SNAPSHOT** (was 0.2.1-SNAPSHOT). Action: make sure Maven can resolve that
  version before bumping syn.
- **Additions to the coordinator plan are limited to handed-over work and owner questions.** `coord-add-item --live`
  takes only text marked `[handed-over]` or `[owner]`. `coord-add-entry` writes a row only if its goal is marked
  `[handed-over]`, it is blocked by `owner:`, or a row already in the plan is blocked by it. Action: mark such additions;
  put other work in the backlog.
- **Priority objective.** When the plan has a paragraph starting `**PRIORITY OBJECTIVE`, `coord-next` prints it first and
  says it outranks the ranking, and `coord-check-plan` reports `priority-not-handed-over` for a handover beside the plan
  that omits it. Action for such a plan: give the handover a `**Priority objective:**` line.
- **`session-clean-scratch`** (new; dry run unless `--apply`): deletes the temp folders of sessions that are closed,
  reviewed or no longer have a transcript, never those of running ones. **`coord-review-previous` now runs it with
  `--apply`** after a real review or verdict (not with `--dry-run` or `--transcripts`).
- **Optional `publish.gate`** names a syn command that the public-repo hooks run first, refusing when it fails or does
  not exist. A repository that relies on a further check sets it and runs `syn publish-install-hooks` again.
- **`DeployHost.docker` no longer refuses `compose`.** A repository that relied on that refusal enforces it itself.
- **Session digest verify counts:** `syn build-run-locked` counts as Maven, a verify moved or sent to the background no
  longer passes on its immediate result, a bare `BUILD SUCCESS` is no longer a verify claim, and recorded rows keep
  whether a final report was found. No action needed.
- **A failed syn rebuild shows Maven's warnings and errors.** No action needed.
- **Backlog cap, optional: `coord.backlog.cap`.** The count is the checkbox Open items and table rows of the coordinator
  plan and backlog together. Once it has been below the cap, `coord-add-item` and `coord-add-entry` refuse an add that
  would leave more than the cap, and record that state in `backlog-cap.tsv` beside the plan (commit it; `--commit-kb`
  does). No action needed: unset means no cap.
- **The coordinator plan's 12-column table is no longer read.** Every row is a pointer row with an `entry` column naming
  `entries/<ID>.md`, which holds the goal, verify, next action and why. A plan without that column is refused, saying
  the column is required. `coord-add-entry` no longer takes `--tree`, `coord-land-row` now requires it,
  `coord-close-row` reads no tree cell, `coord-get-entry` prints those fields only inside the entry body, and
  `coord-check-plan` no longer reports `running-tree-missing` (nor `why-missing`, which `coord-add-entry` still applies).
  Action: before upgrading, add the `entry` column and move those fields of each row into its entry file; pass
  `--tree` to `coord-land-row`.
- **`worktree-land` (repos layout) lands a manifest that adds or renames a library**, says why when a library it removes has
  commits that are not on the main clone's branch, and moves the tree's other library checkouts to the pins it rebased onto. A failed git command in the
  worktree commands now names itself and its output instead of `exited 1`. No action needed.
- **`coord-import-ledger --from-export DIR`** imports what `coord-export-ledger` wrote (titles, details, evidence,
  decisions, handovers; not holders, events, or who and when). No action needed.
- **`session-clean-scratch` sizes are what the files occupy on disk** (`du -sk`), and **`session-list-open` also lists
  ended sessions that still hold temp files**, with their size (`--json`: `tempBytes`). No action needed.
- **`coord-find-ledger`** (new, read-only): the tasks in a running instance's work ledger that a row name picks out. Same
  `SYN_REMOTE_URL` and `AGENT_CLIENT_SECRET` as `coord-record-ledger`. Each line also carries the task's class, tags,
  dependencies and status after the holder. No action needed.
- **Launcher: a rebuild lays `.syn-cache/lib` and `plugins` out fresh.** Copied over the old cache, a newer release's jars sat beside
  the older ones and syn could run the old version. Take the new `launcher/syn.tmpl`; until then delete `.syn-cache/` after a
  version bump.
- **`worktree-land` and `coord-land-row` purposes are within the 130-character default.** Once on a release with this, drop a
  `conventions.purpose-max=140` added for them.
- **`coord-close-row` no longer deletes `.syn-cache` files.** It removed every test-session cookie jar and every uncited
  deploy log over 14 days old, whichever row was closing. A repository that relied on that to prune them does it itself.
- **`worktree-sweep` keeps a fresh unlanded tree recorded `done-unlanded`** until it has been idle for
  `worktree.sweep.idle-hours`, instead of archiving and removing it at once. No action needed.
- **`coord-close-row --evidence` saves each removed Open item** to `archive/coordinator-done.md` beside the plan, as
  `coord-close-item` does (session: `CLAUDE_CODE_SESSION_ID`; without it the close says nothing was saved). No action
  needed.
- **`coord-next` releases reached time gates and applies the engine work limit** (`coord.engine.percent`,
  `coord.engine.window-days`, `coord.engine.cap`; unset holds and prints nothing). A repository that overrode `coord-next` for this
  drops its `override.coord-next` line and its copy.
- **One list of plan row statuses** (`RowStatus`): `verifying` is now allowed by `coord-check-plan`, needs the same tags as
  any live row, and counts as in flight (lane caps, module conflicts, backlog moves). No action needed.
- **`worktree-land` refuses while the main tree is being built or verified**: a live Maven process whose `-f` pom (else
  working directory) or any module of it resolves inside the main checkout or a sibling library clone, or a plan row with
  status `verifying`. A build of a tree under `worktree.root` does not count. No action needed.
- **`coord-import-ledger`** (new): copies the coordinator plan and backlog rows, their entry files, the landed ledger and
  the handover into an instance's work ledger. A task's title starts `<row id>: `, which is how a rerun finds it; only
  `--update` replaces what the instance already holds, and `--dry-run` writes nothing. No action needed.
- **`coord-record-ledger` and `coord-export-ledger`** (new): write tasks, claims, events, evidence, decisions and
  handovers to a running instance's work ledger, and export it as markdown (`coord.ledger.export`, default
  `kb/ledger`) so git keeps a copy. They need `SYN_REMOTE_URL` and `AGENT_CLIENT_SECRET`, and send any headers in
  `SYN_REMOTE_HEADERS` (one `Name: value` a line), plus the access-proxy service token when both
  `CF_ACCESS_CLIENT_ID` and `CF_ACCESS_CLIENT_SECRET` are set. `coord-record-ledger describe` writes a task's class, tags,
  dependencies and status, which the export keeps in a `detail` section. No action needed.
- **`session-list-open` and `session-inspect-transcript`** without `--projects-dir` read those same folders, so from a work
  tree they see the whole repository's sessions. No action needed.
- **The public-repo hooks no longer call `publish-check-gate`** (0.0.7 and 0.0.8 did). Run `syn publish-install-hooks` again
  to replace hooks written by those releases.

## 0.0.8

- **`base-container/`** (a container image build context) is no longer part of this repository: a repository that built
  an image from it keeps its own copy.
- **`worktree.layout=repos`** (optional; the default `superproject` behaves as before): the `worktree-*` commands, the
  coordinator's row close, the remote-run state check and the built-in host sync also cover sibling library clones pinned by
  `worktree.manifest`. `worktree-create` gained `--repos`. Do not switch the setting back while such trees exist: they are
  left alone until it matches.
- **`coord-review-previous`** without `--transcripts` reads every `~/.claude/projects` folder of the repository's sessions
  (main checkout, the workspace around `repos/`, work trees), not only the one named after the tree it runs in, and
  `--quiet-minutes 0` never skips a session as live. No action needed.

## 0.0.7

- **`publish-install-hooks` writes hooks that call `publish-check-gate`**, which a private plugin provides and syn does not
  ship: without one they refuse every commit and push. Fixed after 0.0.8.
- **`worktree-create` seeds the new tree's `.syn-cache`** (`lib` and `plugins`), so hooks with `SYN_NO_SELF_UPDATE=1` find the
  plugins. No action needed.

## 0.0.6

- **`catalog.exclude`** (new setting): commands named in it are left out of `scripts/INDEX.md`, by both the writer and the
  staleness check. No action needed.

## 0.0.5

syn 0.0.5 (tag v0.0.5; dev-toolbox PRs #23 and #24; ai-dev-kit PR #12 "Adopt syn 0.0.5", merge commit 28ef3ae).

- **New commands.** `worktree-create`, `worktree-remove`, `worktree-land`, `worktree-sweep`, `worktree-env`, and the `coord-*`
  coordinator commands (`coord-add-entry`, `coord-add-item`, `coord-check-plan`, `coord-close-item`, `coord-close-row`,
  `coord-get-entry`, `coord-land-row`, `coord-log-decision`, `coord-next`, `coord-plan-show`, `coord-review-previous`,
  `coord-round-end`).
- **Kit hooks replace hand-run git steps.** `.claude/settings.json` has `WorktreeCreate` and `WorktreeRemove` hooks; trees are
  landed with `worktree-land` and cleaned with `worktree-sweep` instead of `git rebase` plus `git merge --ff-only` by hand. The kit
  sets `worktree.branch` in `.syn/config.properties` (the library default is `master`; the kit uses `main`).
- **The manual link step for `kb` in trees is gone** from the kit's docs: `kb` is its own repository beside the project, reached by a
  committed link (`docs/LAYOUT.md`), and the hook makes the trees.
- **Handover skill:** the deploy-lock, container and run-id items were removed; it no longer pushes unless asked.
- **Coordinator skill, its `prompts.md` and `task-table.md`, and the plan template** were rewritten around `coord-*`; the template
  parses under `coord-check-plan`.
- **Launcher** (`tools/syn/syn`): rebuilds the cache when `pom.xml` is newer than it (one more line, so the kit's
  `scripts/legacy-scripts.tsv` was raised from 124 to 125 lines with a dated reason).
- **`kb-check-links`** skips `.syn-cache/`. The kit sets `kb.exclude=/scripts/INDEX\\.md` because the generated index quotes a
  default plan path.
- **Settings to expect:** `conventions.purpose-max=140`. The default limit is 130 and the shipped purposes of `worktree-land`
  (136 characters) and `coord-land-row` (137) exceed it, so `script-check-conventions` complains without it.
- **`scripts/INDEX.md`** lists every command, including commands a plugin adds on top of the kit.
  0.0.5 has no setting to leave commands out of it; regenerate with `script-list-catalog --markdown`.
- **Unproven:** that Claude Code fires `WorktreeRemove` itself, in particular under `claude -p`. Check `git worktree list` after a
  round and run `worktree-sweep` if trees linger.

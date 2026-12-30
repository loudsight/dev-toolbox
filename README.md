# dev-toolbox

**syn**: a task CLI for a repository. Repeatable tasks are named, tiered commands (`read-only`, `local-mutate`, `remote-mutate`,
`irreversible`) that a person or an agent runs the same way every time, instead of a pile of scripts. `syn catalog <term>` finds
one; `syn <command> --help` explains it.

| Module | What it is |
|---|---|
| `syn-spi` | The interface a command implements (`SynCommand`), and the types it is handed. Write your own commands against this: [`docs/PLUGIN_SPI.md`](docs/PLUGIN_SPI.md). |
| `syn-core` | Helpers commands share: running processes, reading settings (`.syn/config.properties`), output, locks. |
| `syn-cli` | The head: finds commands, enforces each command's tier, runs one. |
| `syn-plugin-kit` | The generic commands: dead-link check for a knowledge base, a command scaffold, convention and shell-ceiling checks, a script catalog, a guard that keeps private strings and secrets out of public repositories, tools over local Claude Code sessions, and parallel-work trees (`worktree-*`, below). |
| [`launcher/`](launcher/README.md) | What a repository copies to use syn: a `pom.xml` that fetches the above from Maven Central, and a small `syn` script. |

Plugins are directories (`<name>/current/libs/*.jar`) found under the plugins directory; each gets its own class loader. Two plugins
offering the same command name is an error until `.syn/config.properties` says which wins (`override.<command>=<plugin>`), and
`syn --list-plugins` shows what is there. Every setting has a default, so a repository needs no configuration to start.

## Parallel-work trees

Five commands give each agent or task its own checkout: `worktree-create`, `worktree-env`, `worktree-land`,
`worktree-remove`, `worktree-sweep` (`syn <command> --help`). `worktree-create` makes `<root>/<name>/<repo>` (a detached git
worktree with its submodules cloned from the main checkout) and beside it a Maven repository of its own (`m2/`, wired in by an
untracked `.mvn/maven.config`; a tracked one is left alone) and `.syn-session` (owner, port offset, compose project).
`worktree-land` rebases the tree onto the main checkout's branch and fast-forwards it, refusing unless given the worker's
`mvn -o verify` result line (`--verify-line`) or a reason (`--no-verify-claim`); it never pushes. `worktree-remove` refuses dirty or
unlanded work without `--force`. `worktree-sweep` lists trees, removes idle landed ones and archives the rest first. Every
command leaves a sandbox alone unless it is proven to be this repository's, so several repositories can share one root. The
Claude Code transcript and session checks are specific to Claude Code.

| Setting (`.syn/config.properties`) | Default | Meaning |
|---|---|---|
| `worktree.layout` | `superproject` | `superproject`: libraries are submodules; `repos`: the repository and its libraries are sibling clones in `repos/`, and a tree is `<root>/<name>/repos/<repo>` with a git worktree of each library beside it (`worktree-create --repos` narrows them) |
| `worktree.manifest` | `.syn/repos.tsv` | with `repos`, the tracked pins (`name<TAB>url<TAB>commit`); `worktree-land` fast-forwards the library clones, then commits the new pins and lands the repository. With no `HostSync` plugin, a `--sync` run checks the pinned commits out on the host |
| `worktree.root` | `../wt` beside the repository (beside `repos/` with `repos`) | where sandboxes go |
| `worktree.branch` | `master` | the branch trees start at and land on, in the repository and its submodules |
| `worktree.link` | `kb` | tree-relative paths linked, in each new tree, to the main checkout's real target (a list) |
| `worktree.sandbox-link.<name>` | none | a link `<name>` in each sandbox, to this path from the main checkout |
| `worktree.env.root-variable` | none | a second variable `worktree-env` sets to the sandbox, besides `SYN_WORKTREE_ROOT` |
| `worktree.sweep.idle-hours` | 6 | how long without activity makes a tree idle |
| `worktree.sweep.min-age-hours` | 24 | how old a tree must be before it counts as removable by callers that ask |
| `worktree.sweep.transcripts` | `~/.claude/projects` | where agent transcripts are read for activity |
| `worktree.archive` | `~/.syn/worktree-archive` | where unlanded work is archived before removal |

Claude Code hooks, in `.claude/settings.json` (the name comes from the hook's JSON on stdin). `syn` is not on `PATH`, so name
the launcher; this is where the ai-dev-kit keeps it (`tools/syn/syn`):

```json
{"hooks": {
  "WorktreeCreate": [{"hooks": [{"type": "command", "command": "\"$CLAUDE_PROJECT_DIR/tools/syn/syn\" worktree-create --from-hook --print-path", "timeout": 300}]}],
  "WorktreeRemove": [{"hooks": [{"type": "command", "command": "\"$CLAUDE_PROJECT_DIR/tools/syn/syn\" worktree-remove --from-hook", "timeout": 120}]}]
}}
```

## Upgrading a repository to a newer ai-dev-kit / syn release

For a repository that already uses an earlier [ai-dev-kit](https://github.com/loudsight/ai-dev-kit) (or the launcher above) and may
have edited kit files. It needs only public GitHub and Maven Central. What each release changed is in [`CHANGELOG.md`](CHANGELOG.md);
the kit's own changes are its merged pull requests (it has no release tags). Read both before merging.

In the kit's own [layout](https://github.com/loudsight/ai-dev-kit/blob/master/docs/LAYOUT.md), `kb` is a symlink to a separate
repository (`test -L kb`). Git in your project then sees only the link, so the steps below treat `kb` on its own.

1. **Fetch the release.** `git remote add kit https://github.com/loudsight/ai-dev-kit.git` (once) and `git fetch kit`. This
   comes first: until then git does not know the kit's commits, and answers `bad revision`.
2. **Save your local modifications.** Commit them (`git status` in the project, and `git -C kb status`), then find the kit commit you
   started from. A copy made with **Use this template** begins with the files of one kit commit, so the one with the same tree as
   your first commit is it: `git log --format='%h %T %s' kit/master | grep "$(git rev-parse "$(git rev-list --max-parents=0 HEAD)^{tree}")"`.
   No output means the first commit is not an exact copy (files copied by hand, or edited before it): take the kit as it was when
   you added it, `git log -1 --first-parent --until=<date> --format=%h kit/master`, and check that `git diff <start> <your commit
   that added it>` shows only your own edits. The syn version you pin does not identify it: the kit changes between version bumps.
   Then run `git diff <start> -- AGENTS.md CLAUDE.md .claude .syn .gitignore .gitattributes .github docs scripts tools/syn` and
   `git log --oneline <start>..HEAD` over the same paths. Keep them: `git branch kit-local-backup` and
   `git diff <start> -- <the same paths> > ../kit-local.patch`. Your edits to `kb/skills`, `kb/README.md`, `kb/plans/README.md` and
   `kb/plans/*.template.md` are in the `kb` repository, which that diff does not show: find them with
   `git -C kb log -- skills README.md plans`, or compare a file with the kit's by
   `git show <start>:kb/<file> | diff - kb/<file>`; back them up with `git -C kb branch kit-local-backup`.
   Then work on a short-lived branch, in both repositories (`git switch -c kit-upgrade`, `git -C kb switch -c kit-upgrade`).
   If `kb` is a plain directory in your project, add those `kb` paths to the ones above and ignore the `git -C kb`
   commands; the upgrade does not turn it into its own repository.
3. **Decide per file**, by `git checkout kit/master -- <path>` (take the kit's), keeping yours, or `git merge-file` /
   `git cherry-pick -n` (merge by hand).
   **Never run these on a path under a `kb` symlink**, nor cherry-pick a commit that touches one: git replaces the link with a plain
   directory. Merge each `kb` file into the `kb` repository instead:
   `git show <start>:kb/<file> > ../base`, `git show kit/master:kb/<file> > ../theirs`, `git merge-file kb/<file> ../base ../theirs`
   (a file new in the release: `git show kit/master:kb/<file> > kb/<file>`).
   `git diff --name-status <start> kit/master -- kb` lists the `kb` files the release changed or added.
   A file the kit removed or renamed stays in your project unless you remove or move it:
   `git diff --name-status --diff-filter=DR <start> kit/master` lists them.
   The files that conflict most:
   - the launcher `tools/syn/syn` and `tools/syn/pom.xml`: take the kit's, then re-apply only a change you can justify;
   - `.claude/settings.json`: merge by hand, keeping your hooks and adding the kit's new ones, as valid JSON;
   - `.syn/config.properties`: merge by hand, keeping your keys and adding the new ones. The kit sets
     `worktree.branch=master`: set it to the branch you work on (unset means `master`), or `worktree-land` refuses;
   - `.gitignore` and `.gitattributes`: keep yours and add the kit's lines. Without its `.syn/usage*` lines syn's usage
     counters show up as untracked files;
   - `.github/workflows/public-guard.yml`, if you copied it: take the kit's;
   - the plan template `kb/plans/*.template.md`: take the kit's, so that it matches `coord-check-plan`;
   - `scripts/legacy-scripts.tsv`: keep yours; `script-check-ceiling` rewrites it after step 4, never edit it by hand;
   - `scripts/myEnv.sh`: take the kit's, then restore your "Your toolchain" lines;
   - skills under `kb/skills` (merged as above) and the `docs/` pages: take the kit's, then re-apply local wording; keep your own
     plan and handover files;
   - `scripts/INDEX.md`: never merge, regenerate it after step 4, so that it lists the new release's commands. This release series has no
     setting to leave individual commands out of it; check `CHANGELOG.md` for when that changes.
   - `AGENTS.md`: keep yours, copy over only rules you want.
4. **Bump syn.** The version is `<syn.version>` in `tools/syn/pom.xml` (and the CI workflow's `SYN_VERSION`, if you copied it). Confirm
   the release is on Maven Central (for example `com/loudsight/syn-plugin-kit/<version>/syn-plugin-kit-<version>.pom`), then
   `rm -rf tools/syn/.syn-cache && tools/syn/syn catalog`. Needs Java 25, Maven and network access. Then
   `tools/syn/syn script-list-catalog --markdown`, and `tools/syn/syn script-check-ceiling --lower` to lock in a lower count
   (if the check fails instead, `--raise "<reason>"`).
5. **Verify**, quoting each result: `tools/syn/syn --list-plugins`, `kb-check-links`, `script-check-conventions`,
   `script-check-ceiling`, and `coord-check-plan <plan>` if you use the coordinator. If the conventions check names a setting
   (a limit, a path), read the command's `--help` and the changelog before changing it.
6. **Merge the upgrade.** `git checkout kit/master -- <path>` and `git cherry-pick -n` stage what they change, and staged
   files follow you to another branch, so first commit everything on `kit-upgrade` (`git add` the paths you touched,
   `git commit`; the same in `kb`). Then `git switch <your branch>`, `git merge --ff-only kit-upgrade`, and the same with
   `git -C kb`.
7. **Confirm the hooks.** This comes after the merge: `worktree-land` refuses with `the main tree is not on <branch>`
   unless your checkout is on `worktree.branch`. With the `WorktreeCreate` and `WorktreeRemove` hooks above in place, start
   a subagent with `isolation: "worktree"`, have it commit something small, and find its tree in `git worktree list`. From your
   checkout, land it with `tools/syn/syn worktree-land <tree> --verify-line "<its mvn -o verify result line>"`, or, for a change
   with no code to verify, `tools/syn/syn worktree-land <tree> --no-verify-claim "<reason>"`. That Claude Code fires
   `WorktreeRemove` itself (and in `claude -p`) is unproven: after a round check `git worktree list`, and if trees linger run
   `tools/syn/syn worktree-sweep`.
8. **Roll back.** Before the merge, commit on `kit-upgrade` as in step 6 and switch back to your branches. After it, and
   only if nothing was pushed, `git reset --keep kit-local-backup` and `git -C kb reset --keep kit-local-backup` (this
   drops every later commit too; if you pushed, `git revert` the upgrade commits instead). Then
   `rm -rf tools/syn/.syn-cache` and re-run `tools/syn/syn catalog` on the old pin. Rolling back also takes out the
   `.gitignore` lines the upgrade added: if `git status` then shows `.syn/usage.tsv` (syn's usage counter, which each command
   rewrites), add the line `.syn/usage*` to `.git/info/exclude`. Your edits are also in the patch;
   delete `kit-upgrade` with `git branch -D` when you no longer want it.

Java 25. Build: `mvn verify`.

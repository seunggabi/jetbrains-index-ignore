# Index Ignore

[![GitHub Stars](https://img.shields.io/github/stars/seunggabi/jetbrains-index-ignore?style=social)](https://github.com/seunggabi/jetbrains-index-ignore/stargazers)
[![Release](https://github.com/seunggabi/jetbrains-index-ignore/actions/workflows/release.yml/badge.svg)](https://github.com/seunggabi/jetbrains-index-ignore/actions/workflows/release.yml)
[![Latest Release](https://img.shields.io/github/v/release/seunggabi/jetbrains-index-ignore?color=blue)](https://github.com/seunggabi/jetbrains-index-ignore/releases/latest)
[![JetBrains IDEs 2025.3+](https://img.shields.io/badge/JetBrains%20IDEs-2025.3%2B-000000?logo=jetbrains)](https://www.jetbrains.com/ides/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

[![JetBrains Marketplace](https://img.shields.io/jetbrains/plugin/v/37071?label=Marketplace)](https://plugins.jetbrains.com/plugin/37071-index-ignore)

**[Install from Marketplace](https://plugins.jetbrains.com/plugin/37071-index-ignore)** · **[⬇ Download latest](https://github.com/seunggabi/jetbrains-index-ignore/releases/latest)** · Settings → Plugins → ⚙ → Install Plugin from Disk

Use `.analysisignore` today, and keep your own tool folders out of indexing without committing anything. For JetBrains IDEs (IntelliJ IDEA, WebStorm, PyCharm, GoLand, PhpStorm, Rider, CLion…).

| Layer | Where | Who it affects |
|---|---|---|
| Team rules | `.analysisignore` in the project folder, committed | everyone whose IDE reads it: this plugin, or the IDE's own support (2026.3+, registry `ide.analysisignore.file.enabled`) |
| Personal rules | your IDE settings, *Tools → Index Ignore → Edit Personal Rules…* | only you, in every project; never committed |
| Older file | `.indexignore` (0.1–0.2) | still read, so nothing breaks |

```gitignore
# .analysisignore (committed)
/dist/
coverage/
**/__snapshots__/
```

```gitignore
# personal rules (IDE settings)
.claude/
.cursor/
.omc/
```

## Why

Agent tools, caches and build output (`.omc`, `.claude`, `dist`, `.next`, `coverage`, `.pytest_cache`…) fill up the index, search results and Go to File. IntelliJ can leave folders out, but only by hand and in three different places:

- Settings → Editor → File Types → **Ignored Files and Folders** (by name, for every project)
- Project Structure → Modules → **Exclude files** (patterns per module)
- **Mark Directory as → Excluded** (one folder at a time, stored in `.idea`/`.iml`)

None of them is a file that sits in the repository and reads like `.gitignore`. JetBrains is adding one, `.analysisignore` ([IJPL-252267](https://youtrack.jetbrains.com/issue/IJPL-252267)), but in 2026.3 it is off by default and older IDEs don't have it. And some folders belong to one person, not the repository: `.claude/` or `.cursor/` from your AI tools shouldn't need a commit that teammates don't care about. Related YouTrack issues: [IDEA-140714](https://youtrack.jetbrains.com/issue/IDEA-140714) (exclude gitignored files), [IDEA-127753](https://youtrack.jetbrains.com/issue/IDEA-127753), [IDEA-150784](https://youtrack.jetbrains.com/issue/IDEA-150784).

## How it works

- Every folder a line matches is **excluded** — left out of indexing, Find in Files and Go to File, like *Mark Directory as → Excluded* — but **nothing is written to `.iml`**: the plugin hands the list to IntelliJ through an exclude policy, so there is no diff for teams that commit `.idea`.
- **Rules are combined** in this order: `.analysisignore`, `.indexignore`, personal rules. A later `!` line re-includes.
- **When the IDE's own support is on** (*Tools → Index Ignore → Use Built-in .analysisignore Support…* sets the registry key and restarts), the plugin leaves `.analysisignore` to the IDE and keeps applying `.indexignore` and the personal rules. Until then, and on 2025.3, the plugin applies `.analysisignore` itself.
- **Team sharing has a condition**: a committed `.analysisignore` affects a teammate only if their IDE reads it (this plugin or the registry key). For everyone else it is an inert file.
- **When it applies** — automatically, no button to press:
  - 1 second after you stop typing in `.analysisignore` or `.indexignore` (saved or not), or when you save personal rules,
  - when the file changes on disk (git checkout, pull, another editor),
  - when the project opens,
  - when a folder that matches is created (say `dist/` after a build).

  A notification then says what changed: *Excluded 2 folders, indexing 1 again*.
- Removing a line indexes its folders again. **Exclusions you made yourself are never changed.** (0.1.0 wrote exclusions into `.iml`; 0.2.0 moves them out automatically.) A matched folder that is deleted for a while (`dist/` after a clean) keeps its exclusion.
- **Folders not in the file are left alone**, not forced into the index: hand-made exclusions, *Ignored Files and Folders* and Gradle/Maven output folders keep working. You don't need to copy them into a file; do it only to share them through the repository.
- No file yet: one notification per project offers a default `.analysisignore`. Its dialog lists the safe folders that exist here, folders you excluded by hand (source *excluded now*) and the `.gitignore` lines that match folders, each with a checkbox; all but the other `.gitignore` lines start checked. AI tool folders (`.claude`, `.cursor`, `.omc`) are listed as *personal (not committed)* and go to your personal rules instead of the file.
- **Tools → Index Ignore**: *Apply Now*, *Create or Open .analysisignore*, *Edit Personal Rules…*, *Use Built-in .analysisignore Support…* (shown on 2026.3+ while the support is off).
- Editor: comments and `!` are highlighted, Ctrl+Space completes folder paths, and a weak warning marks folders tools need indexed, and in `.analysisignore` lines the IDE's own reader would skip.

### Default candidates

Offered when the folder exists: `.omc`, `.claude`, `.cursor` (as personal rules), `dist`, `coverage`, `.next`, `.nuxt`, `.turbo`, `.cache`, `.parcel-cache`, `.pytest_cache`, `.mypy_cache`, `.ruff_cache`, `__pycache__`, `logs`, `tmp`. A name found only at the top is written root-relative (`/logs/`), so a same-named folder deeper down stays indexed.

Never offered, also not from `.gitignore`: `node_modules` (JS/TS navigation and completion need it), `build`, `out`, `target` (Gradle and Maven already exclude their output, and generated sources live there), `.venv` / `venv` (the Python SDK).

## Format

`.gitignore` syntax, relative to the project folder (personal rules too):

| Pattern | Meaning |
|---|---|
| `# text` | comment; blank lines are skipped |
| `name/` | trailing `/`: folders only (every match here is a folder anyway) |
| `name` | a folder with this name at any depth |
| `/name` or `a/b` | a leading or middle `/` anchors the pattern to the project folder |
| `*` `?` `[a-z]` `[!a-z]` | any characters / one character / a set, inside one path segment |
| `**/x`, `a/**`, `a/**/b` | any number of folders |
| `!pattern` | re-include; the last matching line wins |
| `\#`, `\!`, `\ ` | a literal `#`, `!` or trailing space |

As in Git, a folder inside an excluded folder cannot be re-included: write `/data/*/` + `!/data/keep/`, not `/data/` + `!/data/keep/`.

The IDE's own `.analysisignore` reader (2026.3) skips `!`, `[..]` and `\` lines, so keep those in personal rules or `.indexignore`; the plugin never writes them into `.analysisignore`, and the editor warns when one is there.

## Limits

- Only folders are excluded. A pattern that matches files only (`*.log`) does nothing — use *Ignored Files and Folders* for those.
- Only the files in the project folder are read; nested ones are not.
- A matched folder must be inside a module content root. Folders outside every module are skipped.
- `node_modules` is not searched unless a line mentions it. The scan stops 16 folders deep and after 200,000 folders; `.git`, `.idea`, symlinks and names in *Ignored Files and Folders* are skipped.
- The current list is kept per machine (`.idea/workspace.xml`) so it applies the moment a project opens; the files themselves are the shared source.

## Built-in support in JetBrains IDEs

JetBrains is adding `.analysisignore` to the platform ([IJPL-252267](https://youtrack.jetbrains.com/issue/IJPL-252267)), off by default for now (registry `ide.analysisignore.file.enabled`). This plugin writes and reads the same file and steps back once the built-in support is on; what stays is the personal layer. JetBrains answered the feedback on the ticket (2026-12-11): character classes and escapes are not planned, `!` negation may come later if users ask for it, and AI tool folders stay out of the defaults because their skills and commands are worth searching. So `.indexignore` and personal rules remain the place for those lines, and the plugin keeps offering AI tool folders only as personal rules. [JetBrains/intellij-community#3804](https://github.com/JetBrains/intellij-community/pull/3804) now proposes the same warning this plugin shows: an editor mark on each `.analysisignore` line the built-in reader skips. Notes: [docs/proposal](docs/proposal).

## Build

No Gradle: `build.sh` compiles with `javac` against the installed IntelliJ (2025.3+, since-build 253), runs the matcher tests and writes `dist/index-ignore-<version>.jar`.

```bash
./build.sh            # build + test
./build.sh install    # also copy into the IDE plugins folder; restart the IDE
./build.sh release    # also tag v<version> and create a GitHub release
```

CI (`.github/workflows/release.yml`) builds against IntelliJ 2025.3 on every push to `main` and creates a release when the version in `plugin.xml` is new.

## Contributing

Issues and pull requests are welcome: see [CONTRIBUTING.md](CONTRIBUTING.md) and the [Code of Conduct](CODE_OF_CONDUCT.md).
Security reports: [SECURITY.md](SECURITY.md).

## Star History

[![Star History Chart](https://api.star-history.com/svg?repos=seunggabi/jetbrains-index-ignore&type=Date)](https://star-history.com/#seunggabi/jetbrains-index-ignore&Date)

## License

MIT

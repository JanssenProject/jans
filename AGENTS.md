# AGENTS.md - Janssen Project

Sub-project `AGENTS.md` files, such as [jans-cedarling/AGENTS.md](jans-cedarling/AGENTS.md), take precedence inside their directories.

## Documentation

- Follow the [documentation style guide](docs/CONTRIBUTING.md#documentation-style-guide), especially "Tone and AI-Assisted Writing".
- Verify every command, flag, property name, endpoint and default value against the source code. Do not guess.
- Write only what the reader needs to do the task. No intro that restates the title, no closing summary.
- Run `vale <changed files>` from the repository root. Fix alerts on lines you changed; leave unrelated existing text alone. An alert may stay when the flagged word is the correct technical term.

## Commits and PRs

- Follow [Conventional Commits](docs/CONTRIBUTING.md#commits) and sign every commit with a GPG signature and DCO sign-off: `git commit -S -s`.
- Fill in [the PR template](.github/pull_request_template.md).

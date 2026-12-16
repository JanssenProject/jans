# Contributing to Janssen Project

This guide provides the information and resources needed to contribute to the Janssen Project.

Contributions are not limited to code. The project also needs documentation and guides, testing, answers on the forums and chat, PR reviews, DevOps and CI/CD work, usability feedback, and outreach. Sharing metrics from production and community test environments helps the project understand how the software performs.

## Join the Community

* **Repo**: Watch and star the [Janssen repository](https://github.com/JanssenProject/jans) on GitHub
* **Discussions**: Join the conversation at [GitHub Discussions](https://github.com/JanssenProject/jans/discussions)
* **Chat**: Join the [community chat on Zulip](https://chat.gluu.org/join/wnsm743ho6byd57r4he2yihn/). Registration is free with a GitHub identity. Use the chat to collaborate with other community members, Janssen core team and get latest release updates.

## First Time Contributors

First-time contributors can start with the [good first issues list](https://github.com/JanssenProject/jans/issues?q=is%3Aissue+is%3Aopen++label%3A%22good+first+issue%22). Community members guide and support contributions to these issues.

To install the Janssen Server for testing a fix, follow the [installation guide](janssen-server/install/README.md).

## Contribution Guidelines

* [Code of Conduct](#code-of-conduct)
* [Issues](#about-issues)
* [Triaging](#triaging)
* [Code Conventions](#code-conventions-and-guidelines)
* [Project Maturity Stages](#project-maturity-stages)
* [Contributing to the Documentation](#contributing-to-the-documentation)
* [Contribution Workflow](#contribution-workflow)

### Code of Conduct

All contributors must follow the Janssen Project [Code of Conduct](CODE_OF_CONDUCT.md). Read it before interacting with the repository or the community.

### About Issues

Open one of the following kinds of issues:

* **Bug report**: Report a problem to discuss and fix it. Use the **bug report template**
* **Feature request**: Propose a new feature. Explain the intent so others can understand and discuss it
* **Failing tests**: Report a flaky test or a broken build

**Security vulnerabilities**: Do not open public issues for security vulnerabilities. Report them privately by email to <security@jans.io>. Include the nature of the problem and, if applicable, steps to reproduce it.

Issues are the best way to get involved:

* **Triage issues**: Join discussions, add details to open issues, verify reported problems, or write test cases that reproduce bugs
* **Fix issues**: Open a pull request that resolves an issue. First-time contributors can start with the [good first issues list](https://github.com/JanssenProject/jans/issues?q=is%3Aissue+is%3Aopen++label%3A%22good+first+issue%22)

### Triaging

Triage evaluates issues and PRs to determine their characteristics and take quick action where possible.

Triaging an issue includes:

* Assessing whether it has merit
* Closing it by answering a question
* Pointing the reporter to a resource or documentation that answers the issue
* Tagging it with labels, projects, or milestones
* Taking ownership by submitting a PR for it

See how the project [continuously triages](governance/triage.md) new issues and PRs.

### Code Conventions and Guidelines

#### Commits

All commits must follow these guidelines.

* **Commit messages**

    Follow [Conventional Commits v1.0.0](https://www.conventionalcommits.org/en/v1.0.0/). Older commits may not follow the convention, but every new commit must follow it to be eligible for merge.

* **Signed commits**

    Sign all commits with a GPG or SSH key that GitHub verifies. This confirms that contributions come from a trusted source. Use the `-S` flag to sign a commit. For setup instructions, see [GitHub's commit signature verification guide](https://docs.github.com/en/authentication/managing-commit-signature-verification).

* **DCO sign-off**

    The [Developer Certificate of Origin (DCO)](https://developercertificate.org/) lets contributors certify that they wrote the code or otherwise have the right to submit it.

    Contributors certify this with a `Signed-off-by` line in each commit message:

    ```text
    This is a commit message

    Signed-off-by: Foo Bar <user@example.com>
    ```

    The `-s` flag adds this line automatically:

    ```bash
    git commit -s -m 'This is my commit message'
    ```

    A signed commit with sign-off looks like this:

    ```bash
    git commit -S -s -m 'message that follows conventional commit style'
    ```

#### Branches

Prefix branch names with the component name, for example `jans-core-mybranch`.

#### PRs

* PR titles must follow [Conventional Commits v1.0.0](https://www.conventionalcommits.org/en/v1.0.0/). This keeps merge commit messages in line with commit message standards
* Squash related commits before raising a PR
* Rebase the PR on the `main` branch to minimize conflicts at merge time
* Include only changes related to the target feature or issue. Create a separate PR for formatting or unrelated fixes
* Include relevant documentation changes
* Include unit and integration tests

#### Issues

* Issue titles must follow [Conventional Commits v1.0.0](https://www.conventionalcommits.org/en/v1.0.0/)

#### Backport Changes to a Different Version

A [backport workflow](https://github.com/zeebe-io/backport-action#backport-action) handles backports through labels prefixed with `backport/`. For example, to backport a PR to version `v1.0.0`, add the label `backport/v1.0.0` to that PR. The workflow creates a new branch, cherry-picks the changes from the original PR, and opens a new PR to merge them.

#### License Header

The Janssen Project uses the Apache-2.0 license. Every code file must start with the following license header. Replace `<year>` with the current year:

```text
/*
 * This software is available under the Apache-2.0 license.
 * See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
 *
 * Copyright (c) <year>, Gluu, Inc.
 */
```

Contributors who [sign the Contributor License Agreement (CLA)](#signing-the-cla) can retain the copyright. After signing, contributions can use the following header. Replace `<year>` with the current year and `[github-username]` with the contributor's GitHub username:

```text
/*
 * This software is available under the Apache-2.0 license.
 * See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
 *
 * Copyright (c) <year>, [github-username].
 */
```

#### Signing the CLA

The current version of the CLA is available [for reference](governance/cla.md). Sign it digitally as follows:

1. Send an email to `legal@jans.io` stating the intent to contribute and sign the CLA. Include the GitHub username used for contributions. When contributing on behalf of an organization, also include the job title and the organization's name
1. Follow the instructions in the reply email to sign the CLA digitally

## Project Maturity Stages

**Graduated**

* Mature, production-ready, and widely adopted projects with a strong and diverse contributor base. They meet the project's criteria for security, governance, and community sustainability

**Incubating**

* Projects that show growth and production use, with active maintainers and contributors. They are still maturing toward graduation

**Experimental**

* Early-stage projects under active development but not yet proven in production. They are accepted for innovation and potential community interest

**Demo**

* Projects focused on tooling. These projects may be transient and are not part of the Janssen Project roadmap

**Sunsetting**

* Projects being retired. These components are no longer under active development

## Contributing to the Documentation

Follow the [documentation guidelines](./docs-contributing.md) and the instructions for AI tools in [AGENTS.md](AGENTS.md).

## Contribution Workflow

### Find Something to Work On

Browse the [open issues](https://github.com/JanssenProject/jans/issues). First-time contributors can start with the [good first issues list](https://github.com/JanssenProject/jans/issues?q=is%3Aopen+is%3Aissue+label%3A%22good+first+issue%22).

### Start a Discussion

Start a [GitHub Discussion](https://github.com/JanssenProject/jans/discussions) about the planned contribution. Describe the feature or issue and the proposed solution or implementation approach. Janssen is a community-driven project, and community feedback helps shape contributions.

### Create an Issue

Write an issue with a clear summary and description. The outcome of the GitHub Discussion helps shape the content. Select the appropriate issue template when creating the issue.

The issue is often the first thing a reviewer reads to understand the proposal. The community also uses issues to learn which features and enhancements a release includes.

### Implement the Change

All contributions to the Janssen Project must be made through GitHub pull requests (PRs).

> New to the PR workflow? Learn and practice it at [first-contributions](https://github.com/firstcontributions/first-contributions).

#### Create a Fork

Fork the [Janssen repository](https://github.com/JanssenProject/jans) and clone the fork.

#### Make the Change

* Follow the [code conventions](#code-conventions-and-guidelines)
* Use static code analysis and linting tools to keep code quality high
* Write tests first, then code. Update and review the integration tests that cover the change
* Create the PR early and push often
* Janssen uses GitHub Actions to run automated checks on PRs. Make sure these checks pass on every push
* Engage PR reviewers early so they can review the code in small chunks as it develops
* For non-trivial changes, such as enhancements or new features, add the appropriate code owners to the PR for design review

### Document

* Include documentation changes with code changes. A bot checks that the PR has one of the following:
    * A commit that follows the [commit guidelines](#commits) with a `docs:` message
    * Changes under `jans/docs`

* If the PR needs no documentation changes, acknowledge that in one of two ways:
    * Add an empty commit (using the `--allow-empty` git flag) with a `docs:` message, for example `docs: no doc changes required`
    * Add a `docs:` footer to the message of one of the code commits, for example:

    ```text
    fix: typo on class name

    More details here.

    docs: no docs modification
    ```

* Check documentation changes with Vale as described in the [documentation guidelines](./docs-contributing.md#tone-and-ai-assisted-writing)

### Raise a PR

* Make sure the PR title follows the [PR guidelines](#prs)
* GitHub fills the PR description from the Janssen PR template. The template helps make PRs complete and easy to review. Edit the description as needed
* GitHub assigns reviewers automatically based on the changed files and the [CODEOWNERS](https://github.com/JanssenProject/jans/blob/main/.github%2FCODEOWNERS) list
* Make sure the PR passes all mandatory GitHub Actions checks. GitHub blocks the merge if any mandatory check fails

### Follow Through

After raising the PR, wait for reviewers to start the review. To draw attention, leave a polite reminder in the PR comments.

Follow the PR closely until it merges. Reviewers may suggest changes or ask questions. Respond and collaborate actively. After a reviewer approves the changes, the PR is merged.

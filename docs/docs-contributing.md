# Contributing to the documentation

Contributing to the Janssen Project documentation is an easy way to learn about the Janssen Project and to get involved in the community.

Follow the guidelines below to keep style, language, format, and terminology consistent across all documents.

## Glossary of terms

This glossary keeps terms and their meanings consistent across the documentation.

* `Janssen Project` or `Jans`:

    The official project name under the Linux Foundation. The project builds a cloud-native identity and access management software platform

* `Janssen Server`:

    A set of software components developed under the Janssen Project. Components include client and server implementations of the OAuth 2.1, OpenID Connect, SCIM, and FIDO standards. `Janssen Server` refers to these components as a group

* `jans-auth-server`:

    A module of the Janssen Server that supports OAuth 2.1 and OpenID Connect

* Janssen Server module names:

    For the correct names of other modules, see the [README](https://github.com/JanssenProject/jans#janssen-modules) and follow [these guidelines](#referencing-the-components).

## Documentation style guide

Janssen Project documentation uses Markdown and follows [Google's developer documentation style guide](https://developers.google.com/style). Follow the Janssen Project rules below when they differ from Google's guide.

Janssen documentation follows a direct, utilitarian engineering style that favors active voice, short explanations, and complete sentences.

!!! note "Testing"

    The [Janssen Project documentation site](https://docs.jans.io) is published with Zensical. GitHub and Zensical use different Markdown parsers, so some documents render differently on each. [Test documentation changes](contribute/testing.md#contributing-to-the-documentation) locally before pushing them to confirm that Zensical renders them as intended.

### Document title

The title summarizes what the document achieves and helps readers find it through search.

* Every document **must** have a level-one title (`# <title text>`) as its first heading. YAML front matter may come before it
* The title summarizes the document's purpose. Examples: `Integrating with the Apache mod_auth_openidc module`, `Integrating DUO's Universal Prompt as an authentication method`, `Install using Ubuntu Linux package`
* Include the document's context in its title. A document under `Installation` > `VM Installation` > `Ubuntu` uses `Install using Ubuntu Linux package`, not `Ubuntu`. Readers can infer `Janssen Server` from the section
* Write titles in [sentence case](https://developers.google.com/style/capitalization). Capitalize the first word and proper nouns. Lowercase the rest

### Document tags

Janssen Project documentation uses [tags](https://zensical.org/docs/setup/tags/#add-tags) to make search more accurate and add context to search results.

* Use at most 6 tags
* The first three tags establish the section hierarchy that contains the document
* The remaining tags describe the content of the document
* Each tag uses one word, without spaces, hyphens, or commas
* All tags are lowercase

A document at `Administration` > `Installation` > `VM Installation` about installing the Janssen Server on Ubuntu uses these tags:

```yaml
---
tags:
 - administration
 - installation
 - vm
 - ubuntu
---
```

### Release numbers in documentation

Documents often reference release numbers. The [Ubuntu package installation guide](./janssen-server/install/vm-install/ubuntu.md) contains this command:

```bash
wget https://github.com/JanssenProject/jans/releases/download/v1.1.4/jans_1.1.4-stable.ubuntu24.04_amd64.deb -P /tmp
```

This command uses the release number twice: `v1.1.4` in the URL and `1.1.4` in the filename. Updating each reference by hand for every release can introduce errors.

The `head` (latest) documentation uses the release marker `replace-janssen-version` in place of release numbers. Use the marker in the command:

```bash
wget https://github.com/JanssenProject/jans/releases/download/vreplace-janssen-version/jans_replace-janssen-version-stable.ubuntu24.04_amd64.deb -P /tmp
```

!!! warning

    * The `head` documentation may contain the release marker in URLs and commands, so these might not work as written. Replace the marker manually or use the latest stable release documentation
    * Use the release marker only in the latest documentation, not when updating documentation for previous releases

### Referencing the components

* Do not use `the` before module names. For example, write `Cedarling` instead of `the Cedarling`
* Do not use `Jans` before module names. For example, write `Lock Server` instead of `Jans Lock Server`

### General text

* Let long lines wrap instead of breaking them manually
* Write short, clear explanations
* Use complete sentences when possible
* To italicize text, put an `_` on each side, like this: `_word_`
* To bold text, put `**` on each side, like this: `**word**`
* Leave a blank line between paragraphs. Count a heading as a paragraph for this purpose
* Use active voice. Make the subject perform the action
* Avoid addressing the reader as `you`. Write `Navigate to...` instead of `You can navigate to...`

### Tone and AI-assisted writing

Contributors may use AI tools, but the contributor owns every line they submit. Review and verify each line before submitting it. AI-generated drafts may be long, vague, or repetitive, and may include commands or property names that do not exist. Revise the draft to match verified Janssen Server behavior.

Test all documentation changes locally before committing:

1. Install [Vale](https://vale.sh/docs/install) and [Reviewdog](https://github.com/reviewdog/reviewdog#installation).

2. Run the following command from the repository root to install the configured Vale styles:

    ```bash
    vale sync
    ```

3. Run Vale with Reviewdog to check added or modified lines in the `docs/` directory:

    ```bash
    vale --output=line docs | reviewdog -efm="%f:%l:%c:%m" -diff="git diff HEAD"
    ```

    This command checks staged and unstaged changes to existing files. Git excludes untracked files from the diff, so use `git add` to include new files in the check.

To check an entire file, run `vale path/to/file.md`.

New content must have no Vale warnings or errors. Leave alerts on unchanged text alone unless editing that text.

In CI, Vale reports alerts on added lines in Markdown files under `docs/` for PRs targeting `main`, without failing the check. Files outside `docs/`, such as `docker-jans-*/README.md`, and PRs to other branches are not checked.

See [AGENTS.md](AGENTS.md) for instructions that AI tools must follow.

### Page setup

* Place the title after any YAML front matter
* Follow with a concise overview of the purpose of the document or product
* Organize information from least to most technical. Start with concepts, then add detail

### Lists

* Leave a blank line between text and the first item in the list
* Use a numbered list when the order matters
* Start each item with a capital letter
* Do not end an item with a period. If it has more than one sentence, omit the final period
* Start each item of a bulleted list with `*`
* Start each item of a numbered list with `1.`. The renderer numbers the items in sequence

    ```text
    1. This is the first item
    1. This is the second item
    1. This is the third item
    ```

    This renders as:

    1. This is the first item
    1. This is the second item
    1. This is the third item

* To add more lines to a list item, indent them with four spaces:

    ```text
    1. This is the first item in a list
        This line starts with four spaces
        This keeps the text inside the list item

    1. The following list item
    ```

This renders as:

1. This is the first item in a list
    This line starts with four spaces
    This keeps the text inside the list item

1. The following list item

#### Admonitions and code blocks in lists

* Do not nest admonitions inside a list. Align them to the left margin. An admonition inside a list breaks the numbering, which restarts from 1
* To nest a [fenced code block](#code-formatting) in a list item, indent every line of the block with four spaces:

````text
1. This is the first item

    ```text
    This is code
    This is also code
    ```

1. This is the second item
````

This renders as:

1. This is the first item

    ```text
    This is code
    This is also code
    ```

1. This is the second item

### Headings

* Write headings in sentence case, like titles
* Start the page title with one `#`. Add one more `#` for each subheading level: `##` for the first level, `###` for the next, and so on

### Code formatting

* To format inline code, surround it with single backticks (\`)
* Put code on its own lines in a fenced code block. Add a line with three backticks before and after the code, and name the language after the opening backticks:

    ````text
    ```bash
    echo "This is code"
    ```
    ````

* The documentation uses the [SuperFences](https://facelessuser.github.io/pymdown-extensions/extensions/superfences/) extension for nested code blocks and syntax highlighting

### Examples and navigation

* When possible, provide an example as code output or a screenshot
* To describe a button click or path through pages and menus, use this style:

    ```text
    Navigate to `Administration console` > `Casa plugins`
    ```

    This renders as:

    Navigate to `Administration console` > `Casa plugins`

### Images

* Store images in the [`docs/assets`](./assets/) directory
* Use lowercase, hyphenated filenames that describe the content, such as `tui-client-screen.png`
* Add alt text that describes the image: `![TUI client screen](../assets/tui-client-screen.png)`
* Crop screenshots to the relevant area and remove sensitive data

### Linking

Use relative links to other documents in the repository: `[text for the link](../where/the/link/goes.md)`.

* Link to the `.md` file, not the published HTML page. Relative `.md` links work both on GitHub and on the documentation site
* Link to the `example.md` file from other files in the same directory using `[this link](./example.md)`


### Tables

* Space columns so the table is readable in plain text
* Separate the header row with at least three dashes per column
* Use outer pipes
* Long entries are fine, but make each cell readable

```text
|This    |Is     |A     |Table    |
|--------|-------|------|---------|
|1       |2      |3     |4        |
|Word    |Code   |Text  |Table    |
```

This renders as:

|This    |Is     |A     |Table    |
|--------|-------|------|---------|
|1       |2      |3     |4        |
|Word    |Code   |Text  |Table    |

### Help with technical writing

Use these short courses to learn the basics of technical writing:

* [Technical Writing One](https://developers.google.com/tech-writing/one)
* [Technical Writing Two](https://developers.google.com/tech-writing/two)


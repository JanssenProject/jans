# Contributing to the Documentation

Contributing to the Janssen Project documentation is an easy way to learn about the Janssen Project and to get involved in the community.

Follow the guidelines below to keep style, language, format, and terminology consistent across all documents.

## Glossary of Terms

This glossary keeps terms and their meanings consistent across the documentation.

* `Janssen Project` or `Jans`:

    The official project name under the Linux Foundation. The project builds a cloud-native identity and access management software platform

* `Janssen Server`:

    A set of software components developed under the Janssen Project. Components include client and server implementations of the OAuth, OpenID Connect, SCIM, and FIDO standards. `Janssen Server` refers to these components as a group

* `jans-auth-server`:

    A module of the Janssen Server that implements OAuth and OpenID Connect

* Janssen Server module names:

    For the correct names of other modules, see the [README](https://github.com/JanssenProject/jans#janssen-modules)

## Documentation Style Guide

Janssen Project documentation uses Markdown and follows the [Google developer documentation style guide](https://developers.google.com/style). Where the guidelines below differ from Google's guide, follow the Janssen Project guidelines.

Janssen documentation follows a direct, utilitarian engineering style that favors active voice, short explanations, and complete sentences.

!!! note "Testing"

    The [Janssen Project documentation site](https://docs.jans.io) is published with Zensical. GitHub and Zensical use different Markdown parsers, so some documents render differently on each. [Test documentation changes](contribute/testing.md#contributing-to-the-documentation) locally before pushing them to confirm that Zensical renders them as intended.

### Document Title

The title summarizes what the document achieves and helps readers find it through search.

* Every document **must** start with a title: `# <title text>`
* The title summarizes what the document achieves. For example: `Integrating with the Apache mod_auth_openidc module`, `Integrating DUO's Universal Prompt as an authentication method`, `Install using Ubuntu Linux package`
* The title includes its context. For example, the document under `Installation` > `VM Installation` > `Ubuntu` is titled `Install using Ubuntu Linux package`, not just `Ubuntu`. To keep titles short, assume `Janssen Server` as context
* Write titles in [sentence case](https://developers.google.com/style/capitalization). Capitalize only the first word and proper nouns, such as product names

### Document Tags

Janssen Project documentation uses [tags](https://zensical.org/docs/setup/tags/#add-tags) to make search more accurate and add context to search results.

* Use at most 6 tags
* The first three tags establish the section hierarchy that contains the document
* The remaining tags describe the content of the document
* Each tag is a single word, without spaces, hyphens, or commas
* All tags are lowercase

For example, a document at `Administration` > `Installation` > `VM Installation` that describes installing the Janssen Server on Ubuntu uses these tags:

```yaml
---
tags:
 - administration
 - installation
 - vm
 - ubuntu
---
```

### Referencing Janssen Project Releases in Documents

Documents often reference release numbers. For example, the [Ubuntu package installation guide](./janssen-server/install/vm-install/ubuntu.md) contains a command similar to this:

```bash
wget https://github.com/JanssenProject/jans/releases/download/v1.1.4/jans_1.1.4-stable.ubuntu24.04_amd64.deb -P /tmp
```

This command references the release number twice: `v1.1.4` in the URL and `1.1.4` in the file name. Updating every such reference by hand for each release is error-prone.

Instead, the `head` (latest) documentation uses the release marker `replace-janssen-version` in place of release numbers. Write the command above as follows so it stays current across releases:

```bash
wget https://github.com/JanssenProject/jans/releases/download/vreplace-janssen-version/jans_replace-janssen-version-stable.ubuntu24.04_amd64.deb -P /tmp
```

!!! warning

    * The `head` documentation may contain the release marker in URLs and commands, so these might not work as written. Replace the marker manually or use the latest stable release documentation
    * Use the release marker only in the latest documentation, not when updating documentation for previous releases

### General Text

* Let long lines wrap instead of breaking them manually. For example, the introduction paragraph is a single line
* Keep explanations short and clear
* Use complete sentences when possible
* To italicize text, put an `_` on each side, like this: `_word_`
* To bold text, put `**` on each side, like this: `**word**`
* Leave a blank line between paragraphs. Count a heading as a paragraph for this purpose
* Use active voice. State that a subject does something rather than that a result was done
* Avoid addressing the reader as `you`. For example, write `Navigate to...` instead of `You can navigate to...`

### Tone and AI-Assisted Writing

AI tools are welcome, but the contributor owns every line they submit. Generated text tends to be long, vague, and repetitive, and it often invents commands or property names that do not exist. Edit drafts until they read like a person who knows the Janssen Server wrote them.

Test all documentation changes locally with [Vale](https://vale.sh). Install Vale, then run `vale sync` from the repository root to install the configured styles. Run `vale path/to/file.md` for each changed file. New content must have no Vale warnings or errors. Vale checks the whole file, so leave alerts on unchanged text alone unless editing that text.

In CI, Vale reports alerts on added lines in Markdown files under `docs/` for PRs targeting `main`, without failing the check. Files outside `docs/`, such as `docker-jans-*/README.md`, and PRs to other branches are not checked.

See [AGENTS.md](AGENTS.md) for instructions that AI tools must follow.

### Page Setup

* Start the page with a title on the first line
* Follow with a concise overview of the purpose of the document or product
* Organize information from least to most technical. Start with concepts, then add detail

### Lists

* Leave a blank line between text and the first item in the list
* Use a numbered list only if the order matters
* Start each item with a capital letter
* Do not end an item with a period. If an item has multiple sentences, like this one, drop the last period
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

#### Admonitions and Code Blocks in Lists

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
* Start the page title with a single `#`. Add one `#` for each subheading level: `##` for the first level, `###` for the next, and so on

### Code Formatting

* To format inline code, surround it with single backticks (\`)
* Put code on its own lines in a fenced code block. Add a line with three backticks before and after the code, and name the language after the opening backticks:

    ````text
    ```bash
    echo "This is code"
    ```
    ````

* The documentation uses the [SuperFences](https://facelessuser.github.io/pymdown-extensions/extensions/superfences/) extension for nested code blocks and syntax highlighting

### Examples and Navigation

* When possible, provide an example as code output or a screenshot
* To describe clicking a button or navigating through pages or menus, use this style:

    ```text
    Navigate to `Administration console` > `Casa plugins`
    ```

    This renders as:

    Navigate to `Administration console` > `Casa plugins`

### Images

* Store images in the [`docs/assets`](./assets/) directory
* Use lowercase, hyphenated file names that describe the content, for example `tui-client-screen.png`
* Add alt text that describes the image: `![TUI client screen](../assets/tui-client-screen.png)`
* Crop screenshots to the relevant area and remove sensitive data

### Linking

Use relative links to other documents in the repository: `[text for the link](../where/the/link/goes.md)`.

* Link to the `.md` file, not the published HTML page. Relative `.md` links work both on GitHub and on the documentation site
* For example, to link the text `this link` to `example.md` in the same directory, write `[this link](./example.md)`

### Service Commands

The Janssen Server supports several operating systems, such as Ubuntu and SUSE, and service commands vary between them. Instead of writing service commands into a document, link to the [checking service status](./janssen-server/vm-ops/checking-service-status.md) and [restarting services](./janssen-server/vm-ops/restarting-services.md) documents.

For example, a process that involves a service restart links the word `Restart`:

```text
## Add the Attribute to MySQL

* Add the custom attribute
* [Restart](../vm-ops/restarting-services.md) the `jans-auth.service` service
```

### Tables

* Space columns so the table is readable in plain text
* Separate the header row with at least three dashes per column
* Use outer pipes
* Long entries are fine, but keep them legible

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

### Help on Technical Writing

Not everyone in the community is trained in technical writing. These short courses cover the basics:

* [Technical Writing One](https://developers.google.com/tech-writing/one)
* [Technical Writing Two](https://developers.google.com/tech-writing/two)

---
tags:
  - administration
  - contribute
  - Testing
  - Quality Assurance
---

# Test And Quality Assurance For Janssen Project

The Janssen Project is a large, complex project with tons of inter-dependency.  If we aren't test-driven, anarchy will ensue.

Every line of code at Janssen Project goes through various tests at different stages of development. Most of these tests
are automated and executed as part of our CI-CD pipeline, while others are executed manually.

## Unit testing

Do not submit any code without a corresponding unit test. Also, any bug fixes should increment unit test coverage.
All unit tests are executed with any subsequent Jenkins build.

## Component testing

Component testing uses real-world use cases to exercise a portion of the software, using typical data inputs.
Developers should document component stories and submit them to the component test library for the respective
repository. A tester should be able to run component tests manually. Component tests should run automatically with each
Jenkins build.

The OpenID Foundation [certification tests](https://openid.net/certification) supplement the component testing library,
and should be run for each major release of the software for which they are available.

## Performance testing

Performance tests are critical to optimization of the persistence and caching implementation.
All major releases of the software should be tested for performance with all supported database and cache
configurations using the Cloud Native distribution. The VM distribution will not be performance tested, as the main
goal for this distribution is development and small deployments. The JMeter test tool should be used to generate the
load. These tests are published so community members can run their own bench-marking analysis.

In addition to standard performance testing, it’s highly recommended to perform full benchmarking to understand your system’s performance under load. The [Benchmarking Documentation](../janssen-server/recipes/benchmark.md) provides a comprehensive guide for testing with JMeter scripts and other load generation tools.

## HA Tests

HA tests should be run against the Cloud Native distribution, which by design is active-active with no single point of
failure. The HA testing should simulate taking down various pieces of infrastructure, to see if authentications can
still proceed. Also, what happens to transactions that were in progress during the crash?

## Penetration tests

Penetration testing is highly deployment specific. Depending on different implementations of the Janssen Project
software, you may achieve different levels of risk mitigation. Thus it is important that organizations that operate
their own IAM platform based on Janssen perform their own penetration
testing.

## Dependency Vulnerabilities

Dependency vulnerabilities are monitored by GitHub. In addition we plan to use
the [Linux Foundation Community Bridge](https://security.communitybridge.org) vulnerability detection platform.

## Contributing to the Documentation

While contributing documentation to official Janssen
Project [documentation](https://jans.io/docs/) it is important
to ensure the following.

- Changes adhere to the [style guidelines](../docs-contributing.md#documentation-style-guide)
- Changes have no Vale warnings or errors
- Changes have been proofread to remove any typographical or grammatical errors
- If section titles are being updated or removed, check and update any reference
links to that section.
- Changes render correctly on the documentation static site

### Check documentation with Vale

[Vale](https://vale.sh) checks documentation against the style rules configured in `.vale.ini` at the repository root.

1. Install Vale using a method in the [Vale installation guide](https://vale.sh/docs/install):

    ```bash
    # macOS
    brew install vale

    # Windows
    choco install vale
    ```

    On Linux, download the binary from the [Vale releases page](https://github.com/errata-ai/vale/releases).

1. From the repository root, download the configured styles:

    ```bash
    vale sync
    ```

1. Check each changed file:

    ```bash
    vale docs/path/to/file.md
    ```

New content must have no Vale warnings or errors. Vale checks the whole file, so leave alerts on unchanged text alone unless editing that text.

### Preview the documentation site

Follow the steps below to preview the documentation site locally.

Run the command below to checkout the documentation directory from Janssen Server.
If you already have Janssen project checkout locally, then you can skip this step.

```bash
git clone --depth 100 --filter blob:none --no-checkout https://github.com/janssenproject/jans \
    && cd jans \
    && git sparse-checkout init --cone \
    && git checkout main \
    && git sparse-checkout add docs \
    && git sparse-checkout add --skip-checks mkdocs.yml
```

To preview the site, run each command from the `docs` directory in the checkout. Changes reload automatically:

```bash
    cd docs \
    && poetry install --no-root \
    && poetry run zensical serve -f ../mkdocs.yml
```

## Open Banking

We are working on developing this content under [issue 2548](https://github.com/JanssenProject/jans/issues/2548). If you’d like to contribute the content, get started with the [Contribution Guide](https://docs.jans.io/head/CONTRIBUTING/#contributing-to-the-documentation)

### How to test OpenBanking?

This test uses a Gluu Testing Certificate.

### device authentication

After installation, we have to complete device authentication to use OpenBanking.

###  Testing using command line mode

We can run the below command on the command line. For example:

```
jans cli -CC /opt/jans/jans-setup/output/CA/client.crt -CK /opt/jans/jans-setup/output/CA/client.key –operation-id get-oauth-openid-clients
```

in the same way we can run other commands. Rest of the testing is same for jans and openbanking.

## Release Quality Assurance

Once all the code changes for a particular release have been committed, we perform a set of tests and go through a list
of checkpoints to make sure release candidate (RC) build is healthy and functioning well.

### Pre-release QA checklist

As part of pre-release QA check, we run a set of [manual sanity checks](#sanity-checks) on
[test environments](#test-environments) with various deployment configurations.

#### Test Environments

| \# | OS Platform	 | Persistance Type | Deployment Type (VM/CN) | Test                            |
|----|--------------|------------------|-------------------------|---------------------------------|
| 2  | SUSE 15      | MySQL            | VM                      | installation and sanity testing |
| 3  | SUSE 15      | Pgsql            | VM                      | installation and sanity testing |
| 5  | RHEL 8       | MySQL            | VM                      | installation and sanity testing |
| 6  | RHEL 8       | Pgsql            | VM                      | installation and sanity testing |
| 8  | Ubuntu20     | MySQL            | VM                      | installation and sanity testing |
| 9  | Ubuntu20     | Pgsql            | VM                      | installation and sanity testing |
| 11 | Ubuntu22     | MySQL            | VM                      | installation and sanity testing |
| 12 | Ubuntu22     | Pgsql            | VM                      | installation and sanity testing |

#### Sanity checks

- Review functioning of `.well-known` endpoints for OpenID, Fido, UMA, SCIM modules 
- Test device authentication flow using TUI  
- Test password authentication flow using Jans Tarp 
- Test Agama project deployment and functioning  

### Post-release QA checklist

| # | QA Checks                                                                     |
|---|-------------------------------------------------------------------------------|
| 1 | Package installation verification on all OS Platforms as in pre-release tests |


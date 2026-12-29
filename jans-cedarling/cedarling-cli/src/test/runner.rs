// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use anyhow::{Context, Result, bail};
use cedarling::{AuthorizeOptions, Cedarling, RequestUnsigned};
use colored::Colorize;
use std::collections::HashSet;
use std::fs;
use std::path::PathBuf;

use crate::output::Untrusted;
use crate::test::spec::{ExpectedDecision, TestFile};

/// Executes a suite of YAML-defined authorization tests against a Cedarling instance.
///
/// Takes a [`cedarling::BootstrapConfig`] to initialize the engine and the path to a
/// YAML test file. It executes each scenario, reporting successes and failures to stdout.
///
/// Returns an exit code:
/// * `Ok(0)` - All tests executed and passed successfully
/// * `Ok(1)` - One or more test scenarios failed
///
/// # Errors
///
/// Returns `Err` for initialization, file-read, YAML-parse, and empty-suite failures.
pub async fn run(config: cedarling::BootstrapConfig, test_file_path: PathBuf) -> Result<i32> {
    let cedarling = Cedarling::new(&config)
        .await
        .context("failed to initialize Cedarling")?;

    let content = fs::read_to_string(&test_file_path)
        .with_context(|| format!("failed to read test file: {}", test_file_path.display()))?;

    let test_file: TestFile = serde_saphyr::from_str(&content)
        .with_context(|| format!("failed to parse YAML in {}", test_file_path.display()))?;

    if test_file.tests.is_empty() {
        bail!("test file contains no tests");
    }

    println!("running {} test(s)", test_file.tests.len());

    let mut passed = 0;
    let mut failed = 0;
    let mut reason_ids_seen = HashSet::new();

    for test in test_file.tests {
        print!("  test {} ... ", Untrusted(&test.name));

        let req = RequestUnsigned {
            principal: test.request.principal.map(std::convert::Into::into),
            action: test.request.action,
            resource: test.request.resource.into(),
            context: test.request.context,
            options: AuthorizeOptions::default(),
            custom_policies: None,
        };

        match cedarling.authorize(req).await {
            Ok(result) => {
                let actual_decision = if result.decision {
                    ExpectedDecision::Allow
                } else {
                    ExpectedDecision::Deny
                };

                let mut test_passed = true;
                let mut fail_reasons = Vec::new();

                if actual_decision != test.result.decision {
                    test_passed = false;
                    fail_reasons.push(format!(
                        "expected decision {:?}, got {:?}",
                        test.result.decision, actual_decision
                    ));
                }

                // Check expected reason_ids (superset match)
                if let Some(expected_ids) = &test.result.reason_ids {
                    let actual_ids: HashSet<String> = result
                        .response
                        .diagnostics()
                        .reason()
                        .map(std::string::ToString::to_string)
                        .collect();

                    let missing_ids: Vec<&String> = expected_ids
                        .iter()
                        .filter(|id| !actual_ids.contains(*id))
                        .collect();

                    if !missing_ids.is_empty() {
                        test_passed = false;
                        fail_reasons.push(format!(
                            "missing expected reason_ids: {missing_ids:?} (got {actual_ids:?})"
                        ));
                    }
                }

                // Collect reason IDs seen
                for id in result.response.diagnostics().reason() {
                    reason_ids_seen.insert(id.to_string());
                }

                // Check expected num_errors
                if let Some(expected_err_count) = test.result.num_errors {
                    let actual_err_count = result.response.diagnostics().errors().count();
                    if expected_err_count != actual_err_count {
                        test_passed = false;
                        fail_reasons.push(format!(
                            "expected {expected_err_count} errors, got {actual_err_count}"
                        ));
                    }
                }

                if test_passed {
                    println!("{}", "ok".green());
                    passed += 1;
                } else {
                    println!("{} ({})", "fail".red(), fail_reasons.join("; "));
                    failed += 1;
                }
            },
            Err(e) => {
                println!("{} (error: {})", "fail".red(), Untrusted(&e.to_string()));
                failed += 1;
            },
        }
    }

    println!(
        "
results: {passed} passed, {failed} failed"
    );

    if failed > 0 {
        return Ok(1);
    }

    // Step 6: Coverage report
    print_coverage(&cedarling, &reason_ids_seen);

    Ok(0)
}

fn print_coverage(cedarling: &Cedarling, reason_ids_seen: &HashSet<String>) {
    let all_metadata = cedarling.all_policy_metadata();
    let total_policies = all_metadata.len();

    if total_policies == 0 {
        println!("Coverage: 0/0 policies (n/a)");
        return;
    }

    let all_ids: HashSet<String> = all_metadata.into_iter().map(|m| m.id).collect();
    let triggered: HashSet<String> = all_ids.intersection(reason_ids_seen).cloned().collect();
    let untriggered: HashSet<String> = all_ids.difference(reason_ids_seen).cloned().collect();

    // Use safe casting to avoid clippy::cast_precision_loss
    let triggered_count = u32::try_from(triggered.len()).unwrap_or(u32::MAX);
    let total_count = u32::try_from(total_policies).unwrap_or(u32::MAX);
    let pct = (f64::from(triggered_count) / f64::from(total_count)) * 100.0;

    println!(
        "Coverage: {}/{} policies triggered ({:.2}%)",
        triggered.len(),
        total_policies,
        pct
    );

    let mut triggered_sorted: Vec<_> = triggered.into_iter().collect();
    triggered_sorted.sort();
    for id in triggered_sorted {
        println!("  {} {}", "✓".green(), Untrusted(&id));
    }

    let mut untriggered_sorted: Vec<_> = untriggered.into_iter().collect();
    untriggered_sorted.sort();
    for id in untriggered_sorted {
        println!("  {} {}", "✗".red(), Untrusted(&id));
    }

    let mut extra_ids: Vec<_> = reason_ids_seen.difference(&all_ids).collect();
    if !extra_ids.is_empty() {
        extra_ids.sort();
        println!(
            "{}",
            "Warning: The following policy IDs were observed in Cedar authorization diagnostics \
             but are absent from the policy store:"
                .yellow()
        );
        for id in extra_ids {
            println!("  - {}", Untrusted(id));
        }
    }
}

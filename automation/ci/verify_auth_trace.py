# This software is available under the Apache-2.0 license.
# See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
#
# Copyright (c) 2026, Gluu, Inc.

"""Run the Auth and Lock TRACE contract tests from the same checkout."""

import subprocess
import tempfile
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
AUTH = Path("jans-auth-server")
LOCK = Path("jans-lock/lock-server")

# Minimum executed cases per class. A successful reactor can still skip an entire provider.
TRACE = {
    "AuthTraceServiceImplTest": 29, "AuthenticationEventBuilderTest": 4,
    "AuthenticationHistoryTest": 6, "ExecutionStartedEventBuilderTest": 5,
    "TraceChainStateTest": 6, "TraceEmitterTest": 20, "TraceFixtureTest": 1,
    "TraceGateTest": 9, "TraceLockDiscoveryTest": 3, "TraceLockTokenServiceTest": 3,
    "TraceLockTransportTest": 8, "TraceLockVerificationTest": 3, "TraceUrlValidatorTest": 4,
}
JUNIT = {
    "AuthTraceHooksTest": 18, "AuthenticationTraceSupportTest": 14,
    "JwtGrantServiceTest": 3, "IdJagAccessTokenTraceTest": 44, "IntrospectionWebServiceTest": 25,
}
TESTNG = {
    "TokenExchangeServiceTest": 14, "IdJagServiceTest": 28, "IdJagValidatorServiceTest": 43,
    "AuthorizationGrantTest": 12, "AuthorizationGrantListTest": 6, "ExecutionContextTest": 1,
    "IntrospectionServiceTest": 7, "ExternalIntrospectionContextTest": 3,
    "ExternalUpdateTokenContextTest": 3, "TokenRestWebServiceImplTest": 3,
}
LOCK_TESTS = {
    "AuthTraceProducerIT": 7, "CommonAssertionValidatorTest": 130, "EventKindValidatorsTest": 121,
    "TraceVerificationServiceTest": 21, "TraceIngestionServiceTest": 16, "TraceChainIntegrityTest": 7,
    "TraceMvp1AuthenticationTest": 95, "TraceMvp1LinkStatusTest": 47, "ProducerKeyRegistryTest": 35,
}


def verify_reports(module, suffix, minimum):
    counts = Counter()
    reports = ROOT / module / "target/surefire-reports"
    for report in reports.glob(f"TEST-*-{suffix}.xml"):
        suite = ET.parse(report).getroot()
        for case in suite.findall("testcase"):
            name = case.attrib["classname"].split("(")[0].split(".")[-1]
            if any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
                raise SystemExit(f"{name}.{case.get('name')} did not pass")
            counts[name] += 1
    for name, needed in minimum.items():
        if counts[name] < needed:
            raise SystemExit(f"{module} ran {counts[name]} of at least {needed} cases in {name}")
    return sum(counts[name] for name in minimum)


def maven(project, modules, *args):
    subprocess.run(["mvn", "-B", "-f", str(project / "pom.xml"), "-pl", modules, *args],
                   cwd=ROOT, check=True)


def main():
    # Auth uses the TokenAttributes class from this checkout.
    maven(Path("jans-core"), "service", "-DskipTests", "install")
    with tempfile.TemporaryDirectory(prefix="auth-trace-") as work:
        fixture = Path(work).resolve() / "records.json"
        run = fixture.parent.name
        common = ("-am", "-Dsurefire.failIfNoSpecifiedTests=false", "-Dnet.bytebuddy.experimental=true")
        export = (f"-Dtrace.auth.fixture={fixture}", f"-Dsurefire.reportNameSuffix={run}")
        maven(AUTH, "trace,server", *common, *export, "-Dtest=" + ",".join([*TRACE, *JUNIT]), "test")
        trace = verify_reports(AUTH / "trace", run, TRACE)
        junit = verify_reports(AUTH / "server", run, JUNIT)
        if not fixture.is_file() or not fixture.stat().st_size:
            raise SystemExit("TraceLockVerificationTest did not export signed records")

        maven(AUTH, "server", *common, "-Ptrace-testng", f"-Dsurefire.reportNameSuffix={run}-ng",
              "-Dtest=" + ",".join(TESTNG), "test")
        testng = verify_reports(AUTH / "server", run + "-ng", TESTNG)

        # Skip OpenAPI generation to leave the tracked lock-server.yaml untouched.
        maven(LOCK, "service", *common, *export, "-Dresolve.skip=true", "-Dtest=" + ",".join(LOCK_TESTS), "test")
        lock = verify_reports(LOCK / "service", run, LOCK_TESTS)
        print(f"Auth TRACE {trace}, Auth JUnit {junit}, Auth TestNG {testng}, Lock {lock}. "
              f"Passed {trace + junit + testng + lock} tests.")


if __name__ == "__main__":
    main()

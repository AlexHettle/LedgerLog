"""Run every implemented local test group and retain evidence for this invocation."""
import fcntl
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path("/suite")
REPORTS = Path("/reports")


def redact(text):
    for secret in SECRETS:
        text = text.replace(secret, "[redacted]")
    return re.sub(r"llp_[a-f0-9-]{36}\.[\w-]+|(?i:JSESSIONID)=[^;\s]+", "[redacted]", text)


SECRETS = ["workflow-test-password", "registration-fixture-only", "synthetic-test-secret"]


def report_xml(source, saved):
    tree = ET.parse(source)
    for parent in tree.iter():
        for node in list(parent):
            if node.tag in ("properties", "system-out", "system-err"):
                parent.remove(node)
    saved.write_text(redact(ET.tostring(tree.getroot(), encoding="unicode")), encoding="utf-8")
    return list(tree.iter("testcase"))


def run_group(name, command, cwd, directory, required, xml_pattern=None):
    start = time.monotonic()
    log = directory / f"{name}.log"
    if xml_pattern:
        for stale in cwd.glob(xml_pattern):
            stale.unlink()
    with log.open("w") as output, subprocess.Popen(command, cwd=cwd, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, text=True, errors="replace") as result:
        for line in result.stdout:
            output.write(redact(line))
        result.wait()
    errors = []
    cases = []
    if xml_pattern:
        for source in sorted(cwd.glob(xml_pattern)):
            saved = directory / source.name
            cases.extend(report_xml(source, saved))
        if not cases:
            errors.append("Missing test cases")
        seen = {(c.get("classname"), c.get("name")) for c in cases}
        for cls, names in required.items():
            for case in names:
                if (cls, case) not in seen:
                    errors.append(f"Missing required test {cls}.{case}")
    else:
        case = ET.Element("testcase", name=name)
        if result.returncode:
            ET.SubElement(case, "failure", message=f"See {log.name}")
        suite = ET.Element("testsuite", name=name, tests="1", failures=str(int(bool(result.returncode))))
        suite.append(case)
        ET.ElementTree(suite).write(directory / f"{name}.xml", encoding="utf-8")
        cases.append(case)

    failed = sum(any(c.find(tag) is not None for tag in ("failure", "error")) for c in cases)
    skipped = sum(c.find("skipped") is not None for c in cases)
    if result.returncode or failed or skipped:
        errors.append(f"exit {result.returncode}, see {log.name}")
        for c in cases:
            if any(c.find(tag) is not None for tag in ("failure", "error", "skipped")):
                errors.append(f"{c.get('classname', name)}.{c.get('name')}")
    status = "FAIL" if errors else "PASS"
    line = (f"{status} {name} | executed {len(cases) - skipped}, passed {len(cases) - failed - skipped}, "
            f"failed {failed}, skipped {skipped} | {time.monotonic() - start:.1f}s")
    return not errors, " | ".join([line, *errors])


def coverage(directory, module, source, classes=None):
    xml = ET.parse(source / "jacoco.xml").getroot()
    if classes:
        selected = [c for c in xml.iter("class") if c.get("name") in classes]
        if len(selected) != len(classes):
            raise ValueError("Missing required verification class in coverage")
    else:
        selected = [xml]
    counts = [node.find("counter[@type='BRANCH']") for node in selected]
    hit = sum(int(c.get("covered")) for c in counts if c is not None)
    total = hit + sum(int(c.get("missed")) for c in counts if c is not None)
    shutil.copytree(source, directory / "coverage" / module)
    if not total:
        raise ValueError(f"Missing branch counts for {module}")
    return hit, total


def main():
    started = time.monotonic()
    REPORTS.mkdir(exist_ok=True)
    with (REPORTS / ".runner.lock").open("a") as report_lock, Path("/run/test-control/.suite.lock").open("a") as project_lock:
        try:
            for lock in (report_lock, project_lock):
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            sys.exit("Another test suite is using this project or report directory.")
        directory = Path(tempfile.mkdtemp(prefix="suite-", dir=REPORTS))
        directory.chmod(0o755)
        os.environ["LEDGERLOG_SUITE_SCOPE"] = directory.name
        backend, frontend = ROOT / "backend", ROOT / "frontend"
        for path in ("/run/test-bootstrap/bootstrap.password", "/run/test-db/spring.datasource.password",
                     "/run/test-reader/storage.secret-key"):
            value = Path(path).read_text().strip()
            if value:
                SECRETS.append(value)
        required = json.loads((ROOT / "required-tests.json").read_text())
        required["registration-postgres"]["io.ledgerlog.registration.PostgresRegistrationIT"].extend(
            required["backend"]["io.ledgerlog.registration.AdminWorkflowTest"])
        groups = [
            ("backend", ["mvn", "-o", "-B", "-ntp", "test"], backend, "target/surefire-reports/TEST-*Test.xml"),
            ("registration-postgres", ["mvn", "-o", "-B", "-ntp", "-Dtest=PostgresRegistrationIT", "test"],
             backend, "target/surefire-reports/TEST-*.PostgresRegistrationIT.xml"),
            ("registration-stack", ["mvn", "-o", "-B", "-ntp", "-Dtest=RegistrationStackIT", "test"],
             backend, "target/surefire-reports/TEST-*.RegistrationStackIT.xml"),
            ("demo-producer", ["mvn", "-o", "-B", "-ntp", "test"], ROOT / "demo", "target/surefire-reports/TEST-*Test.xml"),
            ("lifecycle", ["mvn", "-o", "-B", "-ntp", "-Dtest=ProcessRecoveryIT", "test"],
             backend, "target/surefire-reports/TEST-*.ProcessRecoveryIT.xml"),
            ("libraries", ["mvn", "-o", "-B", "-ntp", "--fail-at-end", "test"], ROOT / "libraries",
             "*/target/surefire-reports/TEST-*.xml"),
            ("typecheck", ["npm", "run", "typecheck"], frontend, None),
            ("lint", ["npm", "run", "lint"], frontend, None),
            ("frontend-tests", ["npm", "test", "--", "--reporter=junit", "--outputFile=frontend-tests.xml"], frontend, "frontend-tests.xml"),
            ("frontend-build", ["npm", "run", "build"], frontend, None),
            ("smoke", ["node", "--test", "--test-reporter=junit", "--test-reporter-destination=smoke.xml", "smoke.test.mjs"], ROOT, "smoke.xml"),
            ("browser", ["npm", "run", "browser"], frontend, "browser-results/junit.xml"),
        ]
        lines = []
        branches = {}
        actual_groups = [group[0] for group in groups]
        expected_groups = set(required) | {"typecheck", "lint", "frontend-build"}
        if set(actual_groups) != expected_groups or len(actual_groups) != len(expected_groups):
            sys.exit("Test groups disagree with the required case inventory")
        passed = True
        for name, command, cwd, xml in groups:
            line = name
            try:
                ok, line = run_group(name, command, cwd, directory, required.get(name, {}), xml)
                if name == "browser":
                    browser = frontend / "browser-results"
                    if not (browser / "html/index.html").is_file():
                        raise FileNotFoundError("Missing Playwright HTML report")
                    shutil.copytree(browser / "html", directory / "browser/html")
                    shutil.copy2(directory / "junit.xml", directory / "browser/junit.xml")
                    if (browser / "dashboard.png").is_file():
                        shutil.copy2(browser / "dashboard.png", directory / "browser/dashboard.png")
                    if not ok and not list((browser / "html/data").glob("*.zip")):
                        raise ValueError("Browser failed without a retained action trace")
                if name == "lifecycle":
                    classes = {"io/ledgerlog/registration/" + c for c in
                               ("HistoryScanner", "VerificationFinalizer", "CheckpointArchive")}
                    branches["backend"] = coverage(directory, "backend", backend / "target/site/jacoco", classes)
                if name == "libraries":
                    for module in ("crypto-core", "protocol", "producer-sdk", "archive"):
                        branches[module] = coverage(directory, module, cwd / module / "target/site/jacoco")
            except (OSError, ValueError, ET.ParseError) as error:
                ok, line = False, f"FAIL {name} | {line} | {error}"
            passed = passed and ok
            lines.append(line)
            print(line)
        for module, (hit, total) in branches.items():
            gate = module in {"crypto-core", "protocol", "backend"}
            ok = not gate or 10 * hit >= 9 * total
            passed = passed and ok
            lines.append(f"{'PASS' if ok else 'FAIL'} {module} branches | {hit}/{total} ({hit/total:.1%})"
                         + (" | target 90%" if gate else " | measured"))
            print(lines[-1])
        lines.append(f"Suite duration: {time.monotonic()-started:.1f}s")
        lines.append("Local suite: " + ("PASS" if passed else "FAIL"))
        summary = directory / "summary.txt"
        summary.write_text("\n".join(lines) + "\n", encoding="utf-8")
        print(*lines[-2:], f"Report: ../test-results/{directory.name}/summary.txt", sep="\n")
        return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())

import { execFileSync } from "node:child_process";
import { basename } from "node:path";
import { unlinkSync } from "node:fs";
import type { Reporter, TestCase, TestError, TestResult, TestStep } from "@playwright/test/reporter";

// This reporter runs before the HTML, JUnit and console reporters. Login and issuance
// put credentials in action arguments, HTTP exchanges, and DOM snapshots.
export default class SafeReports implements Reporter {
  onTestEnd(_test: TestCase, result: TestResult) {
    const scrubError = (error: TestError, step?: TestStep) => {
      const loc = error.location ?? step?.location;
      const location = loc ? basename(loc.file) + " line " + loc.line : "browser workflow";
      error.message = "Browser assertion or action failed at " + location;
      delete error.stack;
      delete error.snippet;
      delete error.value;
      delete error.cause;
    };
    const scrubStep = (step: TestStep) => {
      const source = step.location;
      step.title = source ? step.category + " at " + basename(source.file) + " line " + source.line : step.category;
      if (step.error) scrubError(step.error, step);
      step.attachments.splice(0);
      step.steps.forEach(scrubStep);
    };
    result.steps.forEach(scrubStep);
    result.errors.forEach(e => scrubError(e));
    const traces = result.attachments.filter(a => a.name === "trace" && a.path);
    result.attachments.splice(0);
    for (const attachment of traces) {
      try {
        execFileSync("python3", ["/suite/browser_trace.py", attachment.path!]);
        result.attachments.push(attachment);
      } catch {
        unlinkSync(attachment.path!);
        // The runner requires a retained trace whenever browser assertions fail.
      }
    }
  }
}

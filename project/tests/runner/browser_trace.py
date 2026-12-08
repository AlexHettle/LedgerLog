"""Reduce a Playwright trace to timed actions and source locations before publishing it."""
import json
import os
import sys
import zipfile
from pathlib import Path


def sanitize(path):
    safe = path.with_suffix(".safe.zip")
    with zipfile.ZipFile(path) as source, zipfile.ZipFile(safe, "w", zipfile.ZIP_DEFLATED) as target:
        for name in source.namelist():
            if not name.endswith(".trace"):
                continue
            lines = []
            for line in source.read(name).splitlines():
                event = json.loads(line)
                kind = event["type"]
                if kind == "context-options":
                    keys = ("version", "type", "origin", "browserName", "platform", "wallTime", "monotonicTime", "sdkLanguage", "contextId")
                elif kind == "before":
                    keys = ("type", "callId", "stepId", "parentId", "startTime", "class", "method", "pageId")
                elif kind == "after":
                    keys = ("type", "callId", "endTime")
                else:
                    continue
                clean = {k: event[k] for k in keys if k in event}
                if kind == "before":
                    clean["params"] = {}
                    clean["stack"] = [{"file": Path(s["file"]).name, "line": s["line"], "column": s["column"]}
                                      for s in event.get("stack", []) if "file" in s and "line" in s and "column" in s]
                if kind == "context-options":
                    clean["options"] = {}
                if kind == "after" and event.get("error"):
                    clean["error"] = {"name": "Error", "message": "Browser action failed. See the reported source location."}
                lines.append(json.dumps(clean))
            target.writestr(name, "\n".join(lines) + "\n")
        if not target.namelist():
            raise ValueError("Missing Playwright action trace")
    os.replace(safe, path)


if __name__ == "__main__":
    sanitize(Path(sys.argv[1]))

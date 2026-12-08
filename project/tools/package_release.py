"""Create a clean local release from the reviewed source inventory."""
import argparse
import hashlib
from pathlib import Path
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
INVENTORY = ROOT / "project" / "tools" / "release-files.txt"


def package(destination):
    if destination.exists():
        raise SystemExit(f"Destination already exists: {destination}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    entries = INVENTORY.read_text(encoding="utf-8").splitlines()
    with tempfile.TemporaryDirectory(dir=destination.parent) as temp:
        stage = Path(temp) / "release"
        checksums = []
        for name in entries:
            source = ROOT / name
            if source.resolve() != source or not source.is_file() or ROOT not in source.resolve().parents:
                raise ValueError(f"Invalid release entry: {name}")
            data = source.read_bytes()
            target = stage / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            checksums.append(f"{hashlib.sha256(data).hexdigest()}  {name}")
        (stage / "docs" / "SHA256SUMS").write_bytes(("\n".join(checksums) + "\n").encode("utf-8"))
        stage.rename(destination)
    print(f"Packaged {len(entries)} files in {destination}")


if __name__ == "__main__":
    version = ET.parse(ROOT / "project" / "pom.xml").getroot().findtext("{*}version")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("destination", nargs="?", type=Path, default=ROOT / "releases" / f"LedgerLog-{version}")
    package(parser.parse_args().destination.resolve())

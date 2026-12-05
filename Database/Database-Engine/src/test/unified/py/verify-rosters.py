import csv
import hashlib
import sys
from pathlib import Path

root, manifest, output = map(Path, sys.argv[1:])

with manifest.open(encoding="utf-8", newline="") as source, output.open("w", encoding="utf-8", newline="") as stream:
    source_rows = csv.DictReader(source)
    writer = csv.DictWriter(stream, [*source_rows.fieldnames, "matches"])
    writer.writeheader()
    for row in source_rows:
        file = root / row["path"]
        actual = hashlib.sha256(file.read_bytes().replace(b"\r\n", b"\n")).hexdigest() if file.is_file() else ""
        writer.writerow({**row, "matches": str(actual == row["normalized_sha256"]).lower()})

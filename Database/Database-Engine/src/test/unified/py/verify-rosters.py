import csv
import hashlib
import sys
from pathlib import Path, PurePosixPath


def verify(root, manifest, output):
    inventories = {}
    hashes = {}

    def digest(path):
        if path not in hashes:
            hashes[path] = hashlib.sha256((root / path).read_bytes().replace(b"\r\n", b"\n")).hexdigest()
        return hashes[path]

    with manifest.open(encoding="utf-8-sig", newline="") as source, output.open("w", encoding="utf-8", newline="") as stream:
        source_rows = csv.DictReader(source)
        writer = csv.DictWriter(stream, [*source_rows.fieldnames, "matches", "status", "current_path", "actual_normalized_sha256", "candidates"])
        writer.writeheader()
        for row in source_rows:
            path = PurePosixPath(row["path"].replace("\\", "/"))
            parts = path.parts
            if (len(parts) < 5 or parts[0] != "Database" or not parts[1].startswith("Database-")
                    or parts[2:4] != ("src", "test") or ".." in parts or path.suffix != ".java"):
                raise ValueError(f"Unexpected historical test path: {row['path']}")

            module = PurePosixPath(*parts[:4])
            if module not in inventories:
                sources = {}
                for file in (root / module).rglob("*.java"):
                    if file.is_file() and file.resolve().is_relative_to((root / module).resolve()):
                        sources.setdefault(file.name.casefold(), []).append(file.relative_to(root).as_posix())
                inventories[module] = sources

            expected = row["normalized_sha256"]
            candidates = sorted(inventories[module].get(path.name.casefold(), ()))
            current = ""
            if path.as_posix() in candidates:
                current = path.as_posix()
                status = "exact" if digest(current) == expected else "changed"
            else:
                identical = [candidate for candidate in candidates if digest(candidate) == expected]
                if len(identical) == 1:
                    current, status = identical[0], "relocated"
                elif not candidates:
                    status = "missing"
                elif not identical and len(candidates) == 1:
                    current, status = candidates[0], "relocated-changed"
                else:
                    status = "ambiguous"

            writer.writerow({**row, "matches": str(status in ("exact", "relocated")).lower(), "status": status,
                             "current_path": current, "actual_normalized_sha256": digest(current) if current else "",
                             "candidates": " | ".join(candidates)})


if __name__ == "__main__":
    verify(*map(Path, sys.argv[1:]))

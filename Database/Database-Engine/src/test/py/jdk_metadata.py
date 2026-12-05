import json
import re
import sys
from pathlib import Path


def package(path):
    artifact = json.loads(path.read_text(encoding="utf-8"))[0]["binary"]["package"]
    url, digest = artifact["link"], artifact["checksum"]
    if not url.startswith("https://github.com/adoptium/") or not re.fullmatch(r"[a-f0-9]{64}", digest):
        raise ValueError("Unexpected Adoptium package metadata")
    return url, digest


if __name__ == "__main__":
    print(*package(Path(sys.argv[1])))

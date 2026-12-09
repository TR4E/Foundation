import json
import os
import re
import shutil
import socket
import subprocess
import sys
from contextlib import ExitStack


IMAGES = ("postgres@sha256:266d3c257594e195b309ae9d1805e54c788f1d7b375f56bf6c367aac6c917e7b",
          "redis@sha256:8da19c7399dca900c6822a1cf30f9d2285585e2c4b457ff4095b0f4500054d3f")


def docker(args, environment, timeout=15):
    executable = environment.get("FOUNDATION_REAL_DOCKER") or shutil.which("docker") or "docker"
    try:
        return subprocess.run([executable, *map(str, args)], env=environment, timeout=timeout, capture_output=True, text=True,
                              encoding="utf-8", errors="replace")
    except subprocess.TimeoutExpired:
        raise RuntimeError(f"Docker {args[0]} exceeded its time budget") from None


def verify_owned(environment):
    owner = environment.get("FOUNDATION_RUN_OWNER", "")
    if not owner:
        raise RuntimeError("Missing test backend ownership marker")
    targets = {}
    for kind, env_name, internal in (("PG", "POSTGRES", 5432), ("REDIS", "REDIS", 6379)):
        ident = environment.get(f"FOUNDATION_RUN_{kind}_ID", "")
        scope = f"FOUNDATION_TEST_{env_name}_"
        name, host_port = environment.get(scope + "CONTAINER"), environment.get(scope + "PORT")
        if not re.fullmatch(r"[a-f0-9]{64}", ident) or not name or not host_port:
            raise RuntimeError("Missing exact test backend identity")
        proc = docker(("inspect", "--type", "container", ident), environment)
        if proc.returncode:
            raise RuntimeError("Could not verify a test backend")
        item, = json.loads(proc.stdout)
        if (item["Id"] != ident or item["Name"] != "/" + name or
                (item["Config"].get("Labels") or {}).get("foundation.database.campaign") != owner or
                item["HostConfig"]["PortBindings"].get(f"{internal}/tcp") != [{"HostIp": "127.0.0.1", "HostPort": host_port}]):
            raise RuntimeError("Test backend ownership or loopback binding did not match")
        cpus, memory_mib = (environment.get(key) for key in ("FOUNDATION_RUN_BACKEND_CPUS", "FOUNDATION_RUN_BACKEND_MEMORY_MIB"))
        if cpus is not None or memory_mib is not None:
            limits = item["HostConfig"]
            if not (cpus and memory_mib and limits.get("NanoCpus") == int(cpus) * 10**9
                    and limits.get("Memory") == limits.get("MemorySwap") == int(memory_mib) * 1024**2
                    and limits.get("PidsLimit") == 256):
                raise RuntimeError("Test backend resource limits did not match")
        targets[kind] = ident
    return targets


if __name__ == "__main__":
    if sys.argv[1:] == ["images"]:
        print(*IMAGES)
        sys.exit(0)
    if sys.argv[1:] == ["allocate-ports"]:
        with ExitStack() as stack:
            sockets = [stack.enter_context(socket.socket()) for _ in range(2)]
            for listener in sockets:
                listener.bind(("127.0.0.1", 0))
            print(*(listener.getsockname()[1] for listener in sockets))
        sys.exit(0)
    environment = os.environ.copy()
    if len(sys.argv) == 6 and sys.argv[1:-1] == ["kill", "--signal", "KILL", "--"]:
        fault, target = ("kill", "--signal", "KILL"), sys.argv[-1]
    elif len(sys.argv) == 4 and sys.argv[1:3] == ["start", "--"]:
        fault, target = ("start",), sys.argv[-1]
    else:
        fault, target = None, None
    if fault is not None:
        targets = verify_owned(environment)
        if target != environment["FOUNDATION_TEST_POSTGRES_CONTAINER"]:
            raise SystemExit("PostgreSQL restart verification only accepts its owned PostgreSQL backend")
        result = docker((*fault, "--", targets["PG"]), environment, 22)
        if result.returncode:
            raise SystemExit(f"Owned PostgreSQL {fault[0]} failed")
        verify_owned(environment)
        sys.exit(0)
    if sys.argv[1:] == ["verify"]:
        verify_owned(environment)
        sys.exit(0)
    if sys.argv[1:] != ["guard-self-check"]:
        raise SystemExit(2)
    verify_owned(environment)
    environment["FOUNDATION_TEST_POSTGRES_CONTAINER"] = "not-a-campaign-container"
    try:
        verify_owned(environment)
    except RuntimeError:
        print("Ownership guard denied an unrelated backend identity.")
    else:
        raise SystemExit("Ownership guard did not deny the unrelated backend")

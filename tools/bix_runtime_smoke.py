#!/usr/bin/env python3
"""Host-only post-APK check. Needs Linux PRoot and, on x86_64, qemu-aarch64.
Runs the actual staged bridge under a fresh test root. Never supply a user's real home.
"""
import argparse
import contextlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import selectors
import shutil
import signal
import subprocess
import zipfile
from fetch_bix_runtime import LOCK, verify


def apk_checks(apk):
    with zipfile.ZipFile(apk) as z:
        lock = json.loads(LOCK.read_text())
        assert json.loads(z.read("assets/bix-runtime/runtime.json")) == lock
        for p in lock["inputs"]:
            key = "assets/bix-runtime/" + p["target"]
            assert z.getinfo(key).compress_type == zipfile.ZIP_STORED
            with z.open(key) as stream:
                verify(stream, p)
        for abi in ("arm64-v8a", "x86_64"):
            for lib in ("libproot.so", "libloader.so"):
                assert z.getinfo(f"lib/{abi}/{lib}").file_size > 0
        sources = json.loads(z.read("assets/bix-runtime/ubuntu-sources.json"))
        return {"assets": len(lock["inputs"]), "asset_bytes": sum(p["bytes"] for p in lock["inputs"]),
                "ubuntu_source_entries": {k: len(v) for k, v in sources.items()}}


def probe(port, token, endpoint, expected=200, data=None):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
    try:
        conn.request("GET" if data is None else "POST", "/v1/" + endpoint,
                     body=None if data is None else json.dumps(data),
                     headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        res = conn.getresponse()
        assert res.status == expected, (endpoint, res.status)
        return json.loads(res.read()) if expected == 200 else {}
    finally:
        conn.close()


def smoke(apk, arch, proot, qemu, direct):
    root = Path("app/build/bix-smoke", arch).resolve(strict=True)
    bridge = "cli-bridge.js"
    with zipfile.ZipFile(apk) as z:
        assert (root / "root/.bothive-cli" / bridge).read_bytes() == z.read("assets/cli/" + bridge)
        for lib in ("bothive-http.js", "bothive-hive-mcp.js", "bothive-computer-mcp.js"):
            assert (root / "root/.bothive-cli" / lib).read_bytes() == z.read("assets/cli/" + lib)
    assert not any((root / "root").glob(".config/*"))
    token = secrets.token_hex(32)
    env = dict(HOME="/root", USER="root", LANG="C.UTF-8", TMPDIR="/tmp",
               PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
               BRIDGE_PORT="0", BRIDGE_TOKEN=token, BRIDGE_MAX_AGENTS="4", BOTHIVE_NET_PENDING="1",
               npm_config_offline="true", npm_config_update_notifier="false")
    if os.getenv("LD_LIBRARY_PATH"):
        env["LD_LIBRARY_PATH"] = os.environ["LD_LIBRARY_PATH"]
    cmd = [proot, "-0", "-r", str(root), "-w", "/workspace", "-b", "/dev", "-b", "/proc"]
    if arch == "arm64":
        cmd += ["-q", qemu]
    cmd += ["/bin/sh", "-lc"]
    check = """
set -e
test -s /etc/ssl/certs/ca-certificates.crt
test -x /usr/bin/apt-get
test -x /bin/bash
test -x /usr/bin/gzip
test -x /usr/bin/tar
command -v node
node --version
npm --version
npx --version
apt --version
node --check /root/.bothive-cli/bothive-http.js
node --check /root/.bothive-cli/bothive-computer-mcp.js
node --check /root/.bothive-cli/bothive-hive-mcp.js
"""
    if direct:
        # For build containers that forbid ptrace. Use the actual packed loader and libraries, not
        # an installed host Node. This tests the payload and JS, not Android, PRoot or its bindings.
        home = root / "root"
        bins = root / "opt/node"
        env.update(HOME=str(home), TMPDIR=str(root / "tmp"), PATH=str(bins / "bin"), USER="bix-smoke")
        env.pop("LD_LIBRARY_PATH", None)
        triple = "aarch64-linux-gnu" if arch == "arm64" else "x86_64-linux-gnu"
        loader = "ld-linux-aarch64.so.1" if arch == "arm64" else "ld-linux-x86-64.so.2"
        libs = root / "usr/lib" / triple
        required = [str(libs / loader), "--library-path", str(libs)]
        if arch == "arm64":
            required = [qemu, "-L", str(root), *required]
        node = [*required, str(bins / "bin/node")]

        def output(command):
            return subprocess.check_output(command, cwd=root / "workspace", env=env, timeout=90, text=True).strip()

        dyn = output([*required, "--list", str(bins / "bin/node")])
        for lib in dyn.splitlines():
            if "=>" in lib and "ld-linux" not in lib:
                assert str(libs) in lib, lib
        out = [output(node + ["--version"])]
        for tool in ("npm", "npx"):
            out.append(output(node + [str(bins / "bin" / tool), "--version"]))
        out.append(output([*required, str(root / "usr/bin/apt"), "--version"]))
        assert out[0] == "v24.24.0" and out[1] == out[2]
        for script in ("bothive-http.js", "bothive-computer-mcp.js", "bothive-hive-mcp.js"):
            output(node + ["--check", str(home / ".bothive-cli" / script)])
        launch = node + [str(home / ".bothive-cli/cli-bridge.js")]
        runtime = "Ubuntu glibc direct (no ptrace, not PRoot)"
    else:
        out = subprocess.check_output(cmd + [check], env=env, timeout=125, text=True).strip().splitlines()
        assert "/opt/node/bin/node" in out and "v24.24.0" in out, out
        launch = cmd + ["exec /opt/node/bin/node /root/.bothive-cli/cli-bridge.js"]
        runtime = "Linux PRoot"
    p = subprocess.Popen(launch, cwd=root / "workspace",
                         stdout=subprocess.PIPE, env=env, start_new_session=True)
    try:
        with selectors.DefaultSelector() as wait:
            wait.register(p.stdout, selectors.EVENT_READ)
            assert wait.select(75), "No bridge readiness line"
            ready = p.stdout.readline().decode().strip()
        port = int(re.fullmatch("BRIDGE_READY ([0-9]+)", ready)[1])
        probe(port, "wrong", "health", 401)
        h = probe(port, token, "health")
        assert h["ok"] and h["port"] == port and h["node"] == "v24.24.0"
        assert h["arch"] == {"arm64": "aarch64", "amd64": "x86_64"}[arch]
        probe(port, token, "netcheck?probe=0", 400)
        invalid = "http://127.0.0.1:7890/subscription?demo=legacy"
        assert probe(port, token, "net", data={"global": {"url": invalid}})["ok"]
        blocked = probe(port, token, "netcheck?probe=0")
        assert blocked["proxyConfigured"] and not blocked["proxyReachable"]
        assert "demo=legacy" not in json.dumps(blocked)
        assert not blocked["exitIp"] and probe(port, token, "health")["port"] == port
        assert probe(port, token, "net", data={"global": {"url": ""}})["ok"]
        for endpoint in ("bix/inventory", "bix/check"):
            state = probe(port, token, endpoint)
            assert state["platform"] == "linux" and state["node"] == h["node"]
            assert sorted(t["id"] for t in state["tools"]) == ["antigravity", "claude", "codex"]
            assert not any(t["present"] or t["loggedIn"] or t["runnable"] for t in state["tools"])
        return {"bridge_version": h["version"], "arch": h["arch"], "checks": out,
                "auth_401": True, "authenticated_health": True, "inventory_and_checks": True,
                "startup_gate_and_offline_invalid_proxy": True,
                "model_cli_installed": False, "host": runtime + (" + QEMU" if arch == "arm64" else "")}
    finally:
        with contextlib.suppress(ProcessLookupError):
            os.killpg(p.pid, signal.SIGTERM)
        try:
            p.wait(4)
        except subprocess.TimeoutExpired:
            with contextlib.suppress(ProcessLookupError):
                os.killpg(p.pid, signal.SIGKILL)
            p.wait()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk")
    parser.add_argument("--direct", action="store_true", help="Test using guest glibc directly if PRoot is unavailable")
    parser.add_argument("--arch", choices=["arm64", "amd64", "both"], default="both")
    parser.add_argument("--proot", default=shutil.which("proot"))
    parser.add_argument("--qemu", default=shutil.which("qemu-aarch64") or shutil.which("qemu-aarch64-static"))
    args = parser.parse_args()
    if not __debug__:
        raise SystemExit("Assertions must be enabled")
    report = apk_checks(args.apk)
    for arch in (["amd64", "arm64"] if args.arch == "both" else [args.arch]):
        report[arch] = smoke(args.apk, arch, args.proot, args.qemu, args.direct)
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()

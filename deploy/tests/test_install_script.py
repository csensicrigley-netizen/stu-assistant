"""Tests for deploy/install.sh hygiene, syntax, and mountpoint-safe swap_dir behavior."""
from __future__ import annotations

import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

REPO_ROOT = Path(__file__).resolve().parents[2]
INSTALL_SH = REPO_ROOT / "deploy" / "install.sh"
SHA256SUMS = REPO_ROOT / "backend" / "wheels" / "SHA256SUMS"


def _find_working_bash() -> str | None:
    candidates: list[str] = []
    if os.name == "nt":
        for path in (
            r"C:\Program Files\Git\bin\bash.exe",
            r"C:\Program Files\Git\usr\bin\bash.exe",
        ):
            if Path(path).is_file():
                candidates.append(path)
    which_bash = shutil.which("bash")
    if which_bash and which_bash not in candidates:
        candidates.append(which_bash)

    for candidate in candidates:
        try:
            probe = subprocess.run(
                [candidate, "-c", "printf ok"],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=10,
                check=False,
            )
            if probe.returncode == 0 and probe.stdout == "ok":
                return candidate
        except OSError:
            continue
    return None


def _extract_swap_dir(script_text: str) -> str:
    match = re.search(r"^swap_dir\(\)\s*\{.*?^\}", script_text, flags=re.MULTILINE | re.DOTALL)
    if not match:
        raise AssertionError("Could not locate swap_dir() definition in deploy/install.sh")
    return match.group(0)


class InstallScriptTest(unittest.TestCase):
    def test_lf_only_no_bom_and_wheel_matches_sha256sums(self):
        raw = INSTALL_SH.read_bytes()
        self.assertFalse(raw.startswith(b"\xef\xbb\xbf"), "deploy/install.sh must not have UTF-8 BOM")
        self.assertNotIn(b"\r", raw, "deploy/install.sh must use pure LF line endings")

        text = raw.decode("utf-8")
        self.assertTrue(text.startswith("#!/usr/bin/env bash\n"))
        self.assertIn('mountpoint -q "$dst"', text)
        self.assertIn("rsync -rltc --delete --omit-dir-times", text)
        self.assertNotIn('chown -R root:root "$APP"\n', text)

        wheel_match = re.search(r'^WHEEL="([^"]+)"$', text, flags=re.MULTILINE)
        self.assertIsNotNone(wheel_match, "WHEEL variable missing in deploy/install.sh")
        wheel_name = wheel_match.group(1)

        sums_lines = [line.strip() for line in SHA256SUMS.read_text(encoding="utf-8").splitlines() if line.strip()]
        recorded_wheels = [line.split()[-1] for line in sums_lines]
        self.assertIn(wheel_name, recorded_wheels)
        self.assertTrue((REPO_ROOT / "backend" / "wheels" / wheel_name).is_file())

    def test_bash_syntax_and_swap_dir_behavior(self):
        bash = _find_working_bash()
        if bash is None:
            self.skipTest("No working bash binary available in this environment")

        syntax = subprocess.run(
            [bash, "-n", INSTALL_SH.as_posix()],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        self.assertEqual(syntax.returncode, 0, f"bash -n failed: {syntax.stderr}")

        swap_fn = _extract_swap_dir(INSTALL_SH.read_text(encoding="utf-8"))

        # 1. Normal directory: atomic mv swap, stale files removed, chown -R root:root
        self._run_swap_scenario(bash, swap_fn, is_mountpoint=False, force_no_rsync=False)

        # 2. Mountpoint (2775 setgid + group-writable), find+cp fallback (rsync disabled)
        self._run_swap_scenario(bash, swap_fn, is_mountpoint=True, mode="2775", force_no_rsync=True)

        # 3. Mountpoint (0755 read-only group), find+cp fallback (no g+w / g+s)
        self._run_swap_scenario(bash, swap_fn, is_mountpoint=True, mode="755", force_no_rsync=True)

        # 4. Mountpoint with real rsync if available in this bash environment
        has_rsync = subprocess.run(
            [bash, "-c", "command -v rsync >/dev/null 2>&1"],
            capture_output=True,
            timeout=10,
            check=False,
        ).returncode == 0
        if has_rsync:
            self._run_swap_scenario(bash, swap_fn, is_mountpoint=True, mode="2775", force_no_rsync=False)

    def _run_swap_scenario(
        self,
        bash: str,
        swap_fn: str,
        *,
        is_mountpoint: bool,
        mode: str = "2775",
        force_no_rsync: bool = False,
    ) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fakebin = root / "fakebin"
            fakebin.mkdir()
            src = root / "app.new"
            dst = root / "app"
            (src / "push").mkdir(parents=True)
            (src / "main.py").write_text("new-main\n", encoding="utf-8", newline="\n")
            (src / "push" / "sender.py").write_text("new-sender\n", encoding="utf-8", newline="\n")
            (src / ".env.sample").write_text("sample=1\n", encoding="utf-8", newline="\n")

            (dst / "lost+found").mkdir(parents=True)
            (dst / "lost+found" / "sentinel").write_text("ext4-keep\n", encoding="utf-8", newline="\n")
            (dst / "__pycache__").mkdir()
            (dst / "__pycache__" / "stale.cpython-312.pyc").write_bytes(b"pyc")
            (dst / "mystu_parser.py").write_text("stale-parser\n", encoding="utf-8", newline="\n")
            (dst / ".stale-dot").write_text("stale\n", encoding="utf-8", newline="\n")
            (dst / "main.py").write_text("old-main\n", encoding="utf-8", newline="\n")

            dst_inode_before = os.stat(dst).st_ino
            log_file = root / "ops.log"

            def write_shim(name: str, body: str) -> None:
                shim = fakebin / name
                shim.write_text("#!/usr/bin/env bash\n" + body, encoding="utf-8", newline="\n")
                shim.chmod(0o755)

            write_shim("mountpoint", f"exit {0 if is_mountpoint else 1}\n")
            write_shim(
                "stat",
                f'if [[ "$1" == "-c" && "$2" == "%u:%g" ]]; then echo "1001:999"; exit 0; fi\n'
                f'if [[ "$1" == "-c" && "$2" == "%a" ]]; then echo "{mode}"; exit 0; fi\n'
                f'echo "unexpected stat args: $*" >&2; exit 2\n',
            )
            write_shim("chown", 'printf "chown %s\\n" "$*" >> "$OPS_LOG"\n')
            write_shim("chmod", 'printf "chmod %s\\n" "$*" >> "$OPS_LOG"\n')

            hide_rsync = (
                'command() { if [[ "$1" == "-v" && "$2" == "rsync" ]]; then return 1; fi; builtin command "$@"; }\n'
                if force_no_rsync
                else ""
            )

            harness = (
                "set -euo pipefail\n"
                'export PATH="$PWD/fakebin:$PATH"\n'
                'export OPS_LOG="$PWD/ops.log"\n'
                + hide_rsync
                + swap_fn
                + '\nswap_dir "./app.new" "./app"\n'
            )

            res = subprocess.run(
                [bash, "-c", harness],
                cwd=root,
                capture_output=True,
                text=True,
                timeout=30,
                check=False,
            )
            self.assertEqual(
                res.returncode,
                0,
                f"swap_dir failed (mountpoint={is_mountpoint}, mode={mode}, no_rsync={force_no_rsync}): "
                f"stdout={res.stdout!r} stderr={res.stderr!r}",
            )

            # Common post-conditions
            self.assertFalse(src.exists(), "staged app.new must be removed after swap")
            self.assertFalse((root / "app.old").exists(), "app.old must be removed after swap")
            self.assertEqual((dst / "main.py").read_text(encoding="utf-8"), "new-main\n")
            self.assertEqual((dst / "push" / "sender.py").read_text(encoding="utf-8"), "new-sender\n")
            self.assertEqual((dst / ".env.sample").read_text(encoding="utf-8"), "sample=1\n")
            self.assertFalse((dst / "mystu_parser.py").exists(), "stale mystu_parser.py must be removed")
            self.assertFalse((dst / "__pycache__").exists(), "stale __pycache__ must be removed")
            self.assertFalse((dst / ".stale-dot").exists(), "stale dotfile must be removed")

            ops = log_file.read_text(encoding="utf-8").splitlines() if log_file.exists() else []

            if is_mountpoint:
                # Mountpoint directory itself must never be replaced/moved
                self.assertEqual(os.stat(dst).st_ino, dst_inode_before, "mountpoint directory inode changed!")
                self.assertEqual(
                    (dst / "lost+found" / "sentinel").read_text(encoding="utf-8"),
                    "ext4-keep\n",
                    "ext4 lost+found must be preserved untouched",
                )
                self.assertFalse(
                    any("root:root" in line for line in ops),
                    f"mountpoint swap must never chown to root:root: {ops}",
                )
                self.assertFalse(
                    any("lost+found" in line for line in ops),
                    f"mountpoint swap must never chown/chmod lost+found: {ops}",
                )
                chown_dst_idx = ops.index("chown 1001:999 ./app")
                chmod_dst_idx = ops.index(f"chmod {mode} ./app")
                self.assertLess(
                    chown_dst_idx,
                    chmod_dst_idx,
                    f"chown on mountpoint must precede chmod to avoid clearing setgid: {ops}",
                )
                self.assertTrue(
                    any(line.startswith("chown -R 1001:999 -- ") for line in ops),
                    f"synced entries must inherit mountpoint owner: {ops}",
                )
                if mode == "2775":
                    self.assertTrue(
                        any(line.startswith("chmod -R g+w -- ") for line in ops),
                        f"group-writable mountpoint must preserve g+w on synced entries: {ops}",
                    )
                    self.assertTrue(
                        any(line.startswith("chmod g+s -- ") and "./app/push" in line for line in ops),
                        f"setgid mountpoint must preserve g+s on synced subdirs: {ops}",
                    )
                else:
                    self.assertFalse(
                        any("g+w" in line or "g+s" in line for line in ops),
                        f"non-group-writable 0755 mountpoint must not add g+w/g+s: {ops}",
                    )
            else:
                self.assertIn("chown -R root:root ./app", ops)
                self.assertIn("chmod -R a+rX ./app", ops)


if __name__ == "__main__":
    unittest.main()

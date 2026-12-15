"""Tests for scripts/install-exit-vps.sh and docs sync."""

import base64
import json
import os
import re
import subprocess
import tempfile
import unittest
import urllib.parse
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "scripts" / "install-exit-vps.sh"
ONE_LINER = "https://raw.githubusercontent.com/LeonidYasin/TunXBox/master/scripts/install-exit-vps.sh"


class InstallExitVpsTests(unittest.TestCase):
    def test_bash_syntax(self) -> None:
        res = subprocess.run(["bash", "-n", str(SCRIPT)], capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)

    def test_dry_run_install_show_rotate_uninstall(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            cfg_dir = Path(td) / "exit-vps"

            res = subprocess.run(
                [
                    "bash",
                    str(SCRIPT),
                    "--dry-run",
                    "--host",
                    "203.0.113.10",
                    "--port",
                    "9443",
                    "--config-dir",
                    str(cfg_dir),
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res.returncode, 0, res.stderr + res.stdout)

            cfg_file = cfg_dir / "config.json"
            self.assertTrue(cfg_file.exists())
            cfg = json.loads(cfg_file.read_text(encoding="utf-8"))
            self.assertEqual(len(cfg["inbounds"]), 1)
            inb = cfg["inbounds"][0]
            self.assertEqual(inb["type"], "shadowsocks")
            self.assertEqual(inb["method"], "2022-blake3-aes-128-gcm")
            self.assertEqual(inb["listen"], "::")
            self.assertEqual(inb["listen_port"], 9443)
            raw_key = base64.b64decode(inb["password"])
            self.assertEqual(len(raw_key), 16)

            m = re.search(r"ss://([^\s]+)", res.stdout)
            self.assertIsNotNone(m, res.stdout)
            uri = m.group(1)
            self.assertTrue(uri.endswith("@203.0.113.10:9443#TunXBox-Exit-VPS"), uri)
            creds = uri.split("@", 1)[0]
            method, enc_pw = creds.split(":", 1)
            self.assertEqual(method, "2022-blake3-aes-128-gcm")
            self.assertEqual(urllib.parse.unquote(enc_pw), inb["password"])

            # --show preserves the same password and URI
            res_show = subprocess.run(
                ["bash", str(SCRIPT), "--dry-run", "--show", "--config-dir", str(cfg_dir)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res_show.returncode, 0, res_show.stderr)
            self.assertIn(f"ss://{uri}", res_show.stdout)

            # --rotate generates a new 16-byte key while preserving port 9443
            res_rot = subprocess.run(
                ["bash", str(SCRIPT), "--dry-run", "--rotate", "--config-dir", str(cfg_dir)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res_rot.returncode, 0, res_rot.stderr)
            cfg2 = json.loads(cfg_file.read_text(encoding="utf-8"))
            self.assertEqual(cfg2["inbounds"][0]["listen_port"], 9443)
            self.assertNotEqual(cfg2["inbounds"][0]["password"], inb["password"])
            self.assertEqual(len(base64.b64decode(cfg2["inbounds"][0]["password"])), 16)

            # --uninstall removes temporary config directory
            res_un = subprocess.run(
                ["bash", str(SCRIPT), "--dry-run", "--uninstall", "--config-dir", str(cfg_dir)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res_un.returncode, 0, res_un.stderr)
            self.assertFalse(cfg_dir.exists())

    def test_invalid_port_rejected(self) -> None:
        res = subprocess.run(
            ["bash", str(SCRIPT), "--dry-run", "--port", "99999"],
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(res.returncode, 0)

    def test_auto_picks_free_port_when_busy(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            cfg_dir = Path(td) / "exit-vps"
            res = subprocess.run(
                [
                    "bash",
                    str(SCRIPT),
                    "--dry-run",
                    "--host",
                    "203.0.113.10",
                    "--port",
                    "8443",
                    "--busy-ports",
                    "8443,8444",
                    "--config-dir",
                    str(cfg_dir),
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
            cfg = json.loads((cfg_dir / "config.json").read_text(encoding="utf-8"))
            self.assertEqual(cfg["inbounds"][0]["listen_port"], 8445)
            self.assertIn("@203.0.113.10:8445#TunXBox-Exit-VPS", res.stdout)

    def test_strict_port_fails_when_busy(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            res = subprocess.run(
                [
                    "bash",
                    str(SCRIPT),
                    "--dry-run",
                    "--port",
                    "8443",
                    "--strict-port",
                    "--busy-ports",
                    "8443",
                    "--config-dir",
                    str(Path(td) / "exit-vps"),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res.returncode, 0)
            self.assertIn("8443", res.stderr)

    def test_ipv6_host_brackets_in_uri(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            cfg_dir = Path(td) / "exit-vps"
            res = subprocess.run(
                [
                    "bash",
                    str(SCRIPT),
                    "--dry-run",
                    "--host",
                    "2001:db8::1",
                    "--config-dir",
                    str(cfg_dir),
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
            self.assertIn("@[2001:db8::1]:8443#TunXBox-Exit-VPS", res.stdout)

    def test_docs_and_guides_reference_installer_url(self) -> None:
        required = [ROOT / "docs" / "global-exit-vps.md"]
        in_app = [
            ROOT / "app" / "src" / "main" / "res" / "values" / "ru_protection.xml",
            ROOT / "app" / "src" / "main" / "res" / "values-ru" / "ru_protection.xml",
            ROOT / "app" / "src" / "main" / "res" / "values-zh-rCN" / "ru_protection.xml",
            ROOT / "desktop" / "src" / "main" / "kotlin" / "io" / "nekohasekai" / "sagernet" / "desktop" / "DesktopWebServer.kt",
        ]
        targets = required + [p for p in in_app if p.exists()]
        for p in targets:
            self.assertIn(ONE_LINER, p.read_text(encoding="utf-8"), str(p))


if __name__ == "__main__":
    unittest.main()

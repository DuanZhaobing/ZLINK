"""Offline checks for the Mac-only helper. No signing identities or phones are used."""
import plistlib
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from ios import install_device as helper


class InstallTests(unittest.TestCase):
    inputs = ("TEAM000001", "00000000-0000000000000000", "test.example.zlink")

    def test_check_is_default(self):
        with patch.object(helper, "check") as check, patch.object(helper, "install") as install, \
                patch.object(helper.sys, "argv", ["install_device.py"]):
            helper.main()
            check.assert_called_once_with()
            install.assert_not_called()

    def test_reject_invalid_inputs(self):
        with patch.object(subprocess, "run") as command:
            for i, bad in enumerate(["abc", "any", "dev.*"]):
                values = list(self.inputs)
                values[i] = bad
                with self.assertRaises(ValueError):
                    helper.install(*values)
            command.assert_not_called()

    def test_signature_failure_stops_before_install(self):
        with patch.object(subprocess, "run", side_effect=[None, subprocess.CalledProcessError(1, ["codesign"])]) as run:
            with self.assertRaises(subprocess.CalledProcessError):
                helper.install(*self.inputs)
            self.assertEqual(run.call_count, 2)

    def test_only_install_matching_build(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(helper, "APP", Path(folder)), \
                patch.object(subprocess, "run") as run, patch.object(subprocess, "check_output") as signing:
            for team, platform, bundle in [("OTHER", "iPhoneOS", self.inputs[2]),
                                           (self.inputs[0], "iPhoneSimulator", self.inputs[2]),
                                           (self.inputs[0], "iPhoneOS", "test.wrong.app"),
                                           (self.inputs[0], "iPhoneOS", self.inputs[2])]:
                run.reset_mock()
                signing.return_value = "TeamIdentifier=" + team + "\n"
                (helper.APP / "Info.plist").write_bytes(plistlib.dumps({
                    "CFBundleIdentifier": bundle, "CFBundleSupportedPlatforms": [platform]}))
                if (team, platform, bundle) != (self.inputs[0], "iPhoneOS", self.inputs[2]):
                    with self.assertRaises(RuntimeError):
                        helper.install(*self.inputs)
                    self.assertEqual(run.call_count, 2)
                else:
                    helper.install(*self.inputs)
                    self.assertEqual(run.call_count, 3)
                    self.assertIn("platform=iOS,id=" + self.inputs[1], run.call_args_list[0][0][0])
                    self.assertEqual(run.call_args[0][0][-3:], ["--device", self.inputs[1], folder])

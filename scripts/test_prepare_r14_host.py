"""Offline checks for the optional Debug adb helper."""
import gzip
import subprocess
import unittest

from prepare_r14_host import BACKUP, CAP, FLAG, VERIFIED, Host, validate_kernel


class TestHost(Host):
    def __init__(self, value):
        self.value = value
        self.limit = "null"
        self.saved = None
        self.verified = None
        self.writes = []
        self.files_ready = False

    def shell(self, command, data=b""):
        if command == f"settings get global {FLAG}":
            return self.value.encode()
        if command == f"device_config get {CAP}":
            return self.limit.encode()
        if command == "dumpsys activity settings":
            return f"  max_phantom_processes={self.limit}\n".encode()
        if command == "settings get global boot_count":
            return b"45\n"
        self.writes.append(command)
        if command == f"device_config put {CAP} 160":
            self.limit = "160"
            return b""
        if command == f"device_config delete {CAP}":
            self.limit = "null"
            return b""
        if command == f"settings delete global {FLAG}":
            self.value = "null"
        elif command.startswith(f"settings put global {FLAG} "):
            self.value = command.split()[-1]
        else:
            raise AssertionError(command)
        return b""

    def private(self, command, data=b""):
        if command == "mkdir -p files":
            self.files_ready = True
            return b""
        if command.startswith("if test -f "):
            return self.saved or b"absent"
        if command == f"rm -f {VERIFIED}":
            self.verified = None
            return b""
        if command == f"rm -f {BACKUP}":
            self.saved = None
            return b""
        raise AssertionError(command)

    def write(self, path, data):
        if path == VERIFIED:
            self.verified = data
            return
        if not self.files_ready or path != BACKUP:
            raise AssertionError(path)
        self.saved = data


class PrepareHostTest(unittest.TestCase):
    def test_limit_preserves_monitor_and_external_values(self):
        host = TestHost("true")
        host.change_monitor(False, raise_limit=True)
        self.assertEqual(host.saved, b"cap-null")
        self.assertEqual(host.limit, "160")
        self.assertEqual(host.verified, b"45:160")
        host.verified = None
        host.change_monitor(False, raise_limit=True)
        self.assertEqual(host.verified, b"45:160")
        self.assertEqual(len(host.writes), 1)
        host.limit = "128"
        with self.assertRaises(ValueError):
            host.change_monitor(True)
        self.assertEqual(host.limit, "128")
        self.assertIsNone(host.verified)
        host.limit = "160"
        host.change_monitor(True)
        self.assertEqual(host.limit, "null")
        self.assertIsNone(host.verified)
        self.assertIsNone(host.saved)
        self.assertEqual(host.value, "true")
        host.limit = "500"
        with self.assertRaises(ValueError):
            host.change_monitor(False, raise_limit=True)
        self.assertEqual(host.limit, "500")

    def test_refused_write_and_stale_backup(self):
        class Refused(TestHost):
            def shell(self, command, data=b""):
                if command.startswith("settings put"):
                    raise subprocess.CalledProcessError(1, command)
                return super().shell(command, data)

        host = Refused("null")
        with self.assertRaisesRegex(ValueError, "verified unchanged"):
            host.change_monitor(False)
        self.assertIsNone(host.saved)
        host.saved = b"null"
        host.change_monitor(True)
        self.assertIsNone(host.saved)
        self.assertEqual(host.value, "null")

    def test_restores_only_original_value(self):
        for value in ("true", "1", "null"):
            host = TestHost(value)
            host.change_monitor(False)
            host.change_monitor(False)
            self.assertEqual(host.value, "false")
            self.assertEqual(host.saved, value.encode())
            host.change_monitor(True)
            self.assertEqual(host.value, value)
            self.assertIsNone(host.saved)
            self.assertEqual(len(host.writes), 2)

    def test_leaves_existing_override_alone(self):
        host = TestHost("false")
        host.change_monitor(False)
        host.change_monitor(True)
        self.assertFalse(host.writes)

    def test_does_not_replace_a_new_user_choice(self):
        host = TestHost("null")
        host.change_monitor(False)
        host.value = "true"
        with self.assertRaises(ValueError):
            host.change_monitor(True)
        self.assertEqual(host.value, "true")
        self.assertEqual(len(host.writes), 1)

    def test_kernel_metadata(self):
        stamp = b"6.6.66-android15\n#1 SMP PREEMPT\n"
        config = gzip.compress(b"# Linux\nCONFIG_ARM64=y\n")
        validate_kernel(stamp, b"33", config)
        for invalid in ((b"old", b"33", config), (stamp, b"0", config),
                        (stamp, b"33", b"Permission denied"),
                        (stamp, b"33", gzip.compress(b"CONFIG_X86=y\n")),
                        (stamp, b"33", gzip.compress(b"\nCONFIG_ARM64=y\n" + b"x" * 4194304))):
            with self.assertRaises(ValueError):
                validate_kernel(*invalid)


if __name__ == "__main__":
    unittest.main()

"""Offline checks for the optional Debug adb helper."""
import gzip
import unittest

from prepare_r14_host import BACKUP, FLAG, Host, validate_kernel


class TestHost(Host):
    def __init__(self, value):
        self.value = value
        self.saved = None
        self.writes = []
        self.files_ready = False

    def shell(self, command, data=b""):
        if command == f"settings get global {FLAG}":
            return self.value.encode()
        self.writes.append(command)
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
        if command == f"rm -f {BACKUP}":
            self.saved = None
            return b""
        raise AssertionError(command)

    def write(self, path, data):
        if not self.files_ready or path != BACKUP:
            raise AssertionError(path)
        self.saved = data


class PrepareHostTest(unittest.TestCase):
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

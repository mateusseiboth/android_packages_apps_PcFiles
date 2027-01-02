"""R8 shrinks the app: what is only reached by name (JSch loads its ciphers, key exchanges, signatures and logins
with Class.forName) has to be kept, or every SFTP connection fails."""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FLAGS = ROOT / "proguard.flags"


class ShrinkerTest(unittest.TestCase):
    def test_app_uses_the_flags_file(self):
        blueprint = (ROOT / "Android.bp").read_text()
        optimize = re.search(r"optimize:\s*\{(.*?)\}", blueprint, re.S)
        self.assertIsNotNone(optimize)
        self.assertRegex(optimize.group(1), r'proguard_flags_files:\s*\[\s*"proguard\.flags"\s*\]')

    def test_jsch_is_kept_whole(self):
        self.assertTrue(FLAGS.exists())
        self.assertRegex(FLAGS.read_text(), r"-keep class com\.jcraft\.jsch\.\*\* \{ \*; \}")

    def test_ed25519_signature_is_registered_and_kept(self):
        store = (ROOT / "src/org/lineageos/pcfiles/shares/SftpStore.kt").read_text()
        self.assertIn('JSch.setConfig("ssh-ed25519", SshEd25519Signature::class.java.name)', store)
        adapter = (ROOT / "src/org/lineageos/pcfiles/shares/SshEd25519Signature.kt").read_text()
        self.assertRegex(adapter, r"@Keep\s+class SshEd25519Signature")


if __name__ == "__main__":
    unittest.main()

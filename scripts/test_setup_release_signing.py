"""Run with python3 scripts/test_setup_release_signing.py. All credentials are temporary."""
import base64
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


class ReleaseSigningTest(unittest.TestCase):
    outputs = ('release.jks', 'keystore.properties', 'release/keystore_base64.txt', 'release/HYPERCAR-SECRETS.txt')

    def setUp(self):
        sandbox = tempfile.TemporaryDirectory()
        self.addCleanup(sandbox.cleanup)
        self.root = Path(sandbox.name)
        scripts = self.root / "scripts"
        scripts.mkdir()
        self.script = scripts / 'setup-release-signing.sh'
        shutil.copyfile(Path(__file__).with_name(self.script.name), self.script)
        self.env = dict(PATH=os.environ['PATH'], HOME=str(self.root), KEYSTORE_PASSWORD='temporary-test-password',
                        JAVA_HOME=os.environ.get('JAVA_HOME', ''))

    def generate(self, **extra):
        return subprocess.run(['bash', self.script], cwd=self.root, env={**self.env, **extra},
                              capture_output=True, text=True, timeout=60)

    def test_refuse_existing_outputs_and_dangling_symlinks(self):
        for path in self.outputs:
            with self.subTest(path=path):
                target = self.root / path
                target.parent.mkdir(exist_ok=True)
                target.write_text('keep')
                self.assertNotEqual(0, self.generate().returncode)
                self.assertEqual('keep', target.read_text())
                target.unlink()
                target.symlink_to('missing')
                self.assertNotEqual(0, self.generate().returncode)
                self.assertTrue(target.is_symlink())
                target.unlink()
                self.assertFalse(any((self.root / name).exists() for name in self.outputs))

    def test_incompatible_passwords_fail_before_creation(self):
        result = self.generate(KEY_PASSWORD='different')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('PKCS12', result.stderr)
        self.assertFalse((self.root / 'release').exists())

    def test_java_home_env_passwords_and_invalid_certificate(self):
        tool = self.root / 'bin/keytool'
        tool.parent.mkdir()
        tool.write_text("""#!/bin/bash
echo "$*" >> calls
[[ "$STORE_PASS" = "$KEYSTORE_PASSWORD" ]] || exit 9
if [[ "$1" = -genkeypair ]]; then
  while [[ "$1" != -keystore ]]; do shift; done
  echo dummy > "$2"
else
  echo 'SHA256: bad'
fi
""")
        tool.chmod(0o700)
        result = self.generate(JAVA_HOME=str(self.root))
        self.assertNotEqual(0, result.returncode)
        self.assertIn('SHA-256', result.stderr)
        args = (self.root / 'calls').read_text()
        self.assertNotIn(self.env['KEYSTORE_PASSWORD'], args)
        self.assertEqual(2, args.count('-storepass:env STORE_PASS'))
        self.assertIn('-keypass:env STORE_PASS', args)
        self.assertFalse(any((self.root / name).exists() for name in self.outputs))

    def test_real_keytool_roundtrip_private_permissions_and_single_line(self):
        result = self.generate()
        self.assertEqual(0, result.returncode, result.stderr)
        for path in self.outputs:
            self.assertEqual(0o600, (self.root / path).stat().st_mode & 0o777)
        self.assertEqual(0o700, (self.root / 'release').stat().st_mode & 0o777)
        data = (self.root / self.outputs[2]).read_bytes()
        self.assertEqual((self.root / self.outputs[0]).read_bytes(), base64.b64decode(data, validate=True))
        self.assertRegex((self.root / self.outputs[3]).read_text(), r'EXPECTED_CERT_SHA256=[a-f0-9]{64}\n$')
        self.assertIn('storeType=PKCS12', (self.root / self.outputs[1]).read_text())


if __name__ == '__main__':
    unittest.main()

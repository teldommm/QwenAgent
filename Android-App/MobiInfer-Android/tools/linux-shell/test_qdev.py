"""Host tests for the foreground helpers. No network or user repository required."""
from pathlib import Path
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

QDEV = Path(__file__).parent.resolve() / "runtime/qdev"


class HelperTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def invoke(self, *args, ok=True, data=None):
        result = subprocess.run([sys.executable, "-I", QDEV, *args], input=data, text=True,
                                cwd=self.root, capture_output=True,
                                env={**os.environ, "LOCAL_AGENT_WEB": "0"})
        self.assertEqual(result.returncode == 0, ok, result.stderr)

    def test_patch_and_rejected_context(self):
        subprocess.run(["git", "init", "-q"], cwd=self.root, check=True)
        f = self.root / "file.txt"
        f.write_text("before\n")
        patch = "--- a/file.txt\n+++ b/file.txt\n@@ -1 +1 @@\n-before\n+after\n"
        self.invoke("patch", "-", data=patch)
        self.assertEqual(f.read_text(), "after\n")
        self.invoke("patch", "-", data=patch, ok=False)
        self.assertEqual(f.read_text(), "after\n")

    def test_python(self):
        source = self.root / "test_app.py"
        source.write_text("import unittest\nclass Test(unittest.TestCase):\n def test_app(self): self.fail()\n")
        self.invoke("check", source.name)
        self.invoke("test", "python", ok=False)
        source.write_text(source.read_text().replace("self.fail()", "pass"))
        self.invoke("test", "python")
        source.write_text("def f(:")
        self.invoke("check", source.name, ok=False)

    @unittest.skipUnless(shutil.which("node"), "needs node")
    def test_node(self):
        source = self.root / "app.test.mjs"
        source.write_text("import test from 'node:test'; test('ok',()=>{});")
        self.invoke("check", source.name)
        self.invoke("test", "node")
        source.write_text("const =")
        self.invoke("check", source.name, ok=False)

    def test_offline_download(self):
        self.invoke("download","https://example.org/test","test",ok=False)
        self.assertFalse(list(self.root.iterdir()))


if __name__ == "__main__":
    unittest.main()

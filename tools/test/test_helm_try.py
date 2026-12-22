"""python3 tools/test/test_helm_try.py"""
import importlib.util, os, sys, unittest
from importlib.machinery import SourceFileLoader
from unittest import mock

sys.dont_write_bytecode = True
path = os.environ.get("HELM_TRY") or os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "helm-try")
loader = SourceFileLoader("helm_try", path)
helm_try = importlib.util.module_from_spec(importlib.util.spec_from_loader("helm_try", loader))
loader.exec_module(helm_try)

TEXT = {"type": "text", "text": "[1] button OK"}
PICTURE = {"type": "image", "source": {"type": "base64", "media_type": "image/webp", "data": "AA=="}}
SOURCE = {"type": "text", "text": "[Image: source: /x/tool-results/blob.webp]"}


class Step(unittest.TestCase):
    def looks(self, content):
        return helm_try.step("js", 1.5, {"content": content})[0]["looks"]

    def test_picture_with_its_source_after_it(self):
        self.assertEqual(self.looks([TEXT, PICTURE, SOURCE]), 1)

    def test_two_pictures(self):
        self.assertEqual(self.looks([PICTURE, SOURCE, PICTURE, SOURCE]), 2)

    def test_the_word_picture_is_not_one(self):
        self.assertEqual(self.looks("(picture)"), 0)
        self.assertEqual(self.looks([{"type": "text", "text": "(picture)"}]), 0)

    def test_the_rest(self):
        s, got = helm_try.step("js", 1.5, {"content": [TEXT, PICTURE], "is_error": True})
        self.assertEqual(got, "[1] button OK\n(picture)")
        self.assertEqual(s, {"tool": "js", "took": 1.5, "read": len(got), "failed": True, "looks": 1})


class Content(unittest.TestCase):
    def test_every_picture_is_attached(self):
        with mock.patch.object(helm_try, "shell", side_effect=lambda on, cmd: (cmd.rsplit("/", 1)[1].encode(), "")):
            got = helm_try.content("layer", {"results": [{"output": "hi", "pictures": ["a", "b"]}], "owner": "stop"})
        self.assertEqual([c.get("text") or c["data"] for c in got], ["hi", "YQ==", "Yg==", "The owner adds: stop"])

    def test_no_pictures(self):
        self.assertEqual(helm_try.content("layer", {"results": [{"output": "hi", "pictures": []}], "owner": ""}), [{"type": "text", "text": "hi"}])


if __name__ == "__main__":
    unittest.main()

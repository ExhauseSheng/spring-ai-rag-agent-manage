# -*- coding: utf-8 -*-
"""Guard test: serve_ocr.main must wire the parent watchdog (production path).

The behavioural tests in OcrParentWatchdogTest drive parent_watchdog_harness.py,
which calls start_parent_watchdog() itself -- so they stay green even if the
production wiring inside serve_ocr.main() is removed. This test covers that gap.

No Paddle, no GPU, no socket, no subprocess.

Run: python tools/ocr/test_main_entry_watchdog.py
"""
import ast
import os
import sys
import types
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import serve_ocr as s

HERE = os.path.dirname(os.path.abspath(__file__))
SERVE = os.path.join(HERE, "serve_ocr.py")


def _tree():
    with open(SERVE, encoding="utf-8") as f:
        return ast.parse(f.read(), filename=SERVE)


def _defs(tree, name):
    return [n for n in ast.walk(tree)
            if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef)) and n.name == name]


def _watchdog_calls(node):
    return [n for n in ast.walk(node)
            if isinstance(n, ast.Call)
            and isinstance(n.func, ast.Name)
            and n.func.id == "start_parent_watchdog"]


class _Stop(Exception):
    pass


class MainEntryWatchdogTest(unittest.TestCase):

    def test_main_calls_watchdog_with_parent_pid_ast(self):
        mains = _defs(_tree(), "main")
        self.assertEqual(len(mains), 1, "serve_ocr.main must exist exactly once")
        calls = _watchdog_calls(mains[0])
        self.assertEqual(len(calls), 1,
                         "serve_ocr.main must call start_parent_watchdog(...) exactly once")
        self.assertTrue(calls[0].args, "the call must receive the parent pid")
        arg = ast.unparse(calls[0].args[0])
        self.assertIn("parent_pid", arg,
                      "the call must pass args.parent_pid, got: " + arg)

    def test_call_is_guarded_by_parent_pid_check(self):
        main = _defs(_tree(), "main")[0]
        guarded = False
        for node in ast.walk(main):
            if isinstance(node, ast.If) and "parent_pid" in ast.unparse(node.test):
                if _watchdog_calls(node):
                    guarded = True
        self.assertTrue(guarded,
                        "start_parent_watchdog must sit under an `if ... parent_pid ...` guard")

    def test_main_runtime_installs_watchdog_with_parent_pid(self):
        recorded = []

        class _Server:
            def __init__(self, *a, **kw):
                pass

            def serve_forever(self):
                pass

        def _sleep(_seconds):
            raise _Stop()

        saved = (s.load_model, s.ThreadingHTTPServer, s.start_parent_watchdog,
                 s.time, sys.argv)
        s.load_model = lambda: None
        s.ThreadingHTTPServer = _Server
        s.start_parent_watchdog = lambda pid: recorded.append(pid)
        s.time = types.SimpleNamespace(sleep=_sleep)
        sys.argv = ["serve_ocr.py", "--port", "1", "--parent-pid", "4242"]
        try:
            with self.assertRaises(_Stop):
                s.main()
        finally:
            (s.load_model, s.ThreadingHTTPServer, s.start_parent_watchdog,
             s.time, sys.argv) = saved

        self.assertEqual(recorded, [4242],
                         "serve_ocr.main must install the watchdog with args.parent_pid")


if __name__ == "__main__":
    unittest.main(verbosity=2)
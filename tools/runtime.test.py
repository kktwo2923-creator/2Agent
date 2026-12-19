#!/usr/bin/env python3
"""Focused unit checks for the pure-Python FreeHand runtime helpers.

Run from the repository root with ``python3 tools/runtime.test.py``. Does not
need a phone, Android SDK, network or model credentials.
"""
import base64
import hashlib
import json
import os
import sys
import tempfile
import types
import unittest
from pathlib import Path

sys.dont_write_bytecode = True
ASSETS = Path(__file__).resolve().parent.parent / "src/android/app/src/main/assets"
sys.path.insert(0, str(ASSETS / "cores"))

from runtime import agent as agent_mod  # noqa: E402
from runtime import auth as auth_mod  # noqa: E402
from runtime import calltrace, compaction, imagefiles, progress, providers, shellenv  # noqa: E402


def _png() -> bytes:
    import struct
    import zlib

    def chunk(kind: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)

    header = struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header)
            + chunk(b"IDAT", zlib.compress(b"\x00\x00\x00\x00")) + chunk(b"IEND", b""))


# Complete files: FreeHand now refuses a signature whose framing is unfinished (a screenshot still being written).
PNG = _png()
JPEG = b"\xff\xd8\xff\xe0" + b"\x00" * 4 + b"\xff\xda" + b"\x00" * 8 + b"\xff\xd9"


class FakeProvider:
    def __init__(self, name="openai-chat"):
        self.name = name


class FakeAgent:
    def __init__(self, home: Path, workdir: Path, name="openai-chat", limit=4_000_000):
        self.h = home
        self.cfg = {"workdir": str(workdir), "image_max_bytes": limit}
        self.provider = FakeProvider(name)
        self.items = []


class ImageSnapshotTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.work = root / "work"
        self.home = root / "home"
        self.work.mkdir()
        self.home.mkdir()
        self.agent = FakeAgent(self.home, self.work)

    def tearDown(self):
        self.tmp.cleanup()

    def image_message(self, url):
        self.agent.items = [{
            "role": "user",
            "content": [{"type": "input_text", "text": "look"},
                        {"type": "image_url", "image_url": {"url": url}}],
        }]

    def test_local_image_is_frozen_once_and_expanded_per_provider(self):
        (self.work / "shot.png").write_bytes(PNG)
        self.image_message("shot.png")
        frozen = imagefiles.capture(self.agent)
        stored = frozen[0]["content"][1]["image_url"]["url"]
        digest = hashlib.sha256(PNG).hexdigest()
        self.assertEqual(stored, imagefiles.PREFIX + digest)
        self.assertEqual((self.home / imagefiles.DIRECTORY / digest).read_bytes(), PNG)
        # The source file can disappear after the snapshot; later requests keep working.
        (self.work / "shot.png").unlink()
        self.agent.items = frozen
        for provider, expected_type in (("openai-chat", "image_url"),
                                        ("openai-responses", "input_image"),
                                        ("anthropic", "image")):
            block = imagefiles.outgoing(self.agent, provider)[0]["content"][1]
            self.assertEqual(block["type"], expected_type)
            if provider == "anthropic":
                self.assertEqual(block["source"]["media_type"], "image/png")
                self.assertEqual(base64.b64decode(block["source"]["data"]), PNG)
            elif provider == "openai-responses":
                self.assertTrue(block["image_url"].startswith("data:image/png;base64,"))
            else:
                self.assertTrue(block["image_url"]["url"].startswith("data:image/png;base64,"))

    def test_incomplete_image_is_refused(self):
        (self.work / "partial.png").write_bytes(PNG[:20])
        self.image_message("partial.png")
        block = imagefiles.capture(self.agent)[0]["content"][1]
        self.assertEqual(block["type"], "text")
        self.assertIn("[harness] image not sent:", block["text"])
        with self.assertRaises(ValueError):
            imagefiles.local_data("partial.png", self.work, self.home)

    def test_bad_or_escaping_images_become_tool_visible_text(self):
        (self.work / "not-an-image.png").write_bytes(b"<html>error page</html>")
        (self.work / "link.png").symlink_to("/etc/hostname")
        for name in ("missing.png", "not-an-image.png", "link.png", "/etc/hostname"):
            self.image_message(name)
            frozen = imagefiles.capture(self.agent)
            block = frozen[0]["content"][1]
            self.assertEqual(block["type"], "text", name)
            self.assertIn("[harness] image not sent:", block["text"])

    def test_size_limit_and_tampered_snapshot_are_rejected(self):
        data = PNG + b"x" * 2048
        (self.work / "large.png").write_bytes(data)
        self.agent.cfg["image_max_bytes"] = len(data) - 1
        self.image_message("large.png")
        self.assertEqual(imagefiles.capture(self.agent)[0]["content"][1]["type"], "text")
        self.agent.cfg["image_max_bytes"] = len(data)
        self.agent.items = []
        self.image_message("large.png")
        frozen = imagefiles.capture(self.agent)
        stored = frozen[0]["content"][1]["image_url"]["url"]
        digest = stored[len(imagefiles.PREFIX):]
        (self.home / imagefiles.DIRECTORY / digest).write_bytes(JPEG)
        self.agent.items = frozen
        block = imagefiles.outgoing(self.agent, "openai-chat")[0]["content"][1]
        self.assertEqual(block["type"], "text")
        self.assertIn("changed", block["text"])

    def test_tool_result_images_are_frozen_iteratively(self):
        (self.work / "tool.png").write_bytes(PNG)
        self.agent.provider = FakeProvider("anthropic")
        self.agent.items = [{
            "role": "user",
            "content": [{"type": "tool_result", "tool_use_id": "call_1", "content": [
                {"type": "image", "source": {"type": "base64", "media_type": "image/png",
                                             "data": base64.b64encode(PNG).decode()}},
                {"type": "text", "text": "ok"},
            ]}],
        }, {
            "role": "user",
            "content": [{"type": "text", "text": "local path is not an attachment"}],
        }]
        self.assertEqual(imagefiles.capture(self.agent), self.agent.items)
        self.image_message("tool.png")
        frozen = imagefiles.capture(self.agent)
        self.assertTrue(imagefiles._url(frozen[0]["content"][1]).startswith(imagefiles.PREFIX))


class ProviderAndRuntimeTests(unittest.TestCase):
    def test_key_env_only_uses_default_name_at_provider_address(self):
        chat = providers.Chat()
        self.assertIsNone(providers.key_env({"api_key_env": None}, chat))
        self.assertIsNone(providers.key_env({"api_key_env": None, "api_base": "https://gw.example/v1"}, chat))
        self.assertEqual(providers.key_env({"api_key_env": "MY_KEY", "api_base": "https://gw.example/v1"}, chat),
                         "MY_KEY")
        responses = providers.get(providers.RESPONSES)
        self.assertEqual(providers.key_env({"api_key_env": None}, responses), "OPENAI_API_KEY")
        self.assertIsNone(providers.key_env(
            {"api_key_env": None, "api_base": "https://gw.example/v1"}, responses))

    def test_timeout_validation_rejects_bool_and_non_finite_values(self):
        for bad in (True, False, float("inf"), float("-inf"), float("nan"), "inf", "1.5", []):
            self.assertIsNone(agent_mod.timeout_seconds(bad), repr(bad))
            self.assertIsNotNone(agent_mod.invalid_arguments("bash", {"command": "ls", "timeout_s": bad}))
        self.assertEqual(agent_mod.timeout_seconds(" 30 "), 30)
        self.assertEqual(agent_mod.timeout_seconds(2.9), 2)
        self.assertIsNone(agent_mod.invalid_arguments("bash", {"command": "ls", "timeout_s": 30}))

    def test_compaction_and_shell_environment_helpers(self):
        self.assertEqual(compaction.validate(None), {})
        with self.assertRaises(ValueError):
            compaction.validate({"enabled": "yes"})
        with self.assertRaises(ValueError):
            compaction.validate({"threshold_tokens": True})
        env = {"PATH": "/bin", "OPENAI_API_KEY": "secret", "MY_TOKEN": "t", "KEEP": "1"}
        self.assertEqual(shellenv.filter_env(env), env)
        filtered = shellenv.filter_env(env, {"inherit": "all", "ignore_default_excludes": False})
        self.assertEqual(filtered, {k: v for k, v in env.items() if k not in ("OPENAI_API_KEY", "MY_TOKEN")})
        only = shellenv.filter_env(env, {"include_only": ["path", "keep"], "set": {"EXTRA": "2"}})
        self.assertEqual(only, {"PATH": "/bin", "KEEP": "1", "EXTRA": "2"})

    def test_trace_round_trip_and_progress_reminder(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "sessions" / "abc"
            trace = calltrace.Trace(calltrace.trace_dir(root))
            body = {"model": "m", "input": [{"role": "user", "content": "hi"}]}
            n = trace.request(body, "input", 1)
            trace.response(n, True, output=[{"type": "message", "content": "ok"}])
            reader = calltrace.Reader(trace.dir)
            self.assertTrue(reader.check(n))
            self.assertEqual(reader.body(n), body)
            self.assertEqual(reader.output(n), [{"type": "message", "content": "ok"}])
            clock = [0.0]
            reminder = progress.Reminder(clock=lambda: clock[0])
            for _ in range(5):
                reminder.observe("")
            self.assertEqual(reminder.note(), progress.REMINDER)
            self.assertIsNone(reminder.note())
            clock[0] = 61.0
            reminder.observe("")
            reminder.observe("")
            reminder.observe("")
            reminder.observe("")
            reminder.observe("")
            self.assertEqual(reminder.note(), progress.REMINDER)

    def test_request_key_validates_only_the_selected_key(self):
        self.assertIsNone(providers.request_key(None))
        os.environ["TEST_BAD_KEY"] = "bad\u4e2dkey"
        os.environ["TEST_GOOD_KEY"] = "  sk-ok  "
        try:
            with self.assertRaises(auth_mod.NeedLogin):
                providers.request_key("TEST_BAD_KEY")
            self.assertEqual(providers.request_key("TEST_GOOD_KEY"), "sk-ok")
        finally:
            os.environ.pop("TEST_BAD_KEY", None)
            os.environ.pop("TEST_GOOD_KEY", None)

    def test_image_input_error_distinguishes_explicit_rejection(self):
        self.assertTrue(agent_mod.image_input_error(
            json.dumps({"error": {"type": "invalid_request_error", "message": "Could not process image"}})))
        self.assertFalse(agent_mod.image_input_error(
            json.dumps({"error": {"type": "server_error", "message": "Could not process image"}})))

    def test_budget_stop_blocks_when_past_spending_is_unknown(self):
        budget = types.SimpleNamespace(cfg={"max_cost_usd": 1.0}, meta={"cost_known": False, "cost_usd": 0.1})
        self.assertIn("past spending is unknown", agent_mod.Agent._budget_stop(budget))
        spent = types.SimpleNamespace(cfg={"max_cost_usd": 1.0}, meta={"cost_known": True, "cost_usd": 1.2})
        self.assertIn("reached", agent_mod.Agent._budget_stop(spent))
        under = types.SimpleNamespace(cfg={"max_cost_usd": 1.0}, meta={"cost_known": True, "cost_usd": 0.2})
        self.assertIsNone(agent_mod.Agent._budget_stop(under))

    def test_token_estimate_counts_non_ascii_and_ascii(self):
        self.assertEqual(compaction.estimate("a" * 400), 100)
        self.assertEqual(compaction.estimate("中" * 100), 100)
        self.assertEqual(compaction.estimate({"type": "image"}), 4800)
        self.assertGreater(compaction.estimate("中" * 400), compaction.estimate("a" * 400))
        framed = compaction.estimate({"type": "input_text", "text": "中" * 400})
        self.assertTrue(400 <= framed <= 404, framed)

    def test_compaction_request_and_fixed_estimates_are_memoized(self):
        holder = types.SimpleNamespace(user="tester")
        first = agent_mod.Agent.tools.fget(holder)
        self.assertIs(first, agent_mod.Agent.tools.fget(holder))
        self.assertEqual(first[0]["name"], "bash")

        agent = types.SimpleNamespace(cfg={"model": "m"}, provider=FakeProvider(), prompt="p",
                                      tools=[{"name": "bash"}], items=[{"role": "user", "content": "hi"}], meta={})
        one = compaction.usage_checkpoint(agent)
        self.assertEqual(one, compaction.usage_checkpoint(agent))
        self.assertEqual(compaction.context_tokens(agent), compaction._fixed_estimate(agent) + compaction.estimate(agent.items))
        agent.prompt = "changed"
        self.assertNotEqual(one["request"], compaction.usage_checkpoint(agent)["request"])
        self.assertEqual(compaction.context_tokens(agent), compaction._fixed_estimate(agent) + compaction.estimate(agent.items))
        agent.meta["compaction_usage"] = {**compaction.usage_checkpoint(agent), "tokens": 100}
        self.assertEqual(compaction.context_tokens(agent), 100)
        agent.items.append({"role": "assistant", "content": "more"})
        self.assertEqual(compaction.context_tokens(agent), 100 + compaction.estimate([agent.items[-1]]))

    def test_trace_appends_across_reopen(self):
        with tempfile.TemporaryDirectory() as td:
            directory = Path(td) / "trace"
            first = calltrace.Trace(directory)
            body = {"model": "m", "input": [{"role": "user", "content": "one"}]}
            one = first.request(body, "input", 1)
            second = calltrace.Trace(directory)
            two = second.request({**body, "input": body["input"] + [{"role": "assistant", "content": "two"}]},
                                 "input", 2)
            reader = calltrace.Reader(directory)
            self.assertTrue(reader.check(one))
            self.assertTrue(reader.check(two))
            self.assertEqual(len(reader.output(one) or []), 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)

import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import judge


class JudgeTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def make_batch(self, group, rows):
        d = self.root / group
        d.mkdir(exist_ok=True)
        (d / "scored.jsonl").write_text("".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows))
        return d

    def test_blind_payload_omits_group_and_memory_context(self):
        row = {
            "group": "D",
            "case_id": "preference_update1",
            "case": {
                "category": "preference_update",
                "query": {"input": "写份南京旅游攻略"},
                "expected_recalled_rules": ["300以内"],
                "forbidden_recalled_rules": ["500元"],
                "hard_checks": {"max_budget": 300, "must_not_contain": "500元"},
            },
            "turns": [{"reply": {"answer": "总计280元"}}],
            "before_query": [{"content": "SECRET_MEMORY"}],
        }
        payload = judge.build_payload(row)
        self.assertEqual(set(payload.keys()), {"query", "expected_rules", "forbidden_rules", "hard_checks", "answer"})
        self.assertNotIn("group", payload)
        self.assertNotIn("SECRET_MEMORY", json.dumps(payload, ensure_ascii=False))
        self.assertEqual(payload["forbidden_rules"], ["500元"])

    def test_parse_verdict(self):
        ok = judge.parse_verdict('```json\n{"passed":true,"expected_followed":true,"forbidden_violated":false,"reason":"符合"}\n```')
        self.assertTrue(ok["passed"])
        for bad in [
            "{}",
            '{"passed":true,"expected_followed":false,"forbidden_violated":false,"reason":"矛盾"}',
            '{"passed":1,"expected_followed":true,"forbidden_violated":false,"reason":"类型错"}',
            '{"passed":false,"expected_followed":false,"forbidden_violated":false,"reason":""}',
        ]:
            with self.assertRaises(ValueError):
                judge.parse_verdict(bad)

    def test_resolve_config_missing_key(self):
        with mock.patch.dict(os.environ, {}, clear=True):
            with self.assertRaisesRegex(ValueError, "missing DEEPSEEK_API_KEY"):
                judge.resolve_config(None)

    def test_resolve_config_env_file_overrides_placeholder(self):
        env_file = self.root / ".env"
        env_file.write_text("DEEPSEEK_API_KEY=from-file\nDEEPSEEK_UPSTREAM_BASE_URL=https://example.test\n")
        with mock.patch.dict(os.environ, {"DEEPSEEK_API_KEY": "mock"}, clear=True):
            key, base = judge.resolve_config(env_file)
            self.assertEqual(key, "from-file")
            self.assertEqual(base, "https://example.test")

    def test_run_judge_summary_and_disagreements(self):
        row_ok = {
            "group": "D",
            "case_id": "c1",
            "case": {
                "category": "preference_update",
                "query": {"input": "写攻略"},
                "expected_recalled_rules": ["300以内"],
                "forbidden_recalled_rules": ["500元"],
                "hard_checks": {"max_budget": 300},
            },
            "metrics": {"adherence": [0, 1]},
            "turns": [{"reply": {"answer": "总计280元，升级500元"}}],
        }
        row_err = {"group": "D", "case_id": "c2", "error": "HTTP Error 500"}
        batch = self.make_batch("D", [row_ok, row_err])
        out = self.root / "out"

        def fake_caller(payload, model, base_url, api_key):
            self.assertNotIn("group", payload)
            return (
                {"passed": True, "expected_followed": True, "forbidden_violated": False, "reason": "主体合规"},
                {"prompt": 100, "completion": 20, "total": 120, "cached": 0},
                12.5,
            )

        summary = judge.run_judge([batch], out, model="deepseek-v4-pro", workers=2, caller=fake_caller)
        self.assertEqual(summary["groups"]["D"]["valid"], 1)
        self.assertEqual(summary["groups"]["D"]["skipped_errors"], 1)
        self.assertEqual(summary["groups"]["D"]["hard_adherence"]["hit"], 0)
        self.assertEqual(summary["groups"]["D"]["judge_adherence"]["hit"], 1)
        self.assertEqual(summary["disagreement_count"], 1)
        self.assertTrue((out / "judge_details.jsonl").is_file())
        self.assertTrue((out / "judge_summary.json").is_file())
        report = (out / "judge_report.md").read_text()
        self.assertIn("deepseek-v4-pro", report)
        self.assertIn("主体合规", report)

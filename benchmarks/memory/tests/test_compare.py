import json
import subprocess
import tempfile
import unittest
from pathlib import Path

import compare as c


class Compare(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.cases = list(c.rows(c.CASES))

    def batch(self, names, n=30, real=False):
        path = self.root/names
        path.mkdir(exist_ok=True)
        manifest = dict(groups=list(names), planned=n*len(names), engineering_errors=0, window_errors=0,
                        observed_protocols={g: c.PROTOCOL[g] for g in names if g != "A"},
                        parameters=dict(mode="real" if real else "mock", judge="none"),
                        git="abc", dirty=False, hashes=dict.fromkeys(c.HASHES, "a"*64),
                        mock_version="v", models=["test"])
        summary, details, scored = {}, [], []
        for g in names:
            metrics = {k: dict(hit=int(k == "adherence"), total=1, rate=int(k == "adherence"))
                       for k in c.CORE}
            timings = {k: c.distribution([90 if g == "D" else 10]) for k in c.TIMINGS}
            if g == "A":
                timings["extraction_wait_ms"] = c.distribution([])
            summary[g] = dict(valid=n, coverage=1, engineering_failures=0, business_failures=int(g=="B"),
                              metrics=metrics, categories={r["category"]: metrics for r in self.cases[:n]},
                              calls=2*n, missing_usage=0, tokens={}, timings=timings, means={"context_bytes": 77})
            for i, row in enumerate(self.cases[:n]):
                pair = dict(group=g, case_id=row["case_id"])
                events = [dict(kind=kind, response=json.dumps(dict(usage=dict(
                    prompt_tokens=100, prompt_cache_hit_tokens=70 if g=="A" else 60))))
                          for kind in ("agent_decision", "memory_extraction")]
                details.append(dict(pair, turns=[dict(events=events)]))
                scored.append(dict(pair, context_bytes=[0]*(1+i%2) if g=="A" else [2048]))
        for name, obj in [("manifest", manifest), ("summary", summary)]:
            (path/(name+".json")).write_text(json.dumps(obj))
        for name, obj in [("details", details), ("scored", scored)]:
            (path/(name+".jsonl")).write_text("\n".join(map(json.dumps, obj)))
        return path

    def edit(self, path, name, change):
        lines = name in ("details", "scored")
        file = path/(name+(".jsonl" if lines else ".json"))
        obj = list(c.rows(file)) if lines else json.loads(file.read_text())
        change(obj)
        file.write_text("\n".join(map(json.dumps, obj)) if lines else json.dumps(obj))

    def test_full(self):
        for batches in ["ABCD", ["AB", "C", "D"]]:
            report = c.compare([self.batch(g) for g in batches], "A,B,C,D", True, True)
            self.assertIn("Δ(C-B)", c.markdown(report))
            self.assertEqual(report["deltas"]["Δ(C-B)"]["business_failures"], -1)
            self.assertEqual(report["deltas"]["Δ(D-A)"]["extraction_wait_ms"]["p95"], "N/A")
            self.assertEqual(report["groups"]["A"]["context_bytes"], dict(mean=0,p50=0,p95=0,max=0))
            self.assertEqual(report["groups"]["D"]["context_bytes"]["max"], 2048)
            t = report["triggers"]
            self.assertEqual(t["mock_health"], "OK")
            self.assertEqual(t["sync_prepare_latency_budget"], "OK")
            self.assertEqual(t["es_vector_hybrid_recall"], dict(offline_quality="PENDING_REAL_RUN",
                                                                online_scale="PENDING_ONLINE_DATA"))
            self.assertEqual(json.dumps(t).count("PENDING_REAL_RUN"), 4)

    def test_selection(self):
        paths = [self.batch(g, 6) for g in "ABCD"]
        with self.assertRaises(ValueError):
            c.compare(paths, full=True)
        for names in ["A,B,C", "A,B,C,D,D", "X", ""]:
            with self.assertRaises(ValueError):
                c.compare(paths, names)
        with self.assertRaises(ValueError):
            c.compare(paths+paths)
        for value in [{}, {"B":"operations"}, {"A":"x","B":"candidates"}]:
            b = self.batch("B")
            self.edit(b, "manifest", lambda m: m.update(observed_protocols=value))
            with self.assertRaisesRegex(ValueError, "observed_protocols"):
                c.compare([b])

    def test_offline_rescore(self):
        from analyze import analyze, SCORING_FILES

        batch = self.batch("A", 1)
        case = self.cases[0]
        row = dict(group="A", case_id=case["case_id"], case=case, user_id=1,
                   before_query=[], after_query=[], turns=[dict(
                       spec=case["query"], before=[], after=[], reply=dict(answer="技术文章示例"),
                       events=[dict(kind="agent_decision", messages=[], llm_call_ms=2)])])
        (batch/"details.jsonl").write_text(json.dumps(row))
        self.edit(batch, "manifest", lambda m: m.update(window=dict(errors=[], pending=0)))
        original = {f:f.read_bytes() for f in batch.iterdir()}
        out = self.root/"rescored"
        analyze(batch, out=out)
        self.assertEqual(original, {f:f.read_bytes() for f in batch.iterdir()})
        with self.assertRaises(FileExistsError):
            analyze(batch, out=out)
        result = c.compare([out])
        self.assertEqual(result["groups"]["A"]["metrics"]["adherence"]["hit"], 1)
        self.assertEqual(next(c.rows(out/"scored.jsonl"))["metrics"]["adherence"], [1,1])
        self.assertEqual(set(result["scoring_hashes"]), set(SCORING_FILES))
        self.assertEqual(result["hashes"]["scorers.py"], "a"*64)
        b = self.batch("B", 1)
        for paths in [[out, b], [b, out]]:
            with self.assertRaisesRegex(ValueError, "scoring_hashes"):
                c.compare(paths)
        self.edit(b, "manifest", lambda m: m.update(scoring_hashes={"budget.py":"bad"}))
        with self.assertRaisesRegex(ValueError, "scoring_hashes"):
            c.compare([b])

    def test_baselines(self):
        a = self.batch("A")
        changes = [dict(git="other"), dict(dirty=True), dict(dirty=0), dict(mock_version="2"),
                   dict(parameters=dict(mode="real", judge="none")),
                   dict(parameters=dict(mode="mock", judge="other"))]
        for key in c.HASHES:
            changes.append(dict(hashes={**dict.fromkeys(c.HASHES,"a"*64), key:"b"*64}))
        for opts in changes:
            b = self.batch("B")
            self.edit(b, "manifest", lambda m: m.update(opts))
            with self.subTest(opts=opts), self.assertRaises(ValueError):
                c.compare([a,b])
        for change in [lambda m: m["hashes"].pop("proxy.py"),
                       lambda m: m["hashes"].update({"proxy.py":"A"*64}), lambda m: m.update(dirty=True)]:
            paths = [self.batch(g) for g in "AB"]
            for p in paths:
                self.edit(p, "manifest", change)
            with self.assertRaises(ValueError):
                c.compare(paths, clean=True)

    def test_corruption(self):
        for file, change in [
            ("manifest", lambda m: m.update(planned=29)),
            ("manifest", lambda m: m.update(groups=["D","D"])),
            ("manifest", lambda m: m.update(engineering_errors=1)),
            ("manifest", lambda m: m.update(window_errors=1)),
            ("summary", lambda s: s.pop("D")),
            ("summary", lambda s: s["D"].update(valid=29)),
            ("summary", lambda s: s["D"].update(coverage=.9)),
            ("summary", lambda s: s["D"].update(engineering_failures=1)),
            ("details", lambda r: r.pop()),
            ("details", lambda r: r[0].update(group="A")),
            ("details", lambda r: r[0].update(case_id=r[1]["case_id"])),
            ("scored", lambda r: r.pop()),
            ("scored", lambda r: r.append(r[0])),
            ("scored", lambda r: r.append(dict(r[0],case_id="extra"))),
            ("scored", lambda r: r[0].update(group="A")),
            ("scored", lambda r: r[0].update(case_id="wrong")),
        ]:
            d = self.batch("D")
            self.edit(d, file, change)
            with self.subTest(file=file, change=change), self.assertRaises(ValueError):
                c.compare([d])
        for value in [[], [-1], [False], [1.1], "0"]:
            d = self.batch("D")
            self.edit(d, "scored", lambda r: r[0].update(context_bytes=value))
            with self.assertRaisesRegex(ValueError, "context_bytes"):
                c.compare([d])

    def test_optional_scored(self):
        d = self.batch("D")
        (d/"scored.jsonl").unlink()
        with self.assertRaises(FileNotFoundError):
            c.compare([d], full=True)
        report = c.compare([d])
        self.assertEqual(report["groups"]["D"]["context_bytes"], dict(mean=77,p50="N/A",p95="N/A",max="N/A"))
        self.assertEqual(report["triggers"]["mock_health"], c.SHORT)

    def test_real(self):
        a = self.batch("A",real=True)
        for models in [[], [""], ["different"]]:
            d = self.batch("D",real=True)
            self.edit(d,"manifest",lambda m: m.update(models=models))
            with self.assertRaisesRegex(ValueError,"models"):
                c.compare([a,d])
        d = self.batch("D",real=True)
        self.edit(d,"details",lambda r: r[0]["turns"][0]["events"][0].update(response='{"usage":{"prompt_tokens":1}}'))
        report = c.compare([a,d])
        s = report["groups"]["D"]
        self.assertEqual((s["cache_valid_calls"],s["decision_cache_valid_calls"]), (59,29))
        self.assertEqual(s["decision_cache_coverage"],29/30)
        self.assertEqual(report["triggers"]["l3_persona_or_context_compression"]["prompt_cache_regression"], c.SHORT)
        self.assertEqual(c.compare([d])["triggers"]["sync_prepare_latency_budget"], c.SHORT)
        self.assertEqual(c.compare([a])["triggers"]["es_vector_hybrid_recall"]["offline_quality"], c.SHORT)

    def test_thresholds(self):
        data = c.compare([self.batch("AD",real=True)])["groups"]
        d = data["D"]
        cats = d["categories"]
        checks = [(cats["ambiguous_followup"][k], .85) for k in ["adherence","recall_final"]]
        checks += [(cats["scene_isolation_override"]["recall_final"], .90),
                   (cats["scene_isolation_override"]["recall_final_forbidden"], .05),
                   (cats["preference_update"]["storage_forbidden"], .05),
                   (cats["preference_reversal"]["storage_forbidden"], .05),
                   (d["metrics"]["false_rejection"], .05)]
        for item, limit in checks:
            item.update(rate=limit,total=100,hit=round(limit*100))
        def states():
            return json.dumps(c.evaluate(data,False))
        self.assertEqual(states().count('"OK"'), 6)
        for item, limit in checks:
            item["total"] = 0
            self.assertEqual(states().count(c.SHORT),1)
            item.update(total=100, rate=limit+(.01 if limit==.05 else -.01))
            self.assertEqual(states().count("TRIGGERED"),1)
            item["rate"] = limit
        d["context_bytes"]["p95"] = 2049
        d["timings"]["first_llm_prepare_ms"]["p95"] = 90.01
        d["decision_cache_hit"] = .599
        self.assertEqual(states().count("TRIGGERED"),3)

    def test_atomic(self):
        path = self.batch("A",6)
        out = self.root/"out"
        cmd = ["python3","compare.py",path,"--out",out]
        for existing in [False,True]:
            if existing:
                subprocess.run(cmd,check=True)
                before = {f:f.read_bytes() for f in out.iterdir()}
                self.assertEqual({f.name for f in before},{"comparison.json","comparison.md"})
            r = subprocess.run(cmd+["--require-full-suite"],capture_output=True)
            self.assertNotEqual(r.returncode,0)
            self.assertEqual(out.exists(), existing)
            if existing:
                self.assertEqual(before,{f:f.read_bytes() for f in out.iterdir()})

    def test_cases_and_files(self):
        a = self.batch("A")
        custom = self.root/"cases.jsonl"
        for changes in [dict(category="other"), dict(case_id="other"), dict(case_id=self.cases[1]["case_id"])]:
            rows = [dict(self.cases[0], **changes), *self.cases[1:]]
            custom.write_text("\n".join(map(json.dumps, rows)))
            with self.assertRaises(ValueError):
                c.compare([a], full=True, cases_file=custom)
        for name in ["manifest.json", "summary.json", "details.jsonl", "scored.jsonl"]:
            file = self.batch("A")/name
            file.write_text("{")
            with self.assertRaises(ValueError):
                c.compare([a], full=True)
            file.unlink()
            with self.assertRaises(FileNotFoundError):
                c.compare([a], full=True)
        self.assertEqual(c.evaluate({},True)["mock_health"], c.SHORT)

    def test_cache_weighted(self):
        def event(prompt, cached, kind="agent_decision"):
            return dict(kind=kind, response=json.dumps(dict(usage=dict(
                prompt_tokens=prompt, prompt_tokens_details=dict(cached_tokens=cached)))))
        events = [event(10,0),event(90,80),event(100,20,"memory_extraction"),event(10,False)]
        s = c.cache_stats([dict(turns=[dict(events=events)])])
        self.assertEqual(s["cache_hit"], .5)
        self.assertEqual(s["decision_cache_hit"], .8)
        self.assertEqual(s["cache_coverage"], .75)
        self.assertEqual(c.cache_stats([dict(turns=[dict(events=[event(0,0)])])])["decision_cache_hit"],"N/A")

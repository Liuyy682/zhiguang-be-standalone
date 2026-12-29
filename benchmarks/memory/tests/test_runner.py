import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from analyze import distribution
from eval import event_delta
from common import cases


class Runner(unittest.TestCase):
    def test_clock(self):
        self.assertAlmostEqual(event_delta(9.999,10),-1)
        self.assertEqual(event_delta(9,10),-1000)
        self.assertEqual(event_delta(11,10),1000)
        with self.assertRaisesRegex(ValueError,"clock skew"):
            event_delta(8.999,10)

    def test_distribution(self):
        self.assertEqual(distribution([])["mean"],"N/A")
        self.assertEqual(distribution([-1]),dict(mean=-1,p50=-1,p95=-1))
        self.assertEqual(distribution([20,0,10]),dict(mean=10,p50=10,p95=19))

    def test_revision(self):
        with tempfile.TemporaryDirectory(dir=".") as tmp:
            root=Path(tmp).resolve()
            (root/"run.sh").write_bytes(Path("run.sh").read_bytes())
            for name in ("prepare.sh","docker"):
                stub=root/name
                stub.write_text('#!/bin/bash\necho "$@"\n')
                stub.chmod(0o700)
            def invoke(*args):
                return subprocess.run(["bash",root/"run.sh",*args],text=True,capture_output=True,
                                      env=dict(os.environ,LOCAL="0",PATH=str(root)+":"+os.environ["PATH"]))
            for cmd,opts in [("mock-smoke",[]),("mock-all",["--groups","B"])]:
                result=invoke(cmd,*opts,"--rev","3f34c79")
                self.assertEqual(result.returncode,0,result.stderr)
                lines=result.stdout.splitlines()
                self.assertEqual(lines[0],"--rev 3f34c79")
                self.assertNotIn("--rev",lines[2])
                if opts:
                    self.assertIn("--groups B",lines[2])
                else:
                    ids=lines[2].split("--cases ")[1].split()[0].split(",")
                    self.assertEqual(len(ids),6)
                    self.assertEqual(len({r["category"] for r in cases() if r["case_id"] in ids}),6)
            for args in [("--rev",),("--rev","x","--rev","y"),("--rev","--groups")]:
                self.assertEqual(invoke("mock-all",*args).returncode,2)

class Protocol(unittest.TestCase):
    def test_groups(self):
        import json
        from eval import extraction
        for g in "BCD":
            for scenes in (False, True):
                for payload in [["x"], dict(inputs=[dict(text="x")], existingMemories=[])]:
                    messages = [dict(role="system",content="仅从用户本人" + ("sceneKey" if scenes else "")),
                                dict(role="user",content=json.dumps(payload))]
                    for name in ["candidates","operations"]:
                        response = json.dumps(dict(choices=[dict(message=dict(content=json.dumps({name:[]})))]))
                        if (g=="B") == isinstance(payload,list) == (name=="candidates") and scenes == (g=="D"):
                            self.assertEqual(extraction(g,messages,response),(["x"],"operations_scene" if scenes else name))
                        else:
                            with self.assertRaisesRegex(ValueError,g+" protocol mismatch"):
                                extraction(g,messages,response)

    def test_mixed_and_switched(self):
        from eval import extraction
        import json
        for group in "CD":
            for snapshot, operations in [([{},dict(sceneKey="GLOBAL")],[]),([],[{},dict(sceneKey=None)])]:
                payload = dict(inputs=[],existingMemories=snapshot)
                messages = [dict(role="system",content="sceneKey" if group=="D" else ""),
                            dict(role="user",content=json.dumps(payload))]
                response = json.dumps(dict(choices=[dict(message=dict(content=json.dumps(dict(operations=operations))))]))
                with self.assertRaisesRegex(ValueError,"protocol mismatch"):
                    extraction(group,messages,response)
        protocols = {}
        messages = [dict(role="system",content="sceneKey"),
                    dict(role="user",content=json.dumps(dict(inputs=[],existingMemories=[])))]
        response = json.dumps(dict(choices=[dict(message=dict(content='{"operations":[]}'))]))
        extraction("D",messages,response,protocols)
        messages[0]["content"] = "仅从用户本人"
        with self.assertRaisesRegex(ValueError,"D protocol switched"):
            extraction("D",messages,response,protocols)


class ReuseBuild(unittest.TestCase):
    def test_skip_and_compare(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root/"run.sh").write_bytes(Path("run.sh").read_bytes())
            for name in ("prepare.sh", "docker", "python3"):
                stub = root/name
                stub.write_text('#!/bin/bash\necho "'+name+' $@"\n')
                stub.chmod(0o700)

            def run(*args):
                env = dict(os.environ, SKIP_PREPARE="1", LOCAL="0", PATH=tmp+":"+os.environ["PATH"])
                return subprocess.run(["bash", root/"run.sh", *args], env=env, text=True, capture_output=True)

            (root/".runtime").mkdir()
            for file in ("app.jar", "schema.sql", "build.json"):
                result = run("mock-all")
                self.assertEqual(result.returncode, 2)
                self.assertIn(file, result.stderr)
                (root/".runtime"/file).touch()
            self.assertEqual(run("mock-all", "--rev", "abc").returncode, 2)
            result = run("mock-all", "--groups", "D")
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertNotIn("prepare.sh", result.stdout)
            self.assertIn("eval.py --groups D --mode mock", result.stdout)
            result = run("compare", "one", "two", "--require-clean")
            self.assertEqual(result.returncode, 0)
            self.assertEqual(result.stdout, "python3 compare.py one two --require-clean\n")

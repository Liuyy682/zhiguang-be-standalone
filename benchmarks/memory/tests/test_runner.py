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
            for payload in [["x"], dict(inputs=[dict(text="x")], existingMemories=[])]:
                for name in ["candidates","operations"]:
                    response = json.dumps(dict(choices=[dict(message=dict(content=json.dumps({name:[]})))]))
                    if (g=="B") == isinstance(payload,list) == (name=="candidates"):
                        self.assertEqual(extraction(g,payload,response),(["x"],name))
                    else:
                        with self.assertRaisesRegex(ValueError,g+" protocol mismatch"):
                            extraction(g,payload,response)

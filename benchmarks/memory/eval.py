import argparse
import json
import os
import time
import uuid
from pathlib import Path
from urllib.request import Request, urlopen
import pymysql
import common
import proxy

local = os.getenv("LOCAL") == "1"
app = ("http://127.0.0.1:23909" if local else "http://app:11111")+"/api/v1/agent/"
base = "http://127.0.0.1:23908" if local else "http://proxy:8000"


def request(url, data=None, token=None, method=None):
    headers = {"Content-Type":"application/json"}
    if token:
        headers["Authorization"]="Bearer "+token
    req = Request(url,None if data is None else common.dump(data).encode(),headers,method=method)
    with urlopen(req,timeout=150) as r:
        return json.load(r)


def sql(query,*args):
    with db.cursor() as cursor:
        cursor.execute(query,args)
        return list(cursor.fetchall())


def snapshot(uid):
    return sql("select * from agent_memory where user_id=%s and status='ACTIVE' order by created_at,memory_id",uid)


def turn(row, spec, conv, token, index, dest, protocols):
    uid = row["user_id"]
    rid = str(uuid.uuid4())
    if index==0 or conv!=row["turns"][0]["conversation_id"]:
        sql("insert into agent_conversation(conversation_id,user_id,title) values(%s,%s,'bench')",conv,uid)
    owner = dict(group=row["group"],case_id=row["case_id"],turn_index=index,run_id=rid,user_id=uid)
    t = dict(owner,conversation_id=conv,before=snapshot(uid),events=[],spec=spec)
    row["turns"].append(t)
    request(base+"/open",owner)
    try:
        t["start_utc"]=time.time()
        start=time.monotonic()
        reply=request(app+"chat",dict(message=spec["input"],conversationId=conv,runId=rid),token)
        end=time.monotonic()
        t.update(reply=reply,sync_e2e_ms=(end-start)*1000)
        run=sql("select status,unix_timestamp(created_at) created from agent_run where user_id=%s and run_id=%s",uid,rid)[0]
        if run["status"]!="COMPLETED":
            raise ValueError(run["status"])
        while True:
            jobs=sql("select status,attempts from agent_memory_job where user_id=%s and run_id=%s",uid,rid)
            t["jobs"]=jobs
            if row["group"]=="A" or (jobs and jobs[0]["status"] in ("COMPLETED","FAILED")):
                break
            if time.monotonic()-end>75:
                raise TimeoutError("job")
            time.sleep(.05)
        t["extraction_wait_ms"]=(time.monotonic()-end)*1000 if jobs else None
    finally:
        t["after"]=snapshot(uid)
        closed=request(base+"/close",owner)
        t["events"]=closed["events"]
        with (dest/"proxy.jsonl").open("a") as f:
            for e in t["events"]:
                print(common.dump(e),file=f)
        if closed["errors"]:
            raise ValueError(closed["errors"])
    decisions=[]
    extracts=[]
    for e in t["events"]:
        if e["owner"]!=owner or e.get("cancelled_or_late") or e["kind"] not in ("agent_decision","memory_extraction"):
            raise ValueError("invalid event")
        event_delta(e["utc"],t["start_utc"])
        data=proxy.users(e["messages"])
        if e["kind"]=="agent_decision":
            if [x["content"] for x in data if x.get("type")=="user_request"][-1]!=spec["input"]:
                raise ValueError("wrong request")
            decisions.append(e)
        else:
            texts, protocol = extraction(row["group"], e["messages"], e["response"], protocols)
            t["protocol"] = protocol
            if spec["input"] not in texts:
                raise ValueError("wrong extraction")
            extracts.append(e)
    first=decisions[0]["utc"]
    t.update(first_llm_prepare_ms=event_delta(first,t["start_utc"]),post_persist_prepare_ms=(first-float(run["created"]))*1000)
    if row["group"]=="A":
        if jobs or extracts or any(x.get("type")=="memory_context" for e in decisions for x in proxy.users(e["messages"])):
            raise ValueError("A contract")
    elif jobs[0]["status"]!="COMPLETED" or not extracts:
        raise ValueError(row["group"]+" contract")


def extraction(group, messages, response, protocols=None):
    if protocols is None:
        protocols = {}
    try:
        texts, actual, protocol = parse_protocol(messages, response)
    except (KeyError, TypeError, IndexError, ValueError):
        raise ValueError(group + " protocol mismatch") from None
    if group in protocols and protocols[group] != protocol:
        raise ValueError(group + " protocol switched")
    if actual != group:
        raise ValueError(group + " protocol mismatch")
    protocols[group] = protocol
    return texts, protocol


def parse_protocol(messages, response):
    system, user = messages
    if system["role"] != "system" or user["role"] != "user" or not isinstance(system["content"], str):
        raise ValueError()
    scenes = "sceneKey" in system["content"]
    payload = json.loads(user["content"])
    result = json.loads(json.loads(response)["choices"][0]["message"]["content"])
    if isinstance(payload, list) and not scenes and "operations" not in result and isinstance(result["candidates"], list):
        return payload, "B", "candidates"
    if (isinstance(payload, dict) and isinstance(payload["inputs"], list)
            and isinstance(payload["existingMemories"], list) and "candidates" not in result
            and isinstance(result["operations"], list) and (scenes or "topicScene" not in payload)
            and all(isinstance(m, dict) and ("sceneKey" in m) == scenes
                    for m in payload["existingMemories"] + result["operations"])):
        texts = [turn["text"] for turn in payload["inputs"]]
        return (texts, "D", "operations_scene") if scenes else (texts, "C", "operations")
    raise ValueError()


def event_delta(timestamp, start):
    delta=timestamp-start
    if delta < -1.0:
        raise ValueError("invalid event clock skew")
    return delta*1000


def main():
    global db
    p=argparse.ArgumentParser()
    p.add_argument("--groups",default="A,B")
    p.add_argument("--cases",default="")
    p.add_argument("--mode",choices=["mock","real"],default="mock")
    p.add_argument("--judge",choices=["none"],default="none")
    args=p.parse_args()
    groups=args.groups.split(",")
    cases={c["case_id"]:c for c in common.cases()}
    ids=args.cases.split(",") if args.cases else list(cases)
    if not set(groups)<={"A","B","C","D"} or len(set(groups))!=len(groups) or not set(ids)<=cases.keys() or len(set(ids))!=len(ids):
        p.error("invalid selection")
    dest=Path("results")/uuid.uuid4().hex
    dest.mkdir(parents=True)
    print(dest,flush=True)
    manifest=json.loads(Path(".runtime/build.json").read_text())
    manifest.update(start=common.utc(),hashes=common.hashes_for_run(),mock_version=proxy.VERSION,parameters=vars(args),groups=groups,planned=len(groups)*len(ids),engineering_errors=0,observed_protocols={})
    db=pymysql.connect(host="127.0.0.1" if local else "mysql",port=23906 if local else 3306,user="bench",password="bench",database="bench",autocommit=True,cursorclass=pymysql.cursors.DictCursor)
    for n in range(90):
        try:
            request(app+"memories/settings",token=common.issue(1))
            break
        except OSError:
            if n==89: raise
            time.sleep(1)
    start=time.time()
    clock=request(base+"/clock",{})
    if clock["mode"]!=args.mode: raise ValueError("proxy mode mismatch")
    manifest["clock_offset_bounds_ms"]=[(clock["utc"]-x)*1000 for x in (time.time(),start)]
    if manifest["clock_offset_bounds_ms"][0]>1_000 or manifest["clock_offset_bounds_ms"][1]<-1_000:
        raise ValueError("clock skew")
    (dest/"manifest.json").write_text(common.dump(manifest))
    for group in groups:
        for cid in ids:
            c=cases[cid]
            uid=uuid.uuid4().int%(2**52)+10000
            row=dict(group=group,case_id=cid,user_id=uid,turns=[],case=c)
            try:
                sql("insert into users(id,nickname) values(%s,'bench')",uid)
                token=common.issue(uid)
                request(app+"memories/settings",{"enabled":group!="A"},token,"PUT")
                conv=str(uuid.uuid4())
                for i,s in enumerate(c["turns"]):
                    turn(row,s,conv,token,i,dest,manifest["observed_protocols"])
                row["before_query"]=snapshot(uid)
                turn(row,c["query"],str(uuid.uuid4()) if c["new_conversation"] else conv,token,i+1,dest,manifest["observed_protocols"])
                row["after_query"]=snapshot(uid)
            except Exception as exc:
                row["error"]=str(exc) or type(exc).__name__
                manifest["engineering_errors"]+=1
            print(group,cid,row.get("error","OK"),flush=True)
            with (dest/"details.jsonl").open("a") as f:
                print(common.dump(row),file=f)
    time.sleep(.6)
    users=[json.loads(line)["user_id"] for line in (dest/"details.jsonl").read_text().splitlines()]
    placeholders=",".join(["%s"]*len(users))
    manifest["job_counts"]=sql(f"select user_id,status,count(*) n from agent_memory_job where user_id in ({placeholders}) group by user_id,status",*users)
    manifest["end"]=common.utc()
    manifest["window"]=request(base+"/clock",{})
    (dest/"manifest.json").write_text(common.dump(manifest))
    from analyze import analyze
    analyze(dest)

if __name__=="__main__":
    main()

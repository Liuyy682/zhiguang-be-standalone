#!/usr/bin/env python3
"""双实例 Agent 故障注入与恢复采集。"""

import argparse
import http.client
import json
import os
import socket
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import quote, urlsplit

import pymysql

from common import token, POST_ID

API = "/api/v1/agent"
RESULT = Path("/results/recovery.jsonl")
CONTAINERS = {"a": "agentbench-a", "b": "agentbench-b"}
BASE = {"a": "http://a:8080", "b": "http://b:8080"}
SOCKET = os.getenv("DOCKER_SOCKET", "/var/run/docker.sock")
DB = dict(host="mysql", user="bench", password="bench", database="bench", autocommit=True,
          connect_timeout=5, cursorclass=pymysql.cursors.DictCursor)


class UnixConnection(http.client.HTTPConnection):
    def connect(self):
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(self.timeout)
        self.sock.connect(SOCKET)


def docker(name, action):
    if name not in CONTAINERS or action not in {"inspect", "kill", "start", "pause", "unpause"}:
        raise ValueError("Docker 操作超出固定实验容器白名单")
    path = (f"/containers/{CONTAINERS[name]}/json" if action == "inspect"
            else f"/containers/{CONTAINERS[name]}/{action}")
    conn = UnixConnection("localhost", timeout=10)
    conn.request("GET" if action == "inspect" else "POST", "/v1.41" + path)
    res = conn.getresponse()
    body = res.read()
    conn.close()
    if res.status not in (200, 204):
        raise RuntimeError(f"docker {action} {name}: HTTP {res.status} {body[:200]!r}")
    return json.loads(body) if action == "inspect" else None


def request(base, method, path, body=None, timeout=10):
    u = urlsplit(base)
    conn = http.client.HTTPConnection(u.hostname, u.port or 80, timeout=timeout)
    data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
    conn.request(method, path, data, {"Authorization": "Bearer " + token, "Content-Type": "application/json"})
    res = conn.getresponse()
    raw = res.read()
    conn.close()
    try:
        payload = json.loads(raw) if raw else None
    except ValueError:
        payload = {"raw": raw.decode(errors="replace")[:200]}
    return res.status, payload


def events(label):
    status, data = request("http://mock:8000", "GET", "/__mock/events?id=" + quote(label), timeout=5)
    if status != 200:
        raise RuntimeError(f"mock events HTTP {status}")
    return data.get("events", [])


def ip_map():
    result = {}
    for key in CONTAINERS:
        info = docker(key, "inspect")
        if info["Config"]["Labels"].get("com.docker.compose.project") != "agentbench":
            raise RuntimeError("实验容器标签不匹配")
        for network in info.get("NetworkSettings", {}).get("Networks", {}).values():
            ip = network.get("IPAddress")
            if ip:
                result[ip] = key
    return result


COUNTS = dict(run=30, task=30, backfill=5, resume=5)
TERMINAL = {'COMPLETED','STEP_LIMIT','FAILED'}

def restore():
    for key in BASE:
        state = docker(key, 'inspect')['State']
        if state['Paused']:
            docker(key, 'unpause')
        elif not state['Running']:
            docker(key, 'start')
    for base in BASE.values():
        for _ in range(120):
            try:
                if request(base,'GET',API+'/runs/not-a-uuid')[0] == 400:
                    break
            except OSError:
                pass
            time.sleep(1)
        else:
            raise TimeoutError(f'{base} 未就绪')

def snapshot(cur, rid):
    cur.execute("""SELECT r.status,r.decision_count,r.answer,r.recovery_count,r.fence,
        r.lease_owner,unix_timestamp(r.lease_until) AS expires,
        unix_timestamp(r.updated_at) AS updated,t.task_id,t.status AS task_status,
        t.attempts,t.fence AS task_fence,t.lease_owner AS task_owner,
        unix_timestamp(t.lease_until) AS task_expires,
        JSON_UNQUOTE(JSON_EXTRACT(t.result_json,'$.status')) AS quality
        FROM agent_run r LEFT JOIN agent_task t USING(user_id,run_id)
        WHERE r.user_id=1 AND r.run_id=%s""", (rid,))
    return cur.fetchone()

def window(state):
    if state['task_status']=='SUCCEEDED':
        return {'WAITING_TASK':'backfill','RESUME_PENDING':'resume'}.get(state['status'])

def collect(cur, record):
    scenario, rid = record['scenario'],record['run_id']
    short_window = scenario in ('backfill','resume')
    ips = ip_map()
    if short_window:
        docker('b','pause')
    if scenario=='task':
        if request('http://mock:8000','POST','/__mock/block-next-report',{'id':rid})[0]!=200:
            raise RuntimeError('无法设置阻塞点')
    kind = 'recover' if scenario=='run' else 'report'
    code,body = request(BASE['a'],'POST',API+'/runs',{'runId':rid,'message':f'{kind} {rid} {POST_ID}'})
    if code!=202:
        raise RuntimeError(f'提交失败 {code} {body}')
    deadline = time.monotonic()+120
    while time.monotonic()<deadline:
        state = snapshot(cur,rid)
        if state['status'] in TERMINAL:
            if short_window and state['status']=='COMPLETED':
                record.update(missed=True,before=state)
                return
            raise RuntimeError(f'注入前已终止 {state}')
        if short_window:
            if window(state)==scenario:
                target='a'
                break
            time.sleep(.001 if scenario=='resume' and state['task_status']=='SUCCEEDED' else .02)
            continue
        calls=events(rid)
        if len(calls)==2:
            if scenario=='run' and state['decision_count']==1 and calls[-1]['kind']=='decision':
                target=ips[calls[-1]['peer']]
                break
            if scenario=='task' and state['task_status']=='RUNNING' and calls[-1]['kind']=='report_generation':
                target=ips[calls[-1]['peer']]
                break
        time.sleep(.1)
    else:
        raise TimeoutError('未到达预期故障点')

    if not short_window:
        time.sleep((record['iteration']%5)*4)
    # 在隔离库锁定已经提交的交付状态，防止 Docker 发出信号前被再次领取。
    if short_window:
        cur.execute('START TRANSACTION')
        cur.execute('SELECT status FROM agent_run WHERE user_id=1 AND run_id=%s FOR UPDATE',(rid,))
        cur.fetchone()
    before=snapshot(cur,rid)
    record.update(before=before,target=target)
    if short_window and window(before)!=scenario:
        cur.execute('ROLLBACK')
        record['missed']=True
        return
    docker(target,'kill')
    if short_window:
        cur.execute('ROLLBACK')
    fault = datetime.fromisoformat(docker(target,'inspect')['State']['FinishedAt'].replace('Z','+00:00')).timestamp()
    record['fault_at']=fault
    if short_window:
        locked=snapshot(cur,rid)
        record['after_kill']=locked
        docker('b','unpause')
        if window(locked)!=scenario:
            record['missed']=True
            return
    expiry=before['task_expires' if scenario=='task' else 'expires']
    while time.time()-fault<360:
        state=snapshot(cur,rid)
        claimed = (state['attempts']>before['attempts'] if scenario=='task'
                   else state['fence']>before['fence'])
        if not short_window and claimed and 'takeover_ms' not in record:
            observed=time.time()
            record.update(takeover_ms=round((observed-fault)*1000),
                          scheduling_ms=round((observed-float(expiry))*1000),claim=state)
        if state['status'] in TERMINAL:
            break
        time.sleep(.1)
    calls=events(rid)
    answer=state['answer'] or ''
    record.update(final=state,events=calls,observed_ms=round((time.time()-fault)*1000))
    if state['status'] not in TERMINAL:
        record['error']='360s 内未见终态'
        return
    record['recovery_ms']=round((float(state['updated'])-fault)*1000)
    # Run 提交终态会清零 recovery_count，短暂的领取状态可由新模型请求时间补证。
    if scenario=='run' and len(calls)==3 and state['fence']>before['fence'] and 'takeover_ms' in record:
        observed=datetime.fromisoformat(calls[-1]['time']).timestamp()
        record['takeover_ms']=min(record['takeover_ms'],round((observed-fault)*1000))
        record['scheduling_ms']=record['takeover_ms']-round((float(expiry)-fault)*1000)
    if scenario=='run':
        valid=(answer=='answer-'+rid and state['fence']==before['fence']+1
               and len(calls)==3 and ips[calls[-1]['peer']]!=target and state['decision_count']==2)
    else:
        reports=[e for e in calls if e['kind']=='report_generation']
        valid=('可补充路线背景' in answer and rid in answer and state['quality']=='ok'
               and state['attempts']==len(reports)==(2 if scenario=='task' else 1))
        if scenario=='task':
            valid=valid and state['task_fence']>before['task_fence'] and ips[reports[-1]['peer']]!=target
    record['success']=bool(valid and state['status']=='COMPLETED')

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--scenario',required=True,choices=COUNTS)
    parser.add_argument('--limit',type=int)
    args=parser.parse_args()
    scenario=args.scenario
    existing=[json.loads(line) for line in RESULT.read_text().splitlines()] if RESULT.exists() else []
    done={r['iteration'] for r in existing if r['scenario']==scenario and not r.get('missed')}
    ip_map()
    restore()
    with pymysql.connect(**DB) as db, db.cursor() as cur, RESULT.open('a',buffering=1) as out:
        for index in range(1,min(args.limit or COUNTS[scenario],COUNTS[scenario])+1):
            if index in done:
                continue
            for attempt in range(6):
                record=dict(scenario=scenario,iteration=index,run_id=str(uuid.uuid4()),success=False)
                try:
                    collect(cur,record)
                except Exception as exc:
                    record['error']=str(exc)
                    if 'fault_at' not in record:
                        record['missed']=True
                    raise
                finally:
                    db.rollback()
                    print(json.dumps(record,default=str,ensure_ascii=False),file=out)
                    print(scenario,index,record.get('missed'),record['success'],record.get('takeover_ms'))
                    restore()
                if not record.get('missed'):
                    break
            else:
                raise RuntimeError('连续六次未命中故障窗口')

if __name__=='__main__':
    main()

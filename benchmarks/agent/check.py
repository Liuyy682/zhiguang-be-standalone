import json
import sys
import time
import urllib.request
from pathlib import Path
from common import token
import pymysql

name = sys.argv[1]
if name == 'ready':
    for host in sys.argv[2:]:
        for _ in range(120):
            try:
                with urllib.request.urlopen(f'http://{host}:8080/api/v1/agent/chat',timeout=2):
                    break
            except urllib.error.HTTPError as error:
                if error.code in (401,403,405):
                    break
                raise
            except OSError:
                time.sleep(1)
        else:
            sys.exit(f'{host} 未就绪')
    print(token)
    sys.exit()

root = Path('/results')
rows = [json.loads(line) for line in (root/f'{name}.log').read_text().splitlines()]
tasks = [x for x in rows if x['event']=='business_result']
summary, = [x for x in rows if x['event']=='summary']
group, mode, rate = name.split('-')
expected = {'smoke':(1,1),'burst':(300,8),'warm':(int(rate)*8//5,int(rate)*2//5),
            'steady':(int(rate)*8,int(rate)*2)}[mode]
actual = tuple(sum(x['kind']==k for x in tasks) for k in ('ordinary','report'))
print(name, '实际普通/报告', actual, '计划',expected,summary)
if summary['dropped_iterations'] or actual!=expected:
    sys.exit('请求数量不符')
if mode=='smoke' and not all(x['business_status']=='completed' and x['answer_valid'] and (x['kind']!='report' or '点赞 8' in x['answer']) for x in tasks):
    sys.exit('基线输出错误')
db = pymysql.connect(host='mysql',user='bench',password='bench',database='bench',autocommit=True)
ids = {x['run_id'] for x in tasks}
placeholders = ','.join(['%s'] * len(ids))
with db.cursor() as cur:
    for _ in range(360):
        cur.execute(f"SELECT COUNT(*) FROM agent_run WHERE run_id IN ({placeholders}) AND status NOT IN ('COMPLETED','FAILED','STEP_LIMIT')", tuple(ids))
        if not cur.fetchone()[0]:
            break
        time.sleep(1)
    else:
        sys.exit('队列未排空')
    cur.execute("SELECT run_id, JSON_UNQUOTE(JSON_EXTRACT(result_json,'$.status')) FROM agent_task WHERE status='SUCCEEDED'")
    quality = {rid:q for rid,q in cur if rid in {x['run_id'] for x in tasks}}
    (root/f'{name}.quality.json').write_text(json.dumps(quality))
    if mode=='smoke' and group != 'A' and list(quality.values()) != ['ok']:
        sys.exit('报告质量未达标')
    cur.execute("SELECT run_id,status,unix_timestamp(created_at),unix_timestamp(updated_at) FROM agent_run")
    (root/f'{name}.db.json').write_text(json.dumps([r for r in cur if r[0] in ids], default=str))

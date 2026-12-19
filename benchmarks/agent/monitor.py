"""每秒采样实验库和 Java 进程，Docker stats 另存原始输出。"""
import json
import os
import sys
import time
from pathlib import Path
import pymysql

name = sys.argv[1]
root = Path("/results")
db = pymysql.connect(host='mysql', user='bench', password='bench', database='bench', autocommit=True)
proc = Path('/proc/1')
ticks = os.sysconf("SC_CLK_TCK")
def cpu():
    stat = (proc / 'stat').read_text().split()
    return (int(stat[13])+int(stat[14])) / ticks

def threads():
    counts = dict(http=0, run=0, task=0, total=0)
    for path in (proc/'task').glob('*/comm'):
        try:
            thread = path.read_text()
        except ProcessLookupError:
            continue
        except FileNotFoundError:
            continue
        counts['total'] += 1
        for prefix, key in [('http-nio-', 'http'), ('AgentRun-', 'run'), ('AgentTask-', 'task')]:
            if thread.startswith(prefix):
                counts[key] += 1
    return counts

def states(table):
    with db.cursor() as cur:
        cur.execute(f"SELECT status,count(*) FROM {table} GROUP BY status")
        return dict(cur.fetchall())

prev, start = cpu(), time.monotonic()
with (root/f'{name}.stats.jsonl').open('w',buffering=1) as out:
    while not (root/f'{name}.stop').exists():
        now, current = time.monotonic(),cpu()
        data = dict(ts=time.time(), run=states('agent_run'), task=states('agent_task'),
                    mem_mb=int((proc/'statm').read_text().split()[1])*os.sysconf('SC_PAGE_SIZE')/1048576,
                    cpu=round(100*(current-prev)/(now-start),2),threads=threads())
        print(json.dumps(data),file=out)
        prev,start=current,now
        time.sleep(max(0,now+1-time.monotonic()))

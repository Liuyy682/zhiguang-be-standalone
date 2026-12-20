"""在宿主机编排独立 Docker Compose 项目。"""
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import os
import re
import subprocess
import sys
import time

os.chdir(Path(__file__).resolve().parent)
root = Path('results')
root.mkdir(exist_ok=True)


def compose(*args, output=False, check=True):
    return subprocess.run(['docker', 'compose', *args], check=check,
                          text=True, stdout=subprocess.PIPE if output else None)


def redis(*args):
    return compose('exec', '-T', 'redis', 'redis-cli', '--no-auth-warning',
                   '-a', 'bench', *args, output=True).stdout.strip()


def sources(start, path):
    log = compose('logs', '--no-color', '--since', start, 'app', output=True).stdout
    path.write_text(log)
    return re.findall(r'feed.public source=(\S+)', log)


def now():
    return datetime.now(timezone.utc).isoformat()


def launch(group):
    os.environ['GROUP'] = group
    compose('stop', 'app')
    if redis('FLUSHDB') != 'OK':
        sys.exit('隔离 Redis 初始化失败')
    # 初始化前 100 页的零计数，避免把冷计数重建的开销算入 Feed 查询。
    count = redis('EVAL', """
        for i=98000,99999 do
            redis.call('SET', 'cnt:v1:knowpost:10000000000000' .. i, string.rep(string.char(0),20))
        end
        return redis.call('DBSIZE')
    """, '0')
    if count != '2000':
        sys.exit('计数初始化失败')
    compose('up', '-d', '--force-recreate', 'app')


def probe(group):
    launch(group)
    start = now()
    result = compose('run', '--rm', '-T', 'tools', 'python', 'probe.py', group, check=False)
    hits = sources(start, root / f'{group}-probe.log')
    expected = ['db'] * 3 if group == 'A' else ['db', 'local', '3tier']
    if result.returncode or hits != expected:
        sys.exit(f'{group} 预检失败，命中路径 {hits}，暂停正式压测')
    if (root / f'{group}-db.json').read_bytes() != (root / 'C-db.json').read_bytes():
        sys.exit('不同构建首页结果不一致')


def fingerprint():
    digest = hashlib.sha256()
    for file in sorted([*Path('.').glob('*.py'), *Path('.').glob('*.sh'),
                        *(Path(f'.runtime/{g}.jar') for g in 'ABC'), Path('compose.yml'),
                        Path('seed.sql'), Path('load.js'), Path('../../db/schema.sql')]):
        if file.name != 'analyze.py':
            digest.update(file.read_bytes())
    stamp = root / 'fingerprint'
    if stamp.exists() and stamp.read_text() != digest.hexdigest():
        sys.exit('构建或实验参数已变化，请先归档 results 再重新运行')
    stamp.write_text(digest.hexdigest())


def benchmark(group, mode, rate, index):
    name = f'{group}-{mode}-{rate}-{index}'
    ok = root / f'{name}.ok'
    if ok.exists():
        return
    print(now(), name, flush=True)
    prefix = f'{name}-{time.time_ns()}'
    if mode == 'hot':
        # 等待 Caffeine 自然过期，再清除隔离库的目标页索引。
        if group != "A":
            time.sleep(16)
        slot = int(time.time() // 3600)
        keys = [f'feed:public:ids:20:{hour}:1:v2{suffix}'
                for hour in (slot, slot + 1) for suffix in ('', ':hasMore')]
        int(redis('DEL', *keys))
    else:
        warm = load(prefix + '-warm', mode, rate, 'warm')
        if warm is None:
            # 过载预热也保留正式采样，单独记录，不纳入有效对照。
            load(prefix, mode, rate, 'official')
            raise ValueError(f'{prefix} 预热过载')

    start = now()
    data = load(prefix, mode, rate, 'official')
    raw = root / f'{prefix}.log'
    hits = Counter(sources(start, raw))
    expected = rate if mode == 'hot' else rate * 180
    queries = raw.read_text().count('feed.query')
    if data is None:
        raise ValueError(f'{prefix} 正式负载过载')
    if sum(hits.values()) != expected or queries != hits['db']:
        raise ValueError(f'回源与请求统计不一致 {queries} {hits}')
    if group == 'A' and queries != expected or mode == 'hot' and not queries:
        raise ValueError('未验证冷回源')
    data.update(group=group, mode=mode, rate=rate, round=index, db=queries,
                local=hits['local'], redis=hits['3tier'] + hits['3tier(after-flight)'],
                raw=prefix)
    temp = ok.with_suffix('.tmp')
    temp.write_text(json.dumps(data))
    temp.replace(ok)


def load(name, mode, rate, phase):
    compose('run', '--rm', '-T', '-e', f'RUN={name}', '-e', f'MODE={mode}',
            '-e', f'VUS={rate}', '-e', f'RATE={rate}', '-e', f'PHASE={phase}',
            'k6', 'run', '-q', '--no-usage-report', '--log-format', 'raw',
            f'--console-output=/results/{name}.jsonl', '/load.js')
    rows = [json.loads(line) for line in (root / f'{name}.jsonl').read_text().splitlines()]
    summary, = [r for r in rows if r['event'] == 'summary']
    calls = [r for r in rows if r['event'] == 'feed_request']
    expected = rate if mode == 'hot' else rate * (30 if phase == 'warm' else 180)
    if (len(calls) != expected or summary['dropped_iterations'] or
            summary['http_requests'] != expected or not all(r['valid'] for r in calls)):
        if mode == 'mixed' and name.startswith('A-') and all(r['valid'] or r['status'] != 200 for r in calls):
            return None
        raise ValueError(f'{name} 请求缺失或业务校验失败')
    times = sorted(r['latency_ms'] for r in calls)
    starts = [r['started_at_ms'] for r in calls]
    elapsed = max(r['started_at_ms'] + r['latency_ms'] for r in calls) - min(starts)
    return dict(requests=expected, p95=times[(expected * 95 - 1) // 100],
                p99=times[(expected * 99 - 1) // 100], launch_ms=max(starts)-min(starts),
                rps=expected * 1000 / max(1, elapsed))


def main():
    action = sys.argv[1] if len(sys.argv) > 1 else 'probe'
    if action not in ('probe', 'all', 'hot', 'mixed'):
        sys.exit('用法 python3 run.py [probe|all|hot|mixed]')
    fingerprint()
    compose('up', '-d', '--wait', 'mysql', 'redis', 'elasticsearch')
    # 避免启动时自动回灌十万篇搜索文档，Feed 查询不使用搜索索引。
    compose('exec', '-T', 'elasticsearch', 'curl', '-fsS', '-XPUT',
            'http://localhost:9200/zhiguang_content_index/_doc/bench?refresh=true',
            '-H', 'Content-Type: application/json', '-d', '{}')
    for group in 'CBA':
        probe(group)
    if action == 'probe':
        return
    current = 'A'
    for mode, rates, count in [('hot', [50,100,200,500,1000], 10), ('mixed', [50,100,200], 3)]:
        if action not in (mode, 'all'):
            continue
        for group in ('ABC' if mode == 'hot' else 'CBA'):
            if all((root / f'{group}-{mode}-{rate}-{i}.ok').exists()
                   for rate in rates for i in range(1, count + 1)):
                continue
            if current != group or mode == 'mixed':
                current = group
                launch(group)
                compose('run', '--rm', '-T', 'tools', 'python', 'probe.py', group)
            for rate in rates:
                for index in range(1, count + 1):
                    try:
                        benchmark(group, mode, rate, index)
                    except (ValueError, subprocess.CalledProcessError) as error:
                        (root / f'{group}-{mode}-{rate}-{index}-{time.time_ns()}.failed').write_text(str(error))
                        if mode != 'mixed' or group != 'A' or '过载' not in str(error):
                            raise
                        time.sleep(30)
            subprocess.run([sys.executable, 'analyze.py'], check=True)
    subprocess.run([sys.executable, 'analyze.py'], check=True)


if __name__ == '__main__':
    main()

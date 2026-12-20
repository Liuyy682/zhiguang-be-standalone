"""在隔离网络中比较同一页的首次查询、本地命中和 Redis 重组结果。"""
import json
import sys
import time
import urllib.request
from pathlib import Path

group = sys.argv[1]
root = Path('/results')
for label in ['db', 'local', 'redis']:
    if label == 'redis':
        time.sleep(16)
    for attempt in range(90):
        try:
            with urllib.request.urlopen('http://app:8080/api/v1/knowposts/feed?page=1&size=20', timeout=15) as response:
                page = json.load(response)
            break
        except OSError:
            if label != 'db' or attempt == 89:
                raise
            time.sleep(1)
    (root / f'{group}-{label}.json').write_text(json.dumps(page, ensure_ascii=False, indent=2))
    print(label, [item['id'] for item in page['items']], flush=True)
    if label == 'db':
        first = page
        if len(page['items']) != 20 or page['page'] != 1 or not page['hasMore']:
            sys.exit('首页分页校验失败')
    elif first != page:
        sys.exit(f'{group} {label} 与首次查询结果不一致')

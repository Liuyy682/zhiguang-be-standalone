"""仅改动压测归档副本，保留公共 Feed 以外的全部代码。"""
from pathlib import Path
import sys
import textwrap

base, group = sys.argv[1:]
path = Path(base) / 'src/main/java/com/tongji/knowpost/service/impl/KnowPostFeedServiceImpl.java'
source = path.read_text()
begin = source.index('    public FeedPageResponse getPublicFeed(')
end = source.index('\n    }', begin)
body = source[begin:end]
query = 'List<KnowPostFeedRow> rows = mapper.listFeedPublic('
if group not in 'ABC' or len(group) != 1 or body.count(query) != 1:
    sys.exit('未知版本或回源位置发生变化')
if group in ('A', 'B'):
    cut = body.index('// 这个 localPageKey' if group == 'A' else '// 当上述两级缓存')
    db = body[body.index('// 数据库回源：'):].rstrip()
    if not db.endswith('}'):
        sys.exit('同步块结构发生变化')
    db = db[:-1].rstrip().replace('singleFlight.remove(idsKey);', '')
    if group == 'A':
        db = db[:db.index('FeedPageResponse respForCache')] + db[db.index('List<FeedItemResponse> enriched = enrich(items,'):]
        db = db.replace('localPageKey={} ', '').replace('localPageKey, safePage', 'safePage')
    body = body[:cut].rstrip() + '\n' + textwrap.indent(textwrap.dedent('            ' + db), '        ')
body = body.replace(query, 'log.info("feed.query");\n            ' + query)
path.write_text(source[:begin] + body + source[end:])

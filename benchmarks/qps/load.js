import http from 'k6/http';
import exec from 'k6/execution';
import { SharedArray } from 'k6/data';
import { Counter, Trend } from 'k6/metrics';

const BASE = (__ENV.BASE_URL || 'http://app:8080').replace(/\/$/, '');
const MODE = (__ENV.MODE || 'feed').toLowerCase();
const RATE = Number(__ENV.RATE || 100);
const DURATION = __ENV.DURATION || '25s';
const PRE_VUS = Number(__ENV.PRE_VUS || Math.max(20, Math.min(200, Math.ceil(RATE * 0.25))));
const MAX_VUS = Number(__ENV.MAX_VUS || Math.max(100, Math.min(600, Math.ceil(RATE * 0.8))));
const RUN = __ENV.RUN || `${MODE}-${RATE}`;
const SEED = Number(__ENV.SEED || 20261224);
const GRACE = __ENV.GRACE || '15s';
const PAIR_OFFSET = Number(__ENV.PAIR_OFFSET || 0);

const VALID_MODES = [
  'feed', 'detail', 'counter', 'like',
  'search', 'suggest', 'following', 'follow', 'me',
  'mixed',
];
if (!VALID_MODES.includes(MODE)) {
  throw new Error(`Invalid MODE: ${MODE}`);
}

const tokens = new SharedArray('tokens', () => JSON.parse(open('/runtime/tokens.json')));

function getAuthHeaders(uidIdx) {
  return { Authorization: `Bearer ${tokens[uidIdx]}` };
}

function getJsonAuthHeaders(uidIdx) {
  return {
    Authorization: `Bearer ${tokens[uidIdx]}`,
    'Content-Type': 'application/json',
  };
}

const KEYWORDS = [
  'Java', 'Spring', 'Redis', 'MySQL',
  'Kafka', 'Elasticsearch', 'Docker', 'Kubernetes',
  '高并发', '分布式锁', '缓存一致性', 'JVM调优',
  '索引优化', '微服务', '向量检索', '分片位图',
];
const PREFIXES = [
  'Java', 'Spring', 'Redis', 'MySQL',
  'Kafka', 'Elastic', 'Docker', 'Kuber',
  '高并发', '分布式', '缓存', 'JVM',
  '索引', '微服务', '向量', '分片',
];

const bizLatency = new Trend('biz_latency', true);
const bizOk = new Counter('biz_ok');
const bizFail = new Counter('biz_fail');

const EP_NAMES = ['feed', 'detail', 'search', 'suggest', 'counter', 'following', 'me', 'like', 'follow'];
const epMetrics = {};
for (const name of EP_NAMES) {
  epMetrics[name] = {
    latency: new Trend(`ep_${name}_latency`, true),
    ok: new Counter(`ep_${name}_ok`),
    fail: new Counter(`ep_${name}_fail`),
  };
}

export const options = {
  scenarios: {
    load: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: PRE_VUS,
      maxVUs: MAX_VUS,
      gracefulStop: GRACE,
      exec: 'runRequest',
    },
  },
  discardResponseBodies: false,
  noConnectionReuse: false,
  noVUConnectionReuse: false,
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

function mix32(n) {
  let x = (n + SEED) | 0;
  x = Math.imul(x ^ (x >>> 16), 0x45d9f3b);
  x = Math.imul(x ^ (x >>> 16), 0x45d9f3b);
  return (x ^ (x >>> 16)) >>> 0;
}

function activePostId(iter) {
  const x = mix32(iter);
  const offset = (x % 100) < 80 ? (x % 500) : 500 + (x % 4500);
  // 1000000000000099999 - offset
  const suffix = String(99999 - offset).padStart(5, '0');
  return `10000000000000${suffix}`;
}

function likePostId(idx) {
  // 500 hot seeded posts: 1000000000000099500..1000000000000099999
  const suffix = String(99500 + idx).padStart(5, '0');
  return `10000000000000${suffix}`;
}

function parseJsonSafe(res) {
  if (res.status !== 200) return null;
  try {
    return res.json();
  } catch (_) {
    return null;
  }
}

function record(ep, res, valid) {
  const dur = res.timings.duration;
  bizLatency.add(dur);
  if (valid) {
    bizOk.add(1);
  } else {
    bizFail.add(1);
  }
  if (MODE === 'mixed') {
    const m = epMetrics[ep];
    m.latency.add(dur);
    if (valid) m.ok.add(1);
    else m.fail.add(1);
  }
}

function doFeed(iter) {
  const x = mix32(iter);
  const page = (x % 100) < 80 ? (x % 5) + 1 : 6 + (x % 95);
  const res = http.get(`${BASE}/api/v1/knowposts/feed?page=${page}&size=20`, {
    timeout: '10s',
    tags: { ep: 'feed' },
  });
  const data = parseJsonSafe(res);
  const valid = data !== null && Array.isArray(data.items) && data.items.length === 20 && data.page === page;
  record('feed', res, valid);
}

function doDetail(iter) {
  const pid = activePostId(iter);
  const uidIdx = iter % 2000;
  const res = http.get(`${BASE}/api/v1/knowposts/detail/${pid}`, {
    headers: getAuthHeaders(uidIdx),
    timeout: '10s',
    tags: { ep: 'detail' },
  });
  const data = parseJsonSafe(res);
  const valid = data !== null && String(data.id) === pid && Boolean(data.title);
  record('detail', res, valid);
}

function doCounter(iter) {
  const pid = activePostId(iter);
  const uidIdx = iter % 2000;
  const res = http.get(`${BASE}/api/v1/counter/knowpost/${pid}?metrics=like,fav`, {
    headers: getAuthHeaders(uidIdx),
    timeout: '10s',
    tags: { ep: 'counter' },
  });
  const data = parseJsonSafe(res);
  const valid = data !== null && data.counts && data.counts.like !== undefined && data.counts.fav !== undefined;
  record('counter', res, valid);
}

function doLike(iter) {
  const seq = PAIR_OFFSET + iter;
  const pairIdx = seq % 1000000;
  const isUnlike = Math.floor(seq / 1000000) % 2 === 1;
  const uidIdx = pairIdx % 2000;
  const pid = likePostId(Math.floor(pairIdx / 2000));
  const action = isUnlike ? 'unlike' : 'like';
  const payload = JSON.stringify({ entityType: 'knowpost', entityId: pid });
  const res = http.post(`${BASE}/api/v1/action/${action}`, payload, {
    headers: getJsonAuthHeaders(uidIdx),
    timeout: '10s',
    tags: { ep: 'like' },
  });
  const data = parseJsonSafe(res);
  const valid = data !== null && data.changed === true && data.liked === !isUnlike;
  record('like', res, valid);
}

function doSearch(iter) {
  const kw = KEYWORDS[iter % KEYWORDS.length];
  const uidIdx = iter % 2000;
  const res = http.get(`${BASE}/api/v1/search?q=${encodeURIComponent(kw)}&size=20`, {
    headers: getAuthHeaders(uidIdx),
    timeout: '10s',
    tags: { ep: 'search' },
  });
  const data = parseJsonSafe(res);
  const valid = data !== null && Array.isArray(data.items) && data.items.length > 0;
  record('search', res, valid);
}

function doSuggest(iter) {
  const prefix = PREFIXES[iter % PREFIXES.length];
  const uidIdx = iter % 2000;
  const res = http.get(`${BASE}/api/v1/search/suggest?prefix=${encodeURIComponent(prefix)}&size=10`, {
    headers: getAuthHeaders(uidIdx),
    timeout: '10s',
    tags: { ep: 'suggest' },
  });
  const data = parseJsonSafe(res);
  const valid = data !== null && Array.isArray(data.items) && data.items.length > 0;
  record('suggest', res, valid);
}

function doFollowing(iter) {
  const targetUid = (iter % 500) + 1;
  const uidIdx = iter % 2000;
  const res = http.get(`${BASE}/api/v1/relation/following?userId=${targetUid}&limit=20&offset=0`, {
    headers: getAuthHeaders(uidIdx),
    timeout: '10s',
    tags: { ep: 'following' },
  });
  const data = parseJsonSafe(res);
  const valid = Array.isArray(data) && data.length === 20;
  record('following', res, valid);
}

function doFollow(iter) {
  const seq = PAIR_OFFSET + iter;
  const uidIdx = seq % 2000;
  const fromUid = uidIdx + 1;
  let toUid = 541 + (Math.floor(seq / 2000) % 1400);
  if (toUid === fromUid) {
    toUid = toUid === 1940 ? 1941 : toUid + 1;
  }
  const res = http.post(`${BASE}/api/v1/relation/follow?toUserId=${toUid}`, null, {
    headers: getAuthHeaders(uidIdx),
    timeout: '10s',
    tags: { ep: 'follow' },
  });
  const valid = res.status === 200 && res.body === 'true';
  record('follow', res, valid);
}

function doMe(iter) {
  const uidIdx = iter % 2000;
  const uid = uidIdx + 1;
  const res = http.get(`${BASE}/api/v1/auth/me`, {
    headers: getAuthHeaders(uidIdx),
    timeout: '10s',
    tags: { ep: 'me' },
  });
  const data = parseJsonSafe(res);
  const valid = data !== null && Number(data.id) === uid;
  record('me', res, valid);
}

function pickMixed(iter) {
  // Deterministic 100-slot shuffle matching 90% read / 10% write mix:
  // 30% feed, 20% detail, 15% search, 10% suggest, 8% counter, 5% following, 2% me, 7% like, 3% follow
  const b = mix32(iter) % 100;
  if (b < 30) return 'feed';
  if (b < 50) return 'detail';
  if (b < 65) return 'search';
  if (b < 75) return 'suggest';
  if (b < 83) return 'counter';
  if (b < 88) return 'following';
  if (b < 90) return 'me';
  if (b < 97) return 'like';
  return 'follow';
}

const DISPATCH = {
  feed: doFeed,
  detail: doDetail,
  counter: doCounter,
  like: doLike,
  search: doSearch,
  suggest: doSuggest,
  following: doFollowing,
  follow: doFollow,
  me: doMe,
};

export function runRequest() {
  const iter = exec.scenario.iterationInTest;
  if (MODE === 'mixed') {
    DISPATCH[pickMixed(iter)](iter);
  } else {
    DISPATCH[MODE](iter);
  }
}

export function handleSummary(data) {
  const m = data.metrics;
  const lat = m.biz_latency?.values || {};
  const httpDur = m.http_req_duration?.values || {};
  const testDurSec = (data.state?.testRunDurationMs || 1) / 1000.0;
  const reqs = m.http_reqs?.values?.count || 0;

  const out = {
    run: RUN,
    mode: MODE,
    target_rate: RATE,
    duration_cfg: DURATION,
    actual_duration_s: Number(testDurSec.toFixed(3)),
    http_reqs: reqs,
    achieved_rps: Number((reqs / Math.max(testDurSec, 0.001)).toFixed(2)),
    http_failed_count: m.http_req_failed?.values?.passes || 0,
    http_failed_rate: m.http_req_failed?.values?.rate || 0,
    dropped_iterations: m.dropped_iterations?.values?.count || 0,
    vus_max_used: m.vus_max?.values?.max || 0,
    biz_ok: m.biz_ok?.values?.count || 0,
    biz_fail: m.biz_fail?.values?.count || 0,
    latency_ms: {
      avg: lat.avg ?? httpDur.avg ?? null,
      min: lat.min ?? httpDur.min ?? null,
      p50: lat.med ?? httpDur.med ?? null,
      p90: lat['p(90)'] ?? httpDur['p(90)'] ?? null,
      p95: lat['p(95)'] ?? httpDur['p(95)'] ?? null,
      p99: lat['p(99)'] ?? httpDur['p(99)'] ?? null,
      max: lat.max ?? httpDur.max ?? null,
    },
    endpoints: {},
  };

  if (MODE === 'mixed') {
    for (const name of EP_NAMES) {
      const el = m[`ep_${name}_latency`]?.values;
      const eok = m[`ep_${name}_ok`]?.values?.count || 0;
      const efail = m[`ep_${name}_fail`]?.values?.count || 0;
      if (el || eok || efail) {
        out.endpoints[name] = {
          ok: eok,
          fail: efail,
          rps: Number(((eok + efail) / Math.max(testDurSec, 0.001)).toFixed(2)),
          p50: el?.med ?? null,
          p95: el?.['p(95)'] ?? null,
          p99: el?.['p(99)'] ?? null,
          max: el?.max ?? null,
        };
      }
    }
  }

  return {
    [`/results/${RUN}.summary.json`]: JSON.stringify(out, null, 2),
  };
}

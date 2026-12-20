import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';

const BASE = (__ENV.BASE_URL || 'http://app:8080').replace(/\/$/, '');
const MODE = (__ENV.MODE || 'hot').toLowerCase();
const VUS = Number(__ENV.VUS || 50);
const RATE = Number(__ENV.RATE || 50);
const PHASE = (__ENV.PHASE || 'official').toLowerCase();
const SEED = Number(__ENV.SEED || 20261220);
const EXPECTED_IDS = (__ENV.EXPECTED_IDS || '').split(',').map((id) => id.trim()).filter(Boolean);
const RUN = __ENV.RUN || `${MODE}-${PHASE}-${MODE === 'hot' ? VUS : RATE}-seed${SEED}`;
const WARMUP = '30s';
const OFFICIAL = '180s';
const GRACE = '30s';

if (!['hot', 'mixed', 'preflight'].includes(MODE)) throw new Error('MODE must be hot, mixed, or preflight');
if (MODE === 'hot' && ![50, 100, 200, 500, 1000].includes(VUS)) throw new Error('hot VUS must be 50, 100, 200, 500, or 1000');
if (MODE === 'mixed' && ![50, 100, 200].includes(RATE)) throw new Error('mixed RATE must be 50, 100, or 200');
if (MODE === 'mixed' && !['warm', 'official'].includes(PHASE)) throw new Error('mixed PHASE must be warm or official');

const duration = PHASE === 'warm' ? WARMUP : OFFICIAL;
const options = MODE === 'hot'
  ? { scenarios: { hot: { executor: 'per-vu-iterations', vus: VUS, iterations: 1, maxDuration: '60s', gracefulStop: GRACE, exec: 'request' } } }
  : MODE === 'mixed'
    ? { scenarios: { mixed: { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration, preAllocatedVUs: Math.max(50, RATE * 2), maxVUs: Math.max(200, RATE * 10), gracefulStop: GRACE, exec: 'request' } } }
    : { scenarios: { preflight: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: '30s', gracefulStop: GRACE, exec: 'request' } } };
export { options };

function pageFor(iteration) {
  // 32-bit integer mixing makes the page stream repeatable across independent invocations.
  let x = (iteration + SEED) | 0;
  x = Math.imul(x ^ (x >>> 16), 0x45d9f3b);
  x = Math.imul(x ^ (x >>> 16), 0x45d9f3b);
  x = (x ^ (x >>> 16)) >>> 0;
  const bucket = x % 100;
  return bucket < 80 ? (x % 5) + 1 : 6 + (x % 95);
}

function emit(row) {
  console.log(JSON.stringify({ event: 'feed_request', run: RUN, mode: MODE, phase: PHASE, seed: SEED, ...row }));
}

function subtractSmallInteger(decimal, amount) {
  const digits = decimal.split('').map(Number);
  let borrow = amount;
  for (let index = digits.length - 1; index >= 0 && borrow > 0; index -= 1) {
    const part = borrow % 10;
    borrow = Math.floor(borrow / 10);
    let value = digits[index] - part;
    if (value < 0) {
      value += 10;
      borrow += 1;
    }
    digits[index] = value;
  }
  if (borrow > 0) throw new Error('seed ID underflow');
  return digits.join('');
}

export function request() {
  const iteration = MODE === 'mixed' ? exec.scenario.iterationInTest : __ITER;
  // k6 可能在结束时刻额外启动一次迭代，固定每组请求序列长度。
  if (MODE === "mixed" && iteration >= RATE * (PHASE === "warm" ? 30 : 180)) return;
  const page = MODE === 'mixed' ? pageFor(iteration) : 1;
  const requestStarted = Date.now();
  const url = `${BASE}/api/v1/knowposts/feed?page=${page}&size=20`;
  const response = http.get(url, { timeout: '30s', tags: { mode: MODE, phase: PHASE, page: String(page) } });
  let data = null;
  let parseError = '';
  try { data = response.json(); } catch (error) { parseError = String(error); }

  let valid = response.status === 200 && data !== null && Array.isArray(data.items);
  let validation = valid ? '' : (parseError || `http_${response.status}_or_invalid_json`);
  if (valid && (data.page !== page || data.size !== 20 || data.items.length !== 20)) {
    valid = false;
    validation = `page_shape:page=${data.page},size=${data.size},items=${data.items.length}`;
  }
  if (valid) {
    const ids = data.items.map((item) => String(item.id));
    const firstId = subtractSmallInteger('1000000000000099999', (page - 1) * 20);
    const expected = Array.from({ length: 20 }, (_, index) => subtractSmallInteger(firstId, index));
    if (ids.some((id, index) => id !== expected[index])) {
      valid = false;
      validation = 'ids_not_equal_seeded_page_order';
    }
  }
  if (valid) {
    const ids = data.items.map((item) => String(item.id));
    const ordered = EXPECTED_IDS.length ? ids.every((id, index) => id === EXPECTED_IDS[index]) : true;
    if (EXPECTED_IDS.length && EXPECTED_IDS.length !== 20) {
      throw new Error('EXPECTED_IDS must contain exactly 20 comma-separated IDs');
    }
    if (!ordered) {
      valid = false;
      validation = 'ids_not_equal_expected_order';
    }
    if (valid && data.hasMore !== true) {
      valid = false;
      validation = 'page1_hasMore_not_true';
    }
  }
  check(response, { 'feed request valid': () => valid });
  emit({ iteration, page, scheduled_at_ms: MODE === 'mixed' ? iteration * 1000 / RATE : null,
    arrived_at: new Date(requestStarted).toISOString(), started_at_ms: requestStarted,
    latency_ms: response.timings.duration, status: response.status,
    valid, validation, item_count: data?.items?.length ?? null, first_id: data?.items?.[0]?.id ?? null,
    last_id: data?.items?.[data?.items?.length - 1]?.id ?? null });
}

export function handleSummary(data) {
  const dropped = data.metrics.dropped_iterations?.values?.count || 0;
  const started = data.metrics.iterations?.values?.count || 0;
  emit({ event: 'summary', started_iterations: started, dropped_iterations: dropped,
    http_requests: data.metrics.http_reqs?.values?.count || 0,
    http_failed: data.metrics.http_req_failed?.values?.passes || 0,
    latency_ms: data.metrics.http_req_duration?.values || {} });
  return {};
}

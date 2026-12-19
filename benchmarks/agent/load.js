import http from 'k6/http';
import exec from "k6/execution";
import { check, sleep } from 'k6';

const BASE = (__ENV.URL || 'http://a:8080').replace(/\/$/, '');
const GROUP = (__ENV.GROUP || 'A').toUpperCase();
const MODE = (__ENV.MODE || 'smoke').toLowerCase();
const RATE = Number(__ENV.RATE || 5); // 总任务/分钟
const TOKEN = __ENV.JWT || '';
const POST_ID = __ENV.POST_ID || '';
const DURATION = MODE === 'warm' ? '120s' : MODE === 'steady' ? '600s' : MODE === 'burst' ? '150s' : '1s';
const GRACE = '380s';

if (!['A', 'B', 'C'].includes(GROUP)) throw new Error('GROUP must be A, B, or C');
if (!['warm', 'steady', 'burst', 'smoke'].includes(MODE)) throw new Error('MODE must be warm, steady, burst, or smoke');
if (!TOKEN || !POST_ID) throw new Error('JWT and POST_ID are required');

const scenarios = MODE === 'smoke'
  ? { smoke: { executor: 'per-vu-iterations', vus: 2, iterations: 1, maxDuration: GRACE, gracefulStop: GRACE, exec: 'smoke' } }
  : MODE === 'burst'
    ? {
        ordinary: { executor: 'constant-arrival-rate', rate: 120, timeUnit: '1m', duration: DURATION, preAllocatedVUs: 90, maxVUs: 90, gracefulStop: GRACE, exec: 'ordinary' },
        burstReports: { executor: 'per-vu-iterations', vus: 8, iterations: 1, maxDuration: GRACE, startTime: '30s', gracefulStop: GRACE, exec: 'report' },
      }
    : {
        ordinary: { executor: 'constant-arrival-rate', rate: RATE * 0.8, timeUnit: '1m', duration: DURATION, preAllocatedVUs: Math.max(10, Math.ceil(RATE)), maxVUs: Math.max(50, RATE * 5), gracefulStop: GRACE, exec: 'ordinary' },
        reports: { executor: 'constant-arrival-rate', rate: RATE * 0.2, timeUnit: '1m', duration: DURATION, preAllocatedVUs: RATE === 30 ? 45 : Math.max(5, Math.ceil(RATE / 2)), maxVUs: Math.max(25, RATE * 3), gracefulStop: GRACE, exec: 'report' },
      };
export const options = { scenarios, summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'] };

const headers = { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/json' };
const uuid = () => crypto.randomUUID();
function record(payload) { console.log(JSON.stringify({ timestamp: new Date().toISOString(), run: __ENV.RUN || `${GROUP}-${MODE}-${RATE}`, group: GROUP, mode: MODE, ...payload })); }

function task(kind) {
  // 到达率计时器可能恰好在窗口结束时触发，限定每个场景的业务样本数。
  const minutes = MODE === "warm" ? 2 : 10;
  const count = MODE === "burst" ? (kind === "report" ? 8 : 300) : RATE * minutes * (kind === "report" ? 0.2 : 0.8);
  if (MODE !== "smoke" && exec.scenario.iterationInTest >= count) return;
  const iteration = __ITER;
  const id = uuid();
  const message = kind === 'report' ? `report ${id} ${POST_ID}` : `short ${id}`;
  const asynchronous = GROUP === 'C' || (GROUP === 'B' && kind === 'report');
  const path = asynchronous ? '/api/v1/agent/runs' : '/api/v1/agent/chat';
  const submittedAt = new Date().toISOString();
  const started = Date.now();
  const response = http.post(`${BASE}${path}`, JSON.stringify({ message, runId: id }), { headers, timeout: '90s', tags: { kind, group: GROUP } });
  const submitMs = response.timings.duration;
  let data = {};
  try { data = response.json() || {}; } catch (_) {}
  let status = data.status || '';
  let answer = data.answer || '';
  let polls = 0;
  let failureReason = "";
  let error = response.status !== (asynchronous ? 202 : 200) ? `http_${response.status}` : '';
  if (asynchronous && response.status === 202) {
    const runId = data.runId || id;
    const deadline = Date.now() + 360000;
    while (Date.now() < deadline) {
      sleep(0.5);
      polls += 1;
      const poll = http.get(`${BASE}/api/v1/agent/runs/${runId}`, { headers, timeout: '30s', tags: { kind, group: GROUP, poll: 'true' } });
      try { data = poll.json() || {}; } catch (_) { data = {}; }
      status = data.status || '';
      failureReason = data.errorMessage || '';
      answer = data.answer || '';
      if (['completed', 'failed', 'step_limit'].includes(status)) break;
    }
    if (!['completed', 'failed', 'step_limit'].includes(status)) error = 'poll_timeout';
  }
  const answerValid = kind === 'report' ? answer.includes('从北门出发') && answer.includes('可补充路线背景') && answer.includes(id) && answer.includes('共 1 张') && !answer.includes('分析 无') && answer.includes('评论：读取 2 条') && answer.includes('点赞 8') && answer.includes('收藏 3') : answer === 'answer-' + id;
  record({ event: 'business_result', scenario: __ENV.SCENARIO || `${GROUP}-${MODE}-${RATE}`, iteration,
    submitted_at: submittedAt, run_id: data.runId || id, task_id: '', target_container: '', kind,
    endpoint: path, http_status: response.status, submit_ms: submitMs, end_to_end_ms: Date.now() - started,
    poll_count: polls, business_status: status, failure_reason: failureReason, answer_valid: answerValid, answer, error });
  check(response, { 'request accepted': (r) => r.status === (asynchronous ? 202 : 200) });
}

export function ordinary() { task('ordinary'); }
export function report() { task('report'); }
export function smoke() { task(__VU === 1 ? 'ordinary' : 'report'); }
export function handleSummary(data) {
  const dropped = data.metrics.dropped_iterations ? data.metrics.dropped_iterations.values.count : 0;
  const started = data.metrics.iterations ? data.metrics.iterations.values.count : 0;
  record({ event: 'summary', dropped_iterations: dropped, started_iterations: started });
  return {};
}

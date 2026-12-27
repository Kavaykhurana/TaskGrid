import http from 'k6/http';
import { check, fail, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const base = (__ENV.BASE || 'http://api:8080') + '/api';
const submissions = new Counter('workflow_submissions');
const completed = new Counter('completed_tasks');
const latency = new Trend('queue_ms', true);
export const options = {
  vus: Number(__ENV.VUS || 4),
  iterations: Number(__ENV.RUNS || 24),
  thresholds: {
    checks: ['rate==1'], http_req_failed: ['rate==0'],
    workflow_submissions: ['count==' + Number(__ENV.RUNS || 24)],
    completed_tasks: ['count==' + 4*Number(__ENV.RUNS || 24)],
    queue_ms: ['p(95)>=0']
  }
};

function request(path, token, data) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = 'Bearer ' + token;
  const r = data === undefined
    ? http.get(base + path, { headers })
    : http.post(base + path, JSON.stringify(data), { headers });
  if (!check(r, { 'request accepted': res => res.status >= 200 && res.status < 300 })) {
    fail('HTTP ' + r.status + ' on ' + path);
  }
  return r.json();
}

export function setup() {
  const nonce = Date.now() + '-' + Math.random().toString(36).slice(2);
  const { token } = request('/auth/register', null, {
    email: 'load-' + nonce + '@example.com', password: 'Load!' + nonce
  });
  const workspace = '/workspaces/' + request('/workspaces', token)[0].id;
  const nodes = [1,2,3,4].map(i => ({
    id: 'n'+i, type: 'DELAY', x: 50, y: 120*i, config: { ms: 250 }
  }));
  const flow = request(workspace + '/workflows', token, {
    name: 'Worker scaling', definition: { nodes, edges: [] }
  });
  return { token, workspace, id: flow.id };
}

export default function ({ token, workspace, id }) {
  const run = request(workspace + '/workflows/' + id + '/runs', token, {});
  submissions.add(1);
  const deadline = Date.now() + 60000;
  while (Date.now() < deadline) {
    sleep(0.35);
    const detail = request(workspace + '/runs/' + run.id, token);
    if (detail.status === 'QUEUED' || detail.status === 'RUNNING') continue;
    if (!check(detail, { 'all four tasks succeeded': d =>
      d.status === 'SUCCEEDED' && d.tasks.length === 4 &&
      d.tasks.every(t => t.status === 'SUCCEEDED' && Number.isFinite(t.queueMs))
    })) fail('Invalid result for ' + run.id);
    completed.add(detail.tasks.length);
    for (const task of detail.tasks) latency.add(task.queueMs);
    return;
  }
  fail('Timed out on ' + run.id);
}

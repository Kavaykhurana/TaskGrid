# Deep functional audit

The audit used three subagents for browser controls, backend/security and infrastructure. A subagent usage limit interrupted delegation. The primary agent completed integration, corrected test assumptions, reran checks and owns these results.

## Local results

| Area | Exercised behavior | Result |
| --- | --- | --- |
| Java | Five graph/node checks, three HTTP user journeys, one worker recovery test | 9 tests passed, none skipped on Java 21 |
| Browser | Seven deep journeys plus three existing journeys in Chrome | 10 passed |
| Authentication | Registration, duplicate email, invalid login, reload, refresh rotation, replay rejection, logout, expired-session recovery | Passed |
| Organizations and teams | New organization/workspace, switch, invite existing account, update roles, remove member, prevent own demotion | Passed |
| Workspace authorization | Viewer/editor/admin permissions, unrelated workspace rejection, credential and audit access, stream closure after revocation | Passed |
| Library | Create, edit, delete, confirm/cancel deletion, optimistic version conflict, history and historical copy | Passed |
| Import/export | JSON download and reimport, invalid JSON/shape/IDs/edges and recoverable errors | Passed |
| Editor | Eight palette actions, fields and priorities, add by drag/drop, move nodes, connect both branch labels, disconnect, remove nodes | Passed |
| Canvas | Zoom in/out, fit, toggle interaction, draw an edge with handles | Passed |
| Scheduling and triggers | UTC cron, invalid cron, signed webhook URL, valid/invalid signature, deleted webhook, manual run | Passed |
| Execution | Dependencies, joins, selected and skipped branches, overlapping independent tasks, run input/output, history, inspector close/reopen | Passed |
| Cancellation and quotas | Cancel queued/running work, terminal states, workspace concurrency ceiling, reject cancellation after success | Passed |
| Failure handling | Three attempts, failed-run retry, explanation, safe errors, failed-load retry and alert dismissal | Passed |
| Live updates and layout | SSE reconnect, status refresh and layouts at 320, 375, 768 and 1440 pixels | Passed |
| HTTP node | Public HTTP execution previously tested live; private destinations rejected before credential lookup and DNS addresses checked | Passed for those cases |
| Credentials | Scoped host binding, encrypted values, no list disclosure, envelope tenant binding, escaped reflected-secret detection, delete | Passed |
| AI provider fixture | Real Spring AI request/response, valid graph preview, invalid graph rejected, text result, timeout after 20 seconds across three attempts | Passed |
| SMTP fixture | JavaMail delivered a message into the isolated SMTP capture server | Passed |
| OAuth fixture | HTTPS client-credentials exchange, encrypted import, actual enabled UI import/remove buttons | Passed |
| Worker crash | SIGKILL, heartbeat expiration, lease recovery and duplicate delivery fencing | Passed |
| Broker failure | Submit during RabbitMQ outage, restart, eventual completion, poison message and exhausted attempts to dead letters | Passed |
| Priority and scaling | Higher priority delivered first, three reachable worker replicas, twelve independent tasks with one attempt each | Passed |
| Storage | PostgreSQL checkpoints, Mongo output copies and seven-day TTL index | Passed; expiry itself was not observed over seven days |
| Redis | Heartbeats, rate counters, outage returns 503, limit returns 429 with Retry-After | Passed |
| Monitoring | Prometheus API and worker targets up, Grafana provisioned dashboard with six panels | Passed |

## Defects fixed

1. Malformed imports could enter the editor and break rendering. Validate node objects, IDs, coordinates, config shapes and edge references before opening.
2. Navigation and sign-out appeared available during loading but ignored clicks. Disable the affected controls until the request completes.
3. An unrelated run lookup returned a generic 400. Return 404 within an authorized workspace.
4. An open SSE stream could continue after membership removal. Recheck the captured actor before each event and terminate on revocation.
5. HTTP output reflection checks compared serialized text, missing escaped credentials. Inspect parsed keys and values before redaction.
6. Worker trigger gating read the process environment directly. Use the injected Spring configuration value.

Initial test failures also exposed incorrect test expectations for zero-based version numbering, accessible select labels and successful failure explanations. Those assertions were corrected without changing working product behavior.

## Repeat the checks

Use the repository's required Java 21. Set DOCKER_HOST to the current runtime socket if Testcontainers cannot detect it. Check that database tests are not skipped.

```sh
mvn -Dmaven.compiler.release=21 verify
docker build --target runtime -t taskgrid:local .
docker compose up -d --no-build --wait
cd frontend
LOCAL_CHROME=1 BASE_URL=http://localhost:8080 npm test -- --workers=1
cd ..
sh test-support/prepare.sh
python3 test-support/protocols.py
LOCAL_CHROME=1 node test-support/oauth-browser.cjs
API_PORT=18085 python3 test-support/failures.py
API_PORT=18085 python3 test-support/scaling.py
```

LOCAL_CHROME selects installed Chrome. Omit it after installing Playwright Chromium where appropriate. The isolated project is taskgrid-audit on port 18085. Fault tests affect only that project's containers. Generated fixture keys and the disposable account state are not committed. Pin DOCKER_CONTEXT when multiple sessions use different container runtimes.

## Scope boundaries

These results verify supported TaskGrid features and failure paths. They do not establish that arbitrary inputs or every possible external service will work. SMTP, AI and OAuth tests use controlled local protocol fixtures. Production provider accounts, deliverability, provider-specific scopes and expiry behavior still need their own credentials. The live Render service uses the in-process executor with persistent Neon PostgreSQL. Distributed infrastructure is tested through Compose. Scheduled work pauses while Render Free sleeps.

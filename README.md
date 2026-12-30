# TaskGrid

Build a directed workflow on a React Flow canvas, schedule it in UTC, or invoke it from a signed webhook. Search workflows by name, review recent activity and filter executions by status. Inspect task outputs, attempts and failures as the run progresses. The Java 21 backend uses Spring Boot 4, Hibernate, JDBC and Flyway.

![Visual editor with a connected three-step graph](docs/editor.png)

## Run locally

With Docker Compose v2 and port 8080 available, run

```sh
docker compose up --build
```

Open http://localhost:8080 and create an account. Leave the sample option checked to create a separate Northstar workspace with four branching workflows and eight real executions using synthetic inputs. Switch to My workspace for a blank library. Select **Prepare incoming data**, review the steps and choose **Save & run**. The first account in each personal workspace is its administrator. Invite existing accounts in Workspace. Each workspace belongs to an organization.

```sh
docker compose up -d --no-deps --wait --scale worker=3 worker
docker compose --profile monitoring up -d prometheus grafana
docker compose ps
```

Grafana is on localhost:3000, Prometheus on localhost:9090. The observer dashboard is readable anonymously on loopback. Replace local passwords before sharing the stack. Compose generates a signing and encryption secret in a persistent volume. Back up this volume with PostgreSQL. Removing volumes destroys state.

## Architecture

```mermaid
flowchart LR
  UI[React and TypeScript] <-->|REST and SSE| API[Identity, definitions and scheduler]
  API --> PG[(PostgreSQL)]
  API --> MQ[RabbitMQ priority queue]
  MQ --> Workers[Java worker replicas]
  Workers --> PG
  Workers --> Mongo[(MongoDB payload archive)]
  Workers --> Redis[(Redis heartbeats and limits)]
  API --> Redis
  Workers --> DLQ[Dead letters]
```

See [architecture, database schema, trade-offs and interview notes](docs/architecture.md) for message flow, crash recovery and delivery guarantees. A database lease fences duplicate completions. External side effects can repeat. A failed-run retry starts the full graph again. Schedules use six-field Spring cron in UTC. Missed ticks coalesce into one run after downtime.

![Completed run and task inspector](docs/run.png)

## API and trust boundaries

Explore [Swagger UI](http://localhost:8080/swagger-ui.html), [OpenAPI](http://localhost:8080/v3/api-docs) and [integration contracts](CONTRACT.md). POST an email and password to /api/auth/register or /api/auth/login. Use the returned token as a Bearer token and rotate the HttpOnly cookie with POST /api/auth/refresh. JWTs last 15 minutes. BCrypt protects passwords. Workspace membership is checked per request. Viewers can read runs, editors can execute and admins can manage membership and credentials. SSE streams reconnect periodically. Analytics cover the latest 100 runs.

Set the workspace credential named webhook and POST JSON to /api/hooks/{hook} with X-Signature equal to the lowercase hex HMAC-SHA256 over the exact UTF-8 body. Signatures do not prevent replay. Keep sensitive inputs out of graphs, prompts and run data. Credential values use AES-GCM with tenant, name and destination binding. HTTP nodes allow HTTPS only, pin public DNS results, reject redirects and restrict hosts via GRID_HTTP_HOSTS. Limit these to trusted providers. Each worker runs supported operations only. There is no user script evaluator.

Optional integrations use environment variables or a local ignored .env file. Never commit real values.

* GRID_AI_KEY enables Spring AI OpenAI calls. Otherwise simple keyword rules create draft graphs and text steps return excerpts. Review generated recipients, hosts and schedules before saving. Saving a schedule activates it. AI prompts and input can leave the system when configured.
* GRID_OAUTH_WORKSPACE, GRID_OAUTH_TOKEN_URL, GRID_OAUTH_CLIENT_ID, GRID_OAUTH_CLIENT_SECRET and GRID_OAUTH_HOST configure a client credentials grant for one workspace. Reconnect when the external token expires. Configure the allowed HTTP host too.
* SPRING_MAIL_HOST, SPRING_MAIL_USERNAME and SPRING_MAIL_PASSWORD select an SMTP relay. Configure port, authentication and TLS for your provider. No mail provider is included.

## Verify

```sh
mvn -Dmaven.compiler.release=21 verify
cd frontend
npm ci && npm run build
npx playwright install chromium
npm test
cd ..
docker run --rm -i --network taskgrid_default grafana/k6:latest run --quiet - < bench/run.js
```

Tests require Docker for Testcontainers and a running Compose stack for Playwright and k6. On macOS with Docker Desktop, export DOCKER_HOST=unix://$HOME/.docker/run/docker.sock and TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock if container detection fails. Check that RecoveryTest runs. LOCAL_CHROME=1 selects installed Chrome.

## Measured local performance

One short closed-loop k6 run per configuration, four virtual users, 24 submissions each, four independent 250 ms delays per workflow. Each worker has four consumers. Rates include polling and setup. Queue wait measures SQL ready-to-start time including dispatch. These are observed rates under this workload, not saturation estimates.

| Worker replicas | Workflows/s | Tasks/s | Queue p95 | Failed HTTP |
| --- | ---: | ---: | ---: | ---: |
| [1](bench/one-worker.txt) | 3.62 | 14.49 | 760.28 ms | 0/96 |
| [3](bench/three-workers.txt) | 4.99 | 19.96 | 420.26 ms | 0/73 |

## Render

[Open TaskGrid](https://taskgrid-xeug.onrender.com). The Render web service uses persistent PostgreSQL on Neon Free. There is no local database fallback. On a new Blueprint deployment supply these secret environment variables from a dedicated Neon project.

* SPRING_DATASOURCE_URL uses the direct host in `jdbc:postgresql://HOST:5432/DATABASE?sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory`
* SPRING_DATASOURCE_USERNAME and SPRING_DATASOURCE_PASSWORD hold the database role and password.
* Keep GRID_SECRET stable across releases for encrypted credentials and signing keys.

Flyway initializes the database. The alternative render-managed.yaml provisions Render PostgreSQL where capacity permits. GitHub Actions runs Maven, the UI build, Compose, Playwright and k6. Verify /actuator/health and run a template after deployment.

Render uses GRID_MODE=all, a four-thread executor and PostgreSQL. The free web service can sleep, delaying scheduled runs until it wakes. Polling keeps Neon active while the app runs and consumes free compute hours. For independent workers, RabbitMQ, Redis and MongoDB, use the distributed Compose configuration. Keep worker ports internal.

Live SMTP, OAuth and AI providers require separate credentials. Review egress, backups, retention, public registration and metrics access before production use.

The [deep functional audit](docs/deep-testing.md) records the expanded browser, backend, provider and failure checks. Repeat isolated fault and provider tests using [test-support](test-support/README.md).

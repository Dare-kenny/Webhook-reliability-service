# Webhook reliability service

Payment providers send webhooks to tell your server that someone paid. This service checks what your code does
when they arrive twice, late, in the wrong order or faked. Paste one webhook's JSON and your test secret, and it
sends the difficult versions to your test server. Then it reports what your server refused and where to check the money.

You do not change your code, or any setting at your provider. It works with any provider that signs the whole
webhook with HMAC, or sends a fixed token. Use test-mode data only.

It can also receive webhooks for you and deliver them with retries, through the API.

![A test report: fake webhooks were refused, and it says which payments to look up](docs/images/report.png)

- **No webhook is lost.** In [load tests](docs/load-tests.md) the service was killed twice while busy, and every
  webhook still arrived.
- **It runs for free,** on [Cloudflare, Render and Neon](docs/project-plan.md#running-it-for-0), or fully on your
  own computer.
- **Every choice is explained** in the [design decisions](docs/design-decisions.md).

**Try it:** https://webhook-reliability-service.onrender.com. After a quiet time it takes 1 to 2 minutes to wake up.

```
provider -> worker/ (Cloudflare Worker + Queue) -> service/ (Spring Boot + Postgres) -> your handler
```

## Run it locally

You need Docker, Node 22.19 or later and a GitHub account. No Cloudflare account is needed.

Create a GitHub OAuth app (Settings, Developer settings, OAuth Apps) with the homepage
`http://localhost:8080` and the callback `http://localhost:8080/login/oauth2/code/github`. Then copy
`.env.example` to `.env` and fill in the client ID and secret.

```sh
docker compose up --build        # service on :8080, Postgres on :5433

cd worker
npm install
cp .dev.vars.example .dev.vars
npm run dev                      # Worker and a local queue on :8787
```

Open http://localhost:8080 and sign in. You can run the tests there: see
[using the service](docs/using-the-service.md#in-the-dashboard). The rest of this section uses the API
instead, so create an API key on the Account page.
Get your verification code with it, then start the example handler in another terminal:

```sh
curl localhost:8080/api/me -H "Authorization: Bearer YOUR_KEY"
node examples/handler.mjs YOUR_VERIFICATION_CODE
```

Create an endpoint, then verify it using the `id` from the reply. The service runs in Docker, so it
reaches your machine as `host.docker.internal`:

```sh
curl localhost:8080/api/endpoints \
  -H "Authorization: Bearer YOUR_KEY" -H "Content-Type: application/json" \
  -d '{"name":"my shop","targetUrl":"http://host.docker.internal:3000/webhook"}'
curl -X POST localhost:8080/api/endpoints/ENDPOINT_ID/verify -H "Authorization: Bearer YOUR_KEY"
```

Send a webhook using the `ingestKey` from the reply, then look at its history using the `id`:

```sh
curl localhost:8787/in/INGEST_KEY -d '{"event":"payment.success"}'
curl localhost:8080/api/events/EVENT_ID -H "Authorization: Bearer YOUR_KEY"
```

| Request | What it does |
| --- | --- |
| `POST /api/endpoints` | Adds a target URL and returns its ingest key |
| `GET /api/endpoints` | Lists your endpoints |
| `POST /api/endpoints/{id}/verify` | Checks that you control the target, with a file or `?method=DNS`. Nothing is sent before this |
| `PATCH /api/endpoints/{id}` | Renames an endpoint |
| `DELETE /api/endpoints/{id}` | Deletes an endpoint with its events, settings and reports |
| `GET /api/me` | Shows your GitHub login and verification code |
| `GET /api/events?endpointId=` | Lists 50 events, newest first, with their status. Add `&before=` and the last ID for older ones |
| `GET /api/events/{id}` | Shows an event with every delivery and attempt |
| `GET /api/events/{id}/content` | Shows the headers and body as they arrived |
| `POST /api/events/{id}/replay` | Delivers an event again |
| `GET /api/signature-presets` | Lists ready-made signature settings |
| `PUT /api/endpoints/{id}/signature` | Saves your test secret and how your provider signs webhooks |
| `GET /api/endpoints/{id}/test-setup` | Shows the saved signature settings, without the secret |
| `POST /api/endpoints/{id}/attack-runs` | Starts the attack tests |
| `GET /api/endpoints/{id}/attack-runs` | Lists the latest 50 runs with their results counted |
| `GET /api/attack-runs/{id}` | Shows progress, then the report |

For the attack tests, follow [using the service](docs/using-the-service.md#run-the-attack-tests).

## Tests

```sh
cd service && ./mvnw test                      # JDK 21, and Docker for Testcontainers
cd worker && npm test && npm run typecheck
cd dashboard && npm install && npm test        # The main journey in Chrome, on a separate copy in Docker
node loadtest/run.mjs                          # Heavy traffic and crashes, about 5 minutes
```

GitHub runs all but the last on every push.

## See the charts

Prometheus collects numbers from the service and Grafana draws them. Both are free, run in Docker, and start
only when you ask:

```sh
docker compose --profile monitoring up --build -d
```

Open http://localhost:3001. The charts show webhooks received and delivered, how many are waiting and how
late they are, how quickly servers answer, failed tries, and test results. Point at the `i` beside a
title to see what it means. To stop only the charts:

```sh
docker compose stop prometheus grafana
```

## Work on the dashboard

`docker compose up --build` already includes it. To see changes as you make them, leave that running, sign
in on port 8080, then open http://localhost:5173:

```sh
cd dashboard && npm install && npm run dev
```

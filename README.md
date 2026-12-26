# Webhook reliability service

Catches test payment webhooks, delivers them with retries, and keeps a full history of every attempt.
Attack tests for webhook handlers come next. See the [project plan](docs/project-plan.md) and the
[design decisions](docs/design-decisions.md).

**Status:** in progress, stage 1 of 4. Use test-mode data only.

```
provider -> worker/ (Cloudflare Worker + Queue) -> service/ (Spring Boot + Postgres) -> your handler
```

## Run it locally

You need Docker and Node 22.19 or later. No Cloudflare account is needed.

```sh
docker compose up --build        # service on :8080, Postgres on :5433

cd worker
npm install
cp .dev.vars.example .dev.vars
npm run dev                      # Worker and a local queue on :8787
```

Create an endpoint. The service runs in Docker, so it reaches your machine as `host.docker.internal`:

```sh
curl localhost:8080/api/endpoints \
  -H "Authorization: Bearer local-admin-token-change-me" -H "Content-Type: application/json" \
  -d '{"name":"my shop","targetUrl":"http://host.docker.internal:3000/webhook"}'
```

Send a webhook using the `ingestKey` from the reply, then look at its history using the `id`:

```sh
curl localhost:8787/in/INGEST_KEY -d '{"event":"charge.success"}'
curl localhost:8080/api/events/EVENT_ID -H "Authorization: Bearer local-admin-token-change-me"
```

| Request | What it does |
| --- | --- |
| `POST /api/endpoints` | Adds a target URL and returns its ingest key |
| `GET /api/endpoints` | Lists endpoints |
| `GET /api/events?endpointId=` | Lists the latest events for an endpoint |
| `GET /api/events/{id}` | Shows an event with every delivery and attempt |
| `POST /api/events/{id}/replay` | Delivers an event again |

## Tests

```sh
cd service && ./mvnw test                      # JDK 21, and Docker for Testcontainers
cd worker && npm test && npm run typecheck
```

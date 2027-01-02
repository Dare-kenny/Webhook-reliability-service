# Webhook reliability service

A public portfolio project: a free service that helps developers in Nigeria
prove their payment webhook handlers survive real-world failures.
It replaces the earlier payment ledger idea, which is dropped.

- Repo: https://github.com/Dare-kenny/Webhook-reliability-service
- Full plan: docs/project-plan.md. Read it before starting work.

The owner is a backend developer (Java, Spring Boot, NestJS).

## Stack

- From the plan: Java 21, Spring Boot, Postgres (Neon), Cloudflare Workers
  and Queues, Render. k6 for load tests.
- Also:
  jOOQ, Flyway, Testcontainers, Docker, Prometheus, Grafana.

## Rules

- Always ask the owner for the branch name. Never make one up.
- Don't push to GitHub. The owner does that.
- Don't use em dashes in documents or code comments.
- A code comment is at most 2 lines, counting its opening and closing marks. Longer reasons go in
  docs/design-decisions.md. A commit message is at most 3 lines.
- Write this fresh. Don't copy code from the owner's company project.
- Explain each design decision so the owner can defend it in an interview.
- Everything must be free, and it must be possible to run it all locally. Before building on a hosted
  tool or feature, find its official page saying it is free, and add it to docs/project-plan.md.
- Accept test-mode webhook data only.

## Status

Update this section as work moves forward.

- Done: stage 1 (receive, store, deliver and retry, for any provider), in service/ and worker/.
  Committed to Foundation. Not deployed yet.
- Built: stage 2 (accounts, tenant isolation, URL ownership, per-user limits), on
  creating-User-Accounts. Committed, not deployed. Uses GitHub sign-in with API keys, as approved.
- Built: stage 3 (attack tests for any provider, report), on attack-tests.
  Committed, not deployed. Needs SECRETS_KEY and INGEST_KEY_SECRET in the environment.
- In progress: stage 4 (dashboard, monitoring, load tests, launch), on dashboard-implementation, as
  approved in docs/stage-4-plan.md. Step 1 (API gaps) is committed. Step 2 (dashboard,
  in dashboard/) is committed. Step 3 (safety before
  launch) is committed. Step 4 (monitoring, in monitoring/) is committed.
  Step 5 (load tests, in loadtest/) is committed. Step 6 (launch): the service is
  live at https://webhook-reliability-service.onrender.com and the Worker is deployed. Next: the
  Worker needs its two secrets and a new deploy (docs/launch.md step 7), then a full online test (step 8).
- Built: proof of a server with GitHub or DNS, without code changes (decision 48), on dashboard-implementation.
  The owner must register a GitHub App before the GitHub way appears online (docs/launch.md).
- Built: paste-only dashboard (decisions 49 and 50), on dashboard-implementation. The dashboard no longer shows logs or
  a webhook address. The Worker, queue, deliveries and load tests are kept, unused by the dashboard, until the owner
  has tried this on a real app and decides whether to delete them. Logs pages: dashboard/src/pages/Webhook(s).tsx.
- Never ask developers to change their code to use the service. The page that counted credits was removed for
  this reason (decision 24). Code stays only as the last way to prove a server.
- Dashboard look, from the owner: React, one solid colour, no gradients, no purple, no matching cards,
  no italics.
- The service must work with any payment provider. Developers do not choose a provider: webhooks are
  signed in every way in SignaturePresets. Provider names appear only there, never in samples or core code.
- Design: docs/design-decisions.md. The stage 1 schema was rebuilt from the plan because the approved
  one was not saved in the repo, so the owner should check V1__stage_1.sql before the first deploy.
- Later: deploy to Neon, Render and Cloudflare. RECEIVE_URL on Render must be the Worker's address.
  INGEST_KEY_SECRET must be the same in Render and the Worker, and never change after launch.
  Render's health check path is /livez. Do not set MANAGEMENT_SERVER_PORT there (decision 42).

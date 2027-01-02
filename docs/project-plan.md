# Webhook reliability service: project plan

25 December 2026 · Akinrogunde Damilare

A free service that helps developers in Nigeria prove their payment webhook handlers survive real-world failures.

## What it does

Payment providers send webhooks to say money has moved. If an app misses one or handles it twice, someone loses money. The service does three things:

1. **Catch** test webhooks, even when the developer's server is down.
2. **Deliver** them with retries, replay and a full delivery history.
3. **Attack** the developer's handler with duplicates, forged signatures, late events and wrong ordering, then give a pass/fail report.

Hookdeck and Svix already cover catching and delivering, and both have free tiers. The attack tests are the selling point. For example, [Monnify's sandbox does not sign its webhooks](https://hookdeck.com/webhooks/platforms/guide-to-monnify-webhooks-features-and-best-practices), so developers cannot properly test signature checks there. This service could send signed ones.

In January 2027 the dashboard was reduced to the third part. Developers paste a webhook and run the tests, with no
settings to change at their provider. Catching and delivering still work, but only through the API: see
[decision 49](design-decisions.md#49-developers-paste-a-webhook-and-nothing-else-is-needed).

## How results are checked

The service only sees the handler's reply, such as `200 OK`. It cannot see whether a customer was credited twice, because that happens in the developer's database.

So the report passes or fails only what the reply can prove, such as a fake webhook that was refused. For the
rest it gives the developer a payment reference to look up, and says how many times it should be credited.

An earlier version asked the developer to add a small page that counted credits. It was removed so that nobody has
to change their code: see [decision 24](design-decisions.md#24-tests-are-judged-by-replies-and-the-developer-checks-the-money).

## What it proves

- **Scalability:** queues, parallel workers, backoff, dead-letter handling, and limits so one user cannot slow down everyone else.
- **Security:** encrypted secrets, tenant isolation, signature checks and blocked requests to private networks. Users must prove they own a URL before the service attacks it.
- **Reliability:** a test that kills a worker mid-delivery and shows that no event is lost.

## Running it for $0

Every part runs on a free plan, within limits that suit an early public service.

```mermaid
flowchart LR
    P["Payment provider<br/>Sends a test webhook"] --> W["Cloudflare Worker<br/>Accepts it straight away"]
    W --> Q["Cloudflare Queue<br/>Holds it for up to 24 hours"]
    Q -->|wakes it if asleep| J["Java service on Render<br/>Delivers, retries and attacks"]
    J --> D["Developer server<br/>Runs the webhook handler"]
    J <--> N[("Neon Postgres<br/>Events, attempts, reports")]
```

Render's free service sleeps, so Cloudflare accepts and holds events until the Java service wakes. Deliveries may be late. An event could still be lost if the Java service stays down for more than 24 hours.

Checked against each tool's own pages on 28 December 2026.

| Part | Free option | Main limit | If the limit is reached |
| --- | --- | --- | --- |
| Receiving webhooks | [Cloudflare Workers](https://developers.cloudflare.com/workers/platform/limits/) | 100,000 requests a day | Errors until midnight UTC |
| Limit per address | [Cloudflare Durable Objects](https://developers.cloudflare.com/durable-objects/platform/pricing/) | 100,000 requests a day | Errors until midnight UTC |
| Queue | [Cloudflare Queues](https://developers.cloudflare.com/queues/platform/pricing/) | 10,000 operations a day, roughly 3,300 webhooks | Not stated |
| Wake-up call | [Cloudflare Cron Triggers](https://developers.cloudflare.com/workers/platform/limits/) | 5. We use 1 | Does not apply |
| Java service | [Render](https://render.com/docs/free) | 750 hours and [5 GB sent](https://render.com/pricing) a month | Paused until next month, if no payment card was added |
| Proof with GitHub | [GitHub App](https://docs.github.com/en/apps/github-marketplace/github-marketplace-overview/about-github-marketplace-for-apps) | [5,000 requests an hour](https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api) for each user | Users can prove it another way |
| Database | [Neon Postgres](https://neon.com/docs/introduction/plans) | 1 GB, and 100 CU-hours a month (400 hours at the smallest size) | Paused, or refuses new data. No card needed |

The 3,300 figure is an estimate based on three queue operations for each webhook. By our estimate, waking
every 30 minutes uses about 400 of Render's 750 hours and 260 of Neon's 400, before any real use.

These run on your own computer or on GitHub:

| Tool | Why it is free |
| --- | --- |
| [Docker Desktop](https://docs.docker.com/subscription/desktop-license/) | Free for personal use and non-commercial open source projects |
| [Prometheus](https://github.com/prometheus/prometheus), [Grafana](https://github.com/grafana/grafana), [k6](https://github.com/grafana/k6) | Open source. We do not use their paid cloud versions |
| [jOOQ](https://www.jooq.org/download/) | The Open Source Edition is free and supports the latest Postgres |
| [Flyway](https://www.red-gate.com/products/flyway/editions/) | The Community edition is free for individual developers |
| [GitHub Actions](https://docs.github.com/en/billing/concepts/product-billing/github-actions) | Free for public repositories |

Higher load can be shown with k6 on a laptop.

**Accept test-mode data only at first.** Live webhooks contain real customer details, which bring legal and security duties.

## Build order

1. Receive, store, deliver and retry events for one provider.
2. Add accounts, tenant isolation and URL ownership checks.
3. Add the attack tests and the report.
4. Add the dashboard, monitoring and load tests, then launch publicly.

Stage 1 can go on a CV as "In progress". The goal after launch is 10 developers using it.

## Open decisions

- [ ] Project and repo name
- [ ] Branch name for the first version
- [ ] Which payment provider to support first

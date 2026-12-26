# Webhook reliability service: project plan

25 December 2026 · Akinrogunde Damilare

A free service that helps developers in Nigeria prove their payment webhook handlers survive real-world failures.

## What it does

Payment providers send webhooks to say money has moved. If an app misses one or handles it twice, someone loses money. The service does three things:

1. **Catch** test webhooks, even when the developer's server is down.
2. **Deliver** them with retries, replay and a full delivery history.
3. **Attack** the developer's handler with duplicates, forged signatures, late events and wrong ordering, then give a pass/fail report.

Hookdeck and Svix already cover catching and delivering, and both have free tiers. The attack tests are the selling point. For example, [Monnify's sandbox does not sign its webhooks](https://hookdeck.com/webhooks/platforms/guide-to-monnify-webhooks-features-and-best-practices), so developers cannot properly test signature checks there. This service could send signed ones.

## How results are checked

The service only sees the handler's reply, such as `200 OK`. It cannot see whether a customer was credited twice, because that happens in the developer's database.

To check this, the developer adds a small test-only address (a check endpoint) to their server. After an attack, the service asks it how many times a payment was credited:

```
GET /webhook-test/credits?reference=test_123

{ "reference": "test_123", "credits": 1 }
```

- **One credit** after a duplicate webhook is a pass. Two or more is a fail.
- **No check endpoint** means the report judges replies only and marks the duplicate test "Check this yourself".
- **Safety:** the endpoint runs on test servers only, accepts only requests signed by the service, and returns no customer details.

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

| Part | Free option | Main limit |
| --- | --- | --- |
| Receiving events | [Cloudflare Workers](https://developers.cloudflare.com/workers/platform/pricing/) | 100,000 requests a day |
| Queue | [Cloudflare Queues](https://developers.cloudflare.com/workers/platform/pricing/) | 10,000 operations a day, roughly 3,000 events |
| Main service (Java 21, Spring Boot) | [Render](https://render.com/docs/free) | Sleeps after 15 idle minutes, takes about a minute to wake |
| Database | [Neon Postgres](https://neon.com/faqs/free-plan-limits-and-quotas) | 1 GB of storage per project |

The 3,000 figure is an estimate based on about three queue operations per event. Higher load can be shown with k6 on a laptop.

**Accept test-mode data only at first.** Live webhooks contain real customer details, which bring legal and security duties.

## Build order

1. Receive, store, deliver and retry events for one provider.
2. Add accounts, tenant isolation and URL ownership checks.
3. Add the attack tests, support for the check endpoint, and the report.
4. Add the dashboard, monitoring and load tests, then launch publicly.

Stage 1 can go on a CV as "In progress". The goal after launch is 10 developers using it.

## Open decisions

- [ ] Project and repo name
- [ ] Branch name for the first version
- [ ] Which payment provider to support first
- [ ] Final format of the check endpoint (settle before stage 3)

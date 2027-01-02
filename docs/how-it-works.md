# How the service works, step by step

This follows one test webhook from the payment provider to a developer's server. The attack
tests are described after step 9, and the last section covers what is planned.

For the reasons behind each choice, see [design-decisions.md](design-decisions.md).

```mermaid
sequenceDiagram
    participant P as Payment provider
    participant W as Cloudflare Worker
    participant Q as Cloudflare Queue
    participant S as Java service
    participant DB as Postgres
    participant H as Developer's handler
    P->>W: POST /in/{ingestKey}
    W->>Q: Queue the event
    W-->>P: 200 and the event ID
    Q->>W: Hand over the event
    W->>S: POST /internal/events
    S->>DB: Save event and delivery together
    S-->>W: 200, so the queue drops its copy
    S->>DB: Claim the delivery, record the attempt
    S->>H: POST the original webhook
    H-->>S: Reply
    S->>DB: Save the result, or schedule a retry
```

## Words used here

| Word | Meaning |
| --- | --- |
| Endpoint | A developer's target URL, plus the ingest key that identifies it |
| Ingest key | The random part of the receiving URL, such as `/in/abc...` |
| Event | One received webhook. It never changes once saved |
| Delivery | The job of getting one event to its target URL |
| Attempt | One HTTP call made for a delivery |
| Verification code | Text a user publishes on their server to prove they control it |

## Step 1: The developer signs in and registers an endpoint

1. They sign in with GitHub on the start page. The first sign-in creates their account.
2. They create an API key. It is shown once, and only its hash is saved.
3. They call `POST /api/endpoints` with a name and the URL of their webhook handler.
4. The service checks that it is a full `http` or `https` URL, then creates an ingest key: random bytes
   and a short signature.
5. They publish their verification code on their server at `/.well-known/webhook-reliability.txt`, then
   call `POST /api/endpoints/{id}/verify`. The service fetches that file and looks for the code. A DNS record or a
   GitHub deployment record can prove it too: see [decision 48](design-decisions.md#48-a-server-can-be-proved-without-changing-its-code).
6. The developer builds their receiving URL from the key: `https://<worker address>/in/<ingestKey>`.
7. They enter that URL in the payment provider's **test** dashboard.

Every `/api` call needs an API key or a browser sign-in, and only ever returns the caller's own data.
Managing API keys needs the browser sign-in, so a leaked key cannot create more keys.

## Step 2: The Worker receives the webhook

1. The provider sends a `POST` to the receiving URL.
2. The Worker checks the signature in the key, that the key has sent at most 30 webhooks this minute,
   and that the event fits in a queue message (about 120 KB once encoded).
3. It creates an event ID, notes the time, and keeps the headers and the exact body bytes.
4. It puts the event in the Cloudflare Queue, then replies `200` with the event ID.

| Problem | Reply to the provider |
| --- | --- |
| The service did not make this key | `404` |
| The request is not a `POST` | `405` |
| The key has sent more than 30 webhooks in a minute | `429`, so the provider knows to send it again |
| The webhook is too large | `413` |
| The queue is unavailable | `503`, so the provider knows to send it again |

The Java service is not involved yet, so the provider gets a quick reply even when it is asleep.

## Step 3: The queue passes the event to the Java service

1. Cloudflare hands queued events back to the Worker, which sends each one to
   `POST /internal/events` with the ingest token.
2. If the service is asleep, this call wakes it. The Worker waits up to 90 seconds.
3. Any reply other than a `2xx`, or no reply, puts the event back in the queue. The waits are 30
   seconds, then 1, 2, 4 and 8 minutes, then 15 minutes each time.

The queue holds an event for up to 24 hours. If the service is down for longer, the event is lost.

## Step 4: The service saves the event

It checks the event, then returns one of four outcomes:

| Outcome | What happened |
| --- | --- |
| `STORED` | The event and a `PENDING` delivery were saved in one transaction. If the endpoint is not verified yet, only the event is saved |
| `DUPLICATE` | The queue sent the same event ID twice, so the second copy was ignored |
| `UNKNOWN_KEY` | The endpoint with this ingest key was deleted, so the event was dropped |
| `LIVE_DATA_REJECTED` | The payload says it is live data, so it was dropped |

All four return `200`, which tells the Worker to remove the event from the queue. For a stored event,
that reply is sent only after the database commit. A crash before then means the queue tries again.

## Step 5: The dispatcher claims the delivery

The dispatcher is a background thread. It sleeps until a delivery is due or new work arrives.

1. It looks for due deliveries, taking only as many as it has free slots (20 at most), and
   no more than 5 at a time for any one user.
2. In one short transaction, it marks each one `DELIVERING`, adds 1 to its attempt count, sets a
   60-second lease and records the attempt.
3. The transaction ends before any HTTP call is made.

`FOR UPDATE SKIP LOCKED` stops two workers from claiming the same delivery at once.

## Step 6: The webhook is sent to the developer's handler

1. The service refuses the target if it is on a private network. It checks this on every attempt.
2. It sends the original body, byte for byte, with the provider's headers. Headers that only describe
   the original connection are left out.
3. It adds two headers: `Webhook-Event-Id` and `Webhook-Attempt`.
4. It waits up to 15 seconds and keeps the first 1 KB of the reply.

Only a `2xx` reply counts as success. Redirects are not followed and count as failures.

## Step 7: The result is saved

- **Success:** the delivery becomes `SUCCEEDED`.
- **Failure with attempts left:** it goes back to `PENDING` with a new due time.
- **Failure on attempt 8:** it becomes `DEAD` and is not retried automatically.

| After failed attempt | Wait before the next one |
| --- | --- |
| 1 | 10 seconds |
| 2 | 30 seconds |
| 3 | 1.5 minutes |
| 4 | 4.5 minutes |
| 5 | 13.5 minutes |
| 6 | 40.5 minutes |
| 7 | 1 hour |

Each wait is moved up to 20% either way at random. All 8 attempts are spread over about 2 hours.

On Render's free plan the service may fall asleep between retries. The Worker calls it every 30
minutes to wake it, and it then sends whatever is overdue. A retry can therefore be up to about 30
minutes late.

## Step 8: The developer checks the history or replays

- `GET /api/events?endpointId=...` lists 50 events, newest first, with the status of
  the latest delivery. Add `&before=` and the last ID to see older ones.
- `GET /api/events/{id}/content` shows the headers and body exactly as they arrived.
- `GET /api/events/{id}` shows every delivery and attempt, with times, status codes, errors and the
  start of each reply.
- `POST /api/events/{id}/replay` adds a new delivery for the same event. The old history stays. The
  endpoint must be verified.

The dashboard uses these same requests, with the browser sign-in in place of an API key. It asks again
every 2 seconds, but only while something is being sent, or when a retry is due.

## Step 9: Old data is deleted

Webhooks and test reports are deleted after 30 days. The service looks for them one minute after it
starts, then once a day if it stays up. A webhook that is still being delivered is kept until that ends.

## What happens when something breaks

| Failure | Result |
| --- | --- |
| The service is asleep or down when a webhook arrives | The queue holds the event and keeps trying for up to 24 hours |
| The service crashes before saving the event | The Worker gets no `200`, so the queue sends it again |
| The service crashes during a delivery | The lease runs out after 60 seconds and the delivery is claimed again. The cut-off attempt stays in the history with no finish time |
| The service crashes during attempt 8 | The delivery becomes `DEAD` once the lease runs out |
| The handler replied, but the service crashed before saving the result | The handler receives the same event again |
| A slow worker finishes after losing its lease | Its result is kept on its own attempt, but it cannot change the delivery's status |

Delivery is **at least once**: a handler may get the same event more than once, and events can arrive
out of order. Handlers should use `Webhook-Event-Id` to ignore repeated deliveries. If the provider
itself sends a webhook twice, those are two events with different IDs, so handlers should also check
the provider's own payment reference.

## Attack tests

This is the part the dashboard uses. The developer pastes a webhook there, so steps 2 to 8 are not needed for it.
Those steps are available in the API.

These send difficult webhooks straight to the developer's test server. They do not go through the
Worker, the queue or the dispatcher, because a retry would change the result.

### Setup, once per endpoint

1. The endpoint must be verified, as in step 1.
2. `PUT /api/endpoints/{id}/signature` saves the developer's test secret, encrypted. With the method
   `KNOWN`, webhooks are signed in the way of every provider on our list at once.

### A run

1. `POST /api/endpoints/{id}/attack-runs` gives a sample webhook, and says where its payment reference,
   amount and date are. The service saves the run and replies straight away.
2. In the background, it checks that the developer still controls the server.
3. It runs the tests one after another. For each one it puts a new reference in the sample, signs it and
   sends it. If the developer chose to keep the real payment, that one is sent 5 times at once before anything else.
4. After each test, it judges the replies and saves the result. Where a reply is not enough, the result names
   the payment to look up.
5. `GET /api/attack-runs/{id}` shows progress and then the full report.

A run sends at most 14 webhooks and usually takes less than a minute. Each user can have one run at a time
and 20 in 24 hours.

| Run status | Meaning |
| --- | --- |
| `RUNNING` | Tests are being sent |
| `FINISHED` | Every test was done. Look at each result, because some may have failed |
| `STOPPED` | It could not go on. `problem` says why |
| `INTERRUPTED` | The service restarted. Start a new run |

## What is planned

**Stage 4:** the dashboard, monitoring and [load tests](load-tests.md) are built. The public launch comes next: see [launch.md](launch.md).

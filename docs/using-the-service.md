# How a developer uses the service

You are building an app that takes payments. When a customer pays, your payment provider sends a
webhook to your server, and your code credits the customer. This service helps you find out what
that code does when things go wrong, before real money is involved.

It sits between the provider and your server:

```
Without it:  payment provider -> your webhook handler
With it:     payment provider -> this service -> your webhook handler
```

Use **test-mode** webhooks only.

## The whole journey

| Step | What you do | What you get | Status |
| --- | --- | --- | --- |
| 1 | Sign in with GitHub and create an API key | Your own private account | Built |
| 2 | Add your webhook handler's URL and prove you own the server | A receiving URL | Built |
| 3 | Put the receiving URL in your provider's test dashboard | Test webhooks now go through the service | Built, needs the hosted version |
| 4 | Make a test payment | The webhook reaches your handler, with retries if it fails | Built |
| 5 | Look at the event's history | Every attempt and what your server replied | Built |
| 6 | Fix your code and replay the event | The same webhook again, without another payment | Built |
| 7 | Run the attack tests | A pass/fail report on your handler | Planned, stage 3 |

The service is not hosted yet, and there is no dashboard until stage 4. For now you run it on your own
machine and use its API.

## Try it today

You need Docker, Node 22.19 or later, a GitHub account, and a webhook handler running on your machine.
If you have no handler yet, use the one in `examples/handler.mjs`. The commands
below are for a Unix-style shell, such as Git Bash on Windows.

### 1. Start the service

Follow "Run it locally" in the [README](../README.md). You should have the API on port 8080 and the
Worker on port 8787.

### 2. Sign in and create an API key

Open http://localhost:8080 and sign in with GitHub. The page shows your verification code and lets you
create API keys. Copy a new key straight away, because it is shown only once.

### 3. Add your handler and prove you own it

Replace `3000/webhook` with your handler's port and path. `host.docker.internal` is how the service
reaches your machine from inside Docker.

```sh
curl localhost:8080/api/endpoints \
  -H "Authorization: Bearer YOUR_KEY" \
  -H "Content-Type: application/json" \
  -d '{"name":"my shop","targetUrl":"http://host.docker.internal:3000/webhook"}'
```

Copy the `id` and `ingestKey` from the reply. Your receiving URL is
`http://localhost:8787/in/<ingestKey>`.

Now make your server reply to `/.well-known/webhook-reliability.txt` with your verification code as
plain text. The example handler does this for you: `node examples/handler.mjs YOUR_VERIFICATION_CODE`.
Then ask the service to check it:

```sh
curl -X POST localhost:8080/api/endpoints/ENDPOINT_ID/verify \
  -H "Authorization: Bearer YOUR_KEY"
```

A `verifiedAt` time in the reply means it worked. If not, the reply says what went wrong. Webhooks that
arrive before you verify are kept but not sent. You can replay them afterwards.

### 4. Send a test webhook

A payment provider cannot reach `localhost`, so send one yourself. On the hosted version, you would
paste the receiving URL into your provider's test dashboard instead.

```sh
curl localhost:8787/in/INGEST_KEY \
  -H "Content-Type: application/json" \
  -d '{"event":"payment.success","data":{"reference":"test_123","amount":500000}}'
```

You get an event ID back, and your handler receives the webhook a moment later.

If your handler checks signatures, it should reject this one, because it is not signed. That is
correct. Real test webhooks keep their signature, because the service passes on the provider's
signature header and the exact original body.

### 5. See what happened

```sh
curl localhost:8080/api/events/EVENT_ID \
  -H "Authorization: Bearer YOUR_KEY"
```

The reply lists every attempt, with your server's status code and the start of its response.

| Delivery status | What it means for you |
| --- | --- |
| `SUCCEEDED` | Your handler replied with a `2xx` |
| `PENDING` | It is waiting to be sent, or your handler failed and it will be retried |
| `DELIVERING` | It is being sent now |
| `DEAD` | All 8 attempts failed. Fix the problem, then replay it |

### 6. Break it on purpose

Stop your server and send another webhook. The history shows failed attempts. Start your server again
and the next retry gets through. The first retries come after about 10 seconds, 30 seconds and 1.5
minutes.

### 7. Replay an event

After changing your code, send the same webhook again:

```sh
curl -X POST localhost:8080/api/events/EVENT_ID/replay \
  -H "Authorization: Bearer YOUR_KEY"
```

This is also a quick duplicate test. Replay an event that already succeeded, then look in your own
database. If the customer was credited twice, your handler has a bug.

## What your handler needs to do

- **Reply with a `2xx` within 15 seconds.** Anything else, including a redirect, counts as a failure
  and is retried.
- **Expect repeats.** Before crediting a customer, check whether you have already handled that payment
  reference. The service also sends a `Webhook-Event-Id` header that stays the same on retries and
  replays.
- **Do not rely on order.** Events can arrive late or out of order.

## What the attack tests will do (planned, stage 3)

Today you check your own database after a replay. The attack tests will do that kind of check for you.

1. You choose which of your URLs to test.
2. If you want credits checked automatically, you add a small test-only address to your server. It
   tells the service how many times a payment was credited:

   ```
   GET /webhook-test/credits?reference=test_123

   { "reference": "test_123", "credits": 1 }
   ```

   This is the current plan. The final format is not settled.
3. You start the tests, and the service sends your handler difficult webhooks.
4. You read the report, fix what failed and run it again.

| Test | What a good handler does |
| --- | --- |
| The same webhook twice | Credits the customer once |
| A forged signature | Rejects it |
| A late event | Still handles it correctly |
| Events in the wrong order | Ends up with the correct result |

Without the test-only address, the service can only judge your server's replies. The duplicate test
will then say "Check this yourself".

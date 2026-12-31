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
| 7 | Run the attack tests | A pass/fail report on your handler | Built |

The service is not hosted yet, so for now you run it on your own machine. Everything can be done in the
dashboard or with the API.

## In the dashboard

Follow "Run it locally" in the [README](../README.md), then open http://localhost:8080 and sign in with
GitHub. You do not need an API key.

1. **Add a server.** Give the address on your test server that receives webhooks, and click **Run the tests**.
2. **Prove the server is yours.** The page shows the easiest way for your address. Until one works, the logs and
   tests stay closed.
   - **GitHub**, for apps on Render (`.onrender.com`): choose the repo your app is built from. It lasts 30 days.
   - **DNS**, for your own domain: add one TXT record where you manage the domain.
   - **Code**, for everything else: your app shows a code at an address. There are examples to copy.
3. **Copy the webhook address** it gives you. On the hosted version, paste it into your provider's test
   dashboard and make a test payment. On your own machine, send a webhook yourself, as in
   [step 4](#4-send-a-test-webhook) below.
4. **Test setup** asks how your provider signs webhooks, and where to ask how many times a payment was
   credited. Each gives you a secret for your test server, shown once.
5. **Tests and bugs** sends the difficult webhooks, then shows what your code got wrong. After fixing it, run
   them again: your choices are filled in from last time.
6. **Logs** lists what arrived. Open one to see its content, every try and what your server answered.
   **Send again** delivers it once more.

Webhooks and reports are deleted after 30 days. Each webhook address accepts 30 webhooks a minute. Above
that it answers `429`, and most providers send the webhook again later.

The rest of this guide does the same with the API.

## With the API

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

For your own domain, you can add a TXT record instead, named `_webhook-reliability.` and then your host name, with
the same code as its value. Then add `?method=DNS` to the address above. Proof with GitHub needs the dashboard.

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

## Run the attack tests

These send your handler duplicates, forged signatures, late events and events in the wrong order, and
tell you what it got wrong. **Use a test server with a test database.** The tests create fake payments.

To see them work first, use the example shop in place of your own server. Stop `handler.mjs`, then run
`node examples/shop.mjs YOUR_VERIFICATION_CODE`.

### 1. Say how your provider signs webhooks

This example is for a provider that sends an HMAC SHA-512 of the body, in hex:

```sh
curl -X PUT localhost:8080/api/endpoints/ENDPOINT_ID/signature \
  -H "Authorization: Bearer YOUR_KEY" \
  -H "Content-Type: application/json" \
  -d '{"method":"HMAC","header":"x-provider-signature","algorithm":"SHA512","encoding":"HEX"}'
```

Copy the `secret` from the reply and use it on your **test** server in place of your provider's secret.
It is shown once.

| Setting | Values |
| --- | --- |
| `method` | `HMAC`, `TOKEN` (the secret itself is sent) or `NONE` |
| `header` | The header that carries the signature |
| `algorithm` | `SHA1`, `SHA256` or `SHA512` |
| `encoding` | `HEX`, `BASE64` or `HEX_THEN_BASE64` (hex text, encoded again) |
| `signedText` | What is signed. `{body}` unless you change it, for example to `{timestamp}.{body}` |
| `headerValue` | How the header is written. `{signature}` unless you change it, for example to `t={timestamp},v1={signature}` |
| `timestampHeader` | Only if your provider sends the timestamp in its own header |
| `secret` | Only to use your own test secret. Live keys are refused |
| `generateSecret` | `true` replaces the saved secret with a new one |

`GET /api/signature-presets` lists ready-made settings for some providers. Compare a preset with your
provider's documentation before you rely on it.

### 2. Let the service count credits (recommended)

Add an address to your test server that says how many times a payment was credited:

```
GET /webhook-test/credits?reference=wrs_test_ab12
Webhook-Check-Signature: t=1766700000,v1=<HMAC SHA-256 of "1766700000.wrs_test_ab12", in hex>

200 { "reference": "wrs_test_ab12", "credits": 1 }
```

- Answer `0` for a reference you do not know.
- Count the actual credits in your database, such as ledger rows. Do not just look for a paid flag,
  because that would hide a double credit.
- Check the signature with the secret from the next command, so nobody else can use the address.

```sh
curl -X PUT localhost:8080/api/endpoints/ENDPOINT_ID/check \
  -H "Authorization: Bearer YOUR_KEY" \
  -H "Content-Type: application/json" \
  -d '{"url":"http://host.docker.internal:3000/webhook-test/credits"}'
```

The first reply has the `secret`, and normally a `problem`, because your server does not have that secret
yet. Add it to your server, restart, and send the same command again. A `problem` of `null` means it works.
For the example shop: `node examples/shop.mjs YOUR_VERIFICATION_CODE SIGNING_SECRET CHECK_SECRET`.

Without this address the service sees only your server's replies, so most tests will say
"Check this yourself".

### 3. Start a run

Give it a real test webhook from your provider, and say where the important fields are:

```sh
curl localhost:8080/api/endpoints/ENDPOINT_ID/attack-runs \
  -H "Authorization: Bearer YOUR_KEY" \
  -H "Content-Type: application/json" \
  -d '{
    "testServer": true,
    "event": {"body": "{\"event\":\"payment.success\",\"data\":{\"reference\":\"order_1\",\"amount\":500000,\"paid_at\":\"2026-01-01T10:00:00Z\"}}"},
    "referencePath": "/data/reference",
    "amountPath": "/data/amount",
    "datePath": "/data/paid_at"
  }'
```

| Field | Meaning |
| --- | --- |
| `testServer` | Must be `true`. You confirm that this is not your live server |
| `event` | `{"eventId": "..."}` for a webhook the service caught, or a pasted `body` and optional `headers` |
| `referencePath` | Where your payment reference is. The webhook must be JSON |
| `uniquePaths` | Other IDs to renew for each test. Needed if you remember event IDs, for example `["/data/id"]` |
| `amountPath` | Needed for the changed body test |
| `datePath` | Needed for the late test |
| `earlierEvent` | Needed for the wrong order test: the event that should have come first |
| `creditsAfterBoth` | Credits expected after both events. 1 unless you change it |

Each test uses a new reference that starts with `wrs_test_`. Your test server must credit these even
though it did not create them. If it only credits orders it knows, allow this prefix on the test server.

### 4. Read the report

```sh
curl localhost:8080/api/attack-runs/RUN_ID -H "Authorization: Bearer YOUR_KEY"
```

It takes up to about 80 seconds. Results appear as each test ends.

| Test | Passes when |
| --- | --- |
| `NORMAL` | Your server replies `2xx` and credits once. If this fails, the rest are skipped |
| `DUPLICATE_IN_TURN` | The same webhook twice is credited once |
| `DUPLICATE_AT_ONCE` | The same webhook 5 times at the same moment is credited once |
| `FORGED_WRONG_SECRET` | It is not credited |
| `FORGED_NO_SIGNATURE` | It is not credited |
| `FORGED_CHANGED_BODY` | A webhook whose amount was changed after signing is not credited |
| `LATE` | An event dated 24 hours ago gets a `2xx` and is credited once |
| `WRONG_ORDER` | The later event arrives first, and the credits still end up right |

Each result is `PASSED`, `FAILED`, `CHECK_YOURSELF` or `SKIPPED`, with a reason. To see failures, start
the example shop with `--buggy` at the end of the command.

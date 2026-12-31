# Stage 3 plan: attack tests for any provider

**Changed later:** the check endpoint in this plan was built, then removed. See decision 24 in
[design-decisions.md](design-decisions.md).

Status: **approved and built** on the `attack-tests` branch. Two small changes were made while building:

- A `timestampHeader` setting was added, for providers that send the timestamp in its own header.
- A run sends at most 14 webhooks, plus up to about 40 small calls to the check endpoint.

## Goal

A developer picks one of their verified endpoints, chooses how their provider signs webhooks, and
starts a test run. The service sends difficult webhooks and produces a pass/fail report.

No provider is built into the core. Provider names appear only as presets that fill in a form.

## 1. Signature settings

Each endpoint gets its own settings:

| Setting | Meaning | Examples |
| --- | --- | --- |
| Method | How the webhook is signed | HMAC, fixed token, none |
| Header | Where the signature goes | `x-provider-signature` |
| Algorithm | HMAC only | SHA-256, SHA-512 |
| Encoding | How the result is written | hex, base64 |
| Signed text | What is signed | `{body}` or `{timestamp}.{body}` |
| Header value | How the header is built | `{signature}` or `t={timestamp},v1={signature}` |
| Secret | The key | see below |

The two templates are what make this work across providers. These are the schemes checked so far:

| Provider | Header | Scheme | Confidence |
| --- | --- | --- | --- |
| Paystack, older | `x-paystack-signature` | HMAC SHA-512 of the body, hex | Good |
| Paystack, newer | `Paystack-Signature` | Signed with a timestamp. The older header is being phased out | Exact format still to confirm |
| Monnify | `monnify-signature` | HMAC SHA-512 of the body, hex | Good |
| Flutterwave v3 | `verif-hash` | A fixed token, compared directly | Good |
| Flutterwave v4 | `flutterwave-signature` | HMAC SHA-256 of the body, base64 | Its docs reportedly contradict each other |
| Anchor | `x-anchor-signature` | HMAC SHA-1 of the body, as hex and then base64 | Good, from its own docs |
| Stripe | `Stripe-Signature` | HMAC SHA-256 of `{timestamp}.{body}`, hex | Good |

Paystack changing its scheme shows why this is settings rather than code: a new scheme needs a new
preset, not a new release.

**Limit:** public-key signatures such as RSA are left out. Only the provider holds the private key, so
nobody else can create a valid signature. A developer whose provider works this way can still run every
test that needs no valid signature.

**Presets at launch:** Paystack (older) and Monnify, as in the project plan, and Anchor. Others are added once their
format is confirmed against the provider's own documentation.

### The secret

The service creates a random secret, and the developer puts it in their **test** server's settings in
place of the provider's. This is the default because some providers sign with the same key that calls
their API, and we should never hold a key that can move money.

A developer can paste their own test secret instead. Keys that look live, such as `sk_live_...`, are
refused. Secrets are encrypted with AES-GCM, using a key kept outside the database, and are never
shown again.

## 2. The webhook used for testing

The developer picks a webhook the service has already caught, or pastes a sample. Either way it is
their provider's real format, so the service needs no knowledge of it.

They also say where the payment reference is, for example `/data/reference`. Each test puts a new
reference there, so tests do not affect each other, and signs the changed body again.

## 3. The tests

| Test | What is sent | Passes when |
| --- | --- | --- |
| Normal | One correct webhook | Reply is `2xx`, credited once |
| Duplicate, one after another | The same webhook twice | Credited once |
| Duplicate, at the same moment | The same webhook 5 times in parallel | Credited once |
| Forged: wrong secret | Signed with a different secret | Not credited |
| Forged: no signature | The header is missing | Not credited |
| Forged: changed body | The amount is changed after signing | Not credited |
| Late | An event dated 24 hours ago, signed now | Reply is `2xx`, credited once |
| Wrong order | Two events chosen by the developer, second one first | Ends with the credits the developer expects |

- **Normal runs first.** If it fails, the run stops. Otherwise a handler that rejects everything would
  pass all the forged tests.
- **Parallel duplicates matter most.** "Look it up, then credit" passes when webhooks arrive one after
  another and fails when they arrive together. A unique constraint in the database fixes it.
- **Changed body** needs the location of the amount. It is skipped if the developer does not give one.
- **Wrong order** needs a second event from the same provider. It is skipped if there is none.

Each test ends as **passed**, **failed**, **check this yourself** or **skipped**, always with a reason.

## 4. The check endpoint

This settles the open decision in the project plan. The developer adds it to their test server:

```
GET /webhook-test/credits?reference=wrs_test_ab12
Webhook-Check-Signature: t=1766700000,v1=<HMAC SHA-256 of "{t}.{reference}", hex>

200 { "reference": "wrs_test_ab12", "credits": 1 }
```

- It uses its own secret, so it does not depend on the provider's scheme.
- It must be on the same server the developer proved they own.
- `credits` is how many times the payment was credited. An unknown reference returns `0`.
- Many handlers reply first and credit later, so the service asks repeatedly for up to 10 seconds. For
  a test that expects one credit, it keeps watching for a second one until the time is up.

**Without it:**

- Duplicate, late and wrong-order tests say "Check this yourself".
- A forged webhook that gets a `4xx` passes. One that gets a `2xx` says "Check this yourself", because
  some handlers reply `200` and ignore it.

## 5. Safety

An attack tool must not be usable against someone else.

- **Close the DNS gap first.** Today a hostile DNS server could get past the private network block.
  The connection must go to the exact address that was checked.
- **Check ownership again at the start of every run,** not only once.
- **Limits:** one run at a time per user, 20 runs a day, and about 30 requests a run.
- **Test servers only.** The developer confirms this for each run.
- The test webhooks never go through the retry queue, so a failed one is not sent again by accident.

## 6. Runs and crashes

Starting a run returns straight away, and the developer checks its progress. Runs are saved in Postgres.

If the service restarts in the middle, the run is marked `INTERRUPTED` and is **not** resumed. Sending
part of a duplicate test again would change the result. The developer starts a new run.

## Database (V3)

| Table | Holds |
| --- | --- |
| `signature_settings` | One row per endpoint: the settings above and the encrypted secret |
| `check_settings` | One row per endpoint: the check URL and its encrypted secret |
| `attack_runs` | Endpoint, chosen events, status, start and finish times |
| `attack_results` | One row per test: result, reason, credits expected and found |
| `attack_requests` | One row per webhook sent: which test, status code, time taken, start of the reply |

## API

| Request | What it does |
| --- | --- |
| `GET /api/signature-presets` | Lists the presets |
| `PUT /api/endpoints/{id}/signature` | Saves signature settings. Returns a generated secret once |
| `PUT /api/endpoints/{id}/check` | Saves the check endpoint and tests that it answers |
| `POST /api/endpoints/{id}/attack-runs` | Starts a run |
| `GET /api/attack-runs/{id}` | Progress, then the report |

The report is JSON for now. The dashboard in stage 4 will display it.

## Build order

Each step can be tested alone:

1. Close the DNS gap.
2. Signature settings, encryption and presets.
3. The check endpoint call.
4. Runs with the normal, duplicate and forged tests.
5. Late and wrong-order tests, then the full report.
6. Example handlers: one correct, and one with deliberate bugs. The automated tests run the attacks on
   both. The correct one must pass every test and each bug must be caught.

## Decisions for the owner

- [x] The check endpoint format in section 4
- [x] The service creates the signing secret by default
- [x] Interrupted runs are not resumed
- [x] The list of tests and the limits
- [x] The branch name for stage 3: `attack-tests`
- [ ] Check the Paystack and Monnify presets against the providers' own pages. Both sites block automated reading, so the
      presets still rest on third-party guides.
- [ ] Confirm the exact `Paystack-Signature` format from
      [Paystack's webhook page](https://paystack.com/docs/v2/developer-tools/integration/webhooks), which blocks
      automated reading. Only needed for that one preset.

## Sources for the signature schemes

- Paystack: [webhook docs](https://paystack.com/docs/v2/developer-tools/integration/webhooks) (search summary
  only), [Hookdeck guide](https://hookdeck.com/webhooks/paystack/verify)
- Monnify: [webhook docs](https://developers.monnify.com/docs/webhooks),
  [Hookdeck guide](https://hookdeck.com/webhooks/platforms/guide-to-monnify-webhooks-features-and-best-practices)
- Flutterwave: [webhook docs](https://developer.flutterwave.com/docs/webhooks),
  [Hookdeck guide](https://hookdeck.com/webhooks/platforms/guide-to-flutterwave-webhooks-features-and-best-practices)
- Anchor: [verify webhooks](https://docs.getanchor.co/docs/verify-webhooks)
- Stripe: [webhook docs](https://docs.stripe.com/webhooks),
  [Hookdeck guide](https://hookdeck.com/webhooks/stripe/verify)

Except for Anchor, these were read as search summaries. Check each provider's own page before building its preset.

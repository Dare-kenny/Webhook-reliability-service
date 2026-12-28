# Stage 4 plan: dashboard, monitoring, load tests and launch

Status: **approved**. Branch: `dashboard-implementation`. Steps 1 to 5 are built. The files for step 6 are ready, and
the owner follows [launch.md](launch.md) next.

## Goal

A developer can do everything in the browser, without Postman: add their server, watch webhooks
arrive, run the tests and read the report. Then we measure how the service copes with heavy traffic,
and put it online for free.

Words used here:

- **Server**: the developer's own app, which receives webhooks. The API calls it an endpoint.
- **Tests**: the tricky webhooks from stage 3 (repeated, forged, late, wrong order).

## Build order

Each step works on its own and can be reviewed before the next one starts.

| Step | What you get |
| --- | --- |
| 1. API gaps | The extra data the dashboard needs |
| 2. Dashboard | The React app |
| 3. Safety before launch | Old data removed, free limits protected |
| 4. Monitoring | Charts showing how the service is doing |
| 5. Load tests | Real numbers, and proof that no webhook is lost |
| 6. Launch | The service online |

## 1. API gaps

The dashboard needs some things the API does not offer yet:

| Missing today | Change |
| --- | --- |
| The list of webhooks shows no status, and stops at 100 | Add the latest status, the number of tries, and loading of older ones |
| A webhook's content cannot be read back | Return its headers and body to its owner |
| There is no list of past test runs | Add one for each server |
| Saved signature and check settings cannot be read | Return them, but never the secrets |
| A server cannot be renamed or deleted | Add both. Deleting also removes its webhooks and reports |

A server's address still cannot be changed. A new address needs new proof of ownership, so the
developer adds a new server instead.

**Staying signed in:** sign-ins are kept in memory today. Render's free plan stops the service after 15
quiet minutes, so users would be signed out many times a day. Sign-ins move to Postgres (Spring
Session), which adds one small database read per request.

## 2. The dashboard

### Tools

| Tool | Why |
| --- | --- |
| React and TypeScript | React as requested. TypeScript finds mistakes before the code runs, and the Worker already uses it |
| Vite | Turns the code into plain files that any server can send |
| React Router | Gives each page its own address, so links and the back button work |
| SWR | Loads data and avoids asking for the same thing twice |

There is no ready-made component library, because those are what make many dashboards look alike.

**Where it runs:** the code lives in a new `dashboard/` folder. The build puts the finished files inside
the Spring Boot service, which sends them to the browser. One address means the current sign-in and
its protections keep working, and there is only one thing to deploy.

**Cost:** after a quiet period, the first visit waits about a minute while Render wakes up. Hosting the
pages on Cloudflare would show them at once, but sign-in would then have to work across two addresses.

### Pages

| Page | What it is for |
| --- | --- |
| Start | Says what the service does, with a GitHub sign-in button |
| Servers | All your servers, and what each one still needs before it is ready |
| Add a server | One step at a time: name and address, prove it is yours, copy the webhook address |
| Webhooks | What arrived for one server, and whether it was delivered |
| One webhook | Its content, every delivery try, and a **Send again** button |
| Test setup | Choose a provider preset or your own signature settings, and add the check address |
| Test report | Progress while the tests run, then the result and reason for each |
| Account | Verification code and API keys, replacing today's page |

### Look

Your rules, applied to every page:

- **One solid colour:** deep green `#1f5c4d`, for buttons, links and the current page. No gradients and
  no purple.
- **No matching cards:** lists are tables or plain rows. Each page is laid out for what it shows.
- **No italics:** not even in the browser's own default styles.

The rest of the palette is quiet: page `#e9eeeb`, fields `#f6f8f6`, lines `#9fb3aa` and text `#16302b`.
These are the colours of today's account page.

**Results use words, not extra colours.** Red and green labels would break the one-colour rule, and
some people cannot tell them apart. "Failed" is a solid dark label and "Passed" is plain text, so
failures stand out first.

**Typeface:** Atkinson Hyperlegible, with its fixed-width version for codes. It was made so that
characters such as `0` and `O`, or `l` and `I`, look different. That matters on a page full of codes and
keys. It is free, and served from our own address.

**The one thing to remember it by:** a time line on each webhook and test. It marks when every try was
sent and what the server answered, so "sent 5 at once, credited twice" can be seen as well as read.

```
One webhook

  payment received, 10:50:26                               [Send again]
  Delivered on try 3

  10:50:26      10:50:37            10:51:02
  |-------------|-------------------|
  Try 1         Try 2               Try 3
  No answer     500                 200

  Content
  { "data": { ... } }
```

It will also work on a phone, with a keyboard, and for people who turn animations off.

### How it stays up to date

The page asks for news every 2 seconds, but only while a test or delivery is in progress and the tab is
open. It then stops. Asking all the time would keep Render and Neon awake and use up the free hours.

### Showing webhooks safely

A webhook's content comes from outside, so it is always shown as text and never run as part of the
page. Secrets are shown once, when they are made.

## 3. Safety before launch

These close the gaps listed in the design decisions.

- **Remove old data.** Webhooks and test reports are deleted after 30 days, because Neon's free storage
  is small. This runs when the service wakes, in small groups. The dashboard says so clearly.
- **Reject made-up webhook addresses.** Today the Worker accepts any key of the right length, so a
  stranger could use up the free daily queue. New keys will carry a short signature that the Worker can
  check without a database. The length stays the same. Existing local test keys stop working, which is
  fine because nothing is deployed.
- **Limit each key.** A real key could still be flooded, so the Worker also limits how many webhooks each
  key can send per minute. It uses a Durable Object, which
  Cloudflare's free plan includes.

## 4. Monitoring

**Prometheus** collects numbers from the service. **Grafana** draws them as charts. Both run on your
computer through Docker, for free, and start only when asked for.

| Chart | Question it answers |
| --- | --- |
| Webhooks received and delivered | Is it working? |
| Webhooks waiting, and the age of the oldest | Is it falling behind? |
| Delivery time and failures | Are developers' servers slow, or is ours? |
| Slots in use | Have we reached the limit? |
| Tests run, by result | Are people using the main feature? |

The numbers never include user names, addresses or keys. They are served on a separate port that is
not open to the internet.

**Online:** Prometheus works by asking the service for numbers every few seconds, which would keep
Render awake all month. So the online service uses the logs that Render and Cloudflare already keep.
Live charts are for local use and load tests.

## 5. Load tests

**k6** pretends to be many payment providers sending webhooks at once. It runs on your computer, never
against the online service or anyone else's.

| Test | What it proves |
| --- | --- |
| Steady traffic, slowly increasing | How many webhooks per second it can take before slowing down |
| Sudden burst | The waiting list grows, then empties, and nothing is lost |
| One very slow server | Other users' webhooks still arrive on time |
| Stop the service in the middle of deliveries | Every webhook still arrives after a restart |

The last one is the reliability proof promised in the project plan. It compares the list of webhooks
sent with the list received. Some may arrive twice, because the service promises "at least once". None
may be missing.

These tests send webhooks straight to the Java service, because the local copy of Cloudflare says
nothing about how fast the real one is. The results are written down with the computer they ran on.
They are not a promise about Render's much smaller free machine.

## 6. Launch

I prepare the files and exact steps. You create the accounts, enter the secrets, push and deploy.

1. Check `V1__stage_1.sql`, because changing it is hard after the first deploy.
2. Automatic checks on GitHub (free for public projects): every push runs the tests.
3. Neon database, then the Java service on Render, then the Cloudflare Worker. Do not add a
   payment card to Render, so that it can only pause the service and never charge.
4. A second GitHub sign-in app for the online address. The local one stays as it is.
5. Try the whole journey online with the practice shop before telling anyone.
6. A short privacy note: what is kept, for how long, and that only test webhooks are allowed.
7. README with screenshots, the load test results and the online address.

The goal after launch is 10 developers using it.

## How it will be checked

- Tests for every new API request, including that one user cannot see another's data.
- One automatic browser test of the main journey: sign in, add a server, receive a webhook, run the
  tests, read the report.
- Screenshots on a computer and a phone, checked against your design rules.
- All existing tests, run together.

## Left out for now

- **Testing with a real payment.** Anchor's messages contain only a transfer's ID, so code that asks
  Anchor for the amount rejects our made-up transfers. A later version could resend a real caught
  message twice, late or forged, and keep its real ID.
- Email alerts, teams sharing one account, and a dark theme.

## Decisions approved

1. Deep green `#1f5c4d` as the one solid colour.
2. The dashboard is served by the Java service, with a wait of about a minute after quiet periods.
3. Webhooks and reports are deleted after 30 days.
4. Live charts run on your computer only.

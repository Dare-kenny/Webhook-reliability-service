# Design decisions

Each entry says what was chosen, why, and what it costs.

## 1. A Worker and a queue sit in front of the Java service

Render's free service sleeps and takes one to two minutes to wake. A provider would time out first. The
Worker replies as soon as the event is in Cloudflare's queue, and the queue keeps trying the service.

**Cost:** an event is lost if the service is down for the queue's full 24 hours. The Worker cannot
look up ingest keys, so it only checks that the service made them (see 40).

## 2. The Worker creates the event ID

Cloudflare Queues can deliver a message more than once. The ID is made before the event enters the
queue, so a second copy hits the primary key and is ignored (`ON CONFLICT DO NOTHING`).

If a provider sends the same webhook twice, those are two events, on purpose. Handling that is the
developer's job, and it is what the attack tests check.

## 3. The queue message is removed only after the database commit

The event and its delivery job are saved in one transaction. Only then does the service answer 200,
which lets the Worker acknowledge the message. A crash at any point before that means another try.

## 4. Postgres is the delivery queue

Workers claim jobs with `SELECT ... FOR UPDATE SKIP LOCKED`, so they never wait for or take each
other's rows. Kafka or RabbitMQ would add a paid or self-hosted system, and a job could no longer be
saved in the same transaction as its event.

**Cost:** throughput is limited by one database. That limit is far above what the free plans allow.

## 5. Claims are leases, and no transaction is open during HTTP calls

Claiming sets `due_at` to 60 seconds ahead and commits. If the worker dies, the lease runs out and
the job is due again. Holding a transaction open instead would tie up a database connection for as
long as the slowest handler takes.

`attempt_count` goes up on each claim and works as a fencing token. A slow worker that lost its lease
cannot overwrite the new owner's result, because its update requires the old number.

## 6. Delivery is at least once

If a worker dies after the handler replied but before the result is saved, the handler gets the event
again. Exactly-once delivery over HTTP is not possible, because the sender cannot tell a lost request
from a lost reply. Every request carries `Webhook-Event-Id` so handlers can ignore repeats. Events can
also arrive out of order.

## 7. The attempt is recorded before the call

An attempt cut off by a crash stays in the history with no finish time, instead of vanishing.

## 8. Retries wait longer each time, with jitter

Waits start at 10 seconds and triple up to an hour, for 8 attempts in total. The random 20% either
way stops events that failed together from retrying together. After the last attempt the delivery is
`DEAD`. A replay adds a new delivery and leaves the old history alone.

## 9. The service sleeps until the next due time

Neon only suspends when nothing queries it, and its free compute hours are limited. Polling every
second would keep it awake. The dispatcher asks when the next job is due, then sleeps until that time
or until new work arrives. The connection pool keeps no idle connections for the same reason.

**Cost:** the wake-up signal stays inside one process. A second copy of the service would notice jobs
added by the first only when its own timer ends. Postgres `LISTEN/NOTIFY` would fix that later.

## 10. A cron job wakes the service every 30 minutes

A sleeping service cannot send a retry that comes due. The Worker's cron trigger calls the health
address, and the service sends overdue retries when it starts.

**Cost:** a retry can be up to about 30 minutes late. Waking every 14 minutes would avoid that but
would use nearly all of Render's free monthly hours.

## 11. jOOQ, with classes generated from the Flyway scripts

The queue depends on exact SQL (`SKIP LOCKED`, partial indexes), which JPA hides. jOOQ keeps the SQL
visible and checks column names and types when compiling. Its `DDLDatabase` reads the migration files
in memory, so builds need no database. It cannot read partial indexes, so that one statement is
between `[jooq ignore]` comments. Flyway still runs it.

## 12. The body is stored as raw bytes

Providers sign the exact bytes they send. Parsing and rewriting JSON changes spacing and number
formats, which breaks the signature.

## 13. Virtual threads, with a limit

Deliveries mostly wait on the network, which suits virtual threads and simple blocking code. A
semaphore caps them at 20, and the dispatcher claims only as many jobs as it has free slots.

## 14. Security in stage 1

- The Worker has its own token, which opens only `/internal`. Paths are denied unless listed.
- Targets on private networks are refused on every attempt, and redirects are not followed.
- Replies are cut to 1 KB and must finish within 15 seconds.
- Payloads marked as live, with `domain = "live"` or `livemode = true`, are dropped before storage.

## 15. Sign in with GitHub, then use API keys

The audience is developers, so nearly all have GitHub accounts. We store no passwords and send no
emails, which removes password resets, leaked password hashes and an email provider. Scripts cannot
click through a sign-in, so they use API keys.

Users are matched on GitHub's numeric ID. A login can be renamed and then claimed by someone else, who
would otherwise inherit the account.

**Cost:** nobody can sign in while GitHub is down. API keys keep working.

## 16. API keys are stored as SHA-256 hashes

A stolen copy of the database then holds no usable keys. bcrypt is slow on purpose, to protect short
passwords that can be guessed. A key is 256 random bits, which cannot be guessed, so a fast hash is
safe and does not slow every request. Keys cannot manage keys, so a leaked one cannot make itself
permanent. Revoking takes effect on the next request.

## 17. CSRF checks for browser sessions, not for API keys

Browsers attach cookies to requests that other sites trigger, so session requests need a CSRF token.
They never attach an `Authorization` header by themselves, so key requests do not. A request with a bad
`Authorization` header gets `401` and never falls back to the session.

## 18. Tenant isolation is a filter in every query

Each endpoint has an owner, and events and deliveries are reached through their endpoint. Every query
on user data filters by the caller's ID. Someone else's event gets the same `404` as one that does not
exist, so IDs cannot be probed. A test calls the API as a second user to check this.

**Cost:** a new query that forgets the filter would leak data. Postgres row-level security would guard
against that, but it needs the user set on every pooled connection, including for background work.

## 19. URL ownership can be proved with a file

The user publishes a code at `/.well-known/webhook-reliability.txt`. Without this, anyone could aim the
service and its attack tests at a stranger's server. The path is at the root, so controlling
one page on a shared host is not enough. DNS records would also prove ownership but do not work for
local servers or free hosting subdomains. Two ways that need no code change were added later (see 48).

Events for an unverified endpoint are kept but not sent, so nothing is lost during setup.

**Cost:** ordinary deliveries rely on one check. If a domain later changes hands, they continue. Attack
runs check again each time (see 29).

## 20. At most 5 deliveries at a time per user

One user's slow server could otherwise hold all 20 slots. The claim query numbers each user's due
deliveries and takes only those that fit in their share. Two copies of the service claiming at the same
moment could go slightly over, which is harmless.

**Cost:** the query looks at all due deliveries, so a very large backlog would make claims slower.

## 21. The address that is checked is the address that is called

Checking a host name and then connecting looks the name up twice. A hostile DNS server could give a
public address first and a private one second (DNS rebinding). Apache HttpClient lets our private
network check do the lookup itself, so there is only one answer. The JDK's client does not allow this.

**Cost:** one more dependency.

## 22. Signature schemes are settings, not code

Providers differ in the header, the algorithm, the encoding, and what text is signed. Two small templates,
such as `{timestamp}.{body}` and `t={timestamp},v1={signature}`, cover those differences. A new provider needs no
release, and presets only fill in the same settings.

**Cost:** public-key signatures cannot be supported, because only the provider holds the private key.

## 23. Only test secrets, and always encrypted

The developer gives their own test secret, so nothing changes on their server. Some providers sign with the same
key that calls their API, and we must never hold a key that can move real money. Keys that look live are refused,
but only if the key itself says so. With the API, the service can make a random secret instead.

Secrets are encrypted with AES-GCM and a key kept outside the database. They cannot be hashed like API
keys, because signing needs the original. Each value is tied to its endpoint and purpose, so copying it
to another row makes it unreadable.

**Cost:** losing `SECRETS_KEY` makes every saved secret useless, and there is no key rotation yet.

## 24. Tests are judged by replies, and the developer checks the money

A `200` does not prove that a customer was credited once, and some handlers answer `200` to a forged webhook and
ignore it. Only the developer's server knows. An earlier version asked it, through a small page that the
developer had to add. That was removed, because a code change can need meetings and approvals (see 48), and
people would not use a service that asks for one.

So the report only claims what a reply can show:

- **Failed:** a correct webhook was refused, or got no answer.
- **Passed:** a forged webhook was refused.
- **Check yourself:** everything else. The report names the payment to look up, and says what it means if the money
  was added once, more than once or not at all.

**Cost:** the service no longer finds a double credit by itself. The developer sees it when they look up the
payment. If the service guessed instead, a wrong "passed" could hide the most expensive bug.

## 25. The normal webhook is tested first

A handler that rejects everything would pass every forged test. If a correct webhook is not accepted,
the run stops and the other tests are skipped.

## 26. Each test has its own payment reference

Tests would otherwise affect each other: a handler that remembers the first payment would ignore the
rest. The new reference is written into the developer's own sample webhook and the body is signed
again. Other IDs can be renewed too, for handlers that remember event IDs.

**Cost:** the test server must credit payments whose reference it did not create.

## 27. Interrupted runs are not resumed

A run lives in one process. Sending part of a duplicate test again would change its result, so a run
that was cut off by a restart is marked `INTERRUPTED` and the developer starts a new one.

**Cost:** this assumes one copy of the service. A second copy starting up would close the first one's
runs.

## 28. The database allows one run at a time

A partial unique index allows one `RUNNING` row per user. Checking in code first would have the same
look-then-act race that the attack tests look for in other people's handlers.

## 29. Ownership is checked again before every run

Attack tests do more harm than deliveries if they reach a stranger, and a domain can change hands
after it was verified.

## 30. Browser sign-ins are kept in Postgres

Render stops the service after 15 quiet minutes, and sign-ins held in memory went with it. Spring
Session saves them in the database, so they last through restarts, for 7 days after the last visit.

- Starting to sign in creates a session too, and anyone can do that. Those last 30 minutes, so visitors
  cannot fill the database.
- Old sessions are removed once an hour. The library's default is every minute, which would never let
  Neon sleep.
- GitHub's access token is not saved with the session.

**Cost:** one more database read on each browser request. Unlike API keys, session IDs are stored as they
are, so someone who copied the table could use a sign-in until it expires. Saved sessions are Java
objects, so a major Spring Security upgrade may need the table emptied, which signs everyone out.

## 31. Deleting an endpoint is one statement

The foreign keys cascade, so the database removes events, deliveries, settings and reports together.
Code that deletes table by table could stop halfway or miss a table added later. An endpoint cannot be
deleted while a test run is going, because the run would have nowhere to save its results.

**Cost:** deleted runs no longer count towards the 20 a day. Someone could delete and add their server
again to get more, but still only one run at a time, against a server they own.

## 32. Pages start after an event, not after a number

"Skip 50" repeats events when new ones arrive between two pages. Asking for events older than the last
one shown does not. The ID breaks ties between events with the same time.

## 33. Content is separate from history

The dashboard asks for an event's history every 2 seconds while a delivery is in progress. The body can
be over 100 KB and never changes, so it has its own request. Bytes that are not valid text are returned
as base64, because converting them to text would change them.

## 34. The Java service serves the dashboard

React becomes plain files, which are built into the same Docker image. With one address, the sign-in
cookie and its protection against other sites work as they are, and there is one thing to deploy. The
image is built from the project's root folder, because it needs both `dashboard/` and `service/`.

- Files in `assets/` have a hash of their content in the name, so browsers keep them for a year. The page
  itself is never kept, so a new version shows at once.
- Page addresses are listed in `DashboardConfig`. Any other address is still refused by default.

**Cost:** the first visit after a quiet period waits for Render to wake up.

## 35. The dashboard asks only while something is happening

It asks every 2 seconds while a webhook is being sent or tests are running, and only in an open tab. A
retry can be an hour away, so the page waits until it is due. Asking all the time would keep Render and
Neon awake and use up the free hours. New webhooks do not appear by themselves, so there is a button to
check for them.

## 36. Webhook content is shown as text, with every digit

React never treats the content as part of the page, so code hidden in a webhook does not run. The
browser test sends one to prove it. JavaScript cannot hold long numbers exactly, so the page adds line
breaks to the original text instead of reading it as JSON and writing it out again.

## 37. The last test choices come from the last run

A run already saves what it was started with, so `test-setup` returns the newest one and the form fills
itself in. That makes "fix, then test again" one click, with no new table.

## 38. The browser test uses the real service

It runs the Docker image, a stand-in for GitHub and the example shop, with its own database. It found
that the webhook page never refreshed, which tests of single parts would have missed. It sends webhooks
to the service directly, because the Worker has its own tests. It uses the Chrome that is already
installed, so there is no separate browser to download.

## 39. Webhooks and reports are deleted after 30 days

Neon's free storage is small, and nobody needs an old test webhook. The cleanup runs one minute after the
service starts, and daily if it stays up. A fixed time, such as 3 am, could pass every day while Render
has the service stopped.

- It deletes 500 at a time, each in its own transaction, so locks are short and a restart loses little.
- Deliveries, attempts and results go with them, because the foreign keys cascade (see 31).
- An event that is still being delivered is kept until that ends, so a long outage cannot delete a
  webhook that was never sent.
- An index on the time of storage finds old events without reading the whole table.

**Cost:** the 30 days are written in the Java code and in the dashboard's text, so a change needs both.

## 40. Receiving addresses carry a signature

The Worker must refuse made-up keys, but it cannot ask the database, which may be asleep. So a key is 16
random bytes followed by 8 bytes of their HMAC-SHA256, made with a secret that only the service and the
Worker know. The Worker works out the signature again and compares.

- 8 bytes is a short signature, but each guess needs a request. There are 2^64 possibilities and the free
  plan stops at 100,000 requests a day.
- The secret is separate from `INGEST_TOKEN`, so that token can be replaced without breaking every
  address already given to a payment provider.
- If the secret is missing, the Worker accepts nothing. An empty secret is one that anybody can sign with.
- One test key is in both the Java and the Worker tests, so the two sides cannot drift apart.

**Cost:** a signature cannot be taken back. The key of a deleted endpoint still reaches the queue, and the
service drops the event later. Changing the secret breaks every address at once.

## 41. Each key can send 30 webhooks a minute

A real key could still be flooded, so the Worker counts per key and answers `429` when there are too many.
Payment providers send again later, and a developer testing by hand stays far below 30. Counting in
Postgres would wake the database for every webhook.

The count is kept in a Cloudflare Durable Object: a small object with its own storage, one for each key.
There is only one per key in the world, so the count is exact. Cloudflare also has a simpler rate limit
feature, but its pages do not say that the free plan includes it. They do say so for Durable Objects,
with 100,000 requests a day, which is as many as the Worker itself can receive.

**Cost:** one more step for each webhook. It also slows abuse but does not end it: the free queue has room
for about 3,300 webhooks a day, which one key could use in about 2 hours. The same object could enforce a
daily limit if that happens.

## 42. Monitoring numbers exist only on your own computer

Prometheus works by asking the service for its numbers every 5 seconds, which would never let Render or
Neon sleep. So the numbers are switched on by `compose.yaml` and stay off online, where the logs that Render
and Cloudflare already keep are enough.

- They have their own port, which Docker does not publish, because Prometheus has no way to sign in. The
  security rule that opens them exists only when there is such a port.
- `Metrics.java` names every number we made, so it is easy to check that none of them contains a user, an
  address or a key. A test looks for them too.
- The number of waiting webhooks comes from the database, not from adding and subtracting in memory, so it
  is right after a restart. It is worked out only when Prometheus asks.
- The health check moved to `/livez` on the main port. Its old address would have moved to the private port.

**Cost:** there are no live charts of the online service, so a problem there has to be found in its logs.

## 43. Each chart answers one question

"Is it falling behind?" is answered by how late the oldest webhook is, not only by how many are waiting. A
hundred waiting for an hour is a problem, and a hundred waiting for a second is not. Webhooks waiting for a
planned retry are counted apart, because those mean that a developer's server is failing, not ours.

## 44. The load test checks every webhook by its ID

Comparing totals could hide one lost webhook behind one that arrived twice. So k6 gives each webhook an ID that
can be worked out again, and the test compares the list sent with the list received.

The service is killed with `SIGKILL`, which gives it no chance to finish or tidy up, like a power cut. A
normal stop would test only the easy case. Results are in [load-tests.md](load-tests.md).

**Cost:** the tests skip Cloudflare, because its local copy says nothing about the real one.

## 45. The image is prepared for a fast start

With Render's limit of a tenth of a processor, the service took 250 seconds to start on our computer. Two
changes brought that down to 79 seconds:

- **Classes are loaded in advance.** The image build starts the service once, without a database, and saves the
  loaded classes to a file (class data sharing). Later starts read that file.
- **Only Java's quick compiler is used** (`TieredStopAtLevel=1`). The slower one makes faster code, but its work
  costs more than it saves on such a small processor.

Marking cut-off test runs now happens when the service starts running, not while it is being built, because the
build has no database.

**Cost:** the image build takes a little longer, and heavy calculation would run slower. This service mostly
waits for the network, and the load tests still pass.

## 46. The launch is written in files where possible

`render.yaml` holds the settings, so they are reviewed like code and there is less to click. Secrets are never in
it: Render asks for some and makes up the rest. Render deploys only after the tests pass on GitHub.

The database connection skips Neon's connection pooler. Flyway needs a lock that lasts for a whole session, which
the pooler does not support, and one service with 10 connections does not need it.

## 47. The dashboard asks for proof before it shows anything

A developer gives only an address and clicks "Run the tests". The next page asks them to prove the server is
theirs, and every page about that server shows this request until they do. It gives one clear thing to do next.

This is for guidance, not safety. The API is what protects other people: it refuses to send anything to a server
that is not proved, and it only returns a user's own data.

**Cost:** webhooks that arrive before the proof are kept, but the dashboard does not show them until after it.

## 48. A server can be proved without changing its code

At some companies, a small code change needs meetings and approvals. So the page now offers the easiest way that
can work for the address, and keeps the file (see 19) as the last choice.

**GitHub.** When Render deploys an app, it writes the app's address in the repo's deployment records on GitHub.
The user shares the repo, and we accept it only if:

- they can make changes to the repo, not just see it
- the record was made by Render's own GitHub App, checked by its number, which nobody else can use
- the latest status of that deployment is a success, at exactly the same host name
- the address is one that Render hands out, ending in `.onrender.com`

The last rule leaves out custom domains, which can use DNS. Other hosting companies can be added to the list in
`GithubProof` after checking what they write.

It uses a GitHub App and not the OAuth app that signs people in. A GitHub App can be limited to reading
deployment records in the repos a user picks. The OAuth permission for this covers every repo, and does not let
us check who can change a private one. The token GitHub gives us is used once and never saved.

Without that token the proof cannot be looked up again, so it runs out after 30 days and the user clicks the
button again. The other proofs are looked up before every run (see 29).

**DNS.** The user adds a TXT record named `_webhook-reliability.` and then the exact host name. A record on the
parent domain is not enough, because a parent domain can be shared by many customers of one company.

**Not chosen:** sending webhooks signed with the user's test secret, to see if the server can tell them from fake
ones. It cannot prove a server that accepts everything, which is the kind this service exists to find.

**Cost:** GitHub deletes these records after 90 days, so an app that was not deployed for that long needs a new
deploy. If an address on Render gets a new owner, the old owner's record could still work until then. Webhooks
keep being delivered after any proof, as before.

## 49. Developers paste a webhook, and nothing else is needed

The dashboard used to ask developers to point their provider at our address and wait for a webhook to arrive.
That depends on the provider's settings: an event that is not ticked there never comes, and we cannot see why. The
tests only need the content of one webhook, which every provider shows in its dashboard or documentation. So the
dashboard now has one page: paste the JSON, give the test secret, run the tests.

**No provider to choose.** Each provider puts its signature in a header of its own. We sign the webhook in every way
in `SignaturePresets` and send all those headers together. A server reads the one it expects and ignores the rest. A
developer whose provider is not listed can still describe how it signs.

**Fields are guessed.** The payment reference, amount and date have similar names everywhere. The guesses are filled
in where the developer can see and change them, because a wrong one would make the results wrong.

**Still there:** the Worker, the queue, deliveries, retries and their API all work as before. Only the dashboard
stopped showing them. Removing them is a separate decision for the owner.

**Cost:** one provider on the list sends the secret itself as its signature, so the test secret is sent to the
developer's own server in a header. It is their server and their test secret, and proof of ownership comes first.
Two providers we looked at, Korapay and Nomba, sign only some fields of the webhook, which the service cannot do yet.

## 50. A real payment can be kept

Some webhooks carry only an ID, and the server asks the provider how much was paid. The provider does not know our
made-up IDs (see 26), so no money is added and a double credit cannot show. The developer can choose to keep the
real ID. This is filled in when the webhook has no amount.

- The five copies at the same moment are sent first. If one copy went before them, the server would remember the
  payment, and the bug would stay hidden.
- The other tests that need a payment are skipped, because one payment can only be new once. Fakes still use
  made-up IDs, because they should be refused before anyone looks at the ID.
- The same payment is refused in a later run once the server has accepted it. That run would find nothing, and would
  look like good news.

**Cost:** each run needs a new test payment, and the developer compares the balance before and after.

## Known gaps

- **Providers that sign only some fields:** Korapay and Nomba cannot be tested yet (see 49).

- **Live data:** the check only catches payloads that state their mode. Attack tests also need the
  developer to confirm that the target is a test server.
- **Long waiting lists:** deliveries slow down when thousands are waiting (see 20 and load-tests.md).
- **Deleting an account:** the owner does this by hand (see launch.md). Users can delete their servers themselves.
- **Daily quota:** there is no daily limit per user (see 41), and refused requests still count towards
  Cloudflare's 100,000 a day.

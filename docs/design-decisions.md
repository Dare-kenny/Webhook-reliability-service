# Design decisions

Each entry says what was chosen, why, and what it costs.

## 1. A Worker and a queue sit in front of the Java service

Render's free service sleeps and takes about a minute to wake. A provider would time out first. The
Worker replies as soon as the event is in Cloudflare's queue, and the queue keeps trying the service.

**Cost:** an event is lost if the service is down for the queue's full 24 hours. The Worker cannot
look up ingest keys, so events with an unknown key are only dropped later, by the service.

## 2. The Worker creates the event ID

Cloudflare Queues can deliver a message more than once. The ID is made before the event enters the
queue, so a second copy hits the primary key and is ignored (`ON CONFLICT DO NOTHING`).

If a provider sends the same webhook twice, those are two events, on purpose. Handling that is the
developer's job, and it is what this product will test.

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
- Payloads marked as live, such as Paystack's `data.domain = "live"`, are dropped before storage.

## 15. Sign in with GitHub, then use API keys

The audience is developers, so nearly all have GitHub accounts. We store no passwords and send no
emails, which removes password resets, leaked password hashes and an email provider. Scripts cannot
click through a sign-in, so they use API keys.

Users are matched on GitHub's numeric ID. A login can be renamed and then claimed by someone else, who
would otherwise inherit the account.

**Cost:** nobody can sign in while GitHub is down. API keys keep working. Browser sessions live in memory, so
users sign in again after the service restarts.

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

## 19. URL ownership is proved with a file

The user publishes a code at `/.well-known/webhook-reliability.txt`. Without this, anyone could aim the
service, and later its attack tests, at a stranger's server. The path is at the root, so controlling
one page on a shared host is not enough. DNS records would also prove ownership but do not work for
local servers or free hosting subdomains.

Events for an unverified endpoint are kept but not sent, so nothing is lost during setup.

**Cost:** ownership is checked once. If a domain later changes hands, its endpoint stays verified.

## 20. At most 5 deliveries at a time per user

One user's slow server could otherwise hold all 20 slots. The claim query numbers each user's due
deliveries and takes only those that fit in their share. Two copies of the service claiming at the same
moment could go slightly over, which is harmless.

**Cost:** the query looks at all due deliveries, so a very large backlog would make claims slower.

## Known gaps

- **DNS rebinding:** the private network check and the connection look up the host name separately. A
  hostile DNS server could answer differently each time. Close this before the API is public.
- **Live data:** the check only catches payloads that state their mode. Provider adapters come in
  stage 3.
- **Queue quota:** the Worker accepts any key with the right shape, so someone could use up the daily
  free quota.
- **Retention:** nothing deletes old events yet, and Neon's free storage is limited.

# Load test results

These tests send many webhooks at once, to find how much the service can take and to prove that it loses
none. They use [k6](https://github.com/grafana/k6), which is free, and run only on your own computer.

```sh
node loadtest/run.mjs                  # All four, about 5 minutes
node loadtest/run.mjs crash            # Only one: steady, burst, slow or crash
node loadtest/run.mjs --charts         # Watch the charts at http://localhost:3001
```

They use a separate copy of the service with its own database, and remove it at the end. Stop your own
charts before using `--charts`, because both use the same ports.

## Results

Run on 28 December 2026: AMD Ryzen 7 6800H, 16 threads, with the service limited to 512 MB of memory.
**They say nothing about speed online.** Render's free plan has the same memory but a tenth of one
processor, and Cloudflare's free queue has room for about 3,300 webhooks in a whole day.

| Test | What happened | Lost |
| --- | --- | --- |
| Steady | Kept up with 400 webhooks a second. At 800 a second it fell behind | 0 of 31,070 |
| Burst | 2,000 webhooks saved in 1.6 seconds, all delivered within 8 seconds | 0 of 2,000 |
| Slow server | One user's server took 10 seconds to answer. 95% of other users' webhooks still waited under 0.02 seconds | 0 of 801 |
| Crash | The service was killed twice while busy. 10 deliveries were cut off and sent again | 0 of 1,035 |

### How long a webhook waits before its first try

| Webhooks a second | Half waited under | 95% waited under |
| --- | --- | --- |
| 100 | 0.01 s | 0.05 s |
| 200 | 0.01 s | 0.01 s |
| 400 | 0.03 s | 0.28 s |
| 800 | 36 s | 60 s |
| 1,200 | 90 s | 106 s |

There were 10 users, and their servers answered in 20 milliseconds. Slower servers would lower the limit,
because at most 20 webhooks are sent at once.

## What we learned

- **Too many webhooks cause delay, not loss.** Everything sent at 1,200 a second was delivered in the end.
- **A long waiting list makes the service slower.** To share places fairly, it looks at every waiting webhook
  each time it picks the next ones. This is the cost named in [decision 20](design-decisions.md). It does not
  matter at the free plans' limits, but it is the first thing to improve if traffic grows.
- **A crash can cause repeats.** The 10 deliveries that were cut off arrived twice. That is the "at least
  once" promise, and why handlers must ignore repeats.

## Can these tests be trusted?

- Every webhook has a known ID. The list sent is compared with the list received, one by one.
- The crash test fails if no delivery was in progress when the service was killed.
- We broke things on purpose to see the tests fail. Without the limit per user, 95% of other users' webhooks
  waited up to 27 seconds. Without sending again after a failure, 993 of 1,501 were lost.

k6 plays the part of Cloudflare's queue: it sends a webhook again until the service has saved it. At the
highest speed, and while the service was down, k6 was too busy to start some webhooks (769 and 466). Those
were never sent, so they are not in the totals. Cloudflare's own part is not tested here.

// Load tests on this computer only: node loadtest/run.mjs [steady|burst|slow|crash]. Needs Docker, takes about 5 minutes.
// Add --charts to watch at http://localhost:3001. Everything it starts is removed at the end.
import assert from "node:assert/strict";
import { execFile, execFileSync } from "node:child_process";
import { cpus } from "node:os";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";

const ROOT = fileURLToPath(new URL("..", import.meta.url));
const FILES = ["compose", "-p", "wrs-load", "-f", "compose.yaml", "-f", "loadtest/compose.yaml"];
const CHARTS = process.argv.includes("--charts") ? ["--profile", "monitoring"] : [];
/** Webhooks a second in the steady test, 12 seconds each. */
const RATES = [100, 200, 400, 800, 1200];
const ALL = ["steady", "burst", "slow", "crash"];
const chosen = ALL.filter((name) => process.argv.includes(name));

const compose = (...args) => execFileSync("docker", [...FILES, ...CHARTS, ...args], { cwd: ROOT, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
const query = (sql) => compose("exec", "-T", "db", "psql", "-U", "webhooks", "-At", "-F", ",", "-c", sql).trim();
const rows = (sql) => query(sql).split("\n").filter(Boolean).map((row) => row.split(","));
const seconds = (value) => `${Number(value).toFixed(2)} s`;

async function k6(test, run) {
  const args = [...FILES, "run", "--rm", "-T", "--no-deps", "k6", "run", "--quiet", "--no-color", "-e", `TEST=${test}`, "-e", `RUN=${run}`, "-e", `RATES=${JSON.stringify(RATES)}`, "/load.js"];
  const { stdout } = await promisify(execFile)("docker", args, { cwd: ROOT, maxBuffer: 1e8 });
  return JSON.parse(stdout.slice(stdout.lastIndexOf("{")));
}

function addUser(key, path) {
  query(`with u as (insert into users (id, github_id, github_login, verification_code)
           values (gen_random_uuid(), ${Math.floor(Math.random() * 1e12)}, 'load', 'load') returning id)
         insert into endpoints (id, user_id, name, ingest_key, target_url, verified_at)
         select gen_random_uuid(), id, 'load', '${key}', 'http://receiver:3000${path}', now() from u`);
}

/** Every webhook of this run that is not finished yet. */
const unfinished = (run) => Number(query(`select count(*) from deliveries where event_id::text like '${run}%' and status in ('PENDING', 'DELIVERING')`));

async function untilDelivered(run, minutes = 5) {
  for (const end = Date.now() + minutes * 60_000; Date.now() < end; await sleep(500)) if (unfinished(run) === 0) return;
  throw new Error(`${unfinished(run)} webhooks were still not delivered after ${minutes} minutes`);
}

/** Compares the IDs k6 sent with the IDs the receiver got, one by one. */
async function compare(run, { main, slow }) {
  const ids = (count, kind) => Array.from({ length: count }, (_, i) => `${run}-0000-4000-8${kind}-${String(i).padStart(12, "0")}`);
  const wanted = [...ids(main, "000"), ...ids(slow, "001")];
  const got = new Map((await (await fetch("http://localhost:18090")).json()).filter(([id]) => id.startsWith(run)));
  const lost = wanted.filter((id) => !got.has(id));
  const twice = wanted.filter((id) => got.get(id) > 1).length;
  console.log(`  Sent ${wanted.length}, arrived ${wanted.length - lost.length}, lost ${lost.length}, arrived more than once ${twice}`);
  assert.equal(got.size, wanted.length - lost.length, "something arrived that was never sent");
  assert.equal(lost.length, 0, `lost webhooks, such as ${lost[0]}`);
}

const WAIT = "extract(epoch from (select min(started_at) from delivery_attempts a join deliveries d on d.id = a.delivery_id where d.event_id = e.id) - e.stored_at)";
const middle = (share) => `round((percentile_cont(${share}) within group (order by wait))::numeric, 3)`;

const TESTS = {
  /** Finds where webhooks start to wait before their first try. */
  async steady(run) {
    const sent = await k6("steady", run);
    await untilDelivered(run);
    await compare(run, sent);
    console.log(`  95% saved within ${sent.saveMs.toFixed(0)} ms. k6 could not start ${sent.skipped}`);
    const step = `least(floor(extract(epoch from stored_at - min(stored_at) over ()) / 12), ${RATES.length - 1})`;
    const result = rows(`select step, count(*), ${middle(0.5)}, ${middle(0.95)} from
      (select ${step} as step, ${WAIT} as wait from events e where id::text like '${run}%') s group by step order by step`);
    for (const [index, count, half, most] of result) {
      console.log(`  ${RATES[index]} a second: ${count} saved, half waited under ${seconds(half)}, 95% under ${seconds(most)}`);
    }
  },

  async burst(run) {
    let most = 0;
    let done = false;
    const watch = (async () => {
      for (; !done; await sleep(200)) most = Math.max(most, unfinished(run));
    })();
    const sent = await k6("burst", run);
    await untilDelivered(run);
    done = true;
    await watch;
    await compare(run, sent);
    const [[save, all]] = rows(`select extract(epoch from max(stored_at) - min(stored_at)), extract(epoch from (select max(finished_at)
      from deliveries where event_id::text like '${run}%') - min(stored_at)) from events where id::text like '${run}%'`);
    console.log(`  All saved in ${seconds(save)}. The waiting list grew to ${most} and was empty after ${seconds(all)}`);
  },

  /** One user's server takes 10 seconds to answer. The others must not notice. */
  async slow(run) {
    const sent = await k6("slow", run);
    const [[others, half, most]] = rows(`select count(*), ${middle(0.5)}, ${middle(0.95)} from
      (select ${WAIT} as wait from events e where id::text like '${run}-0000-4000-8000%') s`);
    console.log(`  Slow user: ${unfinished(`${run}-0000-4000-8001`)} of ${sent.slow} still waiting. Other users: ${others} webhooks, half waited under ${seconds(half)}, 95% under ${seconds(most)}`);
    assert.ok(Number(most) < 1, "the slow server held up the other users");
    query("update endpoints set target_url = 'http://receiver:3000/quick' where ingest_key = 'user-slow'"); // Saves 6 minutes.
    await untilDelivered(run);
    await compare(run, sent);
  },

  /** Kills the service without warning, twice, while webhooks are arriving and being delivered. */
  async crash(run) {
    query("update endpoints set target_url = 'http://receiver:3000/normal'");
    const sending = k6("crash", run);
    for (let i = 0; i < 2; i++) {
      await sleep(10_000);
      compose("kill", "-s", "KILL", "service");
      compose("start", "service");
    }
    const sent = await sending;
    await untilDelivered(run);
    const cut = query(`select count(*) from delivery_attempts a join deliveries d on d.id = a.delivery_id
      where a.finished_at is null and d.event_id::text like '${run}%'`);
    console.log(`  Killed twice. ${cut} deliveries were cut off. ${sent.refused} tries to save had to be repeated, and k6 could not start ${sent.skipped}`);
    assert.ok(Number(cut) > 0, "nothing was being delivered when the service was killed, so this proves nothing");
    await compare(run, sent);
  },
};

try {
  console.log("Building a separate copy of the service");
  compose("up", "--build", "-d", "--wait", "db", "receiver", "service", ...(CHARTS.length ? ["prometheus", "grafana"] : []));
  const up = () => fetch("http://localhost:18080/livez").then((reply) => reply.ok, () => false);
  for (let i = 0; !(await up()); i++) {
    assert.ok(i < 120, "the service did not start");
    await sleep(500);
  }
  for (let i = 0; i < 10; i++) addUser(`user-${i}`, "/quick");
  addUser("user-slow", "/slow");
  console.log(`${cpus()[0].model.trim()}, ${cpus().length} threads, service limited to 512 MB of memory`);
  for (const [i, name] of (chosen.length ? chosen : ALL).entries()) {
    console.log(`\n${name}`);
    await TESTS[name](String(i + 1).padStart(8, "0"));
  }
  console.log("\nNo webhook was lost");
} catch (error) {
  console.error(error.stderr || error);
  process.exitCode = 1;
} finally {
  execFileSync("docker", [...FILES, "--profile", "monitoring", "--profile", "k6", "down", "-v", "--rmi", "local"], { cwd: ROOT, stdio: "ignore" });
}

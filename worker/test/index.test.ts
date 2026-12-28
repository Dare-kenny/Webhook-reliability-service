import assert from "node:assert/strict";
import { afterEach, test } from "node:test";
import worker, { KeyLimit, retryDelay } from "../src/index.ts";

/** The same key as in IngestKeysTests.java, which proves that both sides agree. */
const KEY = "AAECAwQFBgcICQoLDA0OD5quG6JBXz1W";
const realFetch = globalThis.fetch;
afterEach(() => { globalThis.fetch = realFetch; });

function setup(send?: () => Promise<void>) {
  const sent: any[] = [];
  const counted: string[] = [];
  const env: any = {
    EVENTS: { send: send ?? (async (event: unknown) => { sent.push(event); }) },
    SERVICE_URL: "http://service",
    INGEST_TOKEN: "secret",
    INGEST_KEY_SECRET: "test-ingest-key-secret-0123456789",
    KEY_LIMIT: {
      getByName: (key: string) => ({
        fetch: async () => { counted.push(key); return new Response(null, { status: counted.length <= 2 ? 204 : 429 }); },
      }),
    },
  };
  const post = (path: string, init: RequestInit = {}) =>
    worker.fetch(new Request(`http://worker${path}`, { method: "POST", ...init }) as any, env);
  return { sent, counted, env, post };
}

test("queues the exact bytes and the provider's headers only", async () => {
  const { sent, post } = setup();
  const body = new Uint8Array([0, 255, 10, 123]);
  const response = await post(`/in/${KEY}`, { body, headers: { "x-provider-signature": "abc", "cf-ray": "1" } });

  assert.equal(response.status, 200);
  assert.deepEqual(new Uint8Array(Buffer.from(sent[0].body, "base64")), body);
  assert.equal(sent[0].ingestKey, KEY);
  assert.equal(sent[0].headers["x-provider-signature"], "abc");
  assert.equal(sent[0].headers["cf-ray"], undefined);
});

test("refuses bad paths, methods and sizes without queueing", async () => {
  const { sent, post } = setup();
  assert.equal((await post("/in/short")).status, 404);
  assert.equal((await post(`/in/${KEY}`, { method: "GET" })).status, 405);
  assert.equal((await post(`/in/${KEY}`, { body: "x".repeat(100_000) })).status, 413);
  assert.equal(sent.length, 0);
});

test("refuses keys the service did not make", async () => {
  const { sent, counted, post } = setup();
  const flip = (at: number) => KEY.slice(0, at) + (KEY[at] === "B" ? "C" : "B") + KEY.slice(at + 1);
  // Changed in the random part, then at both ends of the signature.
  for (const key of ["a".repeat(32), flip(0), flip(22), flip(31)]) {
    assert.equal((await post(`/in/${key}`, { body: "{}" })).status, 404, key);
  }
  assert.equal(sent.length, 0);
  assert.equal(counted.length, 0);
});

test("accepts nothing when the secret was forgotten", async () => {
  const { sent, env, post } = setup();
  env.INGEST_KEY_SECRET = undefined;
  await assert.rejects(post(`/in/${KEY}`, { body: "{}" }), /INGEST_KEY_SECRET is not set/);
  assert.equal(sent.length, 0);
});

test("asks a key that sends too much to wait", async () => {
  const { sent, counted, post } = setup(); // This limit allows 2.
  await post(`/in/${KEY}`, { body: "{}" });
  await post(`/in/${KEY}`, { body: "{}" });
  const refused = await post(`/in/${KEY}`, { body: "{}" });
  assert.equal(refused.status, 429);
  assert.equal(refused.headers.get("Retry-After"), "60");
  assert.equal(sent.length, 2);
  assert.deepEqual(counted, [KEY, KEY, KEY]);
});

test("counts 30 a minute, then starts again", async (t) => {
  t.mock.timers.enable({ apis: ["Date"], now: 60_000 });
  const saved = new Map<string, unknown>();
  const storage = { get: async (name: string) => saved.get(name), put: async (name: string, value: unknown) => { saved.set(name, value); } };
  // A new object each time, as after Cloudflare removes an idle one from memory.
  const next = async () => (await new KeyLimit({ storage } as any).fetch()).status;
  for (let i = 0; i < 30; i++) assert.equal(await next(), 204);
  assert.equal(await next(), 429);
  t.mock.timers.tick(59_999);
  assert.equal(await next(), 429);
  t.mock.timers.tick(1);
  assert.equal(await next(), 204);
});

test("does not claim success when the queue is down", async () => {
  const { post } = setup(async () => { throw new Error("queue down"); });
  assert.equal((await post(`/in/${KEY}`, { body: "{}" })).status, 503);
});

test("acks an event only after the service has stored it", async () => {
  const { env } = setup();
  const log: string[] = [];
  const message = (id: string) => ({
    body: { id }, attempts: 2,
    ack: () => log.push(`ack ${id}`),
    retry: (options: any) => log.push(`retry ${id} ${options.delaySeconds}`),
  });
  globalThis.fetch = (async (_url: string, init: any) => {
    const { id } = JSON.parse(init.body);
    if (id === "offline") throw new Error("offline");
    return new Response(null, { status: id === "good" ? 200 : 500 });
  }) as any;

  await worker.queue({ messages: [message("good"), message("bad"), message("offline")] } as any, env);
  assert.deepEqual(log.sort(), ["ack good", "retry bad 60", "retry offline 60"]);
});

test("100 retries outlast the 24 hours the queue keeps an event", () => {
  let total = 0;
  for (let attempt = 1; attempt <= 100; attempt++) total += retryDelay(attempt);
  assert.ok(total > 24 * 60 * 60);
});

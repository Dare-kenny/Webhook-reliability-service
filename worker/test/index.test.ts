import assert from "node:assert/strict";
import { afterEach, test } from "node:test";
import worker, { retryDelay } from "../src/index.ts";

const KEY = "a".repeat(32);
const realFetch = globalThis.fetch;
afterEach(() => { globalThis.fetch = realFetch; });

function setup(send?: () => Promise<void>) {
  const sent: any[] = [];
  const env: any = {
    EVENTS: { send: send ?? (async (event: unknown) => { sent.push(event); }) },
    SERVICE_URL: "http://service",
    INGEST_TOKEN: "secret",
  };
  const post = (path: string, init: RequestInit = {}) =>
    worker.fetch(new Request(`http://worker${path}`, { method: "POST", ...init }) as any, env);
  return { sent, env, post };
}

test("queues the exact bytes and the provider's headers only", async () => {
  const { sent, post } = setup();
  const body = new Uint8Array([0, 255, 10, 123]);
  const response = await post(`/in/${KEY}`, { body, headers: { "x-paystack-signature": "abc", "cf-ray": "1" } });

  assert.equal(response.status, 200);
  assert.deepEqual(new Uint8Array(Buffer.from(sent[0].body, "base64")), body);
  assert.equal(sent[0].ingestKey, KEY);
  assert.equal(sent[0].headers["x-paystack-signature"], "abc");
  assert.equal(sent[0].headers["cf-ray"], undefined);
});

test("refuses bad paths, methods and sizes without queueing", async () => {
  const { sent, post } = setup();
  assert.equal((await post("/in/short")).status, 404);
  assert.equal((await post(`/in/${KEY}`, { method: "GET" })).status, 405);
  assert.equal((await post(`/in/${KEY}`, { body: "x".repeat(100_000) })).status, 413);
  assert.equal(sent.length, 0);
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

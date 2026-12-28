/**
 * Accepts webhooks while the Java service may be asleep:
 *   fetch      provider -> queue
 *   queue      queue -> Java service, retried until the service has stored the event
 *   scheduled  wakes the service so that due retries are sent
 */
export interface Env {
  EVENTS: Queue<WebhookEvent>;
  SERVICE_URL: string;
  INGEST_TOKEN: string;
  /** Shared with the Java service, which signs each key with it. */
  INGEST_KEY_SECRET: string;
  KEY_LIMIT: DurableObjectNamespace;
}

export interface WebhookEvent {
  id: string;
  ingestKey: string;
  receivedAt: string;
  headers: Record<string, string>;
  /** Base64, because signatures are checked against the exact original bytes. */
  body: string;
}

/** A queue message can hold 128 KB. This leaves room for the queue's own metadata. */
const MAX_MESSAGE_BYTES = 120_000;

/** 24 bytes in base64url: 16 random ones, then the first 8 bytes of their signature. */
const PATH = /^\/in\/([A-Za-z0-9_-]{32})$/;

/** For each key. The free queue has room for about 3,300 webhooks a day from everyone. */
const MAX_PER_MINUTE = 30;

/** Render can take about a minute to wake. */
const SERVICE_TIMEOUT_MS = 90_000;

/**
 * Counts one key's webhooks. Cloudflare keeps one of these for each key, worldwide, so the count is exact.
 * It is saved, because Cloudflare removes an idle object from memory within seconds.
 */
export class KeyLimit {
  private readonly storage: DurableObjectStorage;

  constructor(state: DurableObjectState) {
    this.storage = state.storage;
  }

  async fetch(): Promise<Response> {
    const minute = Math.floor(Date.now() / 60_000);
    const saved = await this.storage.get<{ minute: number; count: number }>("window");
    const count = saved?.minute === minute ? saved.count : 0;
    if (count >= MAX_PER_MINUTE) return new Response(null, { status: 429 });
    await this.storage.put("window", { minute, count: count + 1 });
    return new Response(null, { status: 204 });
  }
}

export default {
  async fetch(request, env): Promise<Response> {
    const key = PATH.exec(new URL(request.url).pathname)?.[1];
    if (!key) return new Response("Not found", { status: 404 });
    if (request.method !== "POST") {
      return new Response("Send webhooks with POST", { status: 405, headers: { Allow: "POST" } });
    }
    // Both checks come before the queue, because its free daily quota is what strangers could use up.
    if (!(await isOurs(key, env.INGEST_KEY_SECRET))) return new Response("Not found", { status: 404 });
    if ((await env.KEY_LIMIT.getByName(key).fetch("http://limit")).status === 429) {
      return new Response("Too many webhooks, try again in a minute", { status: 429, headers: { "Retry-After": "60" } });
    }
    if (Number(request.headers.get("content-length")) > MAX_MESSAGE_BYTES) return tooLarge();

    const event: WebhookEvent = {
      // Made here, before the queue, so the service can spot the same event arriving twice.
      id: crypto.randomUUID(),
      ingestKey: key,
      receivedAt: new Date().toISOString(),
      headers: providerHeaders(request.headers),
      body: base64(new Uint8Array(await request.arrayBuffer())),
    };
    if (new TextEncoder().encode(JSON.stringify(event)).length > MAX_MESSAGE_BYTES) return tooLarge();

    try {
      await env.EVENTS.send(event);
    } catch (error) {
      console.error("Could not queue the event", error);
      // Not a 2xx, so the provider knows to send it again.
      return new Response("Try again later", { status: 503 });
    }
    return Response.json({ id: event.id });
  },

  async queue(batch, env): Promise<void> {
    await Promise.all(
      batch.messages.map(async (message) => {
        if (await store(message.body, env)) message.ack();
        else message.retry({ delaySeconds: retryDelay(message.attempts) });
      }),
    );
  },

  async scheduled(_controller, env): Promise<void> {
    const response = await fetch(`${env.SERVICE_URL}/actuator/health/liveness`, {
      signal: AbortSignal.timeout(SERVICE_TIMEOUT_MS),
    });
    console.log(`Wake-up call: ${response.status}`);
  },
} satisfies ExportedHandler<Env, WebhookEvent>;

/** 30s, 1m, 2m, 4m, 8m, then every 15 minutes. */
export function retryDelay(attempts: number): number {
  return Math.min(30 * 2 ** (attempts - 1), 900);
}

/** Whether the Java service made this key. IngestKeys.java does the signing. */
async function isOurs(key: string, secret: string): Promise<boolean> {
  // Without this, a forgotten secret would mean an empty one, which anybody can sign with.
  if (!secret) throw new Error("INGEST_KEY_SECRET is not set");
  const bytes = Uint8Array.from(atob(key.replaceAll("-", "+").replaceAll("_", "/")), (char) => char.charCodeAt(0));
  const algorithm = { name: "HMAC", hash: "SHA-256" };
  const hmac = await crypto.subtle.importKey("raw", new TextEncoder().encode(secret), algorithm, false, ["sign"]);
  const expected = new Uint8Array(await crypto.subtle.sign("HMAC", hmac, bytes.subarray(0, 16)));
  // Compares every byte, so the time taken does not show how many were right.
  let difference = 0;
  for (let i = 0; i < 8; i++) difference |= bytes[16 + i] ^ expected[i];
  return difference === 0;
}

async function store(event: WebhookEvent, env: Env): Promise<boolean> {
  try {
    const response = await fetch(`${env.SERVICE_URL}/internal/events`, {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${env.INGEST_TOKEN}` },
      body: JSON.stringify(event),
      signal: AbortSignal.timeout(SERVICE_TIMEOUT_MS),
    });
    if (!response.ok) console.warn(`Service answered ${response.status} for event ${event.id}`);
    return response.ok;
  } catch (error) {
    console.warn(`Service unreachable for event ${event.id}`, error);
    return false;
  }
}

/** Drops what Cloudflare added on the way in. */
function providerHeaders(headers: Headers): Record<string, string> {
  return Object.fromEntries(
    [...headers].filter(([name]) => !/^(cf-|x-forwarded-|x-real-ip$|cdn-loop$)/.test(name)),
  );
}

function base64(bytes: Uint8Array): string {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary);
}

function tooLarge(): Response {
  return new Response("Webhook is too large", { status: 413 });
}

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

/** 24 random bytes in base64url. Checking the shape stops random traffic from using up the queue. */
const PATH = /^\/in\/([A-Za-z0-9_-]{32})$/;

/** Render can take about a minute to wake. */
const SERVICE_TIMEOUT_MS = 90_000;

export default {
  async fetch(request, env): Promise<Response> {
    const key = PATH.exec(new URL(request.url).pathname)?.[1];
    if (!key) return new Response("Not found", { status: 404 });
    if (request.method !== "POST") {
      return new Response("Send webhooks with POST", { status: 405, headers: { Allow: "POST" } });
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

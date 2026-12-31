// A small shop for the attack tests: node examples/shop.mjs VERIFICATION_CODE SIGNING_SECRET
// The secret can also be sent later to POST /setup. Add --buggy for a shop with mistakes.
import { createHmac, timingSafeEqual } from "node:crypto";
import { createServer } from "node:http";
import { setTimeout as sleep } from "node:timers/promises";

let buggy = process.argv.includes("--buggy");
let [code, signingSecret] = process.argv.slice(2).filter((arg) => arg !== "--buggy");
if (!code) {
  console.error("Usage: node examples/shop.mjs VERIFICATION_CODE [SIGNING_SECRET] [--buggy]");
  process.exit(1);
}

const credits = new Map(); // Payment reference -> times credited. A real shop uses its database.

function matches(algorithm, secret, text, received) {
  if (!secret || !received) return false;
  const expected = Buffer.from(createHmac(algorithm, secret).update(text).digest("hex"));
  const actual = Buffer.from(received);
  return actual.length === expected.length && timingSafeEqual(actual, expected);
}

async function credit(reference) {
  const add = () => {
    credits.set(reference, (credits.get(reference) ?? 0) + 1);
    console.log(`${reference} credited, ${credits.get(reference)} so far`); // To compare with the report.
  };
  if (buggy) {
    // Webhooks that arrive together all look before any of them has credited.
    if (credits.has(reference)) return;
    await sleep(50);
    add();
  } else if (!credits.has(reference)) {
    // Nothing can run between the look and the credit here. With a database, use a unique constraint.
    add();
  }
}

createServer(async (request, response) => {
  const url = new URL(request.url, "http://localhost");
  const chunks = [];
  for await (const chunk of request) chunks.push(chunk);
  const body = Buffer.concat(chunks);

  if (url.pathname === "/.well-known/webhook-reliability.txt") {
    response.end(code);
  } else if (url.pathname === "/webhook" && request.method === "POST") {
    // The signature covers the exact bytes, so check it before parsing.
    if (!buggy && !matches("sha512", signingSecret, body, request.headers["x-provider-signature"])) {
      response.writeHead(401).end("Bad signature");
      return;
    }
    const event = JSON.parse(body);
    if (event.event === "payment.success") await credit(event.data.reference);
    response.end("ok");
  } else if (url.pathname === "/setup" && request.method === "POST") {
    // Only for this example. A real server must never let a request change its secret.
    ({ signingSecret, buggy = false } = JSON.parse(body));
    response.end(buggy ? "The shop now has mistakes in its code" : "The shop now has good code");
  } else {
    response.writeHead(404).end();
  }
}).listen(3000, () => console.log(`Shop${buggy ? " with bugs" : ""} on http://localhost:3000`));

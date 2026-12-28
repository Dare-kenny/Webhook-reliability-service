// A small shop that credits customers, for trying the attack tests. Needs only Node:
//   node examples/shop.mjs VERIFICATION_CODE SIGNING_SECRET CHECK_SECRET
// Start it with only the code to verify the endpoint, then again with the secrets once you have them.
// Or send the secrets to POST /setup while it runs, as the Postman collection does.
// Add --buggy to see the tests fail: it ignores signatures and can credit the same payment twice.
import { createHmac, timingSafeEqual } from "node:crypto";
import { createServer } from "node:http";
import { setTimeout as sleep } from "node:timers/promises";

let buggy = process.argv.includes("--buggy");
let [code, signingSecret, checkSecret] = process.argv.slice(2).filter((arg) => arg !== "--buggy");
if (!code) {
  console.error("Usage: node examples/shop.mjs VERIFICATION_CODE [SIGNING_SECRET CHECK_SECRET] [--buggy]");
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
  const add = () => credits.set(reference, (credits.get(reference) ?? 0) + 1);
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
  } else if (url.pathname === "/webhook-test/credits") {
    const reference = url.searchParams.get("reference") ?? "";
    const [, time, signature] = /^t=(\d+),v1=(\w+)$/.exec(request.headers["webhook-check-signature"] ?? "") ?? [];
    const recent = Math.abs(Date.now() / 1000 - Number(time)) < 300;
    if (!recent || !matches("sha256", checkSecret, `${time}.${reference}`, signature)) {
      response.writeHead(401).end();
      return;
    }
    response.setHeader("Content-Type", "application/json");
    response.end(JSON.stringify({ reference, credits: credits.get(reference) ?? 0 }));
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
    // Only for this example. A real server must never let a request change its secrets.
    ({ signingSecret, checkSecret, buggy = false } = JSON.parse(body));
    response.end(buggy ? "The shop now has mistakes in its code" : "The shop now has good code");
  } else {
    response.writeHead(404).end();
  }
}).listen(3000, () => console.log(`Shop${buggy ? " with bugs" : ""} on http://localhost:3000`));

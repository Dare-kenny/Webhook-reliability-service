// A stand-in for a developer's server, for trying the service locally. Needs only Node:
//   node examples/handler.mjs YOUR_VERIFICATION_CODE
// POST /webhook replies 200. POST /broken always replies 500, to show retries.
import { createServer } from "node:http";

const code = process.argv[2];
if (!code) {
  console.error("Usage: node examples/handler.mjs YOUR_VERIFICATION_CODE");
  process.exit(1);
}

createServer(async (request, response) => {
  if (request.url === "/.well-known/webhook-reliability.txt") {
    response.end(code);
    return;
  }
  let body = "";
  for await (const chunk of request) body += chunk;
  response.statusCode = { "/webhook": 200, "/broken": 500 }[request.url] ?? 404;
  console.log(`${request.method} ${request.url} ${response.statusCode}`, request.headers["webhook-event-id"] ?? "", body);
  response.end();
}).listen(3000, () => console.log("Listening on http://localhost:3000"));

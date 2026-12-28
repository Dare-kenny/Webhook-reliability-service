// Stands in for the developers' servers and remembers which webhooks arrived, and how many times.
import { createServer } from "node:http";

const WAIT_MS = { "/quick": 20, "/normal": 200, "/slow": 10_000 };
const seen = new Map();

createServer((request, response) => {
  if (request.method === "GET") {
    response.end(JSON.stringify([...seen]));
    return;
  }
  const id = request.headers["webhook-event-id"];
  seen.set(id, (seen.get(id) ?? 0) + 1);
  request.resume();
  setTimeout(() => response.end("ok"), WAIT_MS[request.url]);
}).listen(3000);

// The k6 side: plays the Cloudflare queue, sending webhooks straight to the Java service. Started by run.mjs.
import { check, sleep } from "k6";
import encoding from "k6/encoding";
import exec from "k6/execution";
import http from "k6/http";
import { Counter } from "k6/metrics";

const USERS = 10;
const BODY = encoding.b64encode(JSON.stringify({ event: "payment.success", data: { reference: "order_1", amount: 500000 } }));

const steps = JSON.parse(__ENV.RATES).flatMap((target) => [
  { target, duration: "1s" },
  { target, duration: "11s" },
]);
const steady = (rate, duration, more) => ({ executor: "constant-arrival-rate", rate, duration, preAllocatedVUs: 100, maxVUs: 1500, ...more });

const TESTS = {
  steady: { main: { executor: "ramping-arrival-rate", startRate: 100, stages: steps, preAllocatedVUs: 200, maxVUs: 1000 } },
  burst: { main: { executor: "shared-iterations", vus: 200, iterations: 2000, maxDuration: "2m" } },
  slow: {
    main: steady(20, "30s"),
    slow: { executor: "shared-iterations", vus: 20, iterations: 200, exec: "slow" },
  },
  crash: { main: steady(50, "30s", { gracefulStop: "2m" }) },
};

export const options = { scenarios: TESTS[__ENV.TEST], discardResponseBodies: true };

const sent = { main: new Counter("sent_main"), slow: new Counter("sent_slow") };
const refused = new Counter("tries_refused");

/** Repeats until the service has saved it, as the queue does. The ID can be worked out again by run.mjs. */
function send(name, key) {
  const number = exec.scenario.iterationInTest;
  const id = `${__ENV.RUN}-0000-4000-8${name === "slow" ? "001" : "000"}-${String(number).padStart(12, "0")}`;
  const payload = JSON.stringify({ id, ingestKey: key(number), receivedAt: new Date().toISOString(), headers: {}, body: BODY });
  const params = { headers: { "Content-Type": "application/json", Authorization: "Bearer local-ingest-token-change-me" }, timeout: "10s" };
  while (!check(http.post("http://service:8080/internal/events", payload, params), { saved: (reply) => reply.status === 200 })) {
    refused.add(1);
    sleep(0.5);
  }
  sent[name].add(1);
}

export default function main() {
  send("main", (number) => `user-${number % USERS}`);
}

export function slow() {
  send("slow", () => "user-slow");
}

export function handleSummary({ metrics }) {
  const count = (name) => metrics[name]?.values.count ?? 0;
  const numbers = {
    main: count("sent_main"),
    slow: count("sent_slow"),
    refused: count("tries_refused"),
    skipped: count("dropped_iterations"),
    saveMs: metrics.http_req_duration.values["p(95)"],
  };
  return { stdout: JSON.stringify(numbers) };
}

// The main journey in a real browser. Needs Docker, Chrome (or CHANNEL=msedge) and ports 18080, 13100 and 3000.
// npm test runs it on a separate copy. npm test -- --shots DIR also saves a picture of each page.
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { createServer } from "node:http";
import { fileURLToPath } from "node:url";

import { chromium } from "playwright-core";

const ROOT = fileURLToPath(new URL("../..", import.meta.url));
const SITE = "http://localhost:18080";
const SHOP = "http://localhost:3000";
const shots = process.argv.includes("--shots") ? process.argv[process.argv.indexOf("--shots") + 1] : null;

const PAID = (reference) =>
  `{"event":"payment.success","data":{"id":12345678901234567890,"reference":"${reference}","amount":5000.50,"note":"<img src=x onerror=alert(1)>","paid_at":"2026-01-01T10:00:00Z"}}`;
const PENDING = PAID("order_1").replace("payment.success", "payment.pending");

function compose(...args) {
  const files = ["-f", "compose.yaml", "-f", "dashboard/test/compose.yaml"];
  execFileSync("docker", ["compose", "-p", "wrs-journey", ...files, ...args], { cwd: ROOT, stdio: ["ignore", "ignore", "inherit"] });
}

const RENDER = { performed_via_github_app: { id: 14658 } };

/** What the stand-in for GitHub knows. Nothing is shared until the user chooses repos. */
const githubApi = {
  "/api/user/installations": { installations: [] },
  "/api/user/installations/7/repositories": {
    repositories: [{ name: "shop", owner: { login: "test-dev" }, pushed_at: "2026-01-01T00:00:00Z", permissions: { push: true } }],
  },
  "/api/repos/test-dev/shop/deployments": [{ id: 5, ...RENDER }],
  "/api/repos/test-dev/shop/deployments/5/statuses": [
    { id: 1, state: "success", environment_url: "https://corner-shop.onrender.com", ...RENDER },
  ],
};

function startGithub() {
  return createServer((request, response) => {
    const url = new URL(request.url, "http://localhost");
    if (url.pathname === "/authorize") {
      const back = new URL(url.searchParams.get("redirect_uri"));
      back.searchParams.set("code", "abc");
      back.searchParams.set("state", url.searchParams.get("state"));
      response.writeHead(302, { Location: back.href }).end();
      return;
    }
    const choosing = url.pathname === "/apps/proof-app/installations/new";
    if (choosing || url.pathname === "/login/oauth/authorize") {
      if (choosing) githubApi["/api/user/installations"] = { installations: [{ id: 7 }] };
      response.writeHead(302, { Location: `${SITE}/github/callback?code=abc&state=${url.searchParams.get("state")}` }).end();
      return;
    }
    response.setHeader("Content-Type", "application/json");
    if (url.pathname in githubApi) {
      response.end(JSON.stringify(githubApi[url.pathname]));
      return;
    }
    response.end(JSON.stringify(url.pathname.endsWith("token") ? { access_token: "t", token_type: "bearer" } : { id: 1, login: "test-dev" }));
  }).listen(13100);
}

async function until(what, check) {
  for (let i = 0; i < 240; i++) {
    if (await check().catch(() => false)) return;
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
  throw new Error(`Gave up waiting for ${what}`);
}

const signingSecret = "journey-test-secret-0123456789";
let shop;
let browser;
const github = startGithub();
try {
  // Another program on port 3000 would receive this test's webhooks.
  assert.ok(await fetch(SHOP).then(() => false, () => true), "Port 3000 is in use. Stop that program first");
  compose("up", "--build", "-d");
  await until("the service", async () => (await fetch(`${SITE}/livez`)).ok);

  browser = await chromium.launch({
    channel: process.env.CHANNEL ?? "chrome",
    // The service in Docker and the browser reach the stand-in for GitHub by the same name.
    args: ["--host-resolver-rules=MAP host.docker.internal 127.0.0.1"],
  });
  const page = await browser.newPage({ viewport: { width: 1280, height: 800 } });
  page.setDefaultTimeout(20_000);
  const complaints = [];
  page.on("pageerror", (error) => complaints.push(error.message));
  // A 401 before sign-in and refused requests are part of the journey. Blocked content is not.
  page.on("console", (message) => {
    if (message.type() === "error" && !message.text().startsWith("Failed to load resource")) complaints.push(message.text());
  });
  page.on("dialog", (dialog) => {
    complaints.push("Something in a webhook ran as code");
    void dialog.dismiss();
  });

  let shot = 0;
  async function look(name) {
    await page.evaluate(() => document.fonts.ready);
    for (const [device, width, height] of [["computer", 1280, 800], ["phone", 375, 812]]) {
      await page.setViewportSize({ width, height });
      const wide = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
      assert.ok(wide <= 0, `${name} is ${wide}px too wide on a ${device}`);
      if (shots) await page.screenshot({ path: `${shots}/${String(shot).padStart(2, "0")}-${name}-${device}.png`, fullPage: true });
    }
    shot++;
    await page.setViewportSize({ width: 1280, height: 800 });
    console.log("ok", name);
  }
  const click = (name) => page.getByRole("button", { name, exact: true }).click();
  const follow = (name) => page.getByRole("link", { name, exact: true }).first().click();
  const sees = (text, timeout) => page.getByText(text).first().waitFor({ timeout });

  await page.goto(`${SITE}/account`); // Any address shows the start page until the user signs in.
  await page.getByRole("heading", { level: 1 }).waitFor();
  await look("start");
  await follow("Privacy");
  await sees("Send test webhooks only.");
  await look("privacy");
  await follow("Webhook reliability");
  await follow("Sign in with GitHub");
  await sees("Your servers");
  await look("no-servers");

  // An app on Render: GitHub proves it, and asks which repos to share the first time.
  async function add(address) {
    await page.goto(`${SITE}/servers/new`);
    await page.getByLabel("Your server's address").fill(address);
    await click("Run the tests");
    await sees("Before you run the tests, prove the server is yours");
  }
  async function removeServer(name) {
    await click("Delete this server");
    await click(`Delete ${name} for good`);
    await sees("Want to know if the code");
  }
  await add("https://other-shop.onrender.com/webhook");
  await sees("This is a free service, so it has some limits.");
  await look("prove-with-github");
  await click("Prove it with GitHub");
  await sees("None of the repos you shared is deployed to");
  await look("github-not-found");
  await removeServer("other-shop.onrender.com");
  await add("https://corner-shop.onrender.com/webhook");
  await click("Prove it with GitHub");
  await sees("Find bugs in your webhook code");
  await follow("Details");
  await removeServer("corner-shop.onrender.com");

  await add("https://pay.webhook-journey.invalid/webhook");
  await click("Check my domain");
  await sees("There is no TXT record at _webhook-reliability.pay.webhook-journey.invalid yet");
  await look("prove-with-dns");
  await removeServer("pay.webhook-journey.invalid");

  await follow("Add a server");
  await page.getByLabel("Your server's address").fill("http://localhost:3000/webhook");
  await sees("host.docker.internal");
  await look("add-server");
  await page.getByLabel("Your server's address").fill("http://host.docker.internal:3000/webhook");
  await click("Run the tests");
  await sees("Before you run the tests, prove the server is yours");
  assert.equal(await page.getByLabel("Your webhook's JSON").count(), 0, "tests are open before the proof");

  assert.equal(await page.getByText("Prove it with GitHub").count(), 0, "GitHub cannot prove this address");
  await page.getByText("Spring Boot", { exact: true }).click();
  await page.getByText("Something else", { exact: true }).click();
  await click("Check my server");
  await page.getByRole("alert").waitFor(); // The shop is not running yet.
  await look("prove-problem");
  const code = await page.locator(".copyable code").getByText(/^wrs-verify-[\w-]+$/).textContent();
  shop = spawn(process.execPath, ["examples/shop.mjs", code], { cwd: ROOT, stdio: "ignore" });
  await until("the shop", async () => (await fetch(SHOP)).status === 404);
  await click("Check my server");
  await sees("Find bugs in your webhook code");
  await look("proved");

  await page.getByLabel("Your webhook's JSON").fill(PAID("order_1").slice(0, 40));
  await sees("This is not complete JSON.");
  await page.getByLabel("Your webhook's JSON").fill(PAID("order_1"));
  // The fields are found by their names.
  assert.equal(await page.getByLabel("Payment reference").inputValue(), "/data/reference");
  assert.equal(await page.getByLabel("Amount", { exact: true }).inputValue(), "/data/amount");
  assert.equal(await page.getByLabel("Date", { exact: true }).inputValue(), "/data/paid_at");
  await page.getByLabel("Your test secret").fill(signingSecret);
  await look("tests");
  await page.getByLabel("My provider is not one of these").check();
  await page.getByLabel("Header that carries it").fill("x-provider-signature");
  await page.getByText("More choices", { exact: true }).click();
  await page.getByLabel("A webhook that should come first").fill(PENDING);
  await page.getByLabel("This is a test server").check();
  await look("tests-every-choice");
  const setShop = (buggy) =>
    fetch(`${SHOP}/setup`, { method: "POST", body: JSON.stringify({ signingSecret, buggy }) });
  // The shop does not have the secret yet, so it refuses even the normal webhook.
  let unfinished = true;
  await page.route("**/api/attack-runs/*", async (route) => {
    const response = await route.fetch();
    const report = await response.json();
    // The tests are too quick to look at, so the page first sees a run that is still going.
    const going = { ...report, status: "RUNNING", problem: null, finishedAt: null, results: [] };
    await route.fulfill({ response, json: unfinished ? going : report });
  });
  await click("Run the tests");
  await sees("0 of 8 tests done");
  await look("report-running");
  unfinished = false;
  await sees("Stopped early. Your server did not accept a correct webhook.", 60_000);
  await sees("Check that the test secret is the one your server uses");
  await look("report-stopped");

  await setShop(true);
  await follow("Run the tests again");
  assert.equal(await page.getByLabel("Payment reference").inputValue(), "/data/reference"); // Filled in from last time.
  await sees("Your test secret is saved.");
  assert.ok(!(await page.content()).includes(signingSecret), "a secret was sent back to the page");
  await look("tests-again");
  await click("Run the tests again");
  await sees("Your server did not refuse a fake webhook", 60_000);
  await sees("A bug. Anyone can fake a payment.");
  assert.equal(await page.locator(".meanings").count(), 8);
  await look("report-buggy");

  await setShop(false);
  await follow("Run the tests again");
  await click("Run the tests again");
  await sees("We found no bugs in what your server answered. Now check the money.", 60_000);
  await sees("Your server refused 3 fake webhooks.");
  await look("report-good");

  // The real payment works once. After that the server should ignore it, so a second run is refused.
  await follow("Run the tests again");
  await page.getByLabel("Keep the real payment ID").check();
  await look("tests-real-payment");
  await click("Run the tests again");
  await sees("Look up order_1 on your server", 60_000);
  await sees("your real one was used for the five copies");
  await look("report-real-payment");
  await follow("Run the tests again");
  assert.ok(await page.getByLabel("Keep the real payment ID").isChecked());
  await click("Run the tests again");
  await sees("Your server already accepted this payment in an earlier run");
  await sees("3 passed, 5 to check yourself");
  await look("past-runs");

  await follow("Details");
  await page.getByLabel("Name of this server").fill("Corner shop");
  await click("Save name");
  await page.getByRole("heading", { name: "Corner shop" }).waitFor();
  await look("details");
  await follow("Account");
  await page.getByLabel("Name for a new key").fill("laptop");
  await click("Create key");
  await sees("Copy your new key now.");
  assert.equal(await page.getByText("Verification code").count(), 0);
  await look("account");
  await click("Delete laptop");
  await page.locator(".keys li").waitFor({ state: "detached" });

  await follow("Servers");
  await follow("Corner shop");
  await follow("Details");
  await click("Delete this server");
  await click("Delete Corner shop for good");
  await sees("Want to know if the code");
  await click("Sign out");
  await page.getByRole("link", { name: "Sign in with GitHub" }).waitFor();
  assert.deepEqual(complaints, []);
  console.log("The whole journey works");
} finally {
  await browser?.close();
  shop?.kill();
  github.close();
  compose("down", "-v", "--rmi", "local");
}

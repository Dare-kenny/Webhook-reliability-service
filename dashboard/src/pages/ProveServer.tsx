import type { ReactNode } from "react";
import { useSearchParams } from "react-router";
import { mutate } from "swr";

import { type Me, type Proof, type Server, send } from "../api";
import { Copyable, Problem, useAction } from "../parts";
import { DeleteServer } from "./Details";

const TITLES: Record<Proof, string> = {
  GITHUB: "Prove it with GitHub",
  DNS: "Add a line to your domain's settings",
  FILE: "Add the code to your app",
};

/** Shown in place of every page about a server until its owner has proved it is theirs. */
export function ProveServer({ me, server }: { me: Me; server: Server }) {
  const [easiest, ...others] = server.proofs;
  // After a proof has run out, the server's name and links are already above this.
  const Title = server.proofRanOut ? "h2" : "h1";
  const Part = server.proofRanOut ? "h3" : "h2";
  return (
    <>
      <title>Prove the server is yours</title>
      <Title>Before you run the tests, prove the server is yours{server.proofRanOut ? " again" : ""}</Title>
      <p>
        {server.proofRanOut
          ? "Proof from GitHub lasts 30 days, because an address can get a new owner."
          : "This stops people from testing a server that belongs to someone else. After this, you can run the tests and see your logs and bugs."}
      </p>
      {easiest ? (
        <section>
          <Part>{TITLES[easiest]}</Part>
          <Way proof={easiest} me={me} server={server} />
        </section>
      ) : null}
      {others.length > 0 ? <Part>Other ways</Part> : null}
      {others.map((proof) => (
        <details key={proof}>
          <summary>{TITLES[proof]}</summary>
          <Way proof={proof} me={me} server={server} />
        </details>
      ))}
      {me.chooseReposUrl ? (
        <>
          <Part>Limits</Part>
          <p>This is a free service, so it has some limits. For proof with GitHub:</p>
          <ul className="how-to">
            <li>It only works for apps on Render for now, with an address that ends in <code>.onrender.com</code>.</li>
            <li>It lasts 30 days. After that, click the button again before you run more tests.</li>
            <li>Your app's last deploy must have worked, and must be from the past 90 days.</li>
          </ul>
        </>
      ) : null}
      {server.proofRanOut ? null : (
        <>
          <h2>Wrong address?</h2>
          <p>
            You added <code>{server.targetUrl}</code>. To change it, delete this server and add it again.
          </p>
          <DeleteServer server={server} />
        </>
      )}
    </>
  );
}

function Way(props: { proof: Proof; me: Me; server: Server }) {
  if (props.proof === "GITHUB") return <WithGithub {...props} />;
  return props.proof === "DNS" ? <WithDns {...props} /> : <WithCode {...props} />;
}

function WithGithub({ me, server }: { me: Me; server: Server }) {
  const [query] = useSearchParams();
  const start = useAction();
  const host = new URL(server.targetUrl).host;
  const chooseRepos = me.chooseReposUrl ? <a href={me.chooseReposUrl}>Choose repos on GitHub</a> : null;
  const outcomes: Record<string, ReactNode> = {
    "not-found": (
      <>
        None of the repos you shared is deployed to <code>{host}</code>. Share the repo this app is built from, then try again.
        You must be able to make changes to it. Check the limits below too. {chooseRepos}
      </>
    ),
    waiting: "The owner of the repo has to approve this on GitHub first. Try again after they do.",
    stopped: "You stopped on GitHub before finishing. Nothing was changed.",
    failed: "GitHub did not answer properly. Try again in a minute.",
  };
  const outcome = outcomes[query.get("github") ?? ""];
  return (
    <>
      <p>
        You do not need to change any code. Choose the repo that <code>{host}</code> is built from, and we ask GitHub if it is
        deployed there. We can see its deployment records, but not your code.
      </p>
      {outcome ? (
        <p className="problem" role="alert">
          {outcome}
        </p>
      ) : null}
      <Problem error={start.error} />
      <button
        type="button"
        disabled={start.busy}
        onClick={() =>
          start.run(async () => {
            const { url } = await send<{ url: string }>("POST", `/api/endpoints/${server.id}/github-proof`);
            window.location.assign(url);
          })
        }
      >
        {start.busy ? "Opening GitHub" : "Prove it with GitHub"}
      </button>
    </>
  );
}

function WithDns({ me, server }: { me: Me; server: Server }) {
  return (
    <>
      <p>
        You do not need to change any code. Do this on the website where you manage your domain name. It only works if you own
        the domain.
      </p>
      <ol className="how-to">
        <li>
          Add a new record of the type <strong>TXT</strong>.
        </li>
        <li>
          Give it this name. Some websites add your domain to the end by themselves, so check that it is not there twice.
          <Copyable value={`${me.verificationDnsPrefix}.${new URL(server.targetUrl).hostname}`} label="name" />
        </li>
        <li>
          Give it this value:
          <Copyable value={me.verificationCode} label="value" />
        </li>
        <li>Save it, wait a few minutes, then click the button. Leave the record there, because we look again before each run.</li>
      </ol>
      <Check server={server} method="DNS">
        Check my domain
      </Check>
    </>
  );
}

function WithCode({ me, server }: { me: Me; server: Server }) {
  const { verificationPath: path, verificationCode: code } = me;
  return (
    <>
      <p>
        Your app has to show a code at an address we choose. Pick the example for your app, add it to your code, and put the new
        version online.
      </p>
      <details>
        <summary>NestJS</summary>
        <p>
          In <code>main.ts</code>, above the line with <code>app.listen</code>:
        </p>
        <Copyable
          label="NestJS example"
          value={`app.getHttpAdapter().get('${path}', (_req: any, res: any) => {\n  res.type('text/plain').send('${code}');\n});`}
        />
      </details>
      <details>
        <summary>Express</summary>
        <p>Above your other routes:</p>
        <Copyable label="Express example" value={`app.get('${path}', (req, res) => {\n  res.type('text/plain').send('${code}');\n});`} />
      </details>
      <details>
        <summary>Spring Boot</summary>
        <p>
          In a <code>@RestController</code> with no <code>@RequestMapping</code> of its own. If you use Spring Security, allow
          this address without signing in.
        </p>
        <Copyable
          label="Spring Boot example"
          value={`@GetMapping(value = "${path}", produces = "text/plain")\npublic String webhookProof() {\n    return "${code}";\n}`}
        />
      </details>
      <details>
        <summary>Something else</summary>
        <p>Make your app show this code, on a line by itself:</p>
        <Copyable value={code} label="code" />
        <p>At this address:</p>
        <Copyable value={new URL(path, server.targetUrl).href} label="address" />
      </details>
      <p>Then click the button. Leave the code there, because we look again before each run.</p>
      <Check server={server} method="FILE">
        Check my server
      </Check>
    </>
  );
}

function Check({ server, method, children }: { server: Server; method: Proof; children: string }) {
  const check = useAction();
  return (
    <>
      <Problem error={check.error} />
      <button
        type="button"
        disabled={check.busy}
        onClick={() =>
          check.run(async () => {
            await send("POST", `/api/endpoints/${server.id}/verify?method=${method}`);
            await mutate("/api/endpoints");
          })
        }
      >
        {check.busy ? "Checking" : children}
      </button>
    </>
  );
}

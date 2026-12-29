import { useState } from "react";
import { useNavigate } from "react-router";
import { mutate } from "swr";

import { type Me, type Server, send } from "../api";
import { Copyable, Field, Problem, useAction } from "../parts";
import { DeleteServer } from "./Details";

export function AddServer() {
  const navigate = useNavigate();
  const { busy, error, run } = useAction();
  const [address, setAddress] = useState("");
  const local = /^https?:\/\/(localhost|127\.)/i.test(address);
  return (
    <>
      <title>Add a server</title>
      <h1>Add a server</h1>
      <form
        onSubmit={(event) => {
          event.preventDefault();
          const targetUrl = address.trim();
          // Can be changed later on the Details page.
          const name = (URL.canParse(targetUrl) ? new URL(targetUrl).hostname : targetUrl).slice(0, 100);
          void run(async () => {
            const server = await send<Server>("POST", "/api/endpoints", { name, targetUrl });
            await mutate("/api/endpoints");
            await navigate(`/servers/${server.id}/tests`, { replace: true });
          });
        }}
      >
        <Field
          label="Your server's address"
          hint={
            <>
              Where your code receives webhooks, such as <code>https://test.example.com/webhook</code>. Use a test server,
              never one that handles real money.
            </>
          }
        >
          {(ids) => (
            <input
              {...ids}
              type="url"
              required
              maxLength={2000}
              autoComplete="off"
              spellCheck={false}
              value={address}
              onChange={(event) => setAddress(event.target.value)}
            />
          )}
        </Field>
        {local ? (
          <p className="note">
            We cannot reach <code>localhost</code>, because it only works on your own computer. If you also run this service on
            your computer with Docker, write <code>host.docker.internal</code> instead.
          </p>
        ) : null}
        <Problem error={error} />
        <button disabled={busy}>Run the tests</button>
      </form>
    </>
  );
}

/** Shown in place of every page about a server until its owner has proved it is theirs. */
export function ProveServer({ me, server }: { me: Me; server: Server }) {
  const check = useAction();
  return (
    <>
      <title>Prove the server is yours</title>
      <h1>Before you run the tests, prove the server is yours</h1>
      <p>
        This stops people from testing a server that belongs to someone else. After this, you can run the tests and see your
        logs and bugs.
      </p>
      <ol className="how-to">
        <li>
          Copy this code:
          <Copyable value={me.verificationCode} label="code" />
        </li>
        <li>
          Make your server show the code at this address, on a line by itself:
          <Copyable value={new URL(me.verificationPath, server.targetUrl).href} label="address" />
        </li>
        <li>Click the button, and we will look for the code. Leave it there, because we look again before each run.</li>
      </ol>
      <Problem error={check.error} />
      <button
        type="button"
        disabled={check.busy}
        onClick={() =>
          check.run(async () => {
            await send("POST", `/api/endpoints/${server.id}/verify`);
            await mutate("/api/endpoints");
          })
        }
      >
        {check.busy ? "Checking" : "Check my server"}
      </button>
      <h2>Wrong address?</h2>
      <p>
        You added <code>{server.targetUrl}</code>. To change it, delete this server and add it again.
      </p>
      <DeleteServer server={server} />
    </>
  );
}

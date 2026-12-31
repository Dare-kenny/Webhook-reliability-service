import { useState } from "react";
import { useNavigate } from "react-router";
import { mutate } from "swr";

import { type Server, send } from "../api";
import { Field, Problem, useAction } from "../parts";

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

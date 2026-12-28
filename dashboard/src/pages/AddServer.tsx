import { type ReactNode, useState } from "react";
import { Link, useNavigate, useParams } from "react-router";
import { mutate } from "swr";

import { type Me, receivingAddress, type Server, send, useServers } from "../api";
import { Copyable, Field, Loading, Problem, useAction } from "../parts";

const TITLES = ["Name and address", "Prove it is yours", "Send webhooks to it"];

function Steps({ current, children }: { current: number; children: ReactNode }) {
  return (
    <ol className="steps">
      {TITLES.map((title, i) => (
        <li key={title} aria-current={i === current ? "step" : undefined}>
          <h2>
            {title}
            {i < current ? <span className="step-done"> Done</span> : null}
          </h2>
          {i === current ? children : null}
        </li>
      ))}
    </ol>
  );
}

export function AddServer() {
  const navigate = useNavigate();
  const { busy, error, run } = useAction();
  const [targetUrl, setTargetUrl] = useState("");
  const local = /^https?:\/\/(localhost|127\.)/i.test(targetUrl);
  return (
    <>
      <title>Add a server</title>
      <h1>Add a server</h1>
      <Steps current={0}>
        <form
          onSubmit={(event) => {
            event.preventDefault();
            const name = new FormData(event.currentTarget).get("name");
            void run(async () => {
              const server = await send<Server>("POST", "/api/endpoints", { name, targetUrl: targetUrl.trim() });
              await mutate("/api/endpoints");
              await navigate(`/servers/${server.id}/connect`, { replace: true });
            });
          }}
        >
          <Field label="Name" hint="Only you see this.">
            {(ids) => <input {...ids} name="name" required maxLength={100} autoComplete="off" />}
          </Field>
          <Field
            label="Address that receives webhooks"
            hint={
              <>
                The full address on your test server, such as <code>https://test.example.com/webhook</code>. It cannot be
                changed later.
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
                value={targetUrl}
                onChange={(event) => setTargetUrl(event.target.value)}
              />
            )}
          </Field>
          {local ? (
            <p className="note">
              <code>localhost</code> means the computer this service runs on, so it will not reach yours. If you run this
              service on your own computer with Docker, use <code>host.docker.internal</code> in its place.
            </p>
          ) : null}
          <Problem error={error} />
          <button disabled={busy}>Save and continue</button>
        </form>
      </Steps>
    </>
  );
}

export function ConnectServer({ me }: { me: Me }) {
  const { id } = useParams();
  const { data: servers, error } = useServers();
  const check = useAction();
  if (!servers) return <Loading error={error} />;
  const server = servers.find((one) => one.id === id);
  if (!server) return <Problem error="This server does not exist, or it belongs to another account." />;
  const file = new URL(me.verificationPath, server.targetUrl).href;
  return (
    <>
      <title>{`Connect ${server.name}`}</title>
      <h1>{server.name}</h1>
      {server.verifiedAt ? (
        <Steps current={2}>
          <p>Copy this address into your payment provider's test dashboard, as the webhook address.</p>
          <Copyable value={receivingAddress(me, server)} label="webhook address" />
          <p>
            Webhooks sent there arrive here first. We save each one, then pass it to <code>{server.targetUrl}</code> and
            try again if your server does not answer.
          </p>
          <Link className="button" to={`/servers/${server.id}`}>
            Go to its webhooks
          </Link>
        </Steps>
      ) : (
        <Steps current={1}>
          <p>Nothing is sent to a server until you show that you control it. Make this address:</p>
          <Copyable value={file} label="address" />
          <p>answer with this code, and nothing else on the line:</p>
          <Copyable value={me.verificationCode} label="code" />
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
        </Steps>
      )}
    </>
  );
}

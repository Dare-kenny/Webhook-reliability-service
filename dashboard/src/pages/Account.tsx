import { useState } from "react";
import { Link } from "react-router";
import useSWR, { mutate } from "swr";

import { type ApiKey, type Me, send } from "../api";
import { Copyable, Field, Loading, NewSecret, Problem, useAction } from "../parts";

export function Account({ me }: { me: Me }) {
  const { data: keys, error } = useSWR<ApiKey[]>("/api/keys");
  const change = useAction();
  const [created, setCreated] = useState<string | null>(null);
  return (
    <>
      <title>Account</title>
      <h1>Account</h1>
      <p>
        Signed in as <strong>{me.login}</strong> through GitHub. <Link to="/privacy">What we keep about you</Link>
      </p>

      <h2>Verification code</h2>
      <p>
        Your servers show this code at <code>{me.verificationPath}</code> to prove they are yours. It is the same for all of
        them.
      </p>
      <Copyable value={me.verificationCode} label="verification code" />

      <h2>API keys</h2>
      <p>
        Only needed for scripts. Everything on this site works without one. Send a key with each request as{" "}
        <code>Authorization: Bearer</code>, then a space and the key.
      </p>
      <form
        className="one-line"
        onSubmit={(event) => {
          event.preventDefault();
          const form = event.currentTarget;
          const name = new FormData(form).get("name");
          void change.run(async () => {
            setCreated((await send<{ key: string }>("POST", "/api/keys", { name })).key);
            form.reset();
            await mutate("/api/keys");
          });
        }}
      >
        <Field label="Name for a new key">
          {(ids) => <input {...ids} name="name" required maxLength={100} autoComplete="off" />}
        </Field>
        <button disabled={change.busy}>Create key</button>
      </form>
      <Problem error={change.error} />
      {created ? <NewSecret title="Copy your new key now." value={created} /> : null}
      {keys ? (
        <ul className="keys">
          {keys.map((key) => (
            <li key={key.id}>
              <span>{key.name}</span>
              <code>{key.hint}...</code>
              <button
                type="button"
                className="quiet"
                disabled={change.busy}
                aria-label={`Revoke ${key.name}`}
                onClick={() =>
                  change.run(async () => {
                    await send("DELETE", `/api/keys/${key.id}`);
                    setCreated(null);
                    await mutate("/api/keys");
                  })
                }
              >
                Revoke
              </button>
            </li>
          ))}
        </ul>
      ) : (
        <Loading error={error} />
      )}
    </>
  );
}

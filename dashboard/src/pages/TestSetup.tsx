import { useState } from "react";
import { Link } from "react-router";
import useSWR, { mutate } from "swr";

import { type Server, type Signature, send, type TestSetup } from "../api";
import { Field, Loading, NewSecret, Problem, useAction } from "../parts";

interface Preset {
  name: string;
  settings: Signature;
}

const BLANK: Signature = {
  method: "HMAC",
  header: "",
  timestampHeader: null,
  algorithm: "SHA512",
  encoding: "HEX",
  signedText: "{body}",
  headerValue: "{signature}",
};

type SecretChoice = "keep" | "make" | "own";

export function TestSetupPage({ server }: { server: Server }) {
  const path = `/api/endpoints/${server.id}/test-setup`;
  // Not refreshed on its own, because that would replace what is being typed.
  const { data: setup, error } = useSWR<TestSetup>(path, { revalidateOnFocus: false });
  const { data: presets } = useSWR<Preset[]>("/api/signature-presets", { revalidateOnFocus: false });
  if (!setup || !presets) return <Loading error={error} />;
  const saved = () => Promise.all([mutate(path), mutate("/api/endpoints")]);
  return (
    <>
      <title>{`Test setup for ${server.name}`}</title>
      <SignatureForm server={server} saved={setup.signature} presets={presets} onSaved={saved} />
      {setup.signature ? (
        <p className="onward">
          <Link to={`/servers/${server.id}/tests`}>
            Go to the tests
          </Link>
        </p>
      ) : null}
    </>
  );
}

function SignatureForm(props: {
  server: Server;
  saved: Signature | null;
  presets: Preset[];
  onSaved: () => Promise<unknown>;
}) {
  const { server, saved, presets } = props;
  const [form, setForm] = useState<Signature>({ ...BLANK, ...saved });
  const hasSecret = saved !== null && saved.method !== "NONE";
  const [secretChoice, setSecretChoice] = useState<SecretChoice>(hasSecret ? "keep" : "make");
  const [secret, setSecret] = useState("");
  const [result, setResult] = useState<{ secret: string | null } | null>(null);
  const { busy, error, run } = useAction();
  const set = (change: Partial<Signature>) => {
    setForm((current) => ({ ...current, ...change }));
    setResult(null);
  };
  const preset = presets.findIndex((one) =>
    (Object.keys(one.settings) as (keyof Signature)[]).every((key) => one.settings[key] === (form[key] || null)),
  );
  const signs = form.method !== "NONE";
  return (
    <section>
      <h2>How your provider signs webhooks</h2>
      <p>
        A signature is a code that proves a webhook really came from your provider. Tell us how your provider makes it, so
        that we can send real-looking webhooks and fake ones. You can find this in your provider's documentation.
      </p>
      <form
        onSubmit={(event) => {
          event.preventDefault();
          void run(async () => {
            const made = await send<{ secret: string | null }>("PUT", `/api/endpoints/${server.id}/signature`, {
              ...form,
              header: form.header?.trim() || null,
              timestampHeader: form.timestampHeader?.trim() || null,
              signedText: form.signedText || null,
              headerValue: form.headerValue || null,
              secret: signs && secretChoice === "own" ? secret : undefined,
              generateSecret: signs && secretChoice === "make",
            });
            setResult(made);
            setSecret("");
            setSecretChoice(signs ? "keep" : "make");
            await props.onSaved();
          });
        }}
      >
        <Field label="Fill in for a known provider" hint="Any provider works. If yours is not listed, fill in the form yourself.">
          {(ids) => (
            <select {...ids} value={preset} onChange={(event) => set({ ...BLANK, ...presets[Number(event.target.value)]?.settings })}>
              <option value={-1}>Another provider</option>
              {presets.map((one, i) => (
                <option key={one.name} value={i}>
                  {one.name}
                </option>
              ))}
            </select>
          )}
        </Field>
        <Field label="How it signs">
          {(ids) => (
            <select {...ids} value={form.method} onChange={(event) => set({ method: event.target.value as Signature["method"] })}>
              <option value="HMAC">A new code for each webhook (HMAC)</option>
              <option value="TOKEN">The same secret with every webhook</option>
              <option value="NONE">It does not sign webhooks</option>
            </select>
          )}
        </Field>
        {signs ? (
          <Field label="Header that carries it" hint={<>For example <code>x-provider-signature</code></>}>
            {(ids) => (
              <input
                {...ids}
                required
                maxLength={100}
                autoComplete="off"
                spellCheck={false}
                value={form.header ?? ""}
                onChange={(event) => set({ header: event.target.value })}
              />
            )}
          </Field>
        ) : null}
        {form.method === "HMAC" ? (
          <div className="pair">
            <Field label="Algorithm">
              {(ids) => (
                <select
                  {...ids}
                  value={form.algorithm ?? "SHA512"}
                  onChange={(event) => set({ algorithm: event.target.value as Signature["algorithm"] })}
                >
                  <option value="SHA512">SHA-512</option>
                  <option value="SHA256">SHA-256</option>
                  <option value="SHA1">SHA-1</option>
                </select>
              )}
            </Field>
            <Field label="Written as">
              {(ids) => (
                <select
                  {...ids}
                  value={form.encoding ?? "HEX"}
                  onChange={(event) => set({ encoding: event.target.value as Signature["encoding"] })}
                >
                  <option value="HEX">Hex</option>
                  <option value="BASE64">Base64</option>
                  <option value="HEX_THEN_BASE64">Hex, then base64</option>
                </select>
              )}
            </Field>
          </div>
        ) : null}
        {signs ? (
          <details>
            <summary>Timestamps and unusual formats</summary>
            {form.method === "HMAC" ? (
              <>
                <Field label="Text that is signed" hint={<>Usually just <code>{"{body}"}</code>. Some use <code>{"{timestamp}.{body}"}</code></>}>
                  {(ids) => <input {...ids} spellCheck={false} value={form.signedText ?? ""} onChange={(event) => set({ signedText: event.target.value })} />}
                </Field>
                <Field label="Header for the timestamp" hint="Leave this empty if there is none.">
                  {(ids) => <input {...ids} spellCheck={false} value={form.timestampHeader ?? ""} onChange={(event) => set({ timestampHeader: event.target.value })} />}
                </Field>
              </>
            ) : null}
            <Field label="What the header contains" hint={<>Usually just <code>{"{signature}"}</code>. Some use <code>{"Bearer {signature}"}</code></>}>
              {(ids) => <input {...ids} spellCheck={false} value={form.headerValue ?? ""} onChange={(event) => set({ headerValue: event.target.value })} />}
            </Field>
          </details>
        ) : null}
        {signs ? (
          <fieldset>
            <legend>Test secret</legend>
            <p className="hint">Your test server uses this to tell real webhooks from fake ones. Never use a secret from a live account.</p>
            {(hasSecret ? (["keep", "make", "own"] as const) : (["make", "own"] as const)).map((choice) => (
              <label key={choice} className="choice">
                <input type="radio" name="secret" checked={secretChoice === choice} onChange={() => setSecretChoice(choice)} />
                {{ keep: "Keep the saved one", make: "Make a new one for me", own: "Use my own test secret" }[choice]}
              </label>
            ))}
            {secretChoice === "own" ? (
              <Field label="Your test secret" hint="8 to 500 characters, with no spaces.">
                {(ids) => (
                  <input
                    {...ids}
                    type="password"
                    required
                    minLength={8}
                    maxLength={500}
                    autoComplete="off"
                    value={secret}
                    onChange={(event) => setSecret(event.target.value)}
                  />
                )}
              </Field>
            ) : null}
          </fieldset>
        ) : null}
        <Problem error={error} />
        <button disabled={busy}>Save signature settings</button>
        {result && !result.secret ? (
          <span role="status" className="saved">
            Saved
          </span>
        ) : null}
      </form>
      {result?.secret ? (
        <NewSecret title="Saved. Copy this secret now." value={result.secret}>
          <p>Copy it, and put it on your test server where your provider's secret is now. Then restart the server.</p>
        </NewSecret>
      ) : null}
    </section>
  );
}

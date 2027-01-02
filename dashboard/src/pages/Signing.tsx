import { useState } from "react";

import { type Preset, type Server, type Signature, send } from "../api";
import { Field } from "../parts";

const BLANK: Signature = {
  method: "HMAC",
  header: "",
  timestampHeader: null,
  algorithm: "SHA512",
  encoding: "HEX",
  signedText: "{body}",
  headerValue: "{signature}",
};

function onList(saved: Signature | null, presets: Preset[]): boolean {
  if (!saved || saved.method === "KNOWN") return true;
  return presets.some((one) => (Object.keys(one.settings) as (keyof Signature)[]).every((key) => one.settings[key] === saved[key]));
}

/** The test secret, and how the provider signs if it is not one that we know. */
export function useSigning(server: Server, saved: Signature | null, presets: Preset[]) {
  const [own, setOwn] = useState(() => !onList(saved, presets));
  const [form, setForm] = useState<Signature>(() => (onList(saved, presets) ? BLANK : { ...BLANK, ...saved }));
  const hasSecret = saved !== null && saved.method !== "NONE";
  const [changing, setChanging] = useState(!hasSecret);
  const [secret, setSecret] = useState("");
  const signs = !own || form.method !== "NONE";
  const asks = signs && (changing || !hasSecret);
  return {
    own,
    setOwn,
    form,
    set: (change: Partial<Signature>) => setForm((current) => ({ ...current, ...change })),
    signs,
    asks,
    setChanging,
    secret,
    setSecret,
    save: () =>
      send("PUT", `/api/endpoints/${server.id}/signature`, {
        ...(own
          ? {
              ...form,
              header: form.header?.trim() || null,
              timestampHeader: form.timestampHeader?.trim() || null,
              signedText: form.signedText || null,
              headerValue: form.headerValue || null,
            }
          : { method: "KNOWN" }),
        secret: asks ? secret : undefined,
      }),
  };
}

export function SigningFields({ signing, presets }: { signing: ReturnType<typeof useSigning>; presets: Preset[] }) {
  const { own, form, set } = signing;
  return (
    <>
      {signing.asks ? (
        <Field
          label="Your test secret"
          hint="The secret your test server uses to check webhooks. You chose it, or got it, in your provider's test dashboard. We encrypt it. Never use one from a live account."
        >
          {(ids) => (
            <input
              {...ids}
              type="password"
              required
              minLength={8}
              maxLength={500}
              autoComplete="off"
              value={signing.secret}
              onChange={(event) => signing.setSecret(event.target.value)}
            />
          )}
        </Field>
      ) : signing.signs ? (
        <div className="field">
          <p>Your test secret is saved.</p>
          <button type="button" className="quiet" onClick={() => signing.setChanging(true)}>
            Use a different secret
          </button>
        </div>
      ) : null}
      <label className="choice">
        <input type="checkbox" checked={own} onChange={(event) => signing.setOwn(event.target.checked)} />
        <span>
          My provider is not one of these: {presets.map((one) => one.name).join(", ")}.
        </span>
      </label>
      {own ? (
        <fieldset>
          <legend>How your provider signs webhooks</legend>
          <p className="hint">A signature is a code that proves a webhook is real. Your provider's documentation explains how it is made.</p>
          <Field label="How it signs">
            {(ids) => (
              <select {...ids} value={form.method} onChange={(event) => set({ method: event.target.value as Signature["method"] })}>
                <option value="HMAC">A new code for each webhook (HMAC)</option>
                <option value="TOKEN">The same secret with every webhook</option>
                <option value="NONE">It does not sign webhooks</option>
              </select>
            )}
          </Field>
          {form.method !== "NONE" ? (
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
                    <option value="HEX_UPPERCASE">Hex in capital letters</option>
                    <option value="BASE64">Base64</option>
                    <option value="HEX_THEN_BASE64">Hex, then base64</option>
                  </select>
                )}
              </Field>
            </div>
          ) : null}
          {form.method !== "NONE" ? (
            <details>
              <summary>Timestamps and unusual formats</summary>
              {form.method === "HMAC" ? (
                <>
                  <Field
                    label="Text that is signed"
                    hint={<>Usually just <code>{"{body}"}</code>. Some use <code>{"{timestamp}.{body}"}</code></>}
                  >
                    {(ids) => (
                      <input {...ids} spellCheck={false} value={form.signedText ?? ""} onChange={(event) => set({ signedText: event.target.value })} />
                    )}
                  </Field>
                  <Field label="Header for the timestamp" hint="Leave this empty if there is none.">
                    {(ids) => (
                      <input
                        {...ids}
                        spellCheck={false}
                        value={form.timestampHeader ?? ""}
                        onChange={(event) => set({ timestampHeader: event.target.value })}
                      />
                    )}
                  </Field>
                </>
              ) : null}
              <Field
                label="What the header contains"
                hint={<>Usually just <code>{"{signature}"}</code>. Some use <code>{"Bearer {signature}"}</code></>}
              >
                {(ids) => (
                  <input {...ids} spellCheck={false} value={form.headerValue ?? ""} onChange={(event) => set({ headerValue: event.target.value })} />
                )}
              </Field>
            </details>
          ) : null}
        </fieldset>
      ) : null}
    </>
  );
}

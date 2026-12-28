import { type ReactNode, useId, useState } from "react";

import { ApiError } from "./api";

const DATE = new Intl.DateTimeFormat("en-GB", {
  day: "numeric",
  month: "short",
  hour: "2-digit",
  minute: "2-digit",
  second: "2-digit",
});
const CLOCK = new Intl.DateTimeFormat("en-GB", { hour: "2-digit", minute: "2-digit", second: "2-digit" });

export function When({ at, clock = false }: { at: string; clock?: boolean }) {
  return <time dateTime={at}>{(clock ? CLOCK : DATE).format(new Date(at))}</time>;
}

export function count(n: number, one: string, many = `${one}s`): string {
  return `${n} ${n === 1 ? one : many}`;
}

/** The solid label is kept for failures, so that they are the first thing seen. */
export function Mark({ failed = false, children }: { failed?: boolean; children: ReactNode }) {
  return <span className={failed ? "mark mark-failed" : "mark"}>{children}</span>;
}

export function Problem({ error }: { error: unknown }) {
  if (!error) return null;
  return (
    <p className="problem" role="alert">
      {error instanceof Error ? error.message : String(error)}
    </p>
  );
}

/** What to show while loading, or when loading failed. */
export function Loading({ error }: { error?: unknown }) {
  if (error instanceof ApiError && error.status === 404) {
    return <Problem error="This does not exist, or it belongs to another account." />;
  }
  return error ? <Problem error={error} /> : <p role="status">Loading</p>;
}

/** Runs one action at a time and keeps its error. */
export function useAction() {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  async function run(action: () => Promise<unknown>) {
    setBusy(true);
    setError(null);
    try {
      await action();
    } catch (problem) {
      setError(problem);
    } finally {
      setBusy(false);
    }
  }
  return { busy, error, run };
}

export function Copyable({ value, label }: { value: string; label: string }) {
  const [copied, setCopied] = useState(false);
  return (
    <div className="copyable">
      <code>{value}</code>
      <button
        type="button"
        className="quiet"
        aria-label={`Copy ${label}`}
        onClick={async () => {
          await navigator.clipboard.writeText(value);
          setCopied(true);
          setTimeout(() => setCopied(false), 2000);
        }}
      >
        {copied ? "Copied" : "Copy"}
      </button>
    </div>
  );
}

/** Secrets are never sent to the page again, so this is the only chance to copy one. */
export function NewSecret({ title, value, children }: { title: string; value: string; children?: ReactNode }) {
  return (
    <div className="new-secret" role="status">
      <p>
        <strong>{title}</strong> It will not be shown again.
      </p>
      <Copyable value={value} label="secret" />
      {children}
    </div>
  );
}

/** Gives the control its label and hint. */
export function Field(props: { label: string; hint?: ReactNode; children: (ids: { id: string; "aria-describedby"?: string }) => ReactNode }) {
  const id = useId();
  return (
    <div className="field">
      <label htmlFor={id}>{props.label}</label>
      {props.hint ? (
        <p className="hint" id={`${id}-hint`}>
          {props.hint}
        </p>
      ) : null}
      {props.children({ id, "aria-describedby": props.hint ? `${id}-hint` : undefined })}
    </div>
  );
}

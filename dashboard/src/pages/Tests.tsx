import { useMemo, useState } from "react";
import { Link, useNavigate } from "react-router";
import useSWR, { mutate } from "swr";

import { type Preset, type RunRequest, type RunSummary, type Server, send, type TestSetup } from "../api";
import { fields, guess, type JsonField } from "../json";
import { Field, Loading, Mark, Problem, useAction, When } from "../parts";
import { SigningFields, useSigning } from "./Signing";

export function Tests({ server }: { server: Server }) {
  const { data: runs, error } = useSWR<RunSummary[]>(`/api/endpoints/${server.id}/attack-runs`, {
    refreshInterval: (latest) => (latest?.some((run) => run.status === "RUNNING") ? 2000 : 0),
  });
  // Not refreshed on its own, because that would replace what is being typed.
  const { data: setup } = useSWR<TestSetup>(`/api/endpoints/${server.id}/test-setup`, { revalidateOnFocus: false });
  const { data: presets } = useSWR<Preset[]>("/api/signature-presets", { revalidateOnFocus: false });
  if (!runs || !setup || !presets) return <Loading error={error} />;
  return (
    <>
      <title>{`Tests for ${server.name}`}</title>
      <h2>Find bugs in your webhook code</h2>
      <p>
        Paste one webhook. We send copies of it to your server: some normal, some repeated, fake or late. Then we show you
        what your server did. It usually takes less than a minute.
      </p>
      <RunForm server={server} setup={setup} presets={presets} />
      {runs.length > 0 ? <PastRuns runs={runs} /> : null}
    </>
  );
}

function PastRuns({ runs }: { runs: RunSummary[] }) {
  return (
    <>
      <h2>Past runs</h2>
      <p className="hint">We delete reports after 30 days.</p>
      <table>
        <thead>
          <tr>
            <th scope="col">Started</th>
            <th scope="col">Result</th>
          </tr>
        </thead>
        <tbody>
          {runs.map((run) => (
            <tr key={run.id}>
              <td>
                <Link to={`/reports/${run.id}`}>
                  <When at={run.startedAt} />
                </Link>
              </td>
              <td>
                <RunResult run={run} />
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </>
  );
}

function RunResult({ run }: { run: RunSummary }) {
  if (run.status === "RUNNING") return <>Running now</>;
  const rest = [
    run.passed ? `${run.passed} passed` : null,
    run.checkYourself ? `${run.checkYourself} to check yourself` : null,
    run.skipped ? `${run.skipped} not tested` : null,
  ].filter(Boolean);
  return (
    <>
      {run.failed ? <Mark failed>{run.failed} failed</Mark> : null} {rest.join(", ")}
      {run.status === "FINISHED" ? null : <span className="run-problem">Stopped early: {run.problem}</span>}
    </>
  );
}

function JsonBox(props: { label: string; hint: string; required?: boolean; value: string; onChange: (text: string) => void }) {
  const broken = props.value.trim() !== "" && fields(props.value).length === 0;
  return (
    <>
      <Field label={props.label} hint={props.hint}>
        {(ids) => (
          <textarea
            {...ids}
            required={props.required}
            rows={8}
            maxLength={200_000}
            spellCheck={false}
            value={props.value}
            onChange={(event) => props.onChange(event.target.value)}
          />
        )}
      </Field>
      {broken ? <Problem error="This is not complete JSON. Copy everything from the first { to the last }." /> : null}
    </>
  );
}

function PathPicker(props: {
  label: string;
  hint: string;
  none?: string;
  options: JsonField[];
  value: string;
  onChange: (path: string) => void;
}) {
  return (
    <Field label={props.label} hint={props.hint}>
      {(ids) => (
        <select {...ids} required={!props.none} value={props.value} onChange={(event) => props.onChange(event.target.value)}>
          <option value="">{props.none ?? "Choose a field"}</option>
          {props.options.map((field) => (
            <option key={field.path} value={field.path}>
              {field.path.slice(1).replaceAll("/", ", ")}: {String(field.value).slice(0, 60)}
            </option>
          ))}
        </select>
      )}
    </Field>
  );
}

/** What the developer chose. Anything left out is guessed from the webhook. */
interface Choices {
  reference?: string;
  amount?: string;
  date?: string;
  unique?: string[];
  keep?: boolean;
}

function choicesFrom(last: RunRequest | null): Choices {
  if (!last?.event.body) return {};
  return {
    reference: last.referencePath,
    amount: last.amountPath ?? "",
    date: last.datePath ?? "",
    unique: last.uniquePaths ?? [],
    keep: last.keepReference ?? false,
  };
}

function RunForm({ server, setup, presets }: { server: Server; setup: TestSetup; presets: Preset[] }) {
  const last = setup.lastRequest;
  const navigate = useNavigate();
  const { busy, error, run } = useAction();
  const signing = useSigning(server, setup.signature, presets);
  const [body, setBody] = useState(last?.event.body ?? "");
  const [earlier, setEarlier] = useState(last?.earlierEvent?.body ?? "");
  const [choices, setChoices] = useState<Choices>(() => choicesFrom(last));
  const choose = (change: Choices) => setChoices((current) => ({ ...current, ...change }));

  const all = useMemo(() => fields(body), [body]);
  const guessed = useMemo(() => guess(all), [all]);
  const texts = all.filter((field) => typeof field.value === "string" && field.value !== "");
  // A choice left over from a different webhook does not count.
  const pick = (chosen: string | undefined, guessedPath: string) =>
    chosen === "" || all.some((field) => field.path === chosen) ? chosen! : guessedPath;
  const reference = pick(choices.reference || undefined, guessed.reference);
  const amount = pick(choices.amount, guessed.amount);
  const date = pick(choices.date, guessed.date);
  const unique = (choices.unique ?? guessed.unique).filter(
    (path) => path !== reference && all.some((field) => field.path === path),
  );
  // Without an amount, the server has to ask the provider how much was paid.
  const keep = choices.keep ?? guessed.amount === "";

  return (
    <form
      onSubmit={(submitted) => {
        submitted.preventDefault();
        void run(async () => {
          await signing.save();
          const request: RunRequest = {
            testServer: true,
            event: { body },
            referencePath: reference,
            uniquePaths: unique,
            amountPath: amount || null,
            datePath: keep ? null : date || null,
            earlierEvent: !keep && earlier.trim() ? { body: earlier } : null,
            keepReference: keep,
          };
          try {
            const { id } = await send<{ id: string }>("POST", `/api/endpoints/${server.id}/attack-runs`, request);
            await navigate(`/reports/${id}`);
          } finally {
            await mutate(`/api/endpoints/${server.id}/test-setup`);
          }
        });
      }}
    >
      <JsonBox
        label="Your webhook's JSON"
        hint="Copy it from your payment provider's test dashboard or documentation. Choose a webhook that makes your server add money, such as a successful payment. Test data only."
        required
        value={body}
        onChange={setBody}
      />
      {all.length > 0 ? (
        <>
          <PathPicker
            label="Payment reference"
            hint="The ID that is different for each payment. We guess these fields, so check them."
            options={texts}
            value={reference}
            onChange={(path) => choose({ reference: path })}
          />
          <div className={keep ? undefined : "pair"}>
            <PathPicker
              label="Amount"
              hint="We change it, to see if your server notices."
              none="None, skip that test"
              options={all}
              value={amount}
              onChange={(path) => choose({ amount: path })}
            />
            {keep ? null : (
              <PathPicker
                label="Date"
                hint="We set it to yesterday, to test a late webhook."
                none="None, skip that test"
                options={all}
                value={date}
                onChange={(path) => choose({ date: path })}
              />
            )}
          </div>
          <fieldset>
            <legend>Which payment ID should we send?</legend>
            <label className="choice">
              <input type="radio" name="payment" checked={!keep} onChange={() => choose({ keep: false })} />
              <span>
                <strong>Make up a new ID for each test.</strong> Choose this if the webhook itself tells your server how much
                was paid.
              </span>
            </label>
            <label className="choice">
              <input type="radio" name="payment" checked={keep} onChange={() => choose({ keep: true })} />
              <span>
                <strong>Keep the real payment ID.</strong> Choose this if your server asks your provider about each payment,
                because your provider does not know a made-up ID.
              </span>
            </label>
            {keep ? (
              <p className="note">
                Use a new test payment that your server has not handled yet. Write down the customer's balance before you run
                the tests, so that you can see how much was added.
              </p>
            ) : null}
          </fieldset>
        </>
      ) : null}
      <SigningFields signing={signing} presets={presets} />
      {all.length > 0 ? (
        <details>
          <summary>More choices</summary>
          <fieldset>
            <legend>Which other fields are different for each webhook?</legend>
            <p className="hint">Tick the IDs your server checks. We change them for each test that uses a made-up payment.</p>
            {all
              .filter((field) => field.path !== reference)
              .map((field) => (
                <label key={field.path} className="choice">
                  <input
                    type="checkbox"
                    checked={unique.includes(field.path)}
                    onChange={(changed) =>
                      choose({
                        unique: changed.target.checked ? [...unique, field.path] : unique.filter((path) => path !== field.path),
                      })
                    }
                  />
                  <span>
                    {field.path.slice(1).replaceAll("/", ", ")}: <code>{String(field.value).slice(0, 60)}</code>
                  </span>
                </label>
              ))}
          </fieldset>
          {keep ? null : (
            <JsonBox
              label="A webhook that should come first"
              hint="Such as the same payment while it was pending. We send it last, to see if the wrong order confuses your server. Leave this empty to skip that test."
              value={earlier}
              onChange={setEarlier}
            />
          )}
        </details>
      ) : null}
      <label className="choice">
        <input type="checkbox" required defaultChecked={last !== null} />
        This is a test server. The tests create fake payments on it.
      </label>
      <Problem error={error} />
      <button disabled={busy || all.length === 0}>{last ? "Run the tests again" : "Run the tests"}</button>
    </form>
  );
}

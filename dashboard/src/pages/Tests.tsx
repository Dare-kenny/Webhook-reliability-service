import { useMemo, useState } from "react";
import { Link, useNavigate } from "react-router";
import useSWR, { mutate } from "swr";

import { type Content, type Me, receivingAddress, type RunRequest, type RunSummary, type Sample, type Server, send, type TestSetup, type WebhookSummary } from "../api";
import { fields, indent, type JsonField } from "../json";
import { Copyable, Field, Loading, Mark, Problem, useAction, When } from "../parts";

export function Tests({ me, server }: { me: Me; server: Server }) {
  const runsPath = `/api/endpoints/${server.id}/attack-runs`;
  const { data: runs, error } = useSWR<RunSummary[]>(runsPath, {
    refreshInterval: (latest) => (latest?.some((run) => run.status === "RUNNING") ? 2000 : 0),
  });
  const { data: setup } = useSWR<TestSetup>(`/api/endpoints/${server.id}/test-setup`, { revalidateOnFocus: false });
  const { data: arrived } = useSWR<WebhookSummary[]>(`/api/events?endpointId=${server.id}`, { revalidateOnFocus: false });
  if (!runs || !setup || !arrived) return <Loading error={error} />;
  return (
    <>
      <title>{`Tests for ${server.name}`}</title>
      <h2>Run the tests</h2>
      <p>
        This checks if the code that receives your webhooks has a bug. We make copies of one of your webhooks and send them to
        your server in 8 tests: some are normal, some are repeated, fake, late or in the wrong order. It takes up to 80
        seconds.
      </p>
      {arrived.length === 0 ? (
        <>
          <p>
            <strong>We need one of your webhooks to copy.</strong> Copy this webhook address, paste it into your payment
            provider's test dashboard, then make a test payment.
          </p>
          <Copyable value={receivingAddress(me, server)} label="webhook address" />
        </>
      ) : null}
      {setup.signature ? (
        <RunForm server={server} arrived={arrived} last={setup.lastRequest} checked={server.checkSaved} />
      ) : (
        <>
          <p>Before the first run, tell us how your provider signs webhooks.</p>
          <Link className="button" to={`/servers/${server.id}/setup`}>
            Set up the tests
          </Link>
        </>
      )}
      {runs.length > 0 ? (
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
      ) : null}
    </>
  );
}

function RunResult({ run }: { run: RunSummary }) {
  if (run.status === "RUNNING") return <>Running now</>;
  const rest = [
    run.passed ? `${run.passed} passed` : null,
    run.checkYourself ? `${run.checkYourself} to check yourself` : null,
    run.skipped ? `${run.skipped} skipped` : null,
  ].filter(Boolean);
  return (
    <>
      {run.failed ? <Mark failed>{run.failed} failed</Mark> : null} {rest.join(", ")}
      {run.status === "FINISHED" ? null : <span className="run-problem">Stopped early: {run.problem}</span>}
    </>
  );
}

const PASTE = "paste";
const NONE = "";

/** One choice of webhook, and its text once it is known. */
function useSample(initial: Sample | null | undefined, fallback: string) {
  const [choice, setChoice] = useState(initial?.eventId ?? (initial?.body ? PASTE : fallback));
  const [pasted, setPasted] = useState(initial?.body ?? "");
  const content = useSWR<Content>(choice && choice !== PASTE ? `/api/events/${choice}/content` : null, {
    revalidateIfStale: false,
    revalidateOnFocus: false,
  });
  const text = choice === PASTE ? pasted : (content.data?.body ?? "");
  // Headers given through the API are kept, so that running again sends the same thing.
  const headers = pasted === initial?.body ? initial?.headers : undefined;
  const sample: Sample | null = choice === NONE ? null : choice === PASTE ? { body: pasted, headers } : { eventId: choice };
  return { choice, setChoice, pasted, setPasted, text, sample, error: content.error };
}

function SamplePicker(props: {
  label: string;
  hint: string;
  optional?: boolean;
  arrived: WebhookSummary[];
  sample: ReturnType<typeof useSample>;
}) {
  const { arrived, sample } = props;
  const listed = [NONE, PASTE].includes(sample.choice) || arrived.some((webhook) => webhook.id === sample.choice);
  return (
    <>
      <Field label={props.label} hint={props.hint}>
        {(ids) => (
          <select {...ids} value={sample.choice} onChange={(event) => sample.setChoice(event.target.value)}>
            {props.optional ? <option value={NONE}>None, skip that test</option> : null}
            <option value={PASTE}>Paste one</option>
            {listed ? null : <option value={sample.choice}>The one used last time</option>}
            {arrived.map((webhook) => (
              <option key={webhook.id} value={webhook.id}>
                Arrived {new Date(webhook.receivedAt).toLocaleString("en-GB")}
              </option>
            ))}
          </select>
        )}
      </Field>
      {sample.choice === PASTE ? (
        <Field label="Its content" hint="JSON from your provider's documentation or test dashboard. Test data only.">
          {(ids) => (
            <textarea
              {...ids}
              required
              rows={8}
              spellCheck={false}
              value={sample.pasted}
              onChange={(event) => sample.setPasted(event.target.value)}
            />
          )}
        </Field>
      ) : sample.text ? (
        <details>
          <summary>See its content</summary>
          <pre tabIndex={0} aria-label="Content">
            {indent(sample.text) ?? sample.text}
          </pre>
        </details>
      ) : null}
      {sample.error ? <Problem error="That webhook is no longer saved. Choose another." /> : null}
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
  // A choice left over from a different webhook must not look as if it were still made.
  const value = props.options.some((field) => field.path === props.value) ? props.value : "";
  return (
    <Field label={props.label} hint={props.hint}>
      {(ids) => (
        <select {...ids} required={!props.none} value={value} onChange={(event) => props.onChange(event.target.value)}>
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

function RunForm(props: { server: Server; arrived: WebhookSummary[]; last: RunRequest | null; checked: boolean }) {
  const { server, arrived, last } = props;
  const navigate = useNavigate();
  const { busy, error, run } = useAction();
  const event = useSample(last?.event, arrived[0]?.id ?? PASTE);
  const earlier = useSample(last?.earlierEvent, NONE);
  const [reference, setReference] = useState(last?.referencePath ?? "");
  const [amount, setAmount] = useState(last?.amountPath ?? "");
  const [date, setDate] = useState(last?.datePath ?? "");
  const [unique, setUnique] = useState<string[]>(last?.uniquePaths ?? []);
  const [credits, setCredits] = useState(last?.creditsAfterBoth ?? 1);

  const all = useMemo(() => fields(event.text), [event.text]);
  const texts = all.filter((field) => typeof field.value === "string" && field.value !== "");
  const has = (path: string) => all.some((field) => field.path === path);

  return (
    <form
      onSubmit={(submitted) => {
        submitted.preventDefault();
        void run(async () => {
          const request: RunRequest = {
            testServer: true,
            event: event.sample!,
            referencePath: reference,
            uniquePaths: unique.filter((path) => has(path) && path !== reference),
            amountPath: has(amount) ? amount : null,
            datePath: has(date) ? date : null,
            earlierEvent: earlier.sample,
            creditsAfterBoth: earlier.sample ? credits : null,
          };
          const { id } = await send<{ id: string }>("POST", `/api/endpoints/${server.id}/attack-runs`, request);
          void mutate(`/api/endpoints/${server.id}/test-setup`);
          await navigate(`/reports/${id}`);
        });
      }}
    >
      {props.checked ? null : (
        <p className="note">
          We cannot see how many times your server added the money, so you will have to check most results yourself. To let us
          check, <Link to={`/servers/${server.id}/setup`}>add a check address</Link>.
        </p>
      )}
      <SamplePicker
        label="Webhook to copy"
        hint="Choose one that makes your server add money for a customer, such as a successful payment."
        arrived={arrived}
        sample={event}
      />
      {all.length > 0 ? (
        <>
          <PathPicker
            label="Payment reference"
            hint="The ID that is different for each payment."
            options={texts}
            value={reference}
            onChange={setReference}
          />
          <div className="pair">
            <PathPicker
              label="Amount"
              hint="We change it, to see if your server notices."
              none="None, skip that test"
              options={all}
              value={amount}
              onChange={setAmount}
            />
            <PathPicker
              label="Date"
              hint="We set it to yesterday, to test a late webhook."
              none="None, skip that test"
              options={all}
              value={date}
              onChange={setDate}
            />
          </div>
          <details>
            <summary>Other IDs in the webhook{unique.length ? `, ${unique.length} chosen` : ""}</summary>
            <fieldset>
              <legend>Which of these are also different for each webhook?</legend>
              <p className="hint">Tick the ones your server checks. We will change them for each test.</p>
              {all
                .filter((field) => field.path !== reference)
                .map((field) => (
                  <label key={field.path} className="choice">
                    <input
                      type="checkbox"
                      checked={unique.includes(field.path)}
                      onChange={(changed) =>
                        setUnique(
                          changed.target.checked ? [...unique, field.path] : unique.filter((path) => path !== field.path),
                        )
                      }
                    />
                    <span>
                      {field.path.slice(1).replaceAll("/", ", ")}: <code>{String(field.value).slice(0, 60)}</code>
                    </span>
                  </label>
                ))}
            </fieldset>
          </details>
        </>
      ) : event.text ? (
        <Problem error="This webhook is not JSON with fields in it, so it cannot be used for the tests." />
      ) : null}
      <SamplePicker
        label="Webhook that should come first"
        hint="Such as a pending payment. We send it last, to see if the wrong order confuses your server."
        optional
        arrived={arrived}
        sample={earlier}
      />
      {earlier.choice !== NONE ? (
        <Field label="Times the money should be added" hint="Usually 1.">
          {(ids) => (
            <input
              {...ids}
              className="short"
              type="number"
              min={0}
              max={10}
              required
              value={credits}
              onChange={(changed) => setCredits(changed.target.valueAsNumber)}
            />
          )}
        </Field>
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


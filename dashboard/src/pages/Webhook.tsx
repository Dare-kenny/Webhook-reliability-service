import { useMemo, useState } from "react";
import { Link, useParams } from "react-router";
import useSWR, { mutate } from "swr";

import { type Attempt, type Content, type Delivery, send, useServers, type Webhook } from "../api";
import { indent } from "../json";
import { count, Loading, Mark, Problem, useAction, When } from "../parts";
import { type Moment, Timeline } from "../Timeline";

const SOON = 2000;

/** Zero stops asking. A retry far in the future is asked about once it is due. */
function askAgainIn(webhook: Webhook | undefined): number {
  const waits = (webhook?.deliveries ?? []).flatMap((delivery) => {
    if (delivery.status === "DELIVERING") return [SOON];
    if (delivery.status === "PENDING") return [Math.max(SOON, new Date(delivery.dueAt).getTime() - Date.now())];
    return [];
  });
  return waits.length ? Math.min(...waits) : 0;
}

function moment(attempt: Attempt, cutOff: boolean): Moment {
  const { statusCode: status, error } = attempt;
  const waiting = attempt.finishedAt === null;
  return {
    name: `Try ${attempt.attemptNumber}`,
    start: new Date(attempt.startedAt).getTime(),
    end: attempt.finishedAt ? new Date(attempt.finishedAt).getTime() : null,
    answer: waiting ? (cutOff ? "Cut off when the service stopped" : "Waiting for an answer") : status ? `Answered ${status}` : `No answer: ${error}`,
    failed: waiting ? cutOff : !status || status < 200 || status > 299,
    reply: attempt.responseSnippet,
  };
}

function DeliveryHistory({ delivery }: { delivery: Delivery }) {
  const tries = count(delivery.attempts.length, "try", "tries");
  const newest = delivery.attempts.at(-1)?.attemptNumber;
  return (
    <section className="history">
      <h3>
        Sent <When at={delivery.attempts[0]?.startedAt ?? delivery.createdAt} />
      </h3>
      <p>
        {delivery.status === "SUCCEEDED" ? `Delivered after ${tries}.` : null}
        {delivery.status === "DEAD" ? (
          <>
            <Mark failed>Failed</Mark> after {tries}. It will not be tried again by itself.
          </>
        ) : null}
        {delivery.status === "DELIVERING" ? "Sending now." : null}
        {delivery.status === "PENDING" && delivery.attempts.length === 0 ? "Waiting to be sent." : null}
        {delivery.status === "PENDING" && delivery.attempts.length > 0 ? (
          <>
            Not delivered yet. Next try at <When at={delivery.dueAt} clock />.
          </>
        ) : null}
      </p>
      <Timeline
        moments={delivery.attempts.map((attempt) =>
          moment(attempt, delivery.status !== "DELIVERING" || attempt.attemptNumber !== newest),
        )}
      />
    </section>
  );
}

function ContentView({ id }: { id: string }) {
  // It never changes, so one load is enough.
  const { data: content, error } = useSWR<Content>(`/api/events/${id}/content`, {
    revalidateIfStale: false,
    revalidateOnFocus: false,
    revalidateOnReconnect: false,
  });
  const [asArrived, setAsArrived] = useState(false);
  const spaced = useMemo(() => (content && !content.base64 ? indent(content.body) : null), [content]);
  if (!content) return <Loading error={error} />;
  const headers = Object.entries(content.headers);
  return (
    <>
      <div className="heading">
        <h2>Content</h2>
        {spaced !== null ? (
          <button type="button" className="quiet" aria-pressed={asArrived} onClick={() => setAsArrived(!asArrived)}>
            Show exactly as it arrived
          </button>
        ) : null}
      </div>
      {content.base64 ? <p className="note">This is not text, so it is shown in base64.</p> : null}
      <pre tabIndex={0} aria-label="Content">
        {content.body === "" ? "Empty" : asArrived ? content.body : (spaced ?? content.body)}
      </pre>
      <details>
        <summary>{count(headers.length, "header")}</summary>
        <dl className="headers">
          {headers.map(([name, value]) => (
            <div key={name}>
              <dt>{name}</dt>
              <dd>{value}</dd>
            </div>
          ))}
        </dl>
      </details>
    </>
  );
}

export function WebhookPage() {
  const { id = "" } = useParams();
  const path = `/api/events/${encodeURIComponent(id)}`;
  // A new function on each render, because SWR only works out the wait again when it changes.
  const { data: webhook, error } = useSWR<Webhook>(path, { refreshInterval: (latest) => askAgainIn(latest) });
  const { data: servers } = useServers();
  const again = useAction();
  const server = servers?.find((one) => one.id === webhook?.endpointId);
  return (
    <>
      <title>Webhook</title>
      {server ? (
        <p className="back">
          <Link to={`/servers/${server.id}`}>All webhooks for {server.name}</Link>
        </p>
      ) : null}
      {webhook ? (
        <>
          <div className="heading">
            <h1>
              Webhook from <When at={webhook.receivedAt} />
            </h1>
            {server?.verifiedAt ? (
              <button
                type="button"
                disabled={again.busy}
                onClick={() =>
                  again.run(async () => {
                    await send("POST", `${path}/replay`);
                    await mutate(path);
                  })
                }
              >
                Send again
              </button>
            ) : null}
          </div>
          <Problem error={again.error ?? error} />
          {webhook.deliveries.length === 0 ? (
            <p>
              It arrived before you proved the server is yours, so it was kept and not sent.
              {server && !server.verifiedAt ? (
                <>
                  {" "}
                  <Link to={`/servers/${server.id}/connect`}>Prove it is yours</Link>, then send it again.
                </>
              ) : null}
            </p>
          ) : (
            webhook.deliveries.toReversed().map((delivery) => <DeliveryHistory key={delivery.id} delivery={delivery} />)
          )}
        </>
      ) : (
        <Loading error={error} />
      )}
      {error && !webhook ? null : <ContentView id={encodeURIComponent(id)} />}
    </>
  );
}

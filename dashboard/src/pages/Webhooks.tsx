import { Link } from "react-router";
import useSWRInfinite from "swr/infinite";

import { type Me, receivingAddress, type Server, type WebhookSummary } from "../api";
import { Copyable, count, Loading, Mark, Problem, When } from "../parts";

const PAGE = 50;

/** A retry can be an hour away, so only the first try is worth asking about every 2 seconds. */
function busy(webhook: WebhookSummary): boolean {
  return webhook.status === "DELIVERING" || (webhook.status === "PENDING" && webhook.attemptCount === 0);
}

function Status({ status, attemptCount }: WebhookSummary) {
  const tries = count(attemptCount ?? 0, "try", "tries");
  switch (status) {
    case "SUCCEEDED":
      return <>Delivered after {tries}</>;
    case "DEAD":
      return (
        <>
          <Mark failed>Failed</Mark> after {tries}
        </>
      );
    case "DELIVERING":
      return <>Sending now</>;
    case "PENDING":
      return attemptCount ? <>Trying again, {tries} so far</> : <>Waiting to be sent</>;
    default:
      return <>Kept, not sent</>;
  }
}

export function Webhooks({ me, server }: { me: Me; server: Server }) {
  const { data, error, size, setSize, isValidating, mutate } = useSWRInfinite<WebhookSummary[]>(
    (page: number, previous: WebhookSummary[] | null) => {
      if (previous && previous.length < PAGE) return null;
      const before = page > 0 ? `&before=${previous?.at(-1)?.id}` : "";
      return `/api/events?endpointId=${server.id}${before}`;
    },
    { refreshInterval: (pages) => (pages?.flat().some(busy) ? 2000 : 0) },
  );
  if (!data) return <Loading error={error} />;
  const webhooks = data.flat();
  return (
    <>
      <title>{`Logs for ${server.name}`}</title>
      <div className="heading">
        <h2>Logs</h2>
        <button type="button" className="quiet" disabled={isValidating} onClick={() => void mutate()}>
          Check for new ones
        </button>
      </div>
      <p className="hint">Every webhook that arrived, and what your server answered. We delete them after 30 days.</p>
      <Problem error={error} />
      {webhooks.length === 0 ? (
        <div className="empty">
          <p>No webhooks yet. Copy this address, paste it into your payment provider's test dashboard, then make a test payment.</p>
          <Copyable value={receivingAddress(me, server)} label="webhook address" />
        </div>
      ) : (
        <table>
          <thead>
            <tr>
              <th scope="col">Arrived</th>
              <th scope="col">Delivery</th>
            </tr>
          </thead>
          <tbody>
            {webhooks.map((webhook) => (
              <tr key={webhook.id}>
                <td>
                  <Link to={`/webhooks/${webhook.id}`}>
                    <When at={webhook.receivedAt} />
                  </Link>
                </td>
                <td>
                  <Status {...webhook} />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {data.at(-1)?.length === PAGE ? (
        <button type="button" className="quiet" disabled={isValidating} onClick={() => void setSize(size + 1)}>
          Show older webhooks
        </button>
      ) : null}
    </>
  );
}

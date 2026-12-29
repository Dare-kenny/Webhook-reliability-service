import { Link, useParams } from "react-router";
import useSWR from "swr";

import type { Outcome, Report, TestResult } from "../api";
import { useServers } from "../api";
import { count, Loading, Mark, When } from "../parts";
import { Timeline } from "../Timeline";

/** In the order the service runs them. */
const TESTS: Record<string, { name: string; sent: string }> = {
  NORMAL: { name: "One normal webhook", sent: "Webhook" },
  DUPLICATE_IN_TURN: { name: "The same webhook twice, one after the other", sent: "Copy" },
  DUPLICATE_AT_ONCE: { name: "The same webhook five times at once", sent: "Copy" },
  FORGED_WRONG_SECRET: { name: "A fake, signed with the wrong secret", sent: "Fake" },
  FORGED_NO_SIGNATURE: { name: "A fake with no signature", sent: "Fake" },
  FORGED_CHANGED_BODY: { name: "A real webhook with the amount changed", sent: "Fake" },
  LATE: { name: "A webhook that is a day late", sent: "Webhook" },
  WRONG_ORDER: { name: "Two webhooks in the wrong order", sent: "Webhook" },
};

const OUTCOMES: Record<Outcome, string> = {
  PASSED: "Passed",
  FAILED: "Failed",
  CHECK_YOURSELF: "Check yourself",
  SKIPPED: "Skipped",
};

function Result({ result }: { result: TestResult }) {
  const { name, sent } = TESTS[result.test] ?? { name: result.test, sent: "Webhook" };
  return (
    <li id={result.test}>
      <h2>{name}</h2>
      <p className="result-outcome">
        <Mark failed={result.outcome === "FAILED"}>{OUTCOMES[result.outcome]}</Mark>
      </p>
      <p>{result.reason}.</p>
      <Timeline
        moments={result.requests.map((request, i) => {
          const start = new Date(request.sentAt).getTime();
          return {
            name: result.requests.length > 1 ? `${sent} ${i + 1}` : sent,
            start,
            end: start + request.durationMs,
            answer: request.statusCode ? `Answered ${request.statusCode}` : `No answer: ${request.error}`,
            failed: !request.statusCode,
            reply: request.responseSnippet,
          };
        })}
      />
    </li>
  );
}

function Summary({ report }: { report: Report }) {
  const of = (outcome: Outcome) => report.results.filter((result) => result.outcome === outcome);
  const failed = of("FAILED");
  const unsure = of("CHECK_YOURSELF").length;
  if (report.status === "RUNNING") {
    return (
      <p className="lead" role="status">
        Running. {report.results.length} of {Object.keys(TESTS).length} tests done.
      </p>
    );
  }
  return (
    <div role="status">
      {report.problem ? <p className="lead">Stopped early. {report.problem}.</p> : null}
      {failed.length > 0 ? (
        <>
          <p className="lead">Your server got {count(failed.length, "test")} wrong:</p>
          <ul>
            {failed.map((result) => (
              <li key={result.test}>
                <a href={`#${result.test}`}>{TESTS[result.test]?.name ?? result.test}</a>
              </li>
            ))}
          </ul>
        </>
      ) : null}
      {!report.problem && failed.length === 0 ? (
        <p className="lead">
          {unsure > 0
            ? `Nothing failed, but you need to check ${count(unsure, "result")} yourself. The report says what to look for.`
            : `Your server passed ${count(of("PASSED").length, "test")}.`}
        </p>
      ) : null}
      {of("SKIPPED").length > 0 && !report.problem ? <p>{count(of("SKIPPED").length, "test")} skipped.</p> : null}
    </div>
  );
}

export function ReportPage() {
  const { id = "" } = useParams();
  const { data: report, error } = useSWR<Report>(`/api/attack-runs/${encodeURIComponent(id)}`, {
    refreshInterval: (latest) => (latest?.status === "RUNNING" ? 2000 : 0),
  });
  const { data: servers } = useServers();
  if (!report) return <Loading error={error} />;
  const server = servers?.find((one) => one.id === report.endpointId);
  const done = new Set(report.results.map((result) => result.test));
  const waiting = report.status === "RUNNING" ? Object.keys(TESTS).filter((test) => !done.has(test)) : [];
  return (
    <>
      <title>Test report</title>
      {server ? (
        <p className="back">
          <Link to={`/servers/${server.id}/tests`}>Tests for {server.name}</Link>
        </p>
      ) : null}
      <h1>
        Test report, <When at={report.startedAt} />
      </h1>
      <Summary report={report} />
      <p className="hint">Credited means that your server added the money for the customer.</p>
      <ol className="results">
        {report.results.map((result) => (
          <Result key={result.test} result={result} />
        ))}
        {waiting.map((test, i) => (
          <li key={test} className="result-waiting">
            <h2>{TESTS[test].name}</h2>
            <p className="result-outcome">{i === 0 ? "Running now" : "Waiting"}</p>
          </li>
        ))}
      </ol>
      {server && report.status !== "RUNNING" ? (
        <Link className="button" to={`/servers/${server.id}/tests`}>
          Run the tests again
        </Link>
      ) : null}
    </>
  );
}

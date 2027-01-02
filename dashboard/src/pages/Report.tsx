import { Fragment } from "react";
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
  SKIPPED: "Not tested",
};

function times(count: number): string {
  return count === 0 ? "Not at all" : count === 1 ? "Once" : `${count} times`;
}

/** Whether the payment was made up by the service. Otherwise it is the developer's own. */
function isMadeUp(result: TestResult): boolean {
  return result.requests[0]?.reference.startsWith("wrs_test_") ?? false;
}

/** What each thing the developer may find means, because the service cannot see the money. */
function meanings(result: TestResult): [found: string, meaning: string][] {
  const fix = result.fix ? `${result.fix}.` : "";
  if (result.test.startsWith("FORGED")) {
    return [
      ["Not at all", "We cannot be sure it is safe. Your server may have ignored the fake, or may not know our made-up payment. It should answer 401."],
      ["Once or more", `A bug. Anyone can fake a payment. ${fix}`],
    ];
  }
  const expected = result.creditsExpected ?? 1;
  if (expected === 0) return [["Not at all", "Correct."], ["Once or more", `A bug. ${fix}`]];
  return [
    [times(expected), "Correct."],
    [expected === 1 ? "Two or more times" : "More than that", `A bug. The customer got too much money. ${fix}`],
    [
      expected === 1 ? "Not at all" : "Less than that",
      isMadeUp(result)
        ? "If only this test added no money, it is a bug. If no test did, your server does not know our made-up payments, so run the tests again with the real payment ID."
        : "Your server missed a real payment, or this kind of webhook does not add money on your server.",
    ],
  ];
}

function Result({ result }: { result: TestResult }) {
  const { name, sent } = TESTS[result.test] ?? { name: result.test, sent: "Webhook" };
  return (
    <li id={result.test}>
      <h2>{name}</h2>
      <p className="result-outcome">
        <Mark failed={result.outcome === "FAILED"}>{OUTCOMES[result.outcome]}</Mark>
      </p>
      <p>
        {result.reason}.
        {result.outcome === "CHECK_YOURSELF" && !isMadeUp(result)
          ? " You can also compare the customer's balance with what it was before the tests."
          : null}
      </p>
      {result.outcome === "CHECK_YOURSELF" && result.fix ? (
        <dl className="meanings">
          <dt>Money added</dt>
          <dd>What it means</dd>
          {meanings(result).map(([found, meaning]) => (
            <Fragment key={found}>
              <dt>{found}</dt>
              <dd>{meaning}</dd>
            </Fragment>
          ))}
        </dl>
      ) : result.fix ? (
        <p>{result.fix}.</p>
      ) : null}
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

function Links({ results }: { results: TestResult[] }) {
  return (
    <ul>
      {results.map((result) => (
        <li key={result.test}>
          <a href={`#${result.test}`}>{TESTS[result.test]?.name ?? result.test}</a>
        </li>
      ))}
    </ul>
  );
}

function Summary({ report }: { report: Report }) {
  if (report.status === "RUNNING") {
    return (
      <p className="lead" role="status">
        Running. {report.results.length} of {Object.keys(TESTS).length} tests done.
      </p>
    );
  }
  const of = (outcome: Outcome) => report.results.filter((result) => result.outcome === outcome);
  const failed = of("FAILED");
  const refused = of("PASSED").length;
  const fakes = of("CHECK_YOURSELF").filter((result) => result.test.startsWith("FORGED"));
  const unsure = of("CHECK_YOURSELF").filter((result) => !result.test.startsWith("FORGED"));
  return (
    <div role="status">
      {report.problem ? <p className="lead">Stopped early. {report.problem}.</p> : null}
      {report.problem || failed.length + fakes.length > 0 ? null : (
        <p className="lead">We found no bugs in what your server answered.{unsure.length > 0 ? " Now check the money." : ""}</p>
      )}
      <dl className="facts">
        {failed.length > 0 ? (
          <>
            <dt>Bugs</dt>
            <dd>
              Your server did not accept a correct webhook:
              <Links results={failed} />
            </dd>
          </>
        ) : null}
        {fakes.length > 0 ? (
          <>
            <dt>Probably bugs</dt>
            <dd>
              Your server did not refuse a fake webhook:
              <Links results={fakes} />
            </dd>
          </>
        ) : null}
        {refused > 0 ? (
          <>
            <dt>Safe</dt>
            <dd>Your server refused {count(refused, "fake webhook")}.</dd>
          </>
        ) : null}
        {unsure.length > 0 ? (
          <>
            <dt>Check the money</dt>
            <dd>
              Your server accepted these, but we cannot see if it added the money once. Each one says what to look up:
              <Links results={unsure} />
            </dd>
          </>
        ) : null}
      </dl>
    </div>
  );
}

function NotTested({ results }: { results: TestResult[] }) {
  const reasons = [...new Set(results.map((result) => result.reason))];
  return (
    <section>
      <h2>Not tested</h2>
      <dl className="facts">
        {reasons.map((reason) => (
          <Fragment key={reason}>
            {results
              .filter((result) => result.reason === reason)
              .map((result) => (
                <dt key={result.test}>{TESTS[result.test]?.name ?? result.test}</dt>
              ))}
            <dd>{reason}.</dd>
          </Fragment>
        ))}
      </dl>
    </section>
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
  const shown = report.results.filter((result) => result.outcome !== "SKIPPED");
  // After an early stop they all have the same reason, which is already at the top.
  const skipped = report.problem ? [] : report.results.filter((result) => result.outcome === "SKIPPED");
  const waiting = report.status === "RUNNING" ? Object.keys(TESTS).filter((test) => !done.has(test)) : [];
  return (
    <>
      <title>Test report</title>
      {server ? (
        <p className="back">
          <Link to={`/servers/${server.id}`}>Tests for {server.name}</Link>
        </p>
      ) : null}
      <h1>
        Test report, <When at={report.startedAt} />
      </h1>
      <Summary report={report} />
      <ol className="results">
        {shown.map((result) => (
          <Result key={result.test} result={result} />
        ))}
        {waiting.map((test) => (
          <li key={test} className="result-waiting">
            <h2>{TESTS[test].name}</h2>
            <p className="result-outcome">Waiting</p>
          </li>
        ))}
      </ol>
      {skipped.length > 0 ? <NotTested results={skipped} /> : null}
      {server && report.status !== "RUNNING" ? (
        <Link className="button" to={`/servers/${server.id}`}>
          Run the tests again
        </Link>
      ) : null}
    </>
  );
}

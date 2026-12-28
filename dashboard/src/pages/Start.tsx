import { Link, useSearchParams } from "react-router";

import { Problem } from "../parts";
import { type Moment, Timeline } from "../Timeline";

/** What the buggy example shop does with five copies: all of them look before any has credited. */
const EXAMPLE: Moment[] = [0, 2, 3, 5, 6].map((start, i) => ({
  name: `Copy ${i + 1}`,
  start,
  end: start + 52 + i * 3,
  answer: "200",
  failed: false,
}));

export function Start() {
  const [params] = useSearchParams();
  return (
    <main className="start">
      <title>Webhook reliability service</title>
      <div className="start-say">
        <h1>What does your code do when the same payment webhook arrives five times?</h1>
        <p>
          Payment providers send webhooks to tell your server that someone paid. Sometimes they arrive twice, late, or in
          the wrong order, and sometimes a stranger fakes one. This free service sends all of those to your test server,
          then tells you which ones it got wrong.
        </p>
        {params.has("error") ? <Problem error="GitHub sign-in did not finish. Try again." /> : null}
        <a className="button" href="/oauth2/authorization/github">
          Sign in with GitHub
        </a>
        <p className="hint">
          We keep your GitHub ID and username. Webhooks and reports are deleted after 30 days. Use test-mode webhooks only.{" "}
          <Link to="/privacy">Privacy</Link>
        </p>
      </div>
      <figure>
        <Timeline moments={EXAMPLE} />
        <figcaption>
          An example. Every copy was answered with 200, so everything looked fine. The customer was credited 5 times.
        </figcaption>
      </figure>
    </main>
  );
}

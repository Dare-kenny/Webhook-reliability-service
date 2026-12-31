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
          A webhook is a message that tells your server someone paid. It can arrive twice, late or in the wrong order, and it
          can be fake. This free service sends all of these to your test server, then shows what it answered and which payments to check.
        </p>
        {params.has("error") ? <Problem error="GitHub sign-in did not finish. Try again." /> : null}
        <a className="button" href="/oauth2/authorization/github">
          Sign in with GitHub
        </a>
        <p className="hint">
          We keep your GitHub ID and username. We delete webhooks and reports after 30 days. Only use test webhooks.{" "}
          <Link to="/privacy">Privacy</Link>
        </p>
      </div>
      <figure>
        <Timeline moments={EXAMPLE} />
        <figcaption>
          Example: the same webhook was sent 5 times. The server said OK each time, but it gave the customer the money 5 times.
        </figcaption>
      </figure>
    </main>
  );
}

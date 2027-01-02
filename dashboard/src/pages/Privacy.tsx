import { Link } from "react-router";

const ISSUES = "https://github.com/Dare-kenny/Webhook-reliability-service/issues";

/** Open to everyone, so that people can read it before they sign in. */
export function Privacy() {
  return (
    <main className="page">
      <title>Privacy</title>
      <p className="back">
        <Link to="/">Webhook reliability</Link>
      </p>
      <h1>Privacy</h1>
      <p className="lead">Send test webhooks only. Never send real customers' details here.</p>

      <h2>What we keep</h2>
      <dl className="facts">
        <dt>About you</dt>
        <dd>Your GitHub ID and username. We do not keep your email address or your GitHub password.</dd>
        <dt>About your servers</dt>
        <dd>Their names and addresses. Signing secrets are encrypted. We keep only a fingerprint of each API key.</dd>
        <dt>If you prove a server with GitHub</dt>
        <dd>
          We look at the deployment records of the repos you choose, once, and keep only that the server is yours. We cannot see
          your code.
        </dd>
        <dt>Webhooks and reports</dt>
        <dd>
          The webhook you paste, and a report with the start of what your server answered. If you still send webhooks to an
          address we gave you before, we keep those too.
        </dd>
        <dt>Cookies</dt>
        <dd>Two, for staying signed in and for blocking other sites from acting as you. There is no tracking or advertising.</dd>
      </dl>

      <h2>For how long</h2>
      <p>
        Webhooks and reports are deleted after 30 days. Your sign-in ends 7 days after your last visit. Your account and
        servers stay until you delete them.
      </p>

      <h2>Who can see it</h2>
      <p>
        You can see only your own data. The person who runs this service can reach the database, which is one more reason to
        use test data. We do not sell or share anything. It runs on Neon (database), Render (this site) and Cloudflare
        (receiving webhooks), which keep their own logs, and GitHub signs you in.
      </p>

      <h2>Deleting your data</h2>
      <p>
        Deleting a server on its Details page also deletes its webhooks, secrets and reports, straight away. To delete your
        whole account, <a href={ISSUES}>open an issue on GitHub</a> from the same GitHub account. Issues are public, so do not
        put anything private in it.
      </p>
    </main>
  );
}

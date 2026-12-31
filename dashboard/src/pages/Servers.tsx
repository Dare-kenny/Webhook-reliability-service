import { Link } from "react-router";

import { useServers } from "../api";
import { Loading } from "../parts";

function HowTo() {
  return (
    <section>
      <h2>How to find bugs in your webhook code</h2>
      <ol className="how-to">
        <li>Add your server's address, and click Run the tests.</li>
        <li>Prove the server is yours. We show you the easiest way.</li>
        <li>
          Copy the webhook address we give you, and paste it into your payment provider's test dashboard. Then make a test
          payment.
        </li>
        <li>Tell us how your provider signs webhooks.</li>
        <li>Run the tests, then read the report. It tells you which payments to look up on your server.</li>
      </ol>
    </section>
  );
}

export function Servers() {
  const { data: servers, error } = useServers();
  if (!servers) return <Loading error={error} />;
  return (
    <>
      <title>Your servers</title>
      <div className="heading">
        <h1>Your servers</h1>
        {servers.length > 0 ? (
          <Link className="button" to="/servers/new">
            Add a server
          </Link>
        ) : null}
      </div>
      {servers.length === 0 ? (
        <div className="empty">
          <p>
            Want to know if the code that receives your webhooks has a bug? Add the server it runs on. Use a test server, never
            one that handles real money.
          </p>
          <Link className="button" to="/servers/new">
            Add a server
          </Link>
        </div>
      ) : (
        <table>
          <thead>
            <tr>
              <th scope="col">Name</th>
              <th scope="col">Address</th>
              <th scope="col">Next step</th>
            </tr>
          </thead>
          <tbody>
            {servers.map((server) => (
              <tr key={server.id}>
                <td>
                  <Link to={`/servers/${server.id}`}>
                    <strong>{server.name}</strong>
                  </Link>
                </td>
                <td>
                  <code>{server.targetUrl}</code>
                </td>
                <td>
                  <Link to={`/servers/${server.id}/tests`}>Run the tests</Link>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      <HowTo />
    </>
  );
}

import { Link } from "react-router";

import { type Server, useServers } from "../api";
import { Loading } from "../parts";

function nextStep(server: Server) {
  if (!server.verifiedAt) return <Link to={`/servers/${server.id}/connect`}>Prove it is yours</Link>;
  if (!server.signatureSaved) return <Link to={`/servers/${server.id}/setup`}>Set up the tests</Link>;
  return <Link to={`/servers/${server.id}/tests`}>Run the tests</Link>;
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
            A server is your own app, the one that receives payment webhooks. Add the test copy of it to start. Never add a
            server that handles real money.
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
                <td>{nextStep(server)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  );
}

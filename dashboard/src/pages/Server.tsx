import { NavLink, Route, Routes, useParams } from "react-router";

import { type Me, useServers } from "../api";
import { Loading, Problem } from "../parts";
import { Details } from "./Details";
import { ProveServer } from "./ProveServer";
import { Tests } from "./Tests";
import { TestSetupPage } from "./TestSetup";
import { Webhooks } from "./Webhooks";

/** The pages about one server share its name and links. */
export function ServerPages({ me }: { me: Me }) {
  const { id } = useParams();
  const { data: servers, error } = useServers();
  if (!servers) return <Loading error={error} />;
  const server = servers.find((one) => one.id === id);
  if (!server) return <Problem error="This server does not exist, or it belongs to another account." />;
  if (!server.verifiedAt) return <ProveServer me={me} server={server} />;
  const base = `/servers/${server.id}`;
  return (
    <>
      <h1>{server.name}</h1>
      <nav className="sections" aria-label={server.name}>
        <NavLink to={base} end>
          Logs
        </NavLink>
        <NavLink to={`${base}/tests`}>Tests and bugs</NavLink>
        <NavLink to={`${base}/setup`}>Test setup</NavLink>
        <NavLink to={`${base}/details`}>Details</NavLink>
      </nav>
      {/* The key resets forms when the address changes from one server to another. */}
      <Routes key={server.id}>
        <Route index element={<Webhooks me={me} server={server} />} />
        <Route path="tests" element={server.proofRanOut ? <ProveServer me={me} server={server} /> : <Tests me={me} server={server} />} />
        <Route path="setup" element={<TestSetupPage server={server} />} />
        <Route path="details" element={<Details me={me} server={server} />} />
        <Route path="*" element={<Problem error="There is no page at this address." />} />
      </Routes>
    </>
  );
}

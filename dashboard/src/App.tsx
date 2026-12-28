import { useEffect, useRef } from "react";
import { Link, NavLink, Route, Routes, useLocation, useNavigate } from "react-router";
import { mutate } from "swr";

import { type Me, send, useMe } from "./api";
import { Account } from "./pages/Account";
import { AddServer, ConnectServer } from "./pages/AddServer";
import { Privacy } from "./pages/Privacy";
import { ReportPage } from "./pages/Report";
import { ServerPages } from "./pages/Server";
import { Servers } from "./pages/Servers";
import { Start } from "./pages/Start";
import { WebhookPage } from "./pages/Webhook";
import { Loading, Problem, useAction } from "./parts";

export function App() {
  const { data: me, error } = useMe();
  if (useLocation().pathname === "/privacy") return <Privacy />;
  if (me === undefined) {
    return (
      <main className="page">
        <Loading error={error} />
      </main>
    );
  }
  return me === null ? <Start /> : <SignedIn me={me} />;
}

function SignedIn({ me }: { me: Me }) {
  const { pathname } = useLocation();
  const navigate = useNavigate();
  const signOut = useAction();
  const main = useRef<HTMLElement>(null);
  const shown = useRef(pathname);

  // Following a link here does not load a page, so the browser neither scrolls up nor tells screen readers.
  useEffect(() => {
    if (shown.current === pathname) return;
    shown.current = pathname;
    window.scrollTo(0, 0);
    main.current?.focus();
  }, [pathname]);

  return (
    <>
      <header className="top">
        <div className="top-inner">
          <Link to="/" className="brand">
            Webhook reliability
          </Link>
          <nav aria-label="Main">
            <NavLink to="/" end>
              Servers
            </NavLink>
            <NavLink to="/account">Account</NavLink>
          </nav>
          <button
            type="button"
            disabled={signOut.busy}
            onClick={() =>
              signOut.run(async () => {
                await send("POST", "/logout");
                await navigate("/");
                // Drops everything loaded for this user.
                await mutate(() => true, undefined, { revalidate: false });
                await mutate("/api/me");
              })
            }
          >
            Sign out
          </button>
        </div>
      </header>
      <main className="page" ref={main} tabIndex={-1}>
        <Problem error={signOut.error} />
        <Routes>
          <Route path="/" element={<Servers />} />
          <Route path="/servers/new" element={<AddServer />} />
          <Route path="/servers/:id/connect" element={<ConnectServer me={me} />} />
          <Route path="/servers/:id/*" element={<ServerPages me={me} />} />
          <Route path="/webhooks/:id" element={<WebhookPage />} />
          <Route path="/reports/:id" element={<ReportPage />} />
          <Route path="/account" element={<Account me={me} />} />
          <Route path="*" element={<Problem error="There is no page at this address." />} />
        </Routes>
      </main>
    </>
  );
}

import { lazy, Suspense, useCallback, useEffect, useState } from "react";
import { Link, NavLink, Route, Routes, useLocation } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Activity,
  ArrowRight,
  Blocks,
  BookOpenText,
  ChevronRight,
  CircleUserRound,
  Fingerprint,
  LayoutDashboard,
  ListFilter,
  LogOut,
  Menu,
  Network,
  PanelLeftClose,
  Settings2,
  ShieldCheck,
  Workflow,
} from "lucide-react";
import { api, ApiError, Workspace, useScope, type Session } from "./console";
import { LiveProvider, useLive } from "./Live";
import { Loading, ErrorLine, Field, values } from "./widgets";

const Dashboard = lazy(() => import("./Dashboard")),
  Explorer = lazy(() => import("./Explorer")),
  RecordPage = lazy(() => import("./RecordPage"));
const Applications = lazy(() => import("./Applications")),
  Integrity = lazy(() =>
    import("./Operations").then((m) => ({ default: m.Integrity })),
  );
const Jobs = lazy(() =>
    import("./Operations").then((m) => ({ default: m.Jobs })),
  ),
  Settings = lazy(() =>
    import("./Operations").then((m) => ({ default: m.Settings })),
  );

function Brand() {
  return (
    <span className="brand">
      <img className="brand-icon" src={new URL("./ledgerlog-mark.svg", import.meta.url).href} alt="" width="34" height="34" />
      LedgerLog
    </span>
  );
}
function Health() {
  const q = useQuery({
    queryKey: ["health"],
    queryFn: () => api<{ status: string }>("/health"),
    refetchInterval: 30000,
  });
  return (
    <span className="health">
      <i className={q.data?.status === "UP" ? "dot on" : "dot"} />
      {q.isPending
        ? "Checking services"
        : q.data?.status === "UP"
          ? "Services online"
          : "Services unavailable"}
    </span>
  );
}
function Login({ done }: { done: () => void }) {
  const [busy, setBusy] = useState(false),
    [error, setError] = useState<unknown>();
  return (
    <main className="login">
      <section className="login-art">
        <Brand />
        <div className="blueprint" aria-hidden="true">
          <div className="ledger-layer layer1" />
          <div className="ledger-layer layer2" />
          <div className="ledger-layer layer3">
            <Fingerprint />
          </div>
        </div>
        <div className="login-caption">
          <h2>Signed event console</h2>
          <p>
            Inspect application events, verify their signatures, and investigate
            changes to the ledger.
          </p>
        </div>
      </section>
      <section className="sign-in">
        <Health />
        <form
          onSubmit={async (e) => {
            e.preventDefault();
            const f = values(e.currentTarget);
            setBusy(true);
            setError(undefined);
            try {
              await api(
                "/auth/login",
                undefined,
                "POST",
                new URLSearchParams(f),
              );
              done();
            } catch (err) {
              setError(
                err instanceof ApiError && err.status === 401
                  ? Error("Username or password is incorrect.")
                  : err,
              );
            } finally {
              setBusy(false);
            }
          }}
        >
          <div className="signin-symbol">
            <BookOpenText />
          </div>
          <h1>Sign in</h1>
          <p>Access your LedgerLog workspace.</p>
          <Field name="Username">
            <input name="username" autoComplete="username" required autoFocus />
          </Field>
          <Field name="Password">
            <input
              name="password"
              type="password"
              autoComplete="current-password"
              required
            />
          </Field>
          <ErrorLine error={error} />
          <button className="primary" disabled={busy}>
            {busy ? "Signing in…" : "Sign in"}
            <ArrowRight size={16} />
          </button>
        </form>
      </section>
    </main>
  );
}
const nav = [
  { url: "/", label: "Overview", icon: LayoutDashboard },
  { url: "/logs", label: "Log explorer", icon: ListFilter },
  { url: "/integrity", label: "Integrity center", icon: ShieldCheck },
  { url: "/jobs", label: "Verification jobs", icon: Workflow },
  { url: "/applications", label: "Applications", icon: Blocks },
  { url: "/settings", label: "Settings", icon: Settings2 },
];
function Frame({
  session,
  onOrg,
  onExit,
}: {
  session: Session;
  onOrg: (v: string) => void;
  onExit: () => void;
}) {
  const scope = useScope(),
    live = useLive(),
    loc = useLocation(),
    [open, setOpen] = useState(false),
    [error, setError] = useState<unknown>();
  const routes = nav.filter(
    (n) => n.url !== "/applications" || scope.role === "ADMIN",
  );
  const selected =
    nav.find((n) => n.url !== "/" && loc.pathname.startsWith(n.url))?.label ||
    "Overview";
  return (
    <div className="shell">
      <a href="#content" className="skip">
        Skip to content
      </a>
      <aside className={open ? "rail open" : "rail"}>
        <div className="rail-brand">
          <Brand />
          <button
            className="mobile"
            aria-label="Close navigation"
            onClick={() => setOpen(false)}
          >
            <PanelLeftClose />
          </button>
        </div>
        <nav aria-label="Main navigation">
          {routes.map(({ url, label, icon: Icon }) => (
            <NavLink
              key={url}
              end={url === "/"}
              onClick={() => setOpen(false)}
              to={url}
            >
              <Icon size={18} />
              {label}
            </NavLink>
          ))}
        </nav>
        <div className="rail-bottom">
          <Health />
          <div className="profile">
            <CircleUserRound />
            <div>
              <strong>{scope.username}</strong>
              <small>{scope.role.toLowerCase()}</small>
            </div>
            <button
              title="Sign out"
              aria-label="Sign out"
              onClick={async () => {
                try {
                  await api("/auth/logout", undefined, "POST");
                  onExit();
                } catch (e) {
                  setError(e);
                }
              }}
            >
              <LogOut size={17} />
            </button>
          </div>
        </div>
      </aside>
      {open && (
        <button
          className="backdrop"
          aria-label="Dismiss navigation"
          onClick={() => setOpen(false)}
        />
      )}
      <div className="work">
        <header className="topbar">
          <button
            className="mobile"
            aria-label="Open navigation"
            onClick={() => setOpen(true)}
          >
            <Menu />
          </button>
          <Network size={16} />
          <select
            aria-label="Organization"
            value={scope.org}
            onChange={(e) => onOrg(e.target.value)}
          >
            {session.memberships.map((m) => (
              <option key={m.organizationId}>{m.organizationId}</option>
            ))}
          </select>
          <ChevronRight size={14} />
          <span>{selected}</span>
          <span className="live-pill">
            <i className={live.state === "Live" ? "dot on" : "dot"} />
            {live.state}
          </span>
        </header>
        <main tabIndex={-1} id="content">
          <ErrorLine error={error} />
          <Suspense fallback={<Loading />}>
            <Routes>
              <Route path="/" element={<Dashboard />} />
              <Route path="/logs" element={<Explorer />} />
              <Route path="/logs/:id" element={<RecordPage />} />
              <Route path="/integrity" element={<Integrity />} />
              <Route path="/jobs" element={<Jobs />} />
              <Route path="/settings" element={<Settings />} />
              <Route
                path="/applications"
                element={
                  scope.role === "ADMIN" ? (
                    <Applications />
                  ) : (
                    <p role="alert">Administrator access required.</p>
                  )
                }
              />
              <Route
                path="*"
                element={
                  <p>
                    Page unavailable. <Link to="/">Return to overview</Link>
                  </p>
                }
              />
            </Routes>
          </Suspense>
        </main>
      </div>
    </div>
  );
}
export default function Shell() {
  const cache = useQueryClient(),
    [chosen, choose] = useState(""),
    loc = useLocation();
  const session = useQuery({
    queryKey: ["session"],
    retry: false,
    queryFn: async () => {
      try {
        return await api<Session>("/auth/me");
      } catch (e) {
        if (e instanceof ApiError && e.status === 401) return null;
        throw e;
      }
    },
  });
  const exit = useCallback(() => {
    cache.setQueryData(["session"], null);
    cache.removeQueries({queryKey:["workspace"]});
    cache.getMutationCache().clear();
    choose("");
  }, [cache]);
  useEffect(() => {
    window.addEventListener("session-expired", exit);
    return () => window.removeEventListener("session-expired", exit);
  }, [exit]);
  if (loc.pathname === "/health")
    return (
      <main className="standalone">
        <Activity />
        <h1>Local service health</h1>
        <Health />
        <p>
          <Link to="/">Open workspace</Link>
        </p>
      </main>
    );
  if (session.isPending) return <Loading />;
  if (session.error)
    return (
      <main className="standalone">
        <ErrorLine error={session.error} />
        <button onClick={() => session.refetch()}>Retry</button>
      </main>
    );
  if (!session.data) return <Login done={() => void session.refetch()} />;
  const m =
    session.data.memberships.find((m) => m.organizationId === chosen) ||
    session.data.memberships[0];
  if (!m)
    return (
      <main className="standalone">
        <h1>No organization assigned</h1>
        <button
          onClick={async () => {
            await api("/auth/logout", undefined, "POST");
            exit();
          }}
        >
          Sign out
        </button>
      </main>
    );
  return (
    <Workspace.Provider
      value={{
        org: m.organizationId,
        role: m.role,
        username: session.data.username,
      }}
    >
      <LiveProvider key={m.organizationId}>
        <Frame session={session.data} onOrg={choose} onExit={exit} />
      </LiveProvider>
    </Workspace.Provider>
  );
}

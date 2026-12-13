import { useCallback, useEffect, useState } from "react";
import { getReport, getRequest, getRequests } from "../api/reportApi";

const WINDOWS = [
  { id: "1h", label: "Last hour" },
  { id: "24h", label: "Last 24 hours" },
  { id: "7d", label: "Last 7 days" },
];

const STATUS_STYLE = {
  DELIVERED: "bg-emerald-500/15 text-emerald-400 border-emerald-500/30",
  FAILED: "bg-red-500/15 text-red-400 border-red-500/30",
  RETRYING: "bg-amber-500/15 text-amber-300 border-amber-500/30",
  QUEUED: "bg-sky-500/15 text-sky-300 border-sky-500/30",
};

// What each failure reason means, in plain words.
const REASONS = {
  UPSTREAM_REJECTED: "Your server answered with an error that retrying cannot fix (for example 400, 404 or 422). Not retried.",
  MAX_AGE_EXCEEDED: "Your server kept failing until the retry time limit ran out.",
  API_KEY_DELETED: "The API key was deleted while the request was still waiting.",
  INVALID_REQUEST: "The request could not be sent (for example the target URL is not valid).",
  INVALID_KEY_CONFIG: "The route's rate settings were missing or invalid.",
  UNPARSEABLE: "The queued message was damaged and could not be read.",
};

const EVENT_TEXT = {
  ACCEPTED: "Accepted and queued",
  ATTEMPT_FAILED: "Attempt failed, will retry",
  DELIVERED: "Delivered to your server",
};

const fmtTime = (ms) => (ms ? new Date(ms).toLocaleString() : "-");
const fmtClock = (ms) => (ms ? new Date(ms).toLocaleTimeString() : "-");

function fmtDuration(ms) {
  if (ms === null || ms === undefined) return "-";
  if (ms < 1000) return `${ms} ms`;
  if (ms < 60000) return `${(ms / 1000).toFixed(1)} s`;
  if (ms < 3600000) return `${Math.floor(ms / 60000)} min ${Math.round((ms % 60000) / 1000)} s`;
  return `${(ms / 3600000).toFixed(1)} h`;
}

function StatusBadge({ status }) {
  return (
    <span className={`px-2 py-0.5 text-[11px] font-semibold rounded-full border ${STATUS_STYLE[status] ?? "border-slate-600 text-slate-300"}`}>
      {status}
    </span>
  );
}

function Stat({ label, value, sub, tone = "text-white" }) {
  return (
    <div className="bg-slate-800 border border-slate-700 rounded-xl p-4">
      <p className="text-xs text-slate-400">{label}</p>
      <p className={`text-2xl font-semibold mt-1 ${tone}`}>{value}</p>
      {sub && <p className="text-[11px] text-slate-500 mt-1">{sub}</p>}
    </div>
  );
}

function describeEvent(e) {
  if (e.type?.startsWith("FAILED:")) {
    const reason = e.type.slice(7);
    return `Gave up: ${reason}${e.status ? ` (HTTP ${e.status})` : ""}`;
  }
  let text = EVENT_TEXT[e.type] ?? e.type;
  if (e.type === "ATTEMPT_FAILED") {
    text = `Attempt ${e.attempt} failed${e.status ? ` with HTTP ${e.status}` : e.error ? ` (${e.error})` : ""}; retrying in ${fmtDuration(e.retryInMs)}`;
  } else if (e.type === "DELIVERED") {
    text = `Attempt ${e.attempt}: delivered${e.status ? ` (HTTP ${e.status})` : ""}`;
  }
  return text;
}

function RequestDetail({ routeId, requestId, onClose }) {
  const [data, setData] = useState(null);
  const [error, setError] = useState("");

  useEffect(() => {
    let cancelled = false;
    getRequest(routeId, requestId)
      .then((res) => !cancelled && setData(res.data))
      .catch((err) => !cancelled && setError(err.response?.data?.message || "Could not load this request."));
    return () => {
      cancelled = true;
    };
  }, [routeId, requestId]);

  return (
    <div className="fixed inset-0 z-50 flex justify-end bg-black/60" onClick={onClose}>
      <div className="w-full max-w-lg bg-slate-900 border-l border-slate-700 p-6 overflow-y-auto" onClick={(e) => e.stopPropagation()}>
        <div className="flex justify-between items-start mb-4">
          <h3 className="text-lg font-semibold text-white">Request details</h3>
          <button onClick={onClose} className="text-slate-400 hover:text-white text-xl leading-none">×</button>
        </div>
        {error && <p className="text-red-400 text-sm">{error}</p>}
        {!data && !error && <p className="text-slate-400 text-sm">Loading…</p>}
        {data && (
          <div className="space-y-5 text-sm">
            <div className="flex items-center gap-3">
              <StatusBadge status={data.status} />
              {data.reason && <span className="text-xs text-red-300">{data.reason}</span>}
            </div>
            {data.reason && REASONS[data.reason] && <p className="text-slate-300 bg-slate-800 rounded-lg p-3 border border-slate-700">{REASONS[data.reason]}</p>}
            <dl className="grid grid-cols-3 gap-y-2 gap-x-3">
              <dt className="text-slate-500">Request id</dt>
              <dd className="col-span-2 text-slate-200 break-all select-all font-mono text-xs">{data.requestId}</dd>
              <dt className="text-slate-500">Call</dt>
              <dd className="col-span-2 text-slate-200 break-all">{data.method} {data.path}</dd>
              <dt className="text-slate-500">API key</dt>
              <dd className="col-span-2 text-slate-200">{data.keyName}</dd>
              <dt className="text-slate-500">Accepted</dt>
              <dd className="col-span-2 text-slate-200">{fmtTime(data.createdAt)}</dd>
              <dt className="text-slate-500">Finished</dt>
              <dd className="col-span-2 text-slate-200">{data.finishedAt ? `${fmtTime(data.finishedAt)} (${fmtDuration(data.durationMs)} later)` : data.nextRetryAt ? `still trying, next attempt about ${fmtClock(data.nextRetryAt)}` : "not yet"}</dd>
              <dt className="text-slate-500">Attempts</dt>
              <dd className="col-span-2 text-slate-200">{data.attempts}</dd>
              <dt className="text-slate-500">Last answer</dt>
              <dd className="col-span-2 text-slate-200">{data.lastStatus ? `HTTP ${data.lastStatus}` : data.lastError || "-"}</dd>
            </dl>
            {data.lastBody && (
              <div>
                <p className="text-slate-500 mb-1">Response body from your server (first part)</p>
                <pre className="bg-slate-950 border border-slate-700 rounded-lg p-3 text-xs text-slate-300 whitespace-pre-wrap break-all max-h-48 overflow-auto">{data.lastBody}</pre>
              </div>
            )}
            <div>
              <p className="text-slate-500 mb-2">What happened</p>
              <ol className="border-l border-slate-700 ml-1 space-y-3">
                {(data.events ?? []).map((e, i) => (
                  <li key={i} className="pl-4 relative">
                    <span className={`absolute -left-[5px] top-1.5 w-2.5 h-2.5 rounded-full ${e.type === "DELIVERED" ? "bg-emerald-400" : e.type?.startsWith("FAILED") ? "bg-red-400" : e.type === "ATTEMPT_FAILED" ? "bg-amber-400" : "bg-sky-400"}`} />
                    <p className="text-slate-200">{describeEvent(e)}</p>
                    <p className="text-[11px] text-slate-500">{fmtTime(e.at)}{e.error && e.type === "ATTEMPT_FAILED" ? ` · ${e.error}` : ""}</p>
                  </li>
                ))}
              </ol>
            </div>
          </div>
        )}
      </div>
    </div>
  );
}

export default function ReportPage({ route, onBack }) {
  const [windowId, setWindowId] = useState("24h");
  const [report, setReport] = useState(null);
  const [rows, setRows] = useState([]);
  const [hasMore, setHasMore] = useState(false);
  const [nextBefore, setNextBefore] = useState(null);
  const [status, setStatus] = useState("");
  const [keyId, setKeyId] = useState("");
  const [search, setSearch] = useState("");
  const [query, setQuery] = useState("");
  const [auto, setAuto] = useState(true);
  const [error, setError] = useState("");
  const [loadingMore, setLoadingMore] = useState(false);
  const [selected, setSelected] = useState(null);

  const filters = useCallback(
    () => ({ status: status || undefined, keyId: keyId || undefined, q: query || undefined }),
    [status, keyId, query]
  );

  const loadFirst = useCallback(async () => {
    try {
      const [rep, list] = await Promise.all([
        getReport(route.id, windowId),
        getRequests(route.id, { ...filters(), limit: 50 }),
      ]);
      setReport(rep.data);
      setRows(list.data.requests);
      setHasMore(list.data.hasMore);
      setNextBefore(list.data.nextBefore);
      setError("");
    } catch (err) {
      console.error(err);
      setError(err.response?.data?.message || "Could not load the report.");
    }
  }, [route.id, windowId, filters]);

  useEffect(() => {
    loadFirst();
    if (!auto) return undefined;
    const t = setInterval(loadFirst, 10000);
    return () => clearInterval(t);
  }, [loadFirst, auto]);

  const loadMore = async () => {
    setLoadingMore(true);
    try {
      const list = await getRequests(route.id, { ...filters(), limit: 50, before: nextBefore });
      setRows((prev) => [...prev, ...list.data.requests]);
      setHasMore(list.data.hasMore);
      setNextBefore(list.data.nextBefore);
    } catch (err) {
      setError(err.response?.data?.message || "Could not load more.");
    } finally {
      setLoadingMore(false);
    }
  };

  const exportCsv = async () => {
    // fetch up to 1000 rows with the current filters, not just the ones on screen
    const all = [];
    let before;
    for (let i = 0; i < 5; i++) {
      const res = await getRequests(route.id, { ...filters(), limit: 200, before });
      all.push(...res.data.requests);
      if (!res.data.hasMore) break;
      before = res.data.nextBefore;
    }
    const esc = (v) => `"${String(v ?? "").replace(/"/g, '""')}"`;
    const head = ["requestId", "status", "reason", "key", "method", "path", "attempts", "accepted", "finished", "durationMs", "lastStatus", "lastError"];
    const lines = all.map((r) =>
      [r.requestId, r.status, r.reason, r.keyName, r.method, r.path, r.attempts,
        r.createdAt ? new Date(r.createdAt).toISOString() : "",
        r.finishedAt ? new Date(r.finishedAt).toISOString() : "",
        r.durationMs, r.lastStatus, r.lastError].map(esc).join(",")
    );
    const blob = new Blob([[head.join(","), ...lines].join("\n")], { type: "text/csv" });
    const a = document.createElement("a");
    a.href = URL.createObjectURL(blob);
    a.download = `${route.name.replace(/[^a-z0-9]+/gi, "-")}-requests.csv`;
    a.click();
    URL.revokeObjectURL(a.href);
  };

  const pending = report ? report.queued + report.retrying : 0;
  const maxBar = report ? Math.max(1, ...report.timeline.map((b) => b.total)) : 1;
  const selectCls = "bg-slate-900 border border-slate-700 rounded-lg px-3 py-1.5 text-sm text-white focus:outline-none focus:border-emerald-500";

  return (
    <div className="min-h-screen bg-slate-950 text-slate-200 p-4 sm:p-8">
      <div className="max-w-6xl mx-auto space-y-6">
        <div className="flex flex-wrap justify-between items-center gap-3">
          <div>
            <button onClick={onBack} className="text-sm text-slate-400 hover:text-white">← Back to routes</button>
            <h1 className="text-2xl font-semibold text-white mt-1">Report: {route.name}</h1>
            <p className="text-xs text-slate-500">What happened to the requests sent through this route. Details are kept for 7 days.</p>
          </div>
          <div className="flex items-center gap-2">
            <select className={selectCls} value={windowId} onChange={(e) => setWindowId(e.target.value)}>
              {WINDOWS.map((w) => <option key={w.id} value={w.id}>{w.label}</option>)}
            </select>
            <label className="text-xs text-slate-400 flex items-center gap-1">
              <input type="checkbox" checked={auto} onChange={(e) => setAuto(e.target.checked)} /> Live
            </label>
          </div>
        </div>

        {error && <p className="text-red-400 text-sm">{error}</p>}

        {report && (
          <>
            <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
              <Stat label="Requests" value={report.total} sub={report.truncated ? "newest 5000 shown" : `in the ${WINDOWS.find((w) => w.id === windowId).label.toLowerCase()}`} />
              <Stat label="Delivered" value={report.delivered} tone="text-emerald-400" sub={report.successRate === null ? "nothing finished yet" : `${report.successRate}% of finished`} />
              <Stat label="Failed" value={report.failed} tone={report.failed ? "text-red-400" : "text-white"} sub="never delivered" />
              <Stat label="Still waiting" value={pending} tone="text-amber-300" sub={`${report.queued} queued, ${report.retrying} retrying`} />
              <Stat label="Needed retries" value={report.retried} sub={`${report.avgAttempts} attempts on average`} />
              <Stat label="Typical time" value={fmtDuration(report.latencyMs.p50)} sub="accepted to delivered (median)" />
              <Stat label="Slow requests" value={fmtDuration(report.latencyMs.p95)} sub="95% were faster than this" />
              <Stat label="Slowest" value={fmtDuration(report.latencyMs.max)} sub="longest accepted to delivered" />
            </div>

            <div className="bg-slate-800 border border-slate-700 rounded-xl p-4">
              <div className="flex justify-between text-xs text-slate-400 mb-3">
                <span>Requests over time</span>
                <span className="flex gap-3">
                  <span><span className="inline-block w-2 h-2 bg-emerald-400 rounded-sm" /> delivered</span>
                  <span><span className="inline-block w-2 h-2 bg-red-400 rounded-sm" /> failed</span>
                  <span><span className="inline-block w-2 h-2 bg-slate-500 rounded-sm" /> waiting</span>
                </span>
              </div>
              <div className="flex items-end gap-1 h-28">
                {report.timeline.map((b) => {
                  const other = b.total - b.delivered - b.failed;
                  const h = (n) => `${(n / maxBar) * 100}%`;
                  return (
                    <div key={b.from} className="flex-1 h-full flex flex-col justify-end"
                      title={`${fmtTime(b.from)}: ${b.total} requests, ${b.delivered} delivered, ${b.failed} failed`}>
                      <div style={{ height: h(other) }} className="bg-slate-500" />
                      <div style={{ height: h(b.failed) }} className="bg-red-400" />
                      <div style={{ height: h(b.delivered) }} className="bg-emerald-400" />
                    </div>
                  );
                })}
              </div>
            </div>

            <div className="grid md:grid-cols-2 gap-4">
              <div className="bg-slate-800 border border-slate-700 rounded-xl p-4">
                <h3 className="text-sm font-semibold text-white mb-3">Why requests failed</h3>
                {Object.keys(report.failureReasons).length === 0 ? (
                  <p className="text-sm text-slate-500">No failures in this period.</p>
                ) : (
                  <ul className="space-y-3">
                    {Object.entries(report.failureReasons).map(([reason, n]) => (
                      <li key={reason}>
                        <p className="text-sm text-slate-200"><b className="text-red-300">{n}</b> × {reason}</p>
                        <p className="text-xs text-slate-500">{REASONS[reason] ?? ""}</p>
                      </li>
                    ))}
                  </ul>
                )}
              </div>
              <div className="bg-slate-800 border border-slate-700 rounded-xl p-4">
                <h3 className="text-sm font-semibold text-white mb-3">By API key</h3>
                {report.byKey.length === 0 ? (
                  <p className="text-sm text-slate-500">No requests in this period.</p>
                ) : (
                  <table className="w-full text-sm">
                    <thead><tr className="text-left text-xs text-slate-500"><th>Key</th><th className="text-right">Total</th><th className="text-right">Delivered</th><th className="text-right">Failed</th><th className="text-right">Waiting</th></tr></thead>
                    <tbody>
                      {report.byKey.map((k) => (
                        <tr key={k.name} className="border-t border-slate-700">
                          <td className="py-1.5 text-slate-200">{k.name}</td>
                          <td className="text-right">{k.total}</td>
                          <td className="text-right text-emerald-400">{k.delivered}</td>
                          <td className="text-right text-red-400">{k.failed}</td>
                          <td className="text-right text-amber-300">{k.pending}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                )}
              </div>
            </div>
          </>
        )}

        <div className="bg-slate-800 border border-slate-700 rounded-xl p-4">
          <div className="flex flex-wrap items-center gap-2 mb-4">
            <h3 className="text-sm font-semibold text-white mr-auto">Requests</h3>
            <select className={selectCls} value={status} onChange={(e) => setStatus(e.target.value)}>
              <option value="">All statuses</option>
              <option value="DELIVERED">Delivered</option>
              <option value="FAILED">Failed</option>
              <option value="PENDING">Still waiting</option>
            </select>
            <select className={selectCls} value={keyId} onChange={(e) => setKeyId(e.target.value)}>
              <option value="">All keys</option>
              {route.keys.map((k) => <option key={k.id} value={k.id}>{k.name}</option>)}
            </select>
            <form onSubmit={(e) => { e.preventDefault(); setQuery(search.trim()); }} className="flex gap-1">
              <input className={selectCls} placeholder="Path or request id" value={search} onChange={(e) => setSearch(e.target.value)} />
              <button className="px-3 py-1.5 text-sm text-slate-200 border border-slate-600 rounded-lg hover:bg-slate-700">Search</button>
            </form>
            <button onClick={exportCsv} className="px-3 py-1.5 text-sm text-slate-200 border border-slate-600 rounded-lg hover:bg-slate-700">Export CSV</button>
          </div>

          {rows.length === 0 ? (
            <p className="text-sm text-slate-500 text-center py-8">No requests match. Send traffic through one of this route's keys and it appears here.</p>
          ) : (
            <div className="overflow-x-auto">
              <table className="w-full text-sm">
                <thead>
                  <tr className="text-left text-xs text-slate-500">
                    <th className="py-2">Accepted</th><th>Key</th><th>Call</th><th>Status</th><th className="text-right">Attempts</th><th className="text-right">Took</th><th>Last answer</th>
                  </tr>
                </thead>
                <tbody>
                  {rows.map((r) => (
                    <tr key={r.requestId} onClick={() => setSelected(r.requestId)} className="border-t border-slate-700 hover:bg-slate-700/40 cursor-pointer">
                      <td className="py-2 whitespace-nowrap text-slate-300">{fmtTime(r.createdAt)}</td>
                      <td className="text-slate-200">{r.keyName}</td>
                      <td className="max-w-[16rem] truncate text-slate-300" title={`${r.method} ${r.path}`}>{r.method} {r.path}</td>
                      <td><StatusBadge status={r.status} />{r.reason && <span className="ml-2 text-[11px] text-red-300">{r.reason}</span>}</td>
                      <td className="text-right">{r.attempts}</td>
                      <td className="text-right whitespace-nowrap">{fmtDuration(r.durationMs)}</td>
                      <td className="text-slate-400">{r.lastStatus ? `HTTP ${r.lastStatus}` : r.lastError ? r.lastError.slice(0, 30) : "-"}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          {hasMore && (
            <div className="text-center mt-4">
              <button onClick={loadMore} disabled={loadingMore} className="px-4 py-1.5 text-sm text-slate-200 border border-slate-600 rounded-lg hover:bg-slate-700 disabled:opacity-50">
                {loadingMore ? "Loading…" : "Load more"}
              </button>
            </div>
          )}
        </div>
      </div>
      {selected && <RequestDetail routeId={route.id} requestId={selected} onClose={() => setSelected(null)} />}
    </div>
  );
}

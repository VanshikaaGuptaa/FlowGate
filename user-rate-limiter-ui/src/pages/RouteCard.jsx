import { useState } from "react";
import { createKey, deleteKey, deleteRoute, updateRoute } from "../api/routeApi";

const statusStyles = {
  ACTIVE: "bg-emerald-500/20 text-emerald-400 border-emerald-500/30",
  PAUSED: "bg-amber-500/20 text-amber-400 border-amber-500/30",
};

const errorText = (err, fallback) => err.response?.data?.message || fallback;

export default function RouteCard({ route, onChanged, onSelectApi, onOpenReport }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [newKeyName, setNewKeyName] = useState("");
  const [newKeyCap, setNewKeyCap] = useState("");
  const [editing, setEditing] = useState(false);
  const [copied, setCopied] = useState("");
  const [form, setForm] = useState({});

  const startEdit = () => {
    setForm({
      name: route.name,
      targetUrl: route.targetUrl,
      rps: String(route.refillRate),
      maxQueuedPerKey: String(route.maxQueuedPerKey),
    });
    setEditing(true);
    setError("");
  };

  const run = async (fn, fallback) => {
    setBusy(true);
    setError("");
    try {
      await fn();
      await onChanged();
      return true;
    } catch (err) {
      console.error(err);
      setError(errorText(err, fallback));
      return false;
    } finally {
      setBusy(false);
    }
  };

  const saveEdit = async () => {
    const rps = parseFloat(form.rps);
    const cap = parseInt(form.maxQueuedPerKey, 10);
    if (!form.name || !form.targetUrl) return setError("Name and target URL are required.");
    if (isNaN(rps) || rps <= 0) return setError("Requests per second must be a positive number.");
    if (isNaN(cap) || cap < 1) return setError("Max queued per key must be at least 1.");
    const ok = await run(
      () =>
        updateRoute(route.id, {
          name: form.name,
          targetUrl: form.targetUrl,
          capacity: Math.max(1, rps),
          refillRate: rps,
          maxQueuedPerKey: cap,
          maxRetryAgeSeconds: route.maxRetryAgeSeconds,
        }),
      "Failed to update the route."
    );
    if (ok) setEditing(false);
  };

  const addKey = async () => {
    if (!newKeyName.trim()) return setError("Give the new API key a name.");
    const cap = newKeyCap ? parseInt(newKeyCap, 10) : null;
    if (newKeyCap && (isNaN(cap) || cap < 1)) return setError("Queue cap must be at least 1.");
    const ok = await run(() => createKey(route.id, newKeyName.trim(), cap), "Failed to create the API key.");
    if (ok) {
      setNewKeyName("");
      setNewKeyCap("");
    }
  };

  const removeKey = async (key) => {
    if (!window.confirm(`Delete API key "${key.name}"? Requests it still has queued will not be delivered.`)) return;
    await run(() => deleteKey(route.id, key.id), "Failed to delete the API key.");
  };

  const removeRoute = async () => {
    const n = route.keys.length;
    const msg = n
      ? `Delete route "${route.name}" and its ${n} API key(s)? Requests still queued will not be delivered. This cannot be undone.`
      : `Delete route "${route.name}"? This cannot be undone.`;
    if (!window.confirm(msg)) return;
    await run(() => deleteRoute(route.id, n > 0), "Failed to delete the route.");
  };

  const copy = async (text) => {
    try {
      await navigator.clipboard.writeText(text);
      setCopied(text);
      setTimeout(() => setCopied(""), 1500);
    } catch {
      /* clipboard not available (http): the key is selectable text anyway */
    }
  };

  const openRouteMetrics = () =>
    onSelectApi({
      routeMode: true,
      routeId: route.routeId,
      name: `${route.name} (all keys)`,
      apiKey: route.keys[0]?.apiKey ?? "<YOUR_KEY>",
      targetUrl: route.targetUrl,
      capacity: route.capacity,
      refillRate: route.refillRate,
    });

  const openKeyMetrics = (key) =>
    onSelectApi({
      name: `${route.name} / ${key.name}`,
      apiKey: key.apiKey,
      targetUrl: route.targetUrl,
      capacity: route.capacity,
      refillRate: route.refillRate,
    });

  const inputCls =
    "w-full bg-slate-900 border border-slate-700 rounded-lg px-3 py-1.5 text-sm text-white focus:outline-none focus:border-emerald-500";

  return (
    <div className="bg-slate-800 rounded-2xl p-5 border border-slate-700 shadow-xl flex flex-col gap-4">
      {/* Header */}
      <div className="flex justify-between items-start gap-3">
        <div className="min-w-0">
          <h3 className="text-lg font-semibold text-white truncate">{route.name}</h3>
          <p className="text-xs text-slate-400 truncate">
            <b className="text-slate-300">Target:</b> {route.targetUrl}
          </p>
        </div>
        <span
          className={`px-3 py-1 text-xs font-semibold rounded-full border whitespace-nowrap ${
            statusStyles[route.status] ?? "bg-slate-500/20 text-slate-400 border-slate-500/30"
          }`}
          title={route.status === "PAUSED" ? "The target kept failing; FlowGate is waiting before retrying" : ""}
        >
          {route.status}
        </span>
      </div>

      {/* Numbers */}
      <div className="grid grid-cols-3 gap-2 text-center text-xs">
        <div className="bg-slate-900 rounded-lg p-2 border border-slate-700">
          <p className="text-slate-400">Shared rate</p>
          <p className="text-emerald-400 font-semibold text-sm">{route.refillRate}/sec</p>
        </div>
        <div className="bg-slate-900 rounded-lg p-2 border border-slate-700">
          <p className="text-slate-400">Queued now</p>
          <p className="text-amber-300 font-semibold text-sm">{route.queueDepth}</p>
        </div>
        <div className="bg-slate-900 rounded-lg p-2 border border-slate-700">
          <p className="text-slate-400">Cap per key</p>
          <p className="text-slate-200 font-semibold text-sm">{route.maxQueuedPerKey}</p>
        </div>
      </div>
      <p className="text-[11px] text-slate-500 -mt-2">
        All keys below share one queue and this one rate. Requests go out in the order they arrive.
      </p>

      {/* Edit form */}
      {editing && (
        <div className="bg-slate-900/70 rounded-lg p-3 border border-slate-700 space-y-2">
          <input className={inputCls} placeholder="Route name" value={form.name}
            onChange={(e) => setForm({ ...form, name: e.target.value })} />
          <input className={inputCls} placeholder="Target URL" value={form.targetUrl}
            onChange={(e) => setForm({ ...form, targetUrl: e.target.value })} />
          <div className="grid grid-cols-2 gap-2">
            <label className="text-xs text-slate-400">Requests / second
              <input type="number" step="any" className={inputCls} value={form.rps}
                onChange={(e) => setForm({ ...form, rps: e.target.value })} />
            </label>
            <label className="text-xs text-slate-400">Max queued per key
              <input type="number" className={inputCls} value={form.maxQueuedPerKey}
                onChange={(e) => setForm({ ...form, maxQueuedPerKey: e.target.value })} />
            </label>
          </div>
          <p className="text-[11px] text-slate-500">Changes also apply to requests already waiting in the queue.</p>
          <div className="flex justify-end gap-2">
            <button onClick={() => setEditing(false)} className="px-3 py-1 text-xs text-slate-300 hover:text-white">Cancel</button>
            <button onClick={saveEdit} disabled={busy}
              className="px-3 py-1 text-xs font-semibold bg-emerald-500 hover:bg-emerald-400 text-zinc-950 rounded-lg disabled:opacity-50">
              Save
            </button>
          </div>
        </div>
      )}

      {/* Keys */}
      <div>
        <h4 className="text-xs font-bold text-slate-400 uppercase tracking-wider mb-2">
          API keys ({route.keys.length})
        </h4>
        {route.keys.length === 0 ? (
          <p className="text-xs text-slate-500 border border-dashed border-slate-700 rounded-lg p-3 text-center">
            No keys yet. Add one below to start sending requests through this route.
          </p>
        ) : (
          <ul className="space-y-2">
            {route.keys.map((key) => (
              <li key={key.id} className="bg-slate-900 rounded-lg p-3 border border-slate-700">
                <div className="flex justify-between items-center gap-2">
                  <span className="text-sm font-medium text-white truncate">{key.name}</span>
                  <span className="text-[11px] text-slate-400 whitespace-nowrap">
                    queued <b className="text-amber-300">{key.queueDepth}</b> / {key.effectiveQueueCap}
                  </span>
                </div>
                <code className="block text-blue-400 text-[11px] break-all mt-1 select-all">{key.apiKey}</code>
                <div className="flex justify-end gap-2 mt-2">
                  <button onClick={() => copy(key.apiKey)}
                    className="px-2 py-1 text-[11px] text-slate-300 hover:text-white border border-slate-700 rounded-md">
                    {copied === key.apiKey ? "Copied" : "Copy key"}
                  </button>
                  <button onClick={() => openKeyMetrics(key)}
                    className="px-2 py-1 text-[11px] text-indigo-300 hover:text-white border border-indigo-500/30 rounded-md">
                    Key metrics
                  </button>
                  <button onClick={() => removeKey(key)} disabled={busy}
                    className="px-2 py-1 text-[11px] text-red-400 hover:text-white border border-red-500/20 rounded-md disabled:opacity-50">
                    Delete
                  </button>
                </div>
              </li>
            ))}
          </ul>
        )}

        {/* Add key */}
        <div className="mt-3 flex flex-col sm:flex-row gap-2">
          <input className={inputCls} placeholder="New key name, e.g. checkout" value={newKeyName}
            onChange={(e) => setNewKeyName(e.target.value)} />
          <input type="number" className={`${inputCls} sm:w-28`} placeholder="Cap (opt.)" value={newKeyCap}
            title="Optional: overrides this route's cap on queued requests for this key"
            onChange={(e) => setNewKeyCap(e.target.value)} />
          <button onClick={addKey} disabled={busy}
            className="px-3 py-1.5 text-sm font-semibold bg-emerald-500 hover:bg-emerald-400 text-zinc-950 rounded-lg whitespace-nowrap disabled:opacity-50">
            Add key
          </button>
        </div>
      </div>

      {error && <p className="text-red-400 text-xs">{error}</p>}

      {/* Actions */}
      <div className="pt-3 border-t border-slate-700 flex flex-wrap justify-between gap-2">
        <button onClick={openRouteMetrics}
          className="px-3 py-1.5 text-xs font-semibold text-indigo-300 hover:text-white border border-indigo-500/30 hover:bg-indigo-500/10 rounded-lg">
          📊 Route metrics
        </button>
        <button onClick={() => onOpenReport(route)}
          className="px-3 py-1.5 text-xs font-semibold text-emerald-300 hover:text-white border border-emerald-500/30 hover:bg-emerald-500/10 rounded-lg">
          📄 Report
        </button>
        <div className="flex gap-2">
          <button onClick={startEdit}
            className="px-3 py-1.5 text-xs font-semibold text-slate-300 hover:text-white border border-slate-600 rounded-lg">
            Edit route
          </button>
          <button onClick={removeRoute} disabled={busy}
            className="px-3 py-1.5 text-xs font-semibold text-red-400 hover:text-white hover:bg-red-600/30 rounded-lg border border-red-500/20 disabled:opacity-50">
            Delete route
          </button>
        </div>
      </div>
    </div>
  );
}

"use client";

import { useCallback, useEffect, useState, type ReactNode } from "react";
import { motion, AnimatePresence } from "framer-motion";
import {
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  Activity,
  Database,
  Play,
  Trash2,
  Terminal,
  AlertTriangle,
  RefreshCw,
} from "lucide-react";

interface FindingItem {
  ruleId: string;
  severity: "INFO" | "WARN" | "ERROR";
  mode: string;
  statementId?: string;
  message: string;
  suggestion: string;
  at?: string;
}

interface MetricsPayload {
  allowed: number;
  blocked: number;
  explainSubmitted: number;
  explainSeqScans: number;
  parserCacheHits: number;
  parserCacheMisses: number;
  findingsByRule: Record<string, number>;
}

interface PlaygroundResponse {
  allowed: boolean;
  sqlState?: string;
  blockingRule?: string;
  error?: string;
  findings: FindingItem[];
  rewritten: boolean;
  rewrittenSql: string;
  appliedRewrites: string[];
  rewriteSkippedReason?: string | null;
}

interface Scenario {
  id: string;
  title: string;
  subtitle: string;
  method: "GET" | "POST";
  path: string;
  kind: "safe" | "guard" | "lint" | "explain";
}

const SCENARIOS: Scenario[] = [
  {
    id: "customers",
    title: "Safe Customer Read",
    subtitle: "Explicit non-PII columns, sargable query",
    method: "GET",
    path: "/api/demo/customers",
    kind: "safe",
  },
  {
    id: "ledger-append",
    title: "Append Ledger Entry",
    subtitle: "Allowed append-only INSERT on ledger_entries",
    method: "POST",
    path: "/api/demo/ledger/append",
    kind: "safe",
  },
  {
    id: "ledger-tamper",
    title: "Tamper Ledger (Blocked)",
    subtitle: "UPDATE ledger_entries -> GUARD_LEDGER_APPEND_ONLY",
    method: "POST",
    path: "/api/demo/ledger/tamper",
    kind: "guard",
  },
  {
    id: "delete-all",
    title: "DELETE WHERE 1 = 1 (Blocked)",
    subtitle: "Tautology caught by GUARD_WRITE_WITHOUT_WHERE",
    method: "POST",
    path: "/api/demo/delete-all",
    kind: "guard",
  },
  {
    id: "multi-stmt",
    title: "Multi-Statement SQLi (Blocked)",
    subtitle: "SELECT 1; DROP TABLE -> GUARD_MULTI_STATEMENT",
    method: "POST",
    path: "/api/demo/multi-statement",
    kind: "guard",
  },
  {
    id: "pii",
    title: "Read PII Column (cccd)",
    subtitle: "Advisory WARN via LINT_PII_COLUMN_ACCESS",
    method: "GET",
    path: "/api/demo/pii",
    kind: "lint",
  },
  {
    id: "non-sargable",
    title: "Function on Indexed Column",
    subtitle: "WHERE LOWER(email) = ? -> LINT_FUNCTION_ON_INDEXED_COLUMN",
    method: "GET",
    path: "/api/demo/non-sargable",
    kind: "lint",
  },
  {
    id: "slow-search",
    title: "PreparedStatement ? Wildcard + OFFSET",
    subtitle: "LIKE '%...' & OFFSET 2500 via ParamHints",
    method: "GET",
    path: "/api/demo/slow-search",
    kind: "lint",
  },
  {
    id: "seq-scan",
    title: "Async EXPLAIN Seq Scan",
    subtitle: "2,500-row big_events table -> EXPLAIN_SEQ_SCAN",
    method: "GET",
    path: "/api/demo/seq-scan",
    kind: "explain",
  },
];

const PLAYGROUND_PRESETS: { label: string; sql: string }[] = [
  {
    label: "SELECT * Expansion",
    sql: "SELECT c.*, o.total_cents FROM customers c JOIN orders o ON o.customer_id = c.id",
  },
  {
    label: "NOT IN (NOT NULL -> Rewrite)",
    sql: "SELECT id, email FROM customers WHERE id NOT IN (SELECT customer_id FROM orders)",
  },
  {
    label: "NOT IN (Nullable -> Refused)",
    sql: "SELECT id, email FROM customers WHERE id NOT IN (SELECT ref_customer_id FROM orders)",
  },
  {
    label: "CTE Ledger Tamper",
    sql: "WITH d AS (DELETE FROM ledger_entries WHERE id = 1 RETURNING *) SELECT * FROM d",
  },
];

/**
 * Interactive dashboard for exercising sql-optz against live PostgreSQL + Spring Boot.
 */
export default function DemoPage() {
  const [metrics, setMetrics] = useState<MetricsPayload | null>(null);
  const [findings, setFindings] = useState<FindingItem[]>([]);
  const [auditLogs, setAuditLogs] = useState<string[]>([]);
  const [lastResult, setLastResult] = useState<Record<string, unknown> | null>(null);
  const [lastHttpStatus, setLastHttpStatus] = useState<number | null>(null);
  const [runningId, setRunningId] = useState<string | null>(null);
  const [activeFeedTab, setActiveFeedTab] = useState<"findings" | "audit">("findings");

  const [playgroundSql, setPlaygroundSql] = useState<string>(PLAYGROUND_PRESETS[0].sql);
  const [playgroundResult, setPlaygroundResult] = useState<PlaygroundResponse | null>(null);
  const [playgroundLoading, setPlaygroundLoading] = useState<boolean>(false);
  const [errorBanner, setErrorBanner] = useState<string | null>(null);

  const refreshTelemetry = useCallback(async () => {
    try {
      const [mRes, eRes] = await Promise.all([
        fetch("/api/demo/metrics", { cache: "no-store" }),
        fetch("/api/demo/events", { cache: "no-store" }),
      ]);
      if (mRes.ok) {
        setMetrics((await mRes.json()) as MetricsPayload);
      }
      if (eRes.ok) {
        const data = (await eRes.json()) as {
          findings: FindingItem[];
          auditLogs: string[];
        };
        setFindings(data.findings ?? []);
        setAuditLogs(data.auditLogs ?? []);
      }
      setErrorBanner(null);
    } catch {
      setErrorBanner("Cannot reach backend service. Ensure docker compose stack is running.");
    }
  }, []);

  useEffect(() => {
    void refreshTelemetry();
    const timer = setInterval(() => void refreshTelemetry(), 3000);
    return () => clearInterval(timer);
  }, [refreshTelemetry]);

  const runScenario = async (scenario: Scenario) => {
    setRunningId(scenario.id);
    try {
      const res = await fetch(scenario.path, { method: scenario.method });
      setLastHttpStatus(res.status);
      const body = (await res.json()) as Record<string, unknown>;
      setLastResult({ scenario: scenario.title, ...body });
      await refreshTelemetry();
      if (scenario.kind === "explain") {
        // Async EXPLAIN runs in the background; poll shortly after to catch the finding.
        setTimeout(() => void refreshTelemetry(), 600);
      }
    } catch {
      setErrorBanner(`Request failed for ${scenario.title}`);
    } finally {
      setRunningId(null);
    }
  };

  const evaluatePlayground = async () => {
    setPlaygroundLoading(true);
    try {
      const res = await fetch("/api/demo/playground", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ sql: playgroundSql }),
      });
      if (res.ok) {
        setPlaygroundResult((await res.json()) as PlaygroundResponse);
      }
    } catch {
      setErrorBanner("Playground evaluation request failed.");
    } finally {
      setPlaygroundLoading(false);
    }
  };

  const clearTelemetry = async () => {
    try {
      await fetch("/api/demo/events", { method: "DELETE" });
      await refreshTelemetry();
    } catch {
      setErrorBanner("Failed to clear events.");
    }
  };

  const cacheTotal = (metrics?.parserCacheHits ?? 0) + (metrics?.parserCacheMisses ?? 0);
  const hitRate =
    cacheTotal > 0 ? Math.round(((metrics?.parserCacheHits ?? 0) / cacheTotal) * 100) : 0;

  return (
    <main className="mx-auto max-w-7xl px-4 py-8 sm:px-6 lg:px-8">
      <motion.header
        initial={{ opacity: 0, y: -12 }}
        animate={{ opacity: 1, y: 0 }}
        className="mb-8 flex flex-col gap-4 sm:flex-row sm:items-center sm:justify-between"
      >
        <div>
          <div className="inline-flex items-center gap-2 rounded-full border border-emerald-400/25 bg-emerald-500/10 px-3 py-1 text-xs font-medium text-emerald-300">
            <ShieldCheck className="h-3.5 w-3.5" aria-hidden="true" />
            sql-optz 0.1.1 • PostgreSQL 16 + Spring Boot 3 + Next.js
          </div>
          <h1 className="mt-3 text-3xl font-bold tracking-tight text-white sm:text-4xl">
            SQL Guard, Lint &amp; Fintech Console
          </h1>
          <p className="mt-1 text-sm text-slate-400">
            Fail-closed JDBC proxy, live metadata-aware lints, safe SQL rewriter, and async{" "}
            <code className="rounded bg-slate-800 px-1.5 py-0.5 text-xs text-sky-300">
              EXPLAIN (FORMAT JSON)
            </code>
          </p>
        </div>

        <button
          type="button"
          onClick={() => void refreshTelemetry()}
          className="inline-flex items-center gap-2 self-start rounded-xl border border-slate-700/80 bg-slate-900/70 px-4 py-2 text-sm font-medium text-slate-200 transition hover:border-sky-400/50 hover:text-white focus:outline-none focus-visible:ring-2 focus-visible:ring-sky-400"
        >
          <RefreshCw className="h-4 w-4" aria-hidden="true" />
          Refresh Telemetry
        </button>
      </motion.header>

      {errorBanner && (
        <div
          role="alert"
          className="mb-6 flex items-center gap-3 rounded-xl border border-rose-500/40 bg-rose-950/50 px-4 py-3 text-sm text-rose-200"
        >
          <AlertTriangle className="h-4 w-4 shrink-0 text-rose-400" aria-hidden="true" />
          {errorBanner}
        </div>
      )}

      {/* Live Micrometer KPI Cards */}
      <section aria-label="Live telemetry metrics" className="mb-8 grid grid-cols-2 gap-4 lg:grid-cols-4">
        <MetricCard
          label="Allowed Queries"
          value={metrics?.allowed ?? 0}
          accent="text-emerald-400"
          icon={<ShieldCheck className="h-5 w-5 text-emerald-400" aria-hidden="true" />}
        />
        <MetricCard
          label="Blocked Fail-Closed"
          value={metrics?.blocked ?? 0}
          accent="text-rose-400"
          icon={<ShieldAlert className="h-5 w-5 text-rose-400" aria-hidden="true" />}
        />
        <MetricCard
          label="EXPLAIN Seq Scans"
          value={metrics?.explainSeqScans ?? 0}
          accent="text-amber-400"
          icon={<Database className="h-5 w-5 text-amber-400" aria-hidden="true" />}
        />
        <MetricCard
          label="Parser Cache Hit"
          value={`${hitRate}%`}
          sublabel={`${metrics?.parserCacheHits ?? 0} hits / ${metrics?.parserCacheMisses ?? 0} misses`}
          accent="text-sky-400"
          icon={<Activity className="h-5 w-5 text-sky-400" aria-hidden="true" />}
        />
      </section>

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
        {/* Left column: Scenarios + Last Response */}
        <section className="space-y-6 lg:col-span-7" aria-label="Live database scenarios">
          <div className="glass-panel rounded-2xl p-5">
            <div className="mb-4 flex items-center justify-between">
              <h2 className="text-lg font-semibold text-white">Live PostgreSQL Scenarios</h2>
              <span className="text-xs text-slate-400">Hits real SmartDataSourceProxy</span>
            </div>

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              {SCENARIOS.map((s) => {
                const badgeStyle =
                  s.kind === "guard"
                    ? "border-rose-500/30 bg-rose-500/10 text-rose-300"
                    : s.kind === "lint"
                      ? "border-amber-500/30 bg-amber-500/10 text-amber-300"
                      : s.kind === "explain"
                        ? "border-sky-500/30 bg-sky-500/10 text-sky-300"
                        : "border-emerald-500/30 bg-emerald-500/10 text-emerald-300";

                return (
                  <motion.button
                    key={s.id}
                    type="button"
                    whileHover={{ scale: 1.01 }}
                    whileTap={{ scale: 0.99 }}
                    disabled={runningId !== null}
                    onClick={() => void runScenario(s)}
                    className="group flex flex-col justify-between rounded-xl border border-slate-700/60 bg-slate-900/60 p-3.5 text-left transition hover:border-slate-500/80 hover:bg-slate-800/70 focus:outline-none focus-visible:ring-2 focus-visible:ring-emerald-400 disabled:opacity-60"
                  >
                    <div className="flex w-full items-start justify-between gap-2">
                      <span className="font-medium text-slate-100 group-hover:text-white">
                        {s.title}
                      </span>
                      <span
                        className={`shrink-0 rounded-md border px-1.5 py-0.5 text-[10px] font-semibold uppercase ${badgeStyle}`}
                      >
                        {s.kind}
                      </span>
                    </div>
                    <p className="mt-1.5 text-xs text-slate-400">{s.subtitle}</p>
                    <div className="mt-3 flex items-center gap-1.5 text-xs font-medium text-emerald-300">
                      <Play className="h-3 w-3" aria-hidden="true" />
                      {runningId === s.id ? "Executing..." : `${s.method} ${s.path.replace("/api", "")}`}
                    </div>
                  </motion.button>
                );
              })}
            </div>
          </div>

          {/* Last Scenario Response */}
          <AnimatePresence mode="wait">
            {lastResult && (
              <motion.div
                key={JSON.stringify(lastResult)}
                initial={{ opacity: 0, y: 8 }}
                animate={{ opacity: 1, y: 0 }}
                exit={{ opacity: 0 }}
                className="glass-panel rounded-2xl p-5"
              >
                <div className="mb-2 flex items-center justify-between">
                  <h3 className="text-sm font-semibold text-white">Last Execution Response</h3>
                  <span
                    className={`rounded-full px-2.5 py-0.5 text-xs font-semibold ${
                      lastHttpStatus === 403
                        ? "bg-rose-500/20 text-rose-300"
                        : "bg-emerald-500/20 text-emerald-300"
                    }`}
                  >
                    HTTP {lastHttpStatus}
                  </span>
                </div>
                <pre className="max-h-56 overflow-auto rounded-xl bg-slate-950/80 p-3.5 font-mono text-xs text-slate-200">
                  {JSON.stringify(lastResult, null, 2)}
                </pre>
              </motion.div>
            )}
          </AnimatePresence>

          {/* Interactive SQL Playground & SafeSqlRewriter */}
          <div className="glass-panel rounded-2xl p-5">
            <div className="mb-3 flex flex-wrap items-center justify-between gap-2">
              <div className="flex items-center gap-2">
                <Sparkles className="h-4 w-4 text-sky-400" aria-hidden="true" />
                <h2 className="text-lg font-semibold text-white">
                  SQL Playground &amp; SafeSqlRewriter
                </h2>
              </div>
              <div className="flex flex-wrap gap-1.5">
                {PLAYGROUND_PRESETS.map((preset) => (
                  <button
                    key={preset.label}
                    type="button"
                    onClick={() => setPlaygroundSql(preset.sql)}
                    className="rounded-lg border border-slate-700 bg-slate-900/70 px-2.5 py-1 text-xs text-slate-300 transition hover:border-sky-400/60 hover:text-white"
                  >
                    {preset.label}
                  </button>
                ))}
              </div>
            </div>

            <label htmlFor="sql-playground-input" className="sr-only">
              SQL statement to evaluate and rewrite
            </label>
            <textarea
              id="sql-playground-input"
              rows={3}
              value={playgroundSql}
              onChange={(e) => setPlaygroundSql(e.target.value)}
              className="w-full rounded-xl border border-slate-700/80 bg-slate-950/90 p-3 font-mono text-xs text-slate-100 focus:border-sky-400 focus:outline-none focus-visible:ring-2 focus-visible:ring-sky-400/40"
            />

            <div className="mt-3 flex justify-end">
              <button
                type="button"
                disabled={playgroundLoading}
                onClick={() => void evaluatePlayground()}
                className="inline-flex items-center gap-2 rounded-xl bg-emerald-500 px-4 py-2 text-sm font-semibold text-slate-950 transition hover:bg-emerald-400 focus:outline-none focus-visible:ring-2 focus-visible:ring-emerald-300 disabled:opacity-60"
              >
                <Play className="h-4 w-4" aria-hidden="true" />
                {playgroundLoading ? "Analyzing..." : "Evaluate & Preview Rewrite"}
              </button>
            </div>

            {playgroundResult && (
              <div className="mt-4 space-y-3 rounded-xl border border-slate-800 bg-slate-950/70 p-4 text-xs">
                <div className="flex flex-wrap items-center gap-2">
                  <span
                    className={`rounded-md px-2 py-0.5 font-semibold ${
                      playgroundResult.allowed
                        ? "bg-emerald-500/20 text-emerald-300"
                        : "bg-rose-500/20 text-rose-300"
                    }`}
                  >
                    {playgroundResult.allowed
                      ? "ALLOWED"
                      : `BLOCKED (${playgroundResult.sqlState} • ${playgroundResult.blockingRule})`}
                  </span>
                  <span
                    className={`rounded-md px-2 py-0.5 font-semibold ${
                      playgroundResult.rewritten
                        ? "bg-sky-500/20 text-sky-300"
                        : "bg-slate-800 text-slate-300"
                    }`}
                  >
                    {playgroundResult.rewritten
                      ? `REWRITTEN: ${playgroundResult.appliedRewrites.join(", ")}`
                      : `UNCHANGED (${playgroundResult.rewriteSkippedReason ?? "n/a"})`}
                  </span>
                </div>

                {playgroundResult.error && (
                  <p className="text-rose-300">{playgroundResult.error}</p>
                )}

                <div>
                  <p className="mb-1 text-[11px] font-medium uppercase tracking-wider text-slate-400">
                    Rewriter Output
                  </p>
                  <pre className="overflow-x-auto rounded-lg bg-slate-900 p-2.5 font-mono text-sky-200">
                    {playgroundResult.rewrittenSql}
                  </pre>
                </div>

                {playgroundResult.findings.length > 0 && (
                  <div className="space-y-1.5">
                    <p className="text-[11px] font-medium uppercase tracking-wider text-slate-400">
                      Findings ({playgroundResult.findings.length})
                    </p>
                    {playgroundResult.findings.map((f, idx) => (
                      <div
                        key={`${f.ruleId}-${idx}`}
                        className="rounded-lg border border-slate-800 bg-slate-900/80 p-2.5"
                      >
                        <div className="flex items-center gap-2 font-mono text-[11px]">
                          <SeverityBadge severity={f.severity} />
                          <span className="font-semibold text-white">{f.ruleId}</span>
                        </div>
                        <p className="mt-1 text-slate-300">{f.message}</p>
                        {f.suggestion && (
                          <p className="mt-0.5 text-slate-400">Tip: {f.suggestion}</p>
                        )}
                      </div>
                    ))}
                  </div>
                )}
              </div>
            )}
          </div>
        </section>

        {/* Right column: Live Findings & Structured JSON Audit Log */}
        <section className="lg:col-span-5" aria-label="Live findings and audit stream">
          <div className="glass-panel flex h-full flex-col rounded-2xl p-5">
            <div className="mb-4 flex items-center justify-between gap-2">
              <div className="flex items-center gap-1 rounded-xl bg-slate-900/80 p-1" role="tablist">
                <button
                  type="button"
                  role="tab"
                  aria-selected={activeFeedTab === "findings"}
                  onClick={() => setActiveFeedTab("findings")}
                  className={`rounded-lg px-3 py-1.5 text-xs font-semibold transition ${
                    activeFeedTab === "findings"
                      ? "bg-slate-700 text-white"
                      : "text-slate-400 hover:text-slate-200"
                  }`}
                >
                  Findings ({findings.length})
                </button>
                <button
                  type="button"
                  role="tab"
                  aria-selected={activeFeedTab === "audit"}
                  onClick={() => setActiveFeedTab("audit")}
                  className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-semibold transition ${
                    activeFeedTab === "audit"
                      ? "bg-slate-700 text-white"
                      : "text-slate-400 hover:text-slate-200"
                  }`}
                >
                  <Terminal className="h-3.5 w-3.5" aria-hidden="true" />
                  Audit JSON ({auditLogs.length})
                </button>
              </div>

              <button
                type="button"
                onClick={() => void clearTelemetry()}
                className="inline-flex items-center gap-1 rounded-lg border border-slate-700/70 px-2.5 py-1.5 text-xs text-slate-400 transition hover:border-rose-400/50 hover:text-rose-300"
                aria-label="Clear findings log"
              >
                <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
                Clear
              </button>
            </div>

            <div className="flex-1 space-y-2.5 overflow-y-auto pr-1" style={{ maxHeight: "760px" }}>
              {activeFeedTab === "findings" ? (
                findings.length === 0 ? (
                  <p className="rounded-xl border border-dashed border-slate-800 p-6 text-center text-xs text-slate-400">
                    Click any scenario on the left to stream live findings from{" "}
                    <code>SqlGuardListener</code>.
                  </p>
                ) : (
                  findings.map((f, idx) => (
                    <motion.article
                      key={`${f.ruleId}-${f.at ?? idx}-${idx}`}
                      initial={{ opacity: 0, x: 8 }}
                      animate={{ opacity: 1, x: 0 }}
                      className="rounded-xl border border-slate-800 bg-slate-900/70 p-3 text-xs"
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="flex items-center gap-2 font-mono">
                          <SeverityBadge severity={f.severity} />
                          <span className="font-semibold text-white">{f.ruleId}</span>
                        </div>
                        <span className="font-mono text-[10px] text-slate-500">
                          stmt:{f.statementId}
                        </span>
                      </div>
                      <p className="mt-1.5 text-slate-200">{f.message}</p>
                      {f.suggestion && (
                        <p className="mt-1 text-[11px] text-emerald-300/80">
                          Suggestion: {f.suggestion}
                        </p>
                      )}
                    </motion.article>
                  ))
                )
              ) : auditLogs.length === 0 ? (
                <p className="rounded-xl border border-dashed border-slate-800 p-6 text-center text-xs text-slate-400">
                  No WARN/ERROR audit records yet. Trigger a guard block or lint warning to see
                  zero-literal JSON audit output.
                </p>
              ) : (
                auditLogs.map((line, idx) => (
                  <pre
                    key={idx}
                    className="overflow-x-auto rounded-xl border border-slate-800 bg-slate-950/90 p-3 font-mono text-[11px] text-emerald-300"
                  >
                    {line}
                  </pre>
                ))
              )}
            </div>
          </div>
        </section>
      </div>
    </main>
  );
}

function MetricCard({
  label,
  value,
  sublabel,
  accent,
  icon,
}: {
  label: string;
  value: number | string;
  sublabel?: string;
  accent: string;
  icon: ReactNode;
}) {
  return (
    <div className="glass-panel rounded-2xl p-4">
      <div className="flex items-center justify-between">
        <span className="text-xs font-medium text-slate-400">{label}</span>
        {icon}
      </div>
      <div className={`mt-2 text-2xl font-bold tracking-tight ${accent}`}>{value}</div>
      {sublabel && <div className="mt-0.5 text-[11px] text-slate-500">{sublabel}</div>}
    </div>
  );
}

function SeverityBadge({ severity }: { severity: string }) {
  const cls =
    severity === "ERROR"
      ? "bg-rose-500/20 text-rose-300 border-rose-500/40"
      : severity === "WARN"
        ? "bg-amber-500/20 text-amber-300 border-amber-500/40"
        : "bg-sky-500/20 text-sky-300 border-sky-500/40";
  return (
    <span className={`rounded border px-1.5 py-0.5 text-[10px] font-semibold ${cls}`}>
      {severity}
    </span>
  );
}

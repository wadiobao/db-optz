"use client";

import { useState } from "react";
import { Play } from "lucide-react";
import type { PlaygroundResponse } from "./types";
import type { Dictionary } from "./i18n";

interface SqlPlaygroundProps {
  dict: Dictionary;
}

/**
 * Dry-run RuleEngine & provably-safe SafeSqlRewriter workbench against live PostgreSQL metadata.
 */
export function SqlPlayground({ dict }: SqlPlaygroundProps) {
  const presets = dict.playground.presets;
  const [selectedIndex, setSelectedIndex] = useState<number>(0);
  const [sql, setSql] = useState<string>(presets[0].sql);
  const [result, setResult] = useState<PlaygroundResponse | null>(null);
  const [loading, setLoading] = useState(false);

  const evaluate = async () => {
    setLoading(true);
    try {
      const res = await fetch("/api/demo/playground", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ sql }),
      });
      if (res.ok) {
        setResult((await res.json()) as PlaygroundResponse);
      }
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="space-y-6">
      <div className="border-b border-[#E2E8F0] pb-5">
        <h1 className="text-xl font-semibold tracking-[-0.02em] text-[#0F172A]">
          {dict.playground.heading}
        </h1>
        <p className="mt-1 text-sm text-[#475569]">
          {dict.playground.subheadingPrefix}
          <code className="font-mono text-[13px] text-[#0F172A]">RuleEngine</code>
          {dict.playground.subheadingAnd}
          <code className="font-mono text-[13px] text-[#0F172A]">SafeSqlRewriter</code>
          {dict.playground.subheadingEnd}
        </p>
      </div>

      <div className="grid grid-cols-1 gap-8 lg:grid-cols-12">
        <div className="min-w-0 space-y-4 lg:col-span-6">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <label htmlFor="preset-select" className="text-sm font-semibold text-[#0F172A]">
              {dict.playground.sqlInput}
            </label>
            <select
              id="preset-select"
              value={selectedIndex}
              onChange={(e) => {
                const idx = Number(e.target.value);
                setSelectedIndex(idx);
                if (presets[idx]) setSql(presets[idx].sql);
              }}
              className="max-w-full rounded-md border border-[#CBD5E1] bg-white px-2.5 py-1 text-[13px] text-[#0F172A] focus:border-[#1D4ED8] focus:outline-none"
            >
              {presets.map((p, idx) => (
                <option key={idx} value={idx}>
                  {p.label}
                </option>
              ))}
            </select>
          </div>

          <textarea
            rows={6}
            value={sql}
            onChange={(e) => setSql(e.target.value)}
            aria-label={dict.playground.sqlInput}
            className="w-full rounded-md border border-[#CBD5E1] bg-[#F8FAFC] p-3.5 font-mono text-[13px] leading-relaxed text-[#0F172A] focus:border-[#1D4ED8] focus:bg-white focus:outline-none"
          />

          <div className="flex justify-end">
            <button
              type="button"
              disabled={loading}
              onClick={() => void evaluate()}
              className="inline-flex items-center gap-1.5 rounded-md bg-[#1D4ED8] px-4 py-2 text-[13px] font-medium text-white transition-colors duration-150 hover:bg-[#1E40AF] disabled:opacity-60"
            >
              <Play className="h-3.5 w-3.5" aria-hidden="true" />
              {loading ? dict.playground.evaluating : dict.playground.evaluate}
            </button>
          </div>
        </div>

        <div className="min-w-0 space-y-5 lg:col-span-6 lg:border-l lg:border-[#E2E8F0] lg:pl-8">
          {!result ? (
            <div className="flex min-h-[240px] items-center border border-dashed border-[#CBD5E1] bg-[#F8FAFC]/60 p-6 text-sm text-[#475569]">
              {dict.playground.emptyState}
            </div>
          ) : (
            <>
              <div className="flex flex-wrap items-center gap-4 border-b border-[#E2E8F0] pb-3 text-[13px]">
                <span
                  className={`font-mono font-semibold ${
                    result.allowed ? "text-[#047857]" : "text-[#B91C1C]"
                  }`}
                >
                  {result.allowed
                    ? dict.playground.allowed
                    : dict.playground.blocked(
                        result.sqlState ?? "SO001",
                        result.blockingRule ?? "GUARD"
                      )}
                </span>
                <span className="text-[#CBD5E1]">|</span>
                <span className="font-mono text-[#1D4ED8]">
                  {result.rewritten
                    ? dict.playground.rewritten(result.appliedRewrites.join(", "))
                    : dict.playground.unchanged(
                        result.rewriteSkippedReason ?? dict.playground.noRewriteReason
                      )}
                </span>
              </div>

              {result.error && <p className="text-sm text-[#B91C1C]">{result.error}</p>}

              <div>
                <h2 className="mb-2 text-sm font-semibold text-[#0F172A]">
                  {dict.playground.rewriterOutput}
                </h2>
                <pre className="overflow-x-auto border border-[#E2E8F0] bg-[#F8FAFC] p-3.5 font-mono text-[13px] leading-relaxed text-[#0F172A]">
                  {result.rewrittenSql}
                </pre>
              </div>

              <div>
                <h2 className="mb-2 text-sm font-semibold text-[#0F172A]">
                  {dict.playground.findingsTitle(result.findings.length)}
                </h2>
                {result.findings.length === 0 ? (
                  <p className="text-sm text-[#64748B]">{dict.playground.noFindings}</p>
                ) : (
                  <div className="divide-y divide-[#E2E8F0] border border-[#E2E8F0]">
                    {result.findings.map((f, idx) => (
                      <div key={`${f.ruleId}-${idx}`} className="px-3.5 py-2.5 text-[13px]">
                        <div className="font-mono font-semibold text-[#0F172A]">
                          <span
                            className={`mr-2 ${
                              f.severity === "ERROR"
                                ? "text-[#B91C1C]"
                                : f.severity === "WARN"
                                  ? "text-[#B45309]"
                                  : "text-[#1D4ED8]"
                            }`}
                          >
                            {f.severity}
                          </span>
                          {f.ruleId}
                        </div>
                        <p className="mt-1 text-[#0F172A]">{f.message}</p>
                        {f.suggestion && <p className="mt-0.5 text-[#475569]">{f.suggestion}</p>}
                      </div>
                    ))}
                  </div>
                )}
              </div>
            </>
          )}
        </div>
      </div>
    </div>
  );
}

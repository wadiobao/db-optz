"use client";

import { useState } from "react";
import { RotateCcw } from "lucide-react";
import type { ConfigPayload, DbEngine } from "./types";
import type { Dictionary } from "./i18n";

const MODES = ["ENFORCE", "SUGGEST", "OBSERVE", "OFF"] as const;

interface YamlRulesExplorerProps {
  dict: Dictionary;
  config: ConfigPayload | null;
  highlightedKeys: string[];
  updating: boolean;
  onUpdateControl: (patch: Record<string, unknown>) => void;
}

/**
 * Displays the active application.yml side-by-side with the unified PostgreSQL + MongoDB
 * RuntimeControl rule matrix so developers can edit rule modes in real time across both engines.
 */
export function YamlRulesExplorer({
  dict,
  config,
  highlightedKeys,
  updating,
  onUpdateControl,
}: YamlRulesExplorerProps) {
  const [engineFilter, setEngineFilter] = useState<"all" | DbEngine>("all");

  if (!config) {
    return <p className="py-12 text-sm text-[#64748B]">{dict.yaml.loading}</p>;
  }

  const yamlLines = config.rawYaml.split("\n");
  const normalizedNeedles = highlightedKeys
    .map((k) => k.split(":")[0].trim().split(".").pop() ?? "")
    .filter((n) => n.length >= 4);

  const isLineHighlighted = (line: string) =>
    normalizedNeedles.some((needle) => line.includes(needle));

  const visibleRules =
    engineFilter === "all"
      ? config.rules
      : config.rules.filter((r) => r.engine === engineFilter);

  const pgCount = config.rules.filter((r) => r.engine === "postgresql").length;
  const mongoCount = config.rules.filter((r) => r.engine === "mongodb").length;

  return (
    <div className="space-y-6">
      <div className="flex flex-col justify-between gap-4 border-b border-[#E2E8F0] pb-5 md:flex-row md:items-end">
        <div>
          <h1 className="text-xl font-semibold tracking-[-0.02em] text-[#0F172A]">
            {dict.yaml.heading}
          </h1>
          <p className="mt-1 text-sm text-[#475569]">
            {dict.yaml.subheadingPrefix}
            <code className="font-mono text-[13px] text-[#0F172A]">application.yml</code>
            {dict.yaml.subheadingMid}
            <code className="font-mono text-[13px] text-[#0F172A]">RuntimeControl</code>
            {dict.yaml.subheadingEnd}
          </p>
        </div>

        {/* Master RuntimeControl switches */}
        <div className="flex flex-wrap items-center gap-4 text-[13px]">
          <label className="inline-flex cursor-pointer items-center gap-2 font-medium text-[#0F172A]">
            <input
              type="checkbox"
              checked={config.enabled}
              disabled={updating}
              onChange={(e) => onUpdateControl({ enabled: e.target.checked })}
              className="h-4 w-4 accent-[#1D4ED8]"
            />
            {dict.yaml.engineEnabled}
          </label>
          <label className="inline-flex cursor-pointer items-center gap-2 font-medium text-[#0F172A]">
            <input
              type="checkbox"
              checked={config.dryRun}
              disabled={updating}
              onChange={(e) => onUpdateControl({ dryRun: e.target.checked })}
              className="h-4 w-4 accent-[#1D4ED8]"
            />
            {dict.yaml.dryRunMode}
          </label>
          {Object.keys(config.overrides).length > 0 && (
            <button
              type="button"
              disabled={updating}
              onClick={() => onUpdateControl({ resetOverrides: true })}
              className="inline-flex items-center gap-1.5 rounded-md border border-[#E2E8F0] px-2.5 py-1 text-[13px] font-medium text-[#475569] transition-colors duration-150 hover:border-[#CBD5E1] hover:text-[#0F172A]"
            >
              <RotateCcw className="h-3.5 w-3.5" aria-hidden="true" />
              {dict.yaml.resetOverrides(Object.keys(config.overrides).length)}
            </button>
          )}
        </div>
      </div>

      <div className="grid grid-cols-1 gap-8 lg:grid-cols-12">
        {/* Left: Raw application.yml with line numbers */}
        <div className="min-w-0 lg:col-span-5">
          <div className="mb-2.5 flex flex-wrap items-baseline justify-between gap-2">
            <h2 className="text-sm font-semibold text-[#0F172A]">src/main/resources/application.yml</h2>
            {highlightedKeys.length > 0 && (
              <span className="text-[13px] text-[#1D4ED8]">{dict.yaml.highlightingHint}</span>
            )}
          </div>
          <div className="max-h-[680px] overflow-auto border border-[#E2E8F0] bg-[#F8FAFC] py-2 font-mono text-[13px] leading-6">
            {yamlLines.map((line, i) => {
              const hl = isLineHighlighted(line);
              return (
                <div
                  key={i}
                  className={`flex px-3 ${
                    hl ? "border-l-2 border-l-[#1D4ED8] bg-[#EFF6FF]" : ""
                  }`}
                >
                  <span className="w-8 shrink-0 select-none pr-3 text-right tabular-nums text-[#94A3B8]">
                    {i + 1}
                  </span>
                  <span className="whitespace-pre text-[#0F172A]">{line}</span>
                </div>
              );
            })}
          </div>
        </div>

        {/* Right: Unified SQL + MongoDB Live Rule Matrix */}
        <div className="min-w-0 lg:col-span-7">
          <div className="mb-2.5 flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-3">
              <h2 className="text-sm font-semibold text-[#0F172A]">
                {dict.yaml.registeredRules(visibleRules.length)}
              </h2>
              <div className="inline-flex rounded border border-[#E2E8F0] bg-[#F8FAFC] p-0.5 text-[12px]">
                <button
                  type="button"
                  onClick={() => setEngineFilter("all")}
                  className={`rounded-[3px] px-2 py-0.5 font-medium ${
                    engineFilter === "all" ? "bg-white text-[#0F172A] shadow-sm" : "text-[#64748B]"
                  }`}
                >
                  {dict.yaml.filterAll} ({config.rules.length})
                </button>
                <button
                  type="button"
                  onClick={() => setEngineFilter("postgresql")}
                  className={`rounded-[3px] px-2 py-0.5 font-medium ${
                    engineFilter === "postgresql"
                      ? "bg-white text-[#1D4ED8] shadow-sm"
                      : "text-[#64748B]"
                  }`}
                >
                  {dict.yaml.filterPg} ({pgCount})
                </button>
                <button
                  type="button"
                  onClick={() => setEngineFilter("mongodb")}
                  className={`rounded-[3px] px-2 py-0.5 font-medium ${
                    engineFilter === "mongodb"
                      ? "bg-white text-[#0F766E] shadow-sm"
                      : "text-[#64748B]"
                  }`}
                >
                  {dict.yaml.filterMongo} ({mongoCount})
                </button>
              </div>
            </div>
            <span className="text-[13px] text-[#64748B]">
              {dict.yaml.defaultFallback}{" "}
              <code className="font-mono text-[#0F172A]">{config.defaultMode}</code>
            </span>
          </div>

          <div className="max-h-[680px] overflow-auto border border-[#E2E8F0]">
            <table className="w-full border-collapse text-left text-[13px]">
              <thead className="sticky top-0 border-b border-[#E2E8F0] bg-[#F8FAFC] text-[#475569]">
                <tr>
                  <th className="px-3 py-2 font-medium">{dict.yaml.colRuleId}</th>
                  <th className="px-3 py-2 font-medium">{dict.yaml.colEngine}</th>
                  <th className="px-3 py-2 font-medium">{dict.yaml.colSource}</th>
                  <th className="px-3 py-2 font-medium">{dict.yaml.colCategory}</th>
                  <th className="px-3 py-2 font-medium">{dict.yaml.colYamlMode}</th>
                  <th className="px-3 py-2 font-medium">{dict.yaml.colLiveMode}</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-[#E2E8F0]">
                {visibleRules.map((r) => (
                  <tr key={r.ruleId} className={r.overridden ? "bg-[#EFF6FF]/50" : "bg-white"}>
                    <td className="px-3 py-1.5 font-mono font-medium text-[#0F172A]">{r.ruleId}</td>
                    <td className="px-3 py-1.5 font-mono text-[12px]">
                      <span
                        className={
                          r.engine === "mongodb"
                            ? "font-semibold text-[#0F766E]"
                            : "font-semibold text-[#1D4ED8]"
                        }
                      >
                        {r.engine === "mongodb" ? "MONGO" : "PG"}
                      </span>
                    </td>
                    <td className="px-3 py-1.5 text-[#475569]">{r.source}</td>
                    <td className="px-3 py-1.5 font-mono">
                      <span
                        className={
                          r.category === "GUARD" ? "font-semibold text-[#B91C1C]" : "text-[#B45309]"
                        }
                      >
                        {r.category}
                      </span>
                    </td>
                    <td className="px-3 py-1.5 font-mono text-[#64748B]">{r.configuredMode}</td>
                    <td className="px-3 py-1.5">
                      <select
                        aria-label={`Live mode for ${r.ruleId}`}
                        disabled={updating}
                        value={r.effectiveMode}
                        onChange={(e) =>
                          onUpdateControl({
                            ruleId: r.ruleId,
                            mode: e.target.value === r.configuredMode ? "DEFAULT" : e.target.value,
                          })
                        }
                        className="rounded border border-[#CBD5E1] bg-white px-2 py-1 font-mono text-[13px] text-[#0F172A] focus:border-[#1D4ED8] focus:outline-none"
                      >
                        {MODES.map((m) => (
                          <option key={m} value={m}>
                            {m}
                          </option>
                        ))}
                      </select>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </div>
  );
}

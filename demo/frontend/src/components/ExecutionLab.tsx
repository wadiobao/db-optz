"use client";

import { useState } from "react";
import { Play, ArrowRight, Database, FileCode2, ShieldAlert, CheckCircle2, AlertTriangle } from "lucide-react";
import type { AccessLayer, ScenarioExecutionResult, ScenarioMeta } from "./types";
import type { Dictionary } from "./i18n";

const LAYER_ORDER: AccessLayer[] = ["hibernate", "spring-jpa", "native-sql", "jdbc"];

interface ExecutionLabProps {
  dict: Dictionary;
  scenarios: ScenarioMeta[];
  activeLayer: AccessLayer;
  selectedScenarioId: string;
  result: ScenarioExecutionResult | null;
  running: boolean;
  onLayerChange: (layer: AccessLayer) => void;
  onSelectScenario: (id: string) => void;
  onRunScenario: (id: string) => void;
  onInspectTable: (tableName: string) => void;
  onInspectYaml: (yamlKeys: string[]) => void;
}

/**
 * Interactive execution lab showing how sql-optz intercepts real Hibernate, Spring Data JPA,
 * Native SQL, and raw JDBC queries through SmartDataSourceProxy.
 */
export function ExecutionLab({
  dict,
  scenarios,
  activeLayer,
  selectedScenarioId,
  result,
  running,
  onLayerChange,
  onSelectScenario,
  onRunScenario,
  onInspectTable,
  onInspectYaml,
}: ExecutionLabProps) {
  const [traceSubTab, setTraceSubTab] = useState<"findings" | "audit" | "rows">("findings");

  const layerScenarios = scenarios.filter((s) => s.layer === activeLayer);
  const selected =
    layerScenarios.find((s) => s.id === selectedScenarioId) ?? layerScenarios[0] ?? null;
  const activeResult = result && selected && result.scenario.id === selected.id ? result : null;
  const activeLayerMeta = dict.layers[activeLayer];

  const getScenarioTitle = (s: ScenarioMeta) => dict.scenarios[s.id]?.title ?? s.title;
  const getScenarioSummary = (s: ScenarioMeta) => dict.scenarios[s.id]?.summary ?? s.summary;

  return (
    <div className="space-y-6">
      {/* Connected 4-layer segmented selector */}
      <div className="flex flex-col justify-between gap-4 border-b border-[#E2E8F0] pb-5 md:flex-row md:items-end">
        <div>
          <h1 className="text-xl font-semibold tracking-[-0.02em] text-[#0F172A]">
            {dict.lab.heading}
          </h1>
          <p className="mt-1 text-sm text-[#475569]">
            {dict.lab.subheadingPrefix}
            <code className="font-mono text-[13px] text-[#0F172A]">SmartDataSourceProxy</code>
            {dict.lab.subheadingSuffix}
          </p>
        </div>

        <div
          role="tablist"
          aria-label="Data access layer"
          className="inline-flex max-w-full overflow-x-auto rounded-md border border-[#E2E8F0] bg-[#F8FAFC] p-0.5"
        >
          {LAYER_ORDER.map((layerId) => {
            const active = layerId === activeLayer;
            return (
              <button
                key={layerId}
                type="button"
                role="tab"
                aria-selected={active}
                onClick={() => onLayerChange(layerId)}
                className={`shrink-0 whitespace-nowrap rounded-[5px] px-3 py-1.5 text-[13px] font-medium transition-colors duration-150 ${
                  active
                    ? "bg-white text-[#1D4ED8] shadow-[0_1px_2px_rgba(15,23,42,0.08)]"
                    : "text-[#475569] hover:text-[#0F172A]"
                }`}
              >
                {dict.layers[layerId].label}
              </button>
            );
          })}
        </div>
      </div>

      {/* Main 2-column workbench separated by 1px hairline */}
      <div className="grid grid-cols-1 gap-8 lg:grid-cols-12">
        {/* Left rail: scenario selector + Java source + governing YAML & DB links */}
        <div className="min-w-0 space-y-6 lg:col-span-5 lg:border-r lg:border-[#E2E8F0] lg:pr-8">
          <div>
            <div className="mb-3 flex flex-wrap items-baseline justify-between gap-2">
              <h2 className="text-sm font-semibold text-[#0F172A]">
                {dict.lab.scenariosTitle(activeLayerMeta.label)}
              </h2>
              <span className="text-[13px] text-[#64748B]">{activeLayerMeta.detail}</span>
            </div>

            <div className="divide-y divide-[#E2E8F0] border-y border-[#E2E8F0]">
              {layerScenarios.map((item) => {
                const isSelected = selected?.id === item.id;
                const expectedTone =
                  item.expectedVerdict === "BLOCKED"
                    ? "text-[#B91C1C]"
                    : item.expectedVerdict === "WARN"
                      ? "text-[#B45309]"
                      : "text-[#047857]";
                return (
                  <button
                    key={item.id}
                    type="button"
                    onClick={() => onSelectScenario(item.id)}
                    className={`block w-full border-l-2 px-3.5 py-3 text-left transition-colors duration-150 ${
                      isSelected
                        ? "border-l-[#1D4ED8] bg-[#F8FAFC]"
                        : "border-l-transparent hover:bg-[#F8FAFC]/70"
                    }`}
                  >
                    <div className="flex items-baseline justify-between gap-3">
                      <span className="text-sm font-medium text-[#0F172A]">
                        {getScenarioTitle(item)}
                      </span>
                      <span className={`shrink-0 font-mono text-[13px] font-medium ${expectedTone}`}>
                        {item.expectedVerdict}
                      </span>
                    </div>
                    <p className="mt-1 text-[13px] leading-relaxed text-[#475569]">
                      {getScenarioSummary(item)}
                    </p>
                  </button>
                );
              })}
            </div>
          </div>

          {selected && (
            <>
              <div>
                <div className="mb-2 flex items-center justify-between">
                  <h3 className="text-sm font-semibold text-[#0F172A]">{dict.lab.executedJava}</h3>
                  <button
                    type="button"
                    disabled={running}
                    onClick={() => onRunScenario(selected.id)}
                    className="inline-flex items-center gap-1.5 rounded-md bg-[#1D4ED8] px-3.5 py-1.5 text-[13px] font-medium text-white transition-colors duration-150 hover:bg-[#1E40AF] focus:outline-none focus-visible:ring-2 focus-visible:ring-[#1D4ED8] focus-visible:ring-offset-2 disabled:opacity-60"
                  >
                    <Play className="h-3.5 w-3.5" aria-hidden="true" />
                    {running ? dict.lab.executing : dict.lab.runScenario}
                  </button>
                </div>
                <pre className="overflow-x-auto rounded-md border border-[#E2E8F0] bg-[#F8FAFC] p-3.5 font-mono text-[13px] leading-relaxed text-[#0F172A]">
                  {selected.javaCode}
                </pre>
              </div>

              {/* Direct traceability to application.yml and PostgreSQL schema */}
              <div className="grid grid-cols-1 gap-4 border-t border-[#E2E8F0] pt-5 sm:grid-cols-2">
                <div>
                  <div className="mb-2 flex items-center justify-between">
                    <span className="text-[13px] font-semibold text-[#0F172A]">
                      {dict.lab.activeYaml}
                    </span>
                    <button
                      type="button"
                      onClick={() => onInspectYaml(selected.yamlKeys)}
                      className="inline-flex items-center gap-1 text-[13px] font-medium text-[#1D4ED8] hover:underline"
                    >
                      <FileCode2 className="h-3.5 w-3.5" aria-hidden="true" />
                      {dict.lab.openYaml}
                    </button>
                  </div>
                  <ul className="space-y-1 font-mono text-[13px] text-[#475569]">
                    {selected.yamlKeys.map((k) => (
                      <li key={k} className="break-all">
                        {k}
                      </li>
                    ))}
                  </ul>
                </div>

                <div>
                  <div className="mb-2 flex items-center justify-between">
                    <span className="text-[13px] font-semibold text-[#0F172A]">
                      {dict.lab.pgSchema}
                    </span>
                    {selected.dbTables[0] && (
                      <button
                        type="button"
                        onClick={() => onInspectTable(selected.dbTables[0])}
                        className="inline-flex items-center gap-1 text-[13px] font-medium text-[#1D4ED8] hover:underline"
                      >
                        <Database className="h-3.5 w-3.5" aria-hidden="true" />
                        {dict.lab.inspectDb}
                      </button>
                    )}
                  </div>
                  <ul className="space-y-1 font-mono text-[13px] text-[#475569]">
                    {selected.dbArtifacts.map((a) => (
                      <li key={a} className="break-all">
                        {a}
                      </li>
                    ))}
                  </ul>
                </div>
              </div>
            </>
          )}
        </div>

        {/* Right stage: Interception Pipeline + Captured SQL + Findings / SIEM JSON */}
        <div className="min-w-0 space-y-6 lg:col-span-7">
          {!activeResult ? (
            <div className="flex min-h-[420px] flex-col items-start justify-center border border-dashed border-[#CBD5E1] bg-[#F8FAFC]/60 p-8">
              <h2 className="text-base font-semibold text-[#0F172A]">{dict.lab.readyHeading}</h2>
              <p className="mt-1.5 max-w-[58ch] text-sm leading-relaxed text-[#475569]">
                {dict.lab.readyBodyPrefix}
                <strong>{dict.lab.runScenario}</strong>
                {dict.lab.readyBodyMid}
                <span className="font-medium text-[#0F172A]">
                  {selected ? getScenarioTitle(selected) : ""}
                </span>
                {dict.lab.readyBodyEnd}
              </p>
            </div>
          ) : (
            <>
              {/* Execution pipeline trace bar */}
              <div className="border-b border-[#E2E8F0] pb-5">
                <div className="mb-4 flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2">
                    {activeResult.status === "BLOCKED" ? (
                      <ShieldAlert className="h-5 w-5 text-[#B91C1C]" aria-hidden="true" />
                    ) : activeResult.status === "ALLOWED_WITH_FINDINGS" ? (
                      <AlertTriangle className="h-5 w-5 text-[#B45309]" aria-hidden="true" />
                    ) : (
                      <CheckCircle2 className="h-5 w-5 text-[#047857]" aria-hidden="true" />
                    )}
                    <h2 className="text-base font-semibold text-[#0F172A]">
                      {activeResult.status === "BLOCKED"
                        ? dict.lab.blockedBeforePg(
                            activeResult.sqlState ?? "SO001",
                            activeResult.blockingRule ?? "GUARD"
                          )
                        : activeResult.status === "ALLOWED_WITH_FINDINGS"
                          ? dict.lab.allowedWithFindings(activeResult.findings.length)
                          : dict.lab.allowedCleanly}
                    </h2>
                  </div>
                  <div className="tabular-nums text-[13px] text-[#475569]">
                    {dict.lab.sqlIntercepted(activeResult.queryCount)} · {activeResult.totalMs} ms
                    {activeResult.runtimeState.dryRun ? ` · ${dict.lab.dryRunActive}` : ""}
                    {!activeResult.runtimeState.enabled ? ` · ${dict.lab.killSwitchOff}` : ""}
                  </div>
                </div>

                {/* 4-stage pipeline strip */}
                <div className="grid grid-cols-2 gap-2 sm:grid-cols-4">
                  <PipelineStage
                    label={activeLayerMeta.label}
                    detail={dict.lab.stageEmit}
                    state="passed"
                  />
                  <PipelineStage
                    label="SmartDataSourceProxy"
                    detail={dict.lab.stageCapture}
                    state="passed"
                  />
                  <PipelineStage
                    label="RuleEngine & Packs"
                    detail={
                      activeResult.status === "BLOCKED"
                        ? activeResult.blockingRule ?? "BLOCKED"
                        : activeResult.findings.length > 0
                          ? dict.lab.stageAdvisory(activeResult.findings.length)
                          : dict.lab.stagePassedAll
                    }
                    state={
                      activeResult.status === "BLOCKED"
                        ? "blocked"
                        : activeResult.findings.length > 0
                          ? "warn"
                          : "passed"
                    }
                  />
                  <PipelineStage
                    label="PostgreSQL 16"
                    detail={
                      activeResult.status === "BLOCKED"
                        ? dict.lab.stageNeverReached
                        : dict.lab.stageRowsReturned(activeResult.rowCount ?? 0)
                    }
                    state={activeResult.status === "BLOCKED" ? "skipped" : "passed"}
                  />
                </div>

                {(activeResult.error || activeResult.note) && (
                  <p
                    className={`mt-3 text-sm ${
                      activeResult.status === "BLOCKED" ? "text-[#B91C1C]" : "text-[#475569]"
                    }`}
                  >
                    {activeResult.error ?? activeResult.note}
                  </p>
                )}
              </div>

              {/* Captured SQL Statements actually emitted by Hibernate/JPA/Native/JDBC */}
              <div>
                <div className="mb-2.5 flex flex-wrap items-baseline justify-between gap-2">
                  <h3 className="text-sm font-semibold text-[#0F172A]">
                    {dict.lab.actualSqlTitle(activeResult.capturedQueries.length)}
                  </h3>
                  <span className="text-[13px] text-[#64748B]">{dict.lab.paramTypesOnly}</span>
                </div>

                <div className="max-h-72 overflow-y-auto divide-y divide-[#E2E8F0] border border-[#E2E8F0]">
                  {activeResult.capturedQueries.map((q) => {
                    const paramEntries = Object.entries(q.paramTypes);
                    return (
                      <div key={q.index} className="bg-white px-3.5 py-3">
                        <div className="mb-1.5 flex flex-wrap items-center justify-between gap-2 text-[13px]">
                          <span className="tabular-nums font-medium text-[#0F172A]">
                            #{q.index} · <span className="font-mono text-[#475569]">{q.jdbcCall}</span>
                          </span>
                          <div className="flex items-center gap-3 tabular-nums">
                            <span className="text-[#64748B]">{q.durationMs} ms</span>
                            <span
                              className={`font-mono font-semibold ${
                                q.verdict === "BLOCKED"
                                  ? "text-[#B91C1C]"
                                  : q.verdict === "DB_ERROR"
                                    ? "text-[#B45309]"
                                    : "text-[#047857]"
                              }`}
                            >
                              {q.verdict === "BLOCKED" ? `BLOCKED (${q.sqlState})` : q.verdict}
                            </span>
                          </div>
                        </div>
                        <pre className="overflow-x-auto bg-[#F8FAFC] px-2.5 py-2 font-mono text-[13px] text-[#0F172A]">
                          {q.sql}
                        </pre>
                        {paramEntries.length > 0 && (
                          <div className="mt-1.5 font-mono text-[13px] text-[#475569]">
                            {dict.lab.paramsLabel}{" "}
                            {paramEntries.map(([idx, type]) => `?${idx}=${type}`).join(", ")}
                          </div>
                        )}
                      </div>
                    );
                  })}
                </div>
              </div>

              {/* Findings / SIEM JSON / Returned rows */}
              <div>
                <div className="mb-3 flex flex-wrap items-center gap-5 border-b border-[#E2E8F0]" role="tablist">
                  <SubTabButton
                    active={traceSubTab === "findings"}
                    onClick={() => setTraceSubTab("findings")}
                    label={dict.lab.tabFindings(activeResult.findings.length)}
                  />
                  <SubTabButton
                    active={traceSubTab === "audit"}
                    onClick={() => setTraceSubTab("audit")}
                    label={dict.lab.tabAudit(activeResult.auditLogs.length)}
                  />
                  <SubTabButton
                    active={traceSubTab === "rows"}
                    onClick={() => setTraceSubTab("rows")}
                    label={dict.lab.tabRows(activeResult.rowsPreview?.length ?? 0)}
                  />
                </div>

                {traceSubTab === "findings" && (
                  activeResult.findings.length === 0 ? (
                    <p className="py-4 text-sm text-[#64748B]">{dict.lab.noFindings}</p>
                  ) : (
                    <div className="divide-y divide-[#E2E8F0] border border-[#E2E8F0]">
                      {activeResult.findings.map((f, idx) => (
                        <div key={`${f.ruleId}-${idx}`} className="px-3.5 py-3 text-sm">
                          <div className="flex flex-wrap items-center justify-between gap-2">
                            <div className="flex items-center gap-2.5 font-mono text-[13px]">
                              <span
                                className={`font-semibold ${
                                  f.severity === "ERROR"
                                    ? "text-[#B91C1C]"
                                    : f.severity === "WARN"
                                      ? "text-[#B45309]"
                                      : "text-[#1D4ED8]"
                                }`}
                              >
                                {f.severity}
                              </span>
                              <span className="font-semibold text-[#0F172A]">{f.ruleId}</span>
                              <span className="text-[#64748B]">({f.mode})</span>
                            </div>
                            <span className="font-mono text-[13px] text-[#64748B]">
                              sha256:{f.statementId}
                            </span>
                          </div>
                          <p className="mt-1 text-sm text-[#0F172A]">{f.message}</p>
                          {f.suggestion && (
                            <p className="mt-1 flex items-center gap-1.5 text-[13px] text-[#475569]">
                              <ArrowRight className="h-3.5 w-3.5 shrink-0 text-[#1D4ED8]" aria-hidden="true" />
                              {f.suggestion}
                            </p>
                          )}
                        </div>
                      ))}
                    </div>
                  )
                )}

                {traceSubTab === "audit" && (
                  activeResult.auditLogs.length === 0 ? (
                    <p className="py-4 text-sm text-[#64748B]">{dict.lab.noAudit}</p>
                  ) : (
                    <div className="space-y-2">
                      {activeResult.auditLogs.map((line, i) => (
                        <pre
                          key={i}
                          className="overflow-x-auto border border-[#E2E8F0] bg-[#F8FAFC] p-3 font-mono text-[13px] text-[#0F172A]"
                        >
                          {line}
                        </pre>
                      ))}
                    </div>
                  )
                )}

                {traceSubTab === "rows" && (
                  !activeResult.rowsPreview || activeResult.rowsPreview.length === 0 ? (
                    <p className="py-4 text-sm text-[#64748B]">
                      {activeResult.status === "BLOCKED"
                        ? dict.lab.blockedNoRows
                        : dict.lab.noPreviewRows}
                    </p>
                  ) : (
                    <pre className="overflow-x-auto border border-[#E2E8F0] bg-[#F8FAFC] p-3.5 font-mono text-[13px] text-[#0F172A]">
                      {JSON.stringify(activeResult.rowsPreview, null, 2)}
                    </pre>
                  )
                )}
              </div>
            </>
          )}
        </div>
      </div>
    </div>
  );
}

function PipelineStage({
  label,
  detail,
  state,
}: {
  label: string;
  detail: string;
  state: "passed" | "warn" | "blocked" | "skipped";
}) {
  const topBorder =
    state === "blocked"
      ? "border-t-[#B91C1C] bg-[#FEF2F2]/60"
      : state === "warn"
        ? "border-t-[#B45309] bg-[#FFFBEB]/70"
        : state === "skipped"
          ? "border-t-[#CBD5E1] bg-[#F8FAFC] opacity-70"
          : "border-t-[#047857] bg-[#F8FAFC]";
  return (
    <div className={`border border-[#E2E8F0] border-t-2 px-3 py-2.5 ${topBorder}`}>
      <div className="text-[13px] font-semibold text-[#0F172A]">{label}</div>
      <div className="mt-0.5 truncate text-[13px] text-[#475569]" title={detail}>
        {detail}
      </div>
    </div>
  );
}

function SubTabButton({
  active,
  onClick,
  label,
}: {
  active: boolean;
  onClick: () => void;
  label: string;
}) {
  return (
    <button
      type="button"
      role="tab"
      aria-selected={active}
      onClick={onClick}
      className={`border-b-2 pb-2 text-[13px] font-medium transition-colors duration-150 ${
        active
          ? "border-[#1D4ED8] text-[#1D4ED8]"
          : "border-transparent text-[#64748B] hover:text-[#0F172A]"
      }`}
    >
      {label}
    </button>
  );
}

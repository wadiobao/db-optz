"use client";

import { useState } from "react";
import {
  Play,
  ArrowRight,
  Database,
  FileCode2,
  ShieldAlert,
  ShieldCheck,
  CheckCircle2,
  AlertTriangle,
  SlidersHorizontal,
  Sparkles,
} from "lucide-react";
import type {
  AccessLayer,
  ConfigPayload,
  DbEngine,
  ScenarioExecutionResult,
  ScenarioMeta,
  TenantContextChoice,
} from "./types";
import type { Dictionary, IntentFilter } from "./i18n";

const LAYER_ORDER: AccessLayer[] = ["hibernate", "spring-jpa", "native-sql", "jdbc", "mongodb"];
const TENANT_OPTIONS: TenantContextChoice[] = ["1", "2", "off"];
const RULE_MODES = ["ENFORCE", "SUGGEST", "OBSERVE", "OFF"] as const;

interface ExecutionLabProps {
  dict: Dictionary;
  scenarios: ScenarioMeta[];
  config: ConfigPayload | null;
  activeLayer: AccessLayer;
  selectedScenarioId: string;
  activeTenant: TenantContextChoice;
  result: ScenarioExecutionResult | null;
  running: boolean;
  updatingConfig: boolean;
  onLayerChange: (layer: AccessLayer) => void;
  onSelectScenario: (id: string) => void;
  onTenantChange: (tenant: TenantContextChoice) => void;
  onRunScenario: (id: string, tenantOverride?: TenantContextChoice) => void;
  onQuickTour: (layer: AccessLayer, scenarioId: string, tenant: TenantContextChoice) => void;
  onUpdateControl: (patch: Record<string, unknown>) => Promise<void>;
  onInspectDb: (target: string, engine: DbEngine) => void;
  onInspectYaml: (yamlKeys: string[]) => void;
}

function matchesIntent(s: ScenarioMeta, intent: IntentFilter): boolean {
  if (intent === "security") {
    return (
      s.primaryRule.includes("GUARD_") &&
      !s.primaryRule.includes("AI_SANDBOX") &&
      !s.primaryRule.includes("COMPLEXITY")
    );
  }
  if (intent === "performance") {
    return s.primaryRule.includes("LINT_");
  }
  if (intent === "nosql-ai") {
    return (
      s.engine === "mongodb" ||
      s.primaryRule.includes("AI_SANDBOX") ||
      s.primaryRule.includes("COMPLEXITY")
    );
  }
  return true;
}

/**
 * Interactive polyglot execution lab showing how db-optz intercepts real PostgreSQL (Hibernate,
 * Spring Data JPA, Native SQL, Raw JDBC) and MongoDB 7/8 operations with 1-click quick tours,
 * intent-based filtering, inline rule controls, Before/After impact comparison, and live Anti-IDOR.
 */
export function ExecutionLab({
  dict,
  scenarios,
  config,
  activeLayer,
  selectedScenarioId,
  activeTenant,
  result,
  running,
  updatingConfig,
  onLayerChange,
  onSelectScenario,
  onTenantChange,
  onRunScenario,
  onQuickTour,
  onUpdateControl,
  onInspectDb,
  onInspectYaml,
}: ExecutionLabProps) {
  const [traceSubTab, setTraceSubTab] = useState<"findings" | "audit" | "rows">("findings");
  const [intentFilter, setIntentFilter] = useState<IntentFilter>("layer");

  const visibleScenarios =
    intentFilter === "layer"
      ? scenarios.filter((s) => s.layer === activeLayer)
      : scenarios.filter((s) => matchesIntent(s, intentFilter));

  const selected =
    visibleScenarios.find((s) => s.id === selectedScenarioId) ?? visibleScenarios[0] ?? null;
  const activeResult = result && selected && result.scenario.id === selected.id ? result : null;
  const effectiveLayer: AccessLayer = selected?.layer ?? activeLayer;
  const activeLayerMeta = dict.layers[effectiveLayer];
  const isMongoSelected = selected?.engine === "mongodb";

  const getScenarioTitle = (s: ScenarioMeta) => dict.scenarios[s.id]?.title ?? s.title;
  const getScenarioSummary = (s: ScenarioMeta) => dict.scenarios[s.id]?.summary ?? s.summary;
  const getWithoutOptz = (s: ScenarioMeta) => dict.scenarios[s.id]?.withoutOptz ?? "";

  const primaryRuleStatus = selected
    ? config?.rules.find((r) => r.ruleId === selected.primaryRule) ?? null
    : null;

  const handleInlineModeChange = async (nextMode: string) => {
    if (!selected || !primaryRuleStatus) return;
    await onUpdateControl({
      ruleId: selected.primaryRule,
      mode: nextMode === primaryRuleStatus.configuredMode ? "DEFAULT" : nextMode,
    });
  };

  return (
    <div className="space-y-4">
      {/* Compact single-row toolbar: 1-click quick tours + 5-layer selector */}
      <div className="space-y-2.5 border-b border-[#E2E8F0] pb-3.5">
        <div className="flex flex-col justify-between gap-2.5 xl:flex-row xl:items-center">
          <div className="flex flex-wrap items-center gap-2 text-[12px]">
            <Sparkles className="h-3.5 w-3.5 shrink-0 text-[#1D4ED8]" aria-hidden="true" />
            <span className="font-semibold text-[#0F172A]">{dict.intro.tryLabel}</span>
            <button
              type="button"
              disabled={running}
              onClick={() => {
                setIntentFilter("layer");
                onQuickTour("jdbc", "jdbc-anti-idor", "1");
              }}
              className="rounded border border-[#C7D2FE] bg-[#EEF2FF]/60 px-2.5 py-1 font-medium text-[#3730A3] transition-colors hover:bg-[#EEF2FF] disabled:opacity-60"
            >
              {dict.intro.tourIdor}
            </button>
            <button
              type="button"
              disabled={running}
              onClick={() => {
                setIntentFilter("layer");
                onQuickTour("hibernate", "hibernate-n-plus-one", "1");
              }}
              className="rounded border border-[#FDE68A] bg-[#FFFBEB]/60 px-2.5 py-1 font-medium text-[#92400E] transition-colors hover:bg-[#FFFBEB] disabled:opacity-60"
            >
              {dict.intro.tourNPlusOne}
            </button>
            <button
              type="button"
              disabled={running}
              onClick={() => {
                setIntentFilter("layer");
                onQuickTour("mongodb", "mongo-anti-idor", "1");
              }}
              className="rounded border border-[#99F6E4] bg-[#F0FDFA]/70 px-2.5 py-1 font-medium text-[#0F766E] transition-colors hover:bg-[#F0FDFA] disabled:opacity-60"
            >
              {dict.intro.tourMongo}
            </button>
          </div>

          <div
            role="tablist"
            aria-label="Data access layer"
            className="inline-flex max-w-full shrink-0 overflow-x-auto rounded-md border border-[#E2E8F0] bg-[#F8FAFC] p-0.5"
          >
            {LAYER_ORDER.map((layerId) => {
              const active = intentFilter === "layer" && layerId === activeLayer;
              const isNoSql = layerId === "mongodb";
              return (
                <button
                  key={layerId}
                  type="button"
                  role="tab"
                  aria-selected={active}
                  onClick={() => {
                    setIntentFilter("layer");
                    onLayerChange(layerId);
                  }}
                  className={`shrink-0 whitespace-nowrap rounded-[5px] px-3 py-1 text-[13px] font-medium transition-colors duration-150 ${
                    active
                      ? isNoSql
                        ? "bg-white text-[#0F766E] shadow-[0_1px_2px_rgba(15,23,42,0.08)]"
                        : "bg-white text-[#1D4ED8] shadow-[0_1px_2px_rgba(15,23,42,0.08)]"
                      : "text-[#475569] hover:text-[#0F172A]"
                  }`}
                >
                  {dict.layers[layerId].label}
                </button>
              );
            })}
          </div>
        </div>

        {/* Intent filter pills + Live OptzTenantContext switcher */}
        <div className="flex flex-col justify-between gap-2 lg:flex-row lg:items-center">
          <div className="flex flex-wrap items-center gap-1.5 text-[12px]">
            {(
              [
                { id: "layer", label: dict.intents.byLayer },
                { id: "security", label: dict.intents.security },
                { id: "performance", label: dict.intents.performance },
                { id: "nosql-ai", label: dict.intents.nosqlAi },
              ] as { id: IntentFilter; label: string }[]
            ).map((pill) => {
              const active = intentFilter === pill.id;
              return (
                <button
                  key={pill.id}
                  type="button"
                  onClick={() => {
                    setIntentFilter(pill.id);
                    const nextList =
                      pill.id === "layer"
                        ? scenarios.filter((s) => s.layer === activeLayer)
                        : scenarios.filter((s) => matchesIntent(s, pill.id));
                    if (nextList[0]) {
                      onSelectScenario(nextList[0].id);
                    }
                  }}
                  className={`rounded-full border px-2.5 py-0.5 font-medium transition-colors ${
                    active
                      ? "border-[#0F172A] bg-[#0F172A] text-white"
                      : "border-[#E2E8F0] bg-white text-[#475569] hover:border-[#CBD5E1] hover:text-[#0F172A]"
                  }`}
                >
                  {pill.label}
                </button>
              );
            })}
          </div>

          <div className="flex flex-wrap items-center gap-2 rounded-md border border-[#C7D2FE] bg-[#EEF2FF]/50 px-2.5 py-1 text-[12px]">
            <ShieldCheck className="h-3.5 w-3.5 shrink-0 text-[#4338CA]" aria-hidden="true" />
            <span className="shrink-0 whitespace-nowrap font-mono font-semibold text-[#312E81]">
              TenantContext:
            </span>
            <div
              role="group"
              aria-label="Active OptzTenantContext"
              className="inline-flex shrink-0 rounded border border-[#C7D2FE] bg-white p-0.5"
            >
              {TENANT_OPTIONS.map((opt) => {
                const active = activeTenant === opt;
                return (
                  <button
                    key={opt}
                    type="button"
                    onClick={() => onTenantChange(opt)}
                    className={`rounded-[3px] px-2 py-0.5 font-medium transition-colors duration-150 ${
                      active
                        ? opt === "off"
                          ? "bg-[#F1F5F9] text-[#0F172A]"
                          : "bg-[#4338CA] text-white"
                        : "text-[#475569] hover:text-[#0F172A]"
                    }`}
                  >
                    {dict.tenantContext.options[opt]}
                  </button>
                );
              })}
            </div>
          </div>
        </div>
      </div>

      {/* Main 2-column workbench separated by 1px hairline */}
      <div className="grid grid-cols-1 gap-8 lg:grid-cols-12">
        {/* Left rail: scenario selector + Java source + governing YAML & DB links */}
        <div className="min-w-0 space-y-5 lg:col-span-5 lg:border-r lg:border-[#E2E8F0] lg:pr-8">
          <div>
            <div className="mb-2.5 flex flex-wrap items-baseline justify-between gap-2">
              <h2 className="text-sm font-semibold text-[#0F172A]">
                {intentFilter === "layer"
                  ? dict.lab.scenariosTitle(activeLayerMeta.label)
                  : `${visibleScenarios.length} kịch bản`}
              </h2>
              {selected && (
                <button
                  type="button"
                  disabled={running}
                  onClick={() => onRunScenario(selected.id)}
                  className={`inline-flex items-center gap-1.5 rounded-md px-3 py-1 text-[12px] font-medium text-white transition-colors duration-150 disabled:opacity-60 ${
                    selected.engine === "mongodb"
                      ? "bg-[#0F766E] hover:bg-[#115E59]"
                      : "bg-[#1D4ED8] hover:bg-[#1E40AF]"
                  }`}
                >
                  <Play className="h-3 w-3" aria-hidden="true" />
                  {running ? dict.lab.executing : dict.lab.runScenario}
                </button>
              )}
            </div>

            <div className="max-h-[280px] divide-y divide-[#E2E8F0] overflow-y-auto border-y border-[#E2E8F0]">
              {visibleScenarios.map((item) => {
                const isSelected = selected?.id === item.id;
                const expectedTone =
                  item.expectedVerdict === "BLOCKED"
                    ? "text-[#B91C1C]"
                    : item.expectedVerdict === "WARN"
                      ? "text-[#B45309]"
                      : "text-[#047857]";
                const activeBorder =
                  item.engine === "mongodb" ? "border-l-[#0F766E]" : "border-l-[#1D4ED8]";
                return (
                  <button
                    key={item.id}
                    type="button"
                    onClick={() => onSelectScenario(item.id)}
                    className={`block w-full border-l-2 px-3 py-2 text-left transition-colors duration-150 ${
                      isSelected
                        ? `${activeBorder} bg-[#F8FAFC]`
                        : "border-l-transparent hover:bg-[#F8FAFC]/70"
                    }`}
                  >
                    <div className="flex items-baseline justify-between gap-2">
                      <span className="text-[13px] font-medium text-[#0F172A]">
                        {getScenarioTitle(item)}
                      </span>
                      <span className={`shrink-0 font-mono text-[11.5px] font-semibold ${expectedTone}`}>
                        {item.expectedVerdict}
                      </span>
                    </div>
                    <div className="mt-0.5 flex flex-wrap items-center gap-2 font-mono text-[11px] text-[#64748B]">
                      <span>{item.primaryRule}</span>
                      {intentFilter !== "layer" && (
                        <span
                          className={
                            item.engine === "mongodb" ? "font-semibold text-[#0F766E]" : "font-semibold text-[#1D4ED8]"
                          }
                        >
                          · {dict.layers[item.layer].label}
                        </span>
                      )}
                      {item.usesTenantContext && (
                        <span className="font-semibold text-[#4338CA]">· Anti-IDOR</span>
                      )}
                    </div>
                  </button>
                );
              })}
            </div>
          </div>

          {selected && (
            <>
              <div>
                <div className="mb-1.5 flex items-center justify-between">
                  <h3 className="text-[13px] font-semibold text-[#0F172A]">{dict.lab.executedJava}</h3>
                  <span className="text-[12px] text-[#64748B]">{getScenarioSummary(selected)}</span>
                </div>
                <pre className="overflow-x-auto rounded-md border border-[#E2E8F0] bg-[#F8FAFC] p-3 font-mono text-[12px] leading-relaxed text-[#0F172A]">
                  {selected.javaCode}
                </pre>
              </div>

              {/* Direct traceability to application.yml and PostgreSQL / MongoDB schema */}
              <div className="grid grid-cols-1 gap-4 border-t border-[#E2E8F0] pt-4 sm:grid-cols-2">
                <div>
                  <div className="mb-1.5 flex items-center justify-between">
                    <span className="text-[12.5px] font-semibold text-[#0F172A]">
                      {dict.lab.activeYaml}
                    </span>
                    <button
                      type="button"
                      onClick={() => onInspectYaml(selected.yamlKeys)}
                      className="inline-flex items-center gap-1 text-[12.5px] font-medium text-[#1D4ED8] hover:underline"
                    >
                      <FileCode2 className="h-3.5 w-3.5" aria-hidden="true" />
                      {dict.lab.openYaml}
                    </button>
                  </div>
                  <ul className="space-y-1 font-mono text-[12px] text-[#475569]">
                    {selected.yamlKeys.map((k) => (
                      <li key={k} className="break-all">
                        {k}
                      </li>
                    ))}
                  </ul>
                </div>

                <div>
                  <div className="mb-1.5 flex items-center justify-between">
                    <span className="text-[12.5px] font-semibold text-[#0F172A]">
                      {selected.engine === "mongodb" ? dict.lab.mongoSchema : dict.lab.pgSchema}
                    </span>
                    {selected.dbTables[0] && (
                      <button
                        type="button"
                        onClick={() => onInspectDb(selected.dbTables[0], selected.engine)}
                        className={`inline-flex items-center gap-1 text-[12.5px] font-medium hover:underline ${
                          selected.engine === "mongodb" ? "text-[#0F766E]" : "text-[#1D4ED8]"
                        }`}
                      >
                        <Database className="h-3.5 w-3.5" aria-hidden="true" />
                        {selected.engine === "mongodb" ? dict.lab.inspectMongo : dict.lab.inspectDb}
                      </button>
                    )}
                  </div>
                  <ul className="space-y-1 font-mono text-[12px] text-[#475569]">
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

        {/* Right stage: Inline Control + Before/After Impact + Pipeline + Captured SQL/MQL */}
        <div className="min-w-0 space-y-5 lg:col-span-7">
          {/* P1: Inline Quick Runtime Control (zero tab switching!) */}
          {selected && config && (
            <div className="flex flex-wrap items-center justify-between gap-3 rounded-md border border-[#E2E8F0] bg-[#F8FAFC] px-3.5 py-2.5 text-[12.5px]">
              <div className="flex flex-wrap items-center gap-2.5">
                <SlidersHorizontal className="h-3.5 w-3.5 text-[#475569]" aria-hidden="true" />
                <span className="font-semibold text-[#0F172A]">
                  {dict.inlineControl.ruleModeLabel}
                </span>
                <code className="font-mono font-semibold text-[#1D4ED8]">
                  {selected.primaryRule}
                </code>
                {primaryRuleStatus && (
                  <select
                    aria-label={`Inline live mode for ${selected.primaryRule}`}
                    disabled={updatingConfig}
                    value={primaryRuleStatus.effectiveMode}
                    onChange={(e) => void handleInlineModeChange(e.target.value)}
                    className="rounded border border-[#CBD5E1] bg-white px-2 py-0.5 font-mono text-[12px] font-semibold text-[#0F172A] focus:border-[#1D4ED8] focus:outline-none"
                  >
                    {RULE_MODES.map((m) => (
                      <option key={m} value={m}>
                        {m}
                      </option>
                    ))}
                  </select>
                )}
              </div>

              <div className="flex flex-wrap items-center gap-3">
                <label className="inline-flex cursor-pointer items-center gap-1.5 font-medium text-[#0F172A]">
                  <input
                    type="checkbox"
                    checked={config.dryRun}
                    disabled={updatingConfig}
                    onChange={(e) => void onUpdateControl({ dryRun: e.target.checked })}
                    className="h-3.5 w-3.5 accent-[#1D4ED8]"
                  />
                  Dry-run
                </label>
                <label className="inline-flex cursor-pointer items-center gap-1.5 font-medium text-[#0F172A]">
                  <input
                    type="checkbox"
                    checked={config.enabled}
                    disabled={updatingConfig}
                    onChange={(e) => void onUpdateControl({ enabled: e.target.checked })}
                    className="h-3.5 w-3.5 accent-[#1D4ED8]"
                  />
                  Enabled
                </label>
                <button
                  type="button"
                  disabled={running}
                  onClick={() => onRunScenario(selected.id)}
                  className="inline-flex items-center gap-1 rounded border border-[#CBD5E1] bg-white px-2.5 py-0.5 font-medium text-[#0F172A] transition-colors hover:border-[#1D4ED8] hover:text-[#1D4ED8] disabled:opacity-60"
                >
                  <Play className="h-3 w-3" aria-hidden="true" />
                  {dict.inlineControl.rerunAfterChange}
                </button>
              </div>
            </div>
          )}

          {!activeResult ? (
            <div className="flex min-h-[340px] flex-col items-start justify-center border border-dashed border-[#CBD5E1] bg-[#F8FAFC]/60 p-8">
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
              {selected && (
                <button
                  type="button"
                  disabled={running}
                  onClick={() => onRunScenario(selected.id)}
                  className="mt-4 inline-flex items-center gap-1.5 rounded-md bg-[#1D4ED8] px-4 py-2 text-[13px] font-medium text-white hover:bg-[#1E40AF]"
                >
                  <Play className="h-3.5 w-3.5" aria-hidden="true" />
                  {running ? dict.lab.executing : dict.lab.runScenario}
                </button>
              )}
            </div>
          ) : (
            (() => {
              const isMongoResult =
                (activeResult.engine ?? activeResult.scenario.engine) === "mongodb";
              const dbLabel = isMongoResult ? "MongoDB 8" : "PostgreSQL 16";
              const withoutText = getWithoutOptz(activeResult.scenario);
              const withSummary =
                activeResult.status === "BLOCKED"
                  ? dict.inlineControl.withBlockedSummary(
                      activeResult.totalMs,
                      activeResult.blockingRule ?? "GUARD",
                      dbLabel
                    )
                  : activeResult.status === "ALLOWED_WITH_FINDINGS"
                    ? dict.inlineControl.withWarnSummary(
                        activeResult.totalMs,
                        activeResult.findings.length
                      )
                    : dict.inlineControl.withCleanSummary(
                        activeResult.totalMs,
                        activeResult.rowCount ?? 0,
                        isMongoResult
                      );

              return (
                <>
                  {/* Verdict + 1-click Anti-IDOR toggle CTA */}
                  <div className="border-b border-[#E2E8F0] pb-5">
                    <div className="mb-3 flex flex-wrap items-center justify-between gap-2">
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
                            ? dict.lab.blockedBeforeDb(
                                activeResult.sqlState ?? (isMongoResult ? "MONGO" : "SO001"),
                                activeResult.blockingRule ?? "GUARD",
                                dbLabel
                              )
                            : activeResult.status === "ALLOWED_WITH_FINDINGS"
                              ? dict.lab.allowedWithFindings(activeResult.findings.length)
                              : dict.lab.allowedCleanly}
                        </h2>
                      </div>
                      <div className="tabular-nums text-[13px] text-[#475569]">
                        {dict.lab.opsIntercepted(activeResult.queryCount, isMongoResult)} ·{" "}
                        {activeResult.totalMs} ms
                        {activeResult.activeTenant
                          ? ` · Tenant ${activeResult.activeTenant}`
                          : ""}
                        {activeResult.runtimeState.dryRun ? ` · ${dict.lab.dryRunActive}` : ""}
                        {!activeResult.runtimeState.enabled ? ` · ${dict.lab.killSwitchOff}` : ""}
                      </div>
                    </div>

                    {/* P1: 1-click Anti-IDOR Tenant Switch & Re-run button right where the user is looking */}
                    {activeResult.scenario.usesTenantContext && (
                      <div className="mb-3 flex flex-wrap items-center justify-between gap-2 rounded-md border border-[#C7D2FE] bg-[#EEF2FF]/70 px-3 py-2 text-[12.5px]">
                        <span className="text-[#312E81]">
                          {activeResult.status === "BLOCKED"
                            ? "OptzTenantContext = Tenant 1 ≠ đích truy vấn (Tenant 2)."
                            : "OptzTenantContext khớp Tenant 2 → dữ liệu hợp lệ được trả về."}
                        </span>
                        <button
                          type="button"
                          disabled={running}
                          onClick={() => {
                            const nextTenant: TenantContextChoice =
                              activeTenant === "2" ? "1" : "2";
                            onTenantChange(nextTenant);
                            onRunScenario(activeResult.scenario.id, nextTenant);
                          }}
                          className="shrink-0 rounded bg-[#4338CA] px-2.5 py-1 font-medium text-white transition-colors hover:bg-[#3730A3] disabled:opacity-60"
                        >
                          {activeTenant === "2"
                            ? dict.inlineControl.switchTenant1Cta
                            : dict.inlineControl.switchTenant2Cta}
                        </button>
                      </div>
                    )}

                    {/* P1: Before vs After Impact Comparison */}
                    {withoutText && (
                      <div className="mb-4 grid grid-cols-1 gap-2.5 sm:grid-cols-2">
                        <div className="rounded border border-[#FECACA] bg-[#FEF2F2]/50 px-3 py-2.5">
                          <div className="text-[11.5px] font-semibold uppercase tracking-wide text-[#B91C1C]">
                            {dict.inlineControl.withoutLabel}
                          </div>
                          <p className="mt-1 text-[12.5px] leading-relaxed text-[#7F1D1D]">
                            {withoutText}
                          </p>
                        </div>
                        <div className="rounded border border-[#A7F3D0] bg-[#ECFDF5]/60 px-3 py-2.5">
                          <div className="text-[11.5px] font-semibold uppercase tracking-wide text-[#047857]">
                            {dict.inlineControl.withLabel}
                          </div>
                          <p className="mt-1 text-[12.5px] leading-relaxed text-[#065F46]">
                            {withSummary}
                          </p>
                        </div>
                      </div>
                    )}

                    {/* 4-stage pipeline strip */}
                    <div className="grid grid-cols-2 gap-2 sm:grid-cols-4">
                      <PipelineStage
                        label={activeLayerMeta.label}
                        detail={isMongoResult ? dict.lab.stageEmitMongo : dict.lab.stageEmitJdbc}
                        state="passed"
                      />
                      <PipelineStage
                        label={isMongoResult ? "SmartMongoClientProxy" : "SmartDataSourceProxy"}
                        detail={
                          isMongoResult ? dict.lab.stageCaptureMongo : dict.lab.stageCaptureJdbc
                        }
                        state="passed"
                      />
                      <PipelineStage
                        label={isMongoResult ? "MongoRuleEngine" : "RuleEngine & Packs"}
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
                        label={dbLabel}
                        detail={
                          activeResult.status === "BLOCKED"
                            ? dict.lab.stageNeverReached
                            : dict.lab.stageRowsReturned(activeResult.rowCount ?? 0, isMongoResult)
                        }
                        state={activeResult.status === "BLOCKED" ? "skipped" : "passed"}
                      />
                    </div>

                    {activeResult.status === "BLOCKED" && activeResult.error && (
                      <p className="mt-2.5 font-mono text-[12px] text-[#B91C1C]">
                        {activeResult.error}
                      </p>
                    )}
                  </div>

                  {/* Captured SQL or MongoDB operations */}
                  <div>
                    <div className="mb-2 flex flex-wrap items-baseline justify-between gap-2">
                      <h3 className="text-sm font-semibold text-[#0F172A]">
                        {dict.lab.actualSqlTitle(
                          activeResult.capturedQueries.length,
                          isMongoResult
                        )}
                      </h3>
                      <span className="text-[12.5px] text-[#64748B]">
                        {isMongoResult ? dict.lab.bsonSafeMetadata : dict.lab.paramTypesOnly}
                      </span>
                    </div>

                    <div className="max-h-64 divide-y divide-[#E2E8F0] overflow-y-auto border border-[#E2E8F0]">
                      {activeResult.capturedQueries.map((q) => {
                        const paramEntries = Object.entries(q.paramTypes);
                        return (
                          <div key={q.index} className="bg-white px-3.5 py-2.5">
                            <div className="mb-1 flex flex-wrap items-center justify-between gap-2 text-[12.5px]">
                              <span className="tabular-nums font-medium text-[#0F172A]">
                                #{q.index} ·{" "}
                                <span className="font-mono text-[#475569]">{q.jdbcCall}</span>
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
                                  {q.verdict === "BLOCKED"
                                    ? `BLOCKED (${q.ruleId ?? q.sqlState})`
                                    : q.verdict}
                                </span>
                              </div>
                            </div>
                            <pre className="overflow-x-auto bg-[#F8FAFC] px-2.5 py-1.5 font-mono text-[12.5px] text-[#0F172A]">
                              {q.sql}
                            </pre>
                            {paramEntries.length > 0 && (
                              <div className="mt-1 font-mono text-[12px] text-[#475569]">
                                {isMongoResult ? dict.lab.metaLabel : dict.lab.paramsLabel}{" "}
                                {paramEntries
                                  .map(([k, v]) => (isMongoResult ? `${k}=${v}` : `?${k}=${v}`))
                                  .join(", ")}
                              </div>
                            )}
                          </div>
                        );
                      })}
                    </div>
                  </div>

                  {/* Findings / SIEM JSON / Returned rows */}
                  <div>
                    <div
                      className="mb-3 flex flex-wrap items-center gap-5 border-b border-[#E2E8F0]"
                      role="tablist"
                    >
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
                        label={dict.lab.tabRows(
                          activeResult.rowsPreview?.length ?? 0,
                          isMongoResult
                        )}
                      />
                    </div>

                    {traceSubTab === "findings" &&
                      (activeResult.findings.length === 0 ? (
                        <p className="py-4 text-sm text-[#64748B]">{dict.lab.noFindings}</p>
                      ) : (
                        <div className="divide-y divide-[#E2E8F0] border border-[#E2E8F0]">
                          {activeResult.findings.map((f, idx) => (
                            <div key={`${f.ruleId}-${idx}`} className="px-3.5 py-2.5 text-sm">
                              <div className="flex flex-wrap items-center justify-between gap-2">
                                <div className="flex items-center gap-2.5 font-mono text-[12.5px]">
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
                                <span className="font-mono text-[12px] text-[#64748B]">
                                  sha256:{f.statementId}
                                </span>
                              </div>
                              <p className="mt-1 text-[13.5px] text-[#0F172A]">{f.message}</p>
                              {f.suggestion && (
                                <p className="mt-1 flex items-center gap-1.5 text-[12.5px] text-[#475569]">
                                  <ArrowRight
                                    className="h-3.5 w-3.5 shrink-0 text-[#1D4ED8]"
                                    aria-hidden="true"
                                  />
                                  {f.suggestion}
                                </p>
                              )}
                            </div>
                          ))}
                        </div>
                      ))}

                    {traceSubTab === "audit" &&
                      (activeResult.auditLogs.length === 0 ? (
                        <p className="py-4 text-sm text-[#64748B]">{dict.lab.noAudit}</p>
                      ) : (
                        <div className="space-y-2">
                          {activeResult.auditLogs.map((line, i) => (
                            <pre
                              key={i}
                              className="overflow-x-auto border border-[#E2E8F0] bg-[#F8FAFC] p-3 font-mono text-[12.5px] text-[#0F172A]"
                            >
                              {line}
                            </pre>
                          ))}
                        </div>
                      ))}

                    {traceSubTab === "rows" &&
                      (!activeResult.rowsPreview || activeResult.rowsPreview.length === 0 ? (
                        <p className="py-4 text-sm text-[#64748B]">
                          {activeResult.status === "BLOCKED"
                            ? dict.lab.blockedNoRows
                            : dict.lab.noPreviewRows}
                        </p>
                      ) : (
                        <pre className="overflow-x-auto border border-[#E2E8F0] bg-[#F8FAFC] p-3.5 font-mono text-[12.5px] text-[#0F172A]">
                          {JSON.stringify(activeResult.rowsPreview, null, 2)}
                        </pre>
                      ))}
                  </div>
                </>
              );
            })()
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
    <div className={`border border-[#E2E8F0] border-t-2 px-3 py-2 ${topBorder}`}>
      <div className="text-[12.5px] font-semibold text-[#0F172A]">{label}</div>
      <div className="mt-0.5 truncate text-[12px] text-[#475569]" title={detail}>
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

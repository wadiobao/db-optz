"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { RefreshCw, AlertTriangle } from "lucide-react";
import { ExecutionLab } from "@/components/ExecutionLab";
import { SchemaExplorer } from "@/components/SchemaExplorer";
import { YamlRulesExplorer } from "@/components/YamlRulesExplorer";
import { SqlPlayground } from "@/components/SqlPlayground";
import { getDictionary, type Locale } from "@/components/i18n";
import type {
  AccessLayer,
  ConfigPayload,
  DbEngine,
  MetricsPayload,
  ScenarioExecutionResult,
  ScenarioMeta,
  SchemaPayload,
  TenantContextChoice,
} from "@/components/types";

type WorkbenchTab = "lab" | "schema" | "yaml" | "playground";

/**
 * Bilingual (VI / EN) polyglot architectural workbench demonstrating db-optz across PostgreSQL 16
 * (Hibernate, Spring Data JPA, Native SQL, Raw JDBC) and MongoDB 7 (NoSQL) with interactive
 * OptzTenantContext Anti-IDOR switching, live schema inspection, and unified RuntimeControl.
 */
export default function DemoWorkbenchPage() {
  const [locale, setLocale] = useState<Locale>("vi");
  const [activeTab, setActiveTab] = useState<WorkbenchTab>("lab");
  const [scenarios, setScenarios] = useState<ScenarioMeta[]>([]);
  const [activeLayer, setActiveLayer] = useState<AccessLayer>("hibernate");
  const [selectedScenarioId, setSelectedScenarioId] = useState<string>("hibernate-n-plus-one");
  const [activeTenant, setActiveTenant] = useState<TenantContextChoice>("1");
  const [lastResult, setLastResult] = useState<ScenarioExecutionResult | null>(null);
  const [running, setRunning] = useState<boolean>(false);

  const [schema, setSchema] = useState<SchemaPayload | null>(null);
  const [schemaEngine, setSchemaEngine] = useState<DbEngine>("postgresql");
  const [selectedTable, setSelectedTable] = useState<string>("customers");
  const [selectedCollection, setSelectedCollection] = useState<string>("customer_profiles");

  const [config, setConfig] = useState<ConfigPayload | null>(null);
  const [highlightedYamlKeys, setHighlightedYamlKeys] = useState<string[]>([]);
  const [updatingConfig, setUpdatingConfig] = useState<boolean>(false);

  const [metrics, setMetrics] = useState<MetricsPayload | null>(null);
  const [errorBanner, setErrorBanner] = useState<string | null>(null);
  const autoRanRef = useRef<boolean>(false);

  const dict = getDictionary(locale);

  useEffect(() => {
    try {
      const saved = window.localStorage.getItem("sqloptz-demo-locale");
      if (saved === "vi" || saved === "en") {
        setLocale(saved);
      }
    } catch {
      // ignore storage errors
    }
  }, []);

  const changeLocale = (next: Locale) => {
    setLocale(next);
    try {
      window.localStorage.setItem("sqloptz-demo-locale", next);
    } catch {
      // ignore storage errors
    }
  };

  const loadBootstrap = useCallback(async () => {
    try {
      const [sRes, schRes, cfgRes, mRes] = await Promise.all([
        fetch("/api/demo/scenarios", { cache: "no-store" }),
        fetch("/api/demo/schema", { cache: "no-store" }),
        fetch("/api/demo/config", { cache: "no-store" }),
        fetch("/api/demo/metrics", { cache: "no-store" }),
      ]);
      if (sRes.ok) {
        const data = (await sRes.json()) as { scenarios: ScenarioMeta[] };
        setScenarios(data.scenarios ?? []);
      }
      if (schRes.ok) {
        setSchema((await schRes.json()) as SchemaPayload);
      }
      if (cfgRes.ok) {
        setConfig((await cfgRes.json()) as ConfigPayload);
      }
      if (mRes.ok) {
        setMetrics((await mRes.json()) as MetricsPayload);
      }
      setErrorBanner(null);
    } catch {
      setErrorBanner(dict.metrics.backendError);
    }
  }, [dict.metrics.backendError]);

  const refreshMetrics = useCallback(async () => {
    try {
      const mRes = await fetch("/api/demo/metrics", { cache: "no-store" });
      if (mRes.ok) {
        setMetrics((await mRes.json()) as MetricsPayload);
      }
    } catch {
      // ignore transient background poll error
    }
  }, []);

  useEffect(() => {
    void loadBootstrap();
  }, [loadBootstrap]);

  const handleLayerChange = (layer: AccessLayer) => {
    setActiveLayer(layer);
    const first = scenarios.find((s) => s.layer === layer);
    if (first) {
      setSelectedScenarioId(first.id);
    }
  };

  const handleRunScenario = useCallback(
    async (id: string, tenantOverride?: TenantContextChoice) => {
      setRunning(true);
      try {
        const effectiveTenant = tenantOverride ?? activeTenant;
        const params = new URLSearchParams();
        params.set("activeTenant", effectiveTenant);
        const res = await fetch(`/api/demo/scenarios/${id}?${params.toString()}`, {
          method: "POST",
        });
        const data = (await res.json()) as ScenarioExecutionResult;
        setLastResult(data);
        setErrorBanner(null);
        await refreshMetrics();
        setTimeout(() => void refreshMetrics(), 700);
      } catch {
        setErrorBanner(dict.metrics.runFailed(id));
      } finally {
        setRunning(false);
      }
    },
    [activeTenant, dict.metrics, refreshMetrics]
  );

  // P0: Auto-run the default non-mutating scenario on first load so the right stage is immediately alive
  useEffect(() => {
    if (!autoRanRef.current && scenarios.length > 0) {
      autoRanRef.current = true;
      void handleRunScenario("hibernate-n-plus-one", "1");
    }
  }, [scenarios, handleRunScenario]);

  const handleQuickTour = (
    layer: AccessLayer,
    scenarioId: string,
    tenant: TenantContextChoice
  ) => {
    setActiveLayer(layer);
    setSelectedScenarioId(scenarioId);
    setActiveTenant(tenant);
    void handleRunScenario(scenarioId, tenant);
  };

  const handleUpdateControl = async (patch: Record<string, unknown>) => {
    setUpdatingConfig(true);
    try {
      const res = await fetch("/api/demo/config/control", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(patch),
      });
      if (res.ok) {
        setConfig((await res.json()) as ConfigPayload);
      }
    } finally {
      setUpdatingConfig(false);
    }
  };

  const cacheTotal = (metrics?.parserCacheHits ?? 0) + (metrics?.parserCacheMisses ?? 0);
  const hitRate =
    cacheTotal > 0 ? Math.round(((metrics?.parserCacheHits ?? 0) / cacheTotal) * 100) : 0;

  return (
    <div className="min-h-screen overflow-x-hidden bg-white text-[#0F172A]">
      {/* Single-line sticky architectural header */}
      <header className="sticky top-0 z-20 border-b border-[#E2E8F0] bg-white/95 backdrop-blur-sm">
        <div className="mx-auto flex max-w-7xl flex-wrap items-center justify-between gap-3 px-4 py-3 sm:px-5">
          <div className="flex max-w-full items-center gap-4 overflow-x-auto sm:gap-6">
            <span className="shrink-0 whitespace-nowrap font-mono text-lg font-bold tracking-[-0.03em] text-[#0F172A]">
              db-optz
            </span>

            <nav aria-label="Workbench sections" className="flex items-center gap-1">
              {(
                [
                  { id: "lab", label: dict.nav.lab },
                  { id: "schema", label: dict.nav.schema },
                  { id: "yaml", label: dict.nav.yaml },
                  { id: "playground", label: dict.nav.playground },
                ] as { id: WorkbenchTab; label: string }[]
              ).map((tab) => {
                const active = activeTab === tab.id;
                return (
                  <button
                    key={tab.id}
                    type="button"
                    onClick={() => setActiveTab(tab.id)}
                    className={`shrink-0 whitespace-nowrap rounded-md px-2.5 py-1.5 text-sm font-medium transition-colors duration-150 sm:px-3 ${
                      active
                        ? "bg-[#F8FAFC] text-[#1D4ED8]"
                        : "text-[#475569] hover:text-[#0F172A]"
                    }`}
                  >
                    {tab.label}
                  </button>
                );
              })}
            </nav>
          </div>

          {/* Compact tabular telemetry + VI/EN language switch */}
          <div className="flex items-center gap-4 text-[13px] tabular-nums text-[#475569]">
            <span>
              {dict.metrics.allowed}{" "}
              <strong className="font-semibold text-[#047857]">{metrics?.allowed ?? 0}</strong>
            </span>
            <span>
              {dict.metrics.blocked}{" "}
              <strong className="font-semibold text-[#B91C1C]">{metrics?.blocked ?? 0}</strong>
            </span>
            <span>
              {dict.metrics.seqScans}{" "}
              <strong className="font-semibold text-[#B45309]">{metrics?.explainSeqScans ?? 0}</strong>
            </span>
            <span className="hidden md:inline">
              {dict.metrics.cache}{" "}
              <strong className="font-semibold text-[#0F172A]">{hitRate}%</strong>
            </span>

            <div
              role="group"
              aria-label="Language"
              className="inline-flex rounded border border-[#E2E8F0] bg-[#F8FAFC] p-0.5 font-mono text-[12px]"
            >
              {(["vi", "en"] as Locale[]).map((code) => (
                <button
                  key={code}
                  type="button"
                  onClick={() => changeLocale(code)}
                  className={`rounded-[3px] px-2 py-0.5 font-semibold uppercase transition-colors duration-150 ${
                    locale === code
                      ? "bg-white text-[#1D4ED8] shadow-[0_1px_1px_rgba(15,23,42,0.08)]"
                      : "text-[#64748B] hover:text-[#0F172A]"
                  }`}
                >
                  {code}
                </button>
              ))}
            </div>

            <button
              type="button"
              onClick={() => void loadBootstrap()}
              aria-label={dict.metrics.refreshAria}
              className="rounded p-1 text-[#64748B] transition-colors duration-150 hover:bg-[#F8FAFC] hover:text-[#0F172A]"
            >
              <RefreshCw className="h-4 w-4" aria-hidden="true" />
            </button>
          </div>
        </div>
      </header>

      <main className="mx-auto max-w-7xl px-5 py-7">
        {errorBanner && (
          <div
            role="alert"
            className="mb-6 flex items-center gap-2.5 border border-[#FECACA] bg-[#FEF2F2] px-4 py-3 text-sm text-[#991B1B]"
          >
            <AlertTriangle className="h-4 w-4 shrink-0" aria-hidden="true" />
            {errorBanner}
          </div>
        )}

        {activeTab === "lab" && (
          <ExecutionLab
            dict={dict}
            scenarios={scenarios}
            config={config}
            activeLayer={activeLayer}
            selectedScenarioId={selectedScenarioId}
            activeTenant={activeTenant}
            result={lastResult}
            running={running}
            updatingConfig={updatingConfig}
            onLayerChange={handleLayerChange}
            onSelectScenario={setSelectedScenarioId}
            onTenantChange={setActiveTenant}
            onRunScenario={(id, tenantOverride) => void handleRunScenario(id, tenantOverride)}
            onQuickTour={handleQuickTour}
            onUpdateControl={handleUpdateControl}
            onInspectDb={(target, engine) => {
              setSchemaEngine(engine);
              if (engine === "mongodb") {
                setSelectedCollection(target);
              } else {
                setSelectedTable(target);
              }
              setActiveTab("schema");
            }}
            onInspectYaml={(yamlKeys) => {
              setHighlightedYamlKeys(yamlKeys);
              setActiveTab("yaml");
            }}
          />
        )}

        {activeTab === "schema" && (
          <SchemaExplorer
            dict={dict}
            schema={schema}
            engine={schemaEngine}
            selectedTable={selectedTable}
            selectedCollection={selectedCollection}
            onEngineChange={setSchemaEngine}
            onSelectTable={setSelectedTable}
            onSelectCollection={setSelectedCollection}
          />
        )}

        {activeTab === "yaml" && (
          <YamlRulesExplorer
            dict={dict}
            config={config}
            highlightedKeys={highlightedYamlKeys}
            updating={updatingConfig}
            onUpdateControl={(patch) => void handleUpdateControl(patch)}
          />
        )}

        {activeTab === "playground" && (
          <SqlPlayground
            dict={dict}
            activeTenant={activeTenant}
            onTenantChange={setActiveTenant}
          />
        )}
      </main>
    </div>
  );
}

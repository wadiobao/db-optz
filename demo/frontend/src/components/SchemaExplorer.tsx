"use client";

import type { DbEngine, SchemaPayload } from "./types";
import type { Dictionary } from "./i18n";

interface SchemaExplorerProps {
  dict: Dictionary;
  schema: SchemaPayload | null;
  engine: DbEngine;
  selectedTable: string;
  selectedCollection: string;
  onEngineChange: (engine: DbEngine) => void;
  onSelectTable: (name: string) => void;
  onSelectCollection: (name: string) => void;
}

/**
 * Polyglot live schema explorer inspecting PostgreSQL 16 (pg_catalog, B-Tree indexes, FKs,
 * @dboptz:* semantic tags) and MongoDB 7 (collections, ESR indexes, AI Sandbox denied fields,
 * and redacted sample documents).
 */
export function SchemaExplorer({
  dict,
  schema,
  engine,
  selectedTable,
  selectedCollection,
  onEngineChange,
  onSelectTable,
  onSelectCollection,
}: SchemaExplorerProps) {
  if (!schema) {
    return <p className="py-12 text-sm text-[#64748B]">{dict.schema.loading}</p>;
  }

  const mongo = schema.mongo;
  const mongoCollections = mongo?.collections ?? [];
  const activeTable = schema.tables.find((t) => t.name === selectedTable) ?? schema.tables[0] ?? null;
  const activeColl =
    mongoCollections.find((c) => c.name === selectedCollection) ?? mongoCollections[0] ?? null;

  return (
    <div className="space-y-6">
      <div className="flex flex-col justify-between gap-4 border-b border-[#E2E8F0] pb-5 md:flex-row md:items-end">
        <div>
          <h1 className="text-xl font-semibold tracking-[-0.02em] text-[#0F172A]">
            {dict.schema.heading}
          </h1>
          <p className="mt-1 text-sm text-[#475569]">
            {dict.schema.subheadingPrefix}
            <code className="font-mono text-[13px] text-[#0F172A]">pg_catalog</code>
            {dict.schema.subheadingAnd}
            <code className="font-mono text-[13px] text-[#0F172A]">MongoDatabase.listIndexes()</code>.
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-4">
          <div
            role="tablist"
            aria-label="Database engine"
            className="inline-flex rounded-md border border-[#E2E8F0] bg-[#F8FAFC] p-0.5"
          >
            <button
              type="button"
              role="tab"
              aria-selected={engine === "postgresql"}
              onClick={() => onEngineChange("postgresql")}
              className={`rounded-[5px] px-3 py-1.5 text-[13px] font-medium transition-colors duration-150 ${
                engine === "postgresql"
                  ? "bg-white text-[#1D4ED8] shadow-[0_1px_2px_rgba(15,23,42,0.08)]"
                  : "text-[#475569] hover:text-[#0F172A]"
              }`}
            >
              {dict.schema.enginePg(schema.tables.length)}
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={engine === "mongodb"}
              onClick={() => onEngineChange("mongodb")}
              className={`rounded-[5px] px-3 py-1.5 text-[13px] font-medium transition-colors duration-150 ${
                engine === "mongodb"
                  ? "bg-white text-[#0F766E] shadow-[0_1px_2px_rgba(15,23,42,0.08)]"
                  : "text-[#475569] hover:text-[#0F172A]"
              }`}
            >
              {dict.schema.engineMongo(mongoCollections.length)}
            </button>
          </div>

          {engine === "postgresql" && (
            <div className="font-mono text-[13px] text-[#475569]">
              search_path: <span className="font-semibold text-[#0F172A]">{schema.searchPath}</span>
            </div>
          )}
          {engine === "mongodb" && mongo && (
            <div className="font-mono text-[13px] text-[#475569]">
              database: <span className="font-semibold text-[#0F766E]">{mongo.database}</span>
            </div>
          )}
        </div>
      </div>

      {/* POSTGRESQL VIEW */}
      {engine === "postgresql" && (
        <div className="grid grid-cols-1 gap-8 lg:grid-cols-12">
          <div className="min-w-0 lg:col-span-3 lg:border-r lg:border-[#E2E8F0] lg:pr-6">
            <h2 className="mb-3 text-sm font-semibold text-[#0F172A]">
              {dict.schema.tablesTitle(schema.tables.length)}
            </h2>
            <div className="divide-y divide-[#E2E8F0] border-y border-[#E2E8F0]">
              {schema.tables.map((t) => {
                const isSelected = activeTable?.name === t.name;
                return (
                  <button
                    key={t.name}
                    type="button"
                    onClick={() => onSelectTable(t.name)}
                    className={`block w-full border-l-2 px-3 py-2.5 text-left transition-colors duration-150 ${
                      isSelected
                        ? "border-l-[#1D4ED8] bg-[#F8FAFC]"
                        : "border-l-transparent hover:bg-[#F8FAFC]/70"
                    }`}
                  >
                    <div className="flex items-baseline justify-between gap-2">
                      <span className="font-mono text-sm font-semibold text-[#0F172A]">{t.name}</span>
                      <span className="tabular-nums text-[13px] text-[#64748B]">
                        {t.estimatedRows.toLocaleString()} {dict.schema.rowsSuffix}
                      </span>
                    </div>
                    {t.semanticTags.length > 0 && (
                      <div className="mt-1 font-mono text-[13px] text-[#1D4ED8]">
                        {t.semanticTags.join(" ")}
                      </div>
                    )}
                  </button>
                );
              })}
            </div>
          </div>

          {activeTable && (
            <div className="min-w-0 space-y-7 lg:col-span-9">
              <div className="border-b border-[#E2E8F0] pb-4">
                <div className="flex flex-wrap items-baseline justify-between gap-2">
                  <h2 className="font-mono text-lg font-semibold text-[#0F172A]">
                    public.{activeTable.name}
                  </h2>
                  <span className="tabular-nums text-[13px] text-[#475569]">
                    {dict.schema.summaryCounts(
                      activeTable.columns.length,
                      activeTable.indexes.length,
                      activeTable.foreignKeys.length,
                      activeTable.estimatedRows.toLocaleString()
                    )}
                  </span>
                </div>
                {activeTable.comment && (
                  <p className="mt-1.5 text-sm text-[#475569]">
                    <span className="font-mono text-[13px] text-[#64748B]">COMMENT ON TABLE:</span>{" "}
                    {activeTable.comment}
                  </p>
                )}
              </div>

              <div>
                <h3 className="mb-2.5 text-sm font-semibold text-[#0F172A]">
                  {dict.schema.columnsTitle}
                </h3>
                <div className="overflow-x-auto border border-[#E2E8F0]">
                  <table className="w-full border-collapse text-left text-[13px]">
                    <thead className="border-b border-[#E2E8F0] bg-[#F8FAFC] text-[#475569]">
                      <tr>
                        <th className="px-3 py-2 font-medium">#</th>
                        <th className="px-3 py-2 font-medium">{dict.schema.colName}</th>
                        <th className="px-3 py-2 font-medium">{dict.schema.colType}</th>
                        <th className="px-3 py-2 font-medium">{dict.schema.colNullable}</th>
                        <th className="px-3 py-2 font-medium">{dict.schema.colKeyRef}</th>
                        <th className="px-3 py-2 font-medium">{dict.schema.colTagComment}</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-[#E2E8F0]">
                      {activeTable.columns.map((c) => (
                        <tr key={c.name} className="bg-white">
                          <td className="tabular-nums px-3 py-2 text-[#64748B]">{c.position}</td>
                          <td className="px-3 py-2 font-mono font-medium text-[#0F172A]">{c.name}</td>
                          <td className="px-3 py-2 font-mono text-[#475569]">{c.type}</td>
                          <td className="px-3 py-2 text-[#475569]">
                            {c.notNull ? "NOT NULL" : <span className="text-[#B45309]">NULLABLE</span>}
                          </td>
                          <td className="px-3 py-2 font-mono text-[#475569]">
                            {c.primaryKey ? "PRIMARY KEY" : c.foreignKey || "-"}
                          </td>
                          <td className="px-3 py-2 text-[#475569]">
                            {c.semanticTags.length > 0 && (
                              <span className="mr-2 font-mono font-semibold text-[#B91C1C]">
                                {c.semanticTags.join(" ")}
                              </span>
                            )}
                            <span>{c.comment || "-"}</span>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>

              <div className="grid grid-cols-1 gap-6 xl:grid-cols-2">
                <div>
                  <h3 className="mb-2.5 text-sm font-semibold text-[#0F172A]">
                    {dict.schema.indexesTitle(activeTable.indexes.length)}
                  </h3>
                  <div className="divide-y divide-[#E2E8F0] border border-[#E2E8F0]">
                    {activeTable.indexes.map((idx) => (
                      <div key={idx.name} className="px-3.5 py-2.5 text-[13px]">
                        <div className="flex items-baseline justify-between gap-2">
                          <span className="font-mono font-medium text-[#0F172A]">{idx.name}</span>
                          <span className="text-[#64748B]">
                            {idx.primary
                              ? dict.schema.idxPrimary
                              : idx.unique
                                ? dict.schema.idxUnique
                                : dict.schema.idxNonUnique}
                          </span>
                        </div>
                        <div className="mt-1 font-mono text-[#1D4ED8]">
                          ({idx.columns.join(", ")})
                        </div>
                      </div>
                    ))}
                  </div>
                </div>

                <div>
                  <h3 className="mb-2.5 text-sm font-semibold text-[#0F172A]">
                    {dict.schema.fksTitle(activeTable.foreignKeys.length)}
                  </h3>
                  {activeTable.foreignKeys.length === 0 ? (
                    <p className="border border-[#E2E8F0] bg-[#F8FAFC] px-3.5 py-3 text-[13px] text-[#64748B]">
                      {dict.schema.noFks}
                    </p>
                  ) : (
                    <div className="divide-y divide-[#E2E8F0] border border-[#E2E8F0]">
                      {activeTable.foreignKeys.map((fk) => (
                        <div key={fk.name} className="px-3.5 py-2.5 text-[13px]">
                          <div className="flex items-baseline justify-between gap-2">
                            <span className="font-mono font-medium text-[#0F172A]">
                              ({fk.columns.join(", ")}) -&gt; {fk.referencesTable}(
                              {fk.referencesColumns.join(", ")})
                            </span>
                            <span
                              className={`font-semibold ${
                                fk.indexed ? "text-[#047857]" : "text-[#B45309]"
                              }`}
                            >
                              {fk.indexed ? dict.schema.fkIndexed : dict.schema.fkUnindexed}
                            </span>
                          </div>
                          <div className="mt-1 font-mono text-[#64748B]">{fk.name}</div>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              </div>

              <div>
                <h3 className="mb-2.5 text-sm font-semibold text-[#0F172A]">
                  {dict.schema.sampleRowsTitle}
                </h3>
                <div className="overflow-x-auto border border-[#E2E8F0]">
                  <table className="w-full border-collapse text-left font-mono text-[13px]">
                    <thead className="border-b border-[#E2E8F0] bg-[#F8FAFC] font-sans text-[#475569]">
                      <tr>
                        {activeTable.columns.map((c) => (
                          <th key={c.name} className="px-3 py-2 font-medium">
                            {c.name}
                          </th>
                        ))}
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-[#E2E8F0]">
                      {activeTable.sampleRows.map((row, idx) => (
                        <tr key={idx} className="bg-white">
                          {activeTable.columns.map((c) => (
                            <td
                              key={c.name}
                              className="max-w-[200px] truncate px-3 py-2 text-[#0F172A]"
                            >
                              {row[c.name] === null ? (
                                <span className="text-[#B45309]">NULL</span>
                              ) : (
                                row[c.name]
                              )}
                            </td>
                          ))}
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            </div>
          )}
        </div>
      )}

      {/* MONGODB 7 VIEW */}
      {engine === "mongodb" && (
        !mongo || !mongo.available ? (
          <div className="border border-dashed border-[#CBD5E1] bg-[#F8FAFC] p-6 text-sm text-[#475569]">
            {dict.schema.mongoUnavailable}
          </div>
        ) : (
          <div className="grid grid-cols-1 gap-8 lg:grid-cols-12">
            <div className="min-w-0 lg:col-span-3 lg:border-r lg:border-[#E2E8F0] lg:pr-6">
              <h2 className="mb-3 text-sm font-semibold text-[#0F172A]">
                {dict.schema.collectionsTitle(mongoCollections.length)}
              </h2>
              <div className="divide-y divide-[#E2E8F0] border-y border-[#E2E8F0]">
                {mongoCollections.map((c) => {
                  const isSelected = activeColl?.name === c.name;
                  return (
                    <button
                      key={c.name}
                      type="button"
                      onClick={() => onSelectCollection(c.name)}
                      className={`block w-full border-l-2 px-3 py-2.5 text-left transition-colors duration-150 ${
                        isSelected
                          ? "border-l-[#0F766E] bg-[#F8FAFC]"
                          : "border-l-transparent hover:bg-[#F8FAFC]/70"
                      }`}
                    >
                      <div className="flex items-baseline justify-between gap-2">
                        <span className="font-mono text-sm font-semibold text-[#0F172A]">
                          {c.name}
                        </span>
                        <span className="tabular-nums text-[13px] text-[#64748B]">
                          {c.estimatedDocuments.toLocaleString()} {dict.schema.docsSuffix}
                        </span>
                      </div>
                      {c.governanceTags.length > 0 && (
                        <div className="mt-1 font-mono text-[12px] text-[#0F766E]">
                          {c.governanceTags.join(" ")}
                        </div>
                      )}
                    </button>
                  );
                })}
              </div>
            </div>

            {activeColl && (
              <div className="min-w-0 space-y-7 lg:col-span-9">
                <div className="border-b border-[#E2E8F0] pb-4">
                  <div className="flex flex-wrap items-baseline justify-between gap-2">
                    <h2 className="font-mono text-lg font-semibold text-[#0F172A]">
                      {mongo.database}.{activeColl.name}
                    </h2>
                    <span className="tabular-nums text-[13px] text-[#475569]">
                      {dict.schema.mongoSummaryCounts(
                        activeColl.fields.length,
                        activeColl.indexes.length,
                        activeColl.estimatedDocuments.toLocaleString()
                      )}
                    </span>
                  </div>
                  {activeColl.description && (
                    <p className="mt-1.5 text-sm text-[#475569]">{activeColl.description}</p>
                  )}
                </div>

                {/* Fields & AI Sandbox Denied Fields */}
                <div className="grid grid-cols-1 gap-6 xl:grid-cols-2">
                  <div>
                    <h3 className="mb-2.5 text-sm font-semibold text-[#0F172A]">
                      {dict.schema.mongoFieldsTitle}
                    </h3>
                    <div className="flex flex-wrap gap-1.5 border border-[#E2E8F0] bg-[#F8FAFC] p-3.5 font-mono text-[13px]">
                      {activeColl.fields.map((f) => {
                        const denied = activeColl.deniedAiFields.includes(f);
                        return (
                          <span
                            key={f}
                            className={`rounded border px-2 py-0.5 ${
                              denied
                                ? "border-[#FECACA] bg-[#FEF2F2] font-semibold text-[#B91C1C]"
                                : "border-[#E2E8F0] bg-white text-[#0F172A]"
                            }`}
                          >
                            {f}
                          </span>
                        );
                      })}
                    </div>
                  </div>

                  <div>
                    <h3 className="mb-2.5 text-sm font-semibold text-[#0F172A]">
                      {dict.schema.mongoDeniedAiTitle}
                    </h3>
                    {activeColl.deniedAiFields.length === 0 ? (
                      <p className="border border-[#E2E8F0] bg-[#F8FAFC] px-3.5 py-3 text-[13px] text-[#64748B]">
                        {dict.schema.mongoNoDeniedAi}
                      </p>
                    ) : (
                      <div className="divide-y divide-[#E2E8F0] border border-[#FECACA] bg-[#FEF2F2]/60 font-mono text-[13px]">
                        {activeColl.deniedAiFields.map((df) => (
                          <div key={df} className="px-3.5 py-2 font-semibold text-[#B91C1C]">
                            {df} — blocked by MONGO_GUARD_AI_SANDBOX
                          </div>
                        ))}
                      </div>
                    )}
                  </div>
                </div>

                {/* MongoDB / ESR Indexes */}
                <div>
                  <h3 className="mb-2.5 text-sm font-semibold text-[#0F172A]">
                    {dict.schema.mongoIndexesTitle(activeColl.indexes.length)}
                  </h3>
                  <div className="divide-y divide-[#E2E8F0] border border-[#E2E8F0]">
                    {activeColl.indexes.map((idx) => (
                      <div key={idx.name} className="px-3.5 py-2.5 text-[13px]">
                        <div className="flex items-baseline justify-between gap-2">
                          <span className="font-mono font-medium text-[#0F172A]">{idx.name}</span>
                          <span className="text-[#64748B]">
                            {idx.name === "_id_"
                              ? dict.schema.idxPrimary
                              : idx.unique
                                ? dict.schema.idxUnique
                                : dict.schema.idxNonUnique}
                          </span>
                        </div>
                        <div className="mt-1 font-mono text-[#0F766E]">
                          {"{ "}
                          {idx.keys.join(", ")}
                          {" }"}
                        </div>
                      </div>
                    ))}
                  </div>
                </div>

                {/* Live Redacted Sample Documents */}
                <div>
                  <h3 className="mb-2.5 text-sm font-semibold text-[#0F172A]">
                    {dict.schema.sampleDocsTitle}
                  </h3>
                  <pre className="max-h-80 overflow-auto border border-[#E2E8F0] bg-[#F8FAFC] p-3.5 font-mono text-[13px] leading-relaxed text-[#0F172A]">
                    {JSON.stringify(activeColl.sampleDocuments, null, 2)}
                  </pre>
                </div>
              </div>
            )}
          </div>
        )
      )}
    </div>
  );
}

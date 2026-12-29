"use client";

import type { SchemaPayload } from "./types";
import type { Dictionary } from "./i18n";

interface SchemaExplorerProps {
  dict: Dictionary;
  schema: SchemaPayload | null;
  selectedTable: string;
  onSelectTable: (name: string) => void;
}

/**
 * Live PostgreSQL pg_catalog schema inspector showing columns, types, nullability, indexes,
 * foreign keys (with index coverage check), @sqloptz:* semantic COMMENT tags, and live sample rows.
 */
export function SchemaExplorer({
  dict,
  schema,
  selectedTable,
  onSelectTable,
}: SchemaExplorerProps) {
  if (!schema) {
    return <p className="py-12 text-sm text-[#64748B]">{dict.schema.loading}</p>;
  }

  const active = schema.tables.find((t) => t.name === selectedTable) ?? schema.tables[0] ?? null;

  return (
    <div className="space-y-6">
      <div className="flex flex-col justify-between gap-2 border-b border-[#E2E8F0] pb-5 md:flex-row md:items-end">
        <div>
          <h1 className="text-xl font-semibold tracking-[-0.02em] text-[#0F172A]">
            {dict.schema.heading}
          </h1>
          <p className="mt-1 text-sm text-[#475569]">
            {dict.schema.subheadingPrefix}
            <code className="font-mono text-[13px] text-[#0F172A]">pg_class</code>,{" "}
            <code className="font-mono text-[13px] text-[#0F172A]">pg_attribute</code>,{" "}
            <code className="font-mono text-[13px] text-[#0F172A]">pg_index</code>,{" "}
            <code className="font-mono text-[13px] text-[#0F172A]">pg_constraint</code>
            {dict.schema.subheadingAnd}
            <code className="font-mono text-[13px] text-[#0F172A]">pg_description</code>.
          </p>
        </div>
        <div className="font-mono text-[13px] text-[#475569]">
          search_path: <span className="font-semibold text-[#0F172A]">{schema.searchPath}</span>
        </div>
      </div>

      <div className="grid grid-cols-1 gap-8 lg:grid-cols-12">
        {/* Left table list */}
        <div className="min-w-0 lg:col-span-3 lg:border-r lg:border-[#E2E8F0] lg:pr-6">
          <h2 className="mb-3 text-sm font-semibold text-[#0F172A]">
            {dict.schema.tablesTitle(schema.tables.length)}
          </h2>
          <div className="divide-y divide-[#E2E8F0] border-y border-[#E2E8F0]">
            {schema.tables.map((t) => {
              const isSelected = active?.name === t.name;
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

        {/* Right table details */}
        {active && (
          <div className="min-w-0 space-y-7 lg:col-span-9">
            <div className="border-b border-[#E2E8F0] pb-4">
              <div className="flex flex-wrap items-baseline justify-between gap-2">
                <h2 className="font-mono text-lg font-semibold text-[#0F172A]">
                  public.{active.name}
                </h2>
                <span className="tabular-nums text-[13px] text-[#475569]">
                  {dict.schema.summaryCounts(
                    active.columns.length,
                    active.indexes.length,
                    active.foreignKeys.length,
                    active.estimatedRows.toLocaleString()
                  )}
                </span>
              </div>
              {active.comment && (
                <p className="mt-1.5 text-sm text-[#475569]">
                  <span className="font-mono text-[13px] text-[#64748B]">COMMENT ON TABLE:</span>{" "}
                  {active.comment}
                </p>
              )}
            </div>

            {/* Columns table */}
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
                    {active.columns.map((c) => (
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

            {/* Indexes & Foreign Keys */}
            <div className="grid grid-cols-1 gap-6 xl:grid-cols-2">
              <div>
                <h3 className="mb-2.5 text-sm font-semibold text-[#0F172A]">
                  {dict.schema.indexesTitle(active.indexes.length)}
                </h3>
                <div className="divide-y divide-[#E2E8F0] border border-[#E2E8F0]">
                  {active.indexes.map((idx) => (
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
                      <div className="mt-1 font-mono text-[#1D4ED8]">({idx.columns.join(", ")})</div>
                    </div>
                  ))}
                </div>
              </div>

              <div>
                <h3 className="mb-2.5 text-sm font-semibold text-[#0F172A]">
                  {dict.schema.fksTitle(active.foreignKeys.length)}
                </h3>
                {active.foreignKeys.length === 0 ? (
                  <p className="border border-[#E2E8F0] bg-[#F8FAFC] px-3.5 py-3 text-[13px] text-[#64748B]">
                    {dict.schema.noFks}
                  </p>
                ) : (
                  <div className="divide-y divide-[#E2E8F0] border border-[#E2E8F0]">
                    {active.foreignKeys.map((fk) => (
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

            {/* Live sample rows */}
            <div>
              <h3 className="mb-2.5 text-sm font-semibold text-[#0F172A]">
                {dict.schema.sampleRowsTitle}
              </h3>
              <div className="overflow-x-auto border border-[#E2E8F0]">
                <table className="w-full border-collapse text-left font-mono text-[13px]">
                  <thead className="border-b border-[#E2E8F0] bg-[#F8FAFC] font-sans text-[#475569]">
                    <tr>
                      {active.columns.map((c) => (
                        <th key={c.name} className="px-3 py-2 font-medium">
                          {c.name}
                        </th>
                      ))}
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-[#E2E8F0]">
                    {active.sampleRows.map((row, idx) => (
                      <tr key={idx} className="bg-white">
                        {active.columns.map((c) => (
                          <td key={c.name} className="max-w-[200px] truncate px-3 py-2 text-[#0F172A]">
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
    </div>
  );
}

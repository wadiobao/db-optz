export type AccessLayer = "hibernate" | "spring-jpa" | "native-sql" | "jdbc";

export interface ScenarioMeta {
  id: string;
  layer: AccessLayer;
  title: string;
  summary: string;
  primaryRule: string;
  expectedVerdict: "BLOCKED" | "WARN" | "ALLOWED";
  javaCode: string;
  yamlKeys: string[];
  dbTables: string[];
  dbArtifacts: string[];
}

export interface CapturedQuery {
  index: number;
  sql: string;
  jdbcCall: string;
  paramTypes: Record<string, string>;
  durationMs: number;
  verdict: "ALLOWED" | "BLOCKED" | "DB_ERROR";
  sqlState?: string;
  ruleId?: string;
  statementId?: string;
  message?: string;
}

export interface FindingItem {
  ruleId: string;
  severity: "INFO" | "WARN" | "ERROR";
  mode: string;
  statementId?: string;
  message: string;
  suggestion: string;
  at?: string;
}

export interface ScenarioExecutionResult {
  scenario: ScenarioMeta;
  status: "ALLOWED" | "ALLOWED_WITH_FINDINGS" | "BLOCKED" | "ERROR";
  totalMs: number;
  queryCount: number;
  capturedQueries: CapturedQuery[];
  findings: FindingItem[];
  auditLogs: string[];
  runtimeState: {
    enabled: boolean;
    dryRun: boolean;
  };
  sqlState?: string;
  blockingRule?: string;
  statementId?: string;
  error?: string;
  rowCount?: number;
  rowsPreview?: Record<string, unknown>[];
  note?: string;
}

export interface SchemaColumn {
  position: number;
  name: string;
  type: string;
  notNull: boolean;
  primaryKey: boolean;
  foreignKey: string;
  comment: string;
  semanticTags: string[];
}

export interface SchemaIndex {
  name: string;
  primary: boolean;
  unique: boolean;
  columns: string[];
  definition: string;
}

export interface SchemaForeignKey {
  name: string;
  columns: string[];
  referencesTable: string;
  referencesColumns: string[];
  indexed: boolean;
}

export interface SchemaTable {
  name: string;
  estimatedRows: number;
  comment: string;
  semanticTags: string[];
  columns: SchemaColumn[];
  indexes: SchemaIndex[];
  foreignKeys: SchemaForeignKey[];
  sampleRows: Record<string, string | null>[];
}

export interface SchemaPayload {
  schema: string;
  searchPath: string;
  tables: SchemaTable[];
}

export interface RuleStatusRow {
  ruleId: string;
  category: "GUARD" | "LINT";
  order: number;
  configuredMode: string;
  effectiveMode: string;
  overridden: boolean;
  source: string;
}

export interface ConfigPayload {
  rawYaml: string;
  enabled: boolean;
  dryRun: boolean;
  defaultMode: string;
  overrides: Record<string, string>;
  rules: RuleStatusRow[];
}

export interface MetricsPayload {
  allowed: number;
  blocked: number;
  explainSubmitted: number;
  explainSeqScans: number;
  parserCacheHits: number;
  parserCacheMisses: number;
  findingsByRule: Record<string, number>;
}

export interface PlaygroundResponse {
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

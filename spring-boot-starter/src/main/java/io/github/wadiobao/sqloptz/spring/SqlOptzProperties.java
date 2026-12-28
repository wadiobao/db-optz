package io.github.wadiobao.sqloptz.spring;

import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.api.TransactionMonitorConfig;
import io.github.wadiobao.sqloptz.api.explain.ExplainConfig;
import io.github.wadiobao.sqloptz.api.parse.ParserConfig;
import io.github.wadiobao.sqloptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.sqloptz.rule.lint.LargeInListRule;
import io.github.wadiobao.sqloptz.rule.lint.LargeOffsetRule;
import io.github.wadiobao.sqloptz.rule.lint.UnboundedSelectRule;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for {@code sql-optz} Spring Boot auto-configuration.
 *
 * @since 0.1.0
 */
@ConfigurationProperties(prefix = "sql-optz")
public class SqlOptzProperties {

    /** Master switch to enable or disable the proxy and rules. */
    private boolean enabled = true;

    /** Default mode applied to rules without an explicit override. */
    private Mode defaultMode = Mode.OBSERVE;

    /** When {@code true}, blocking decisions are logged as dry-run notices instead of throwing. */
    private boolean dryRun = false;

    /** Enable {@code GUARD_READ_ONLY} for read-only connections. */
    private boolean readOnly = false;

    /** Enable strict interior-semicolon checking on {@code GUARD_MULTI_STATEMENT}. */
    private boolean strictSemicolon = false;

    /** Minimum severity delivered by {@code FindingPublisher}. */
    private Severity minSeverity = Severity.INFO;

    /** Minimum interval between identical log lines; zero disables throttling. */
    private Duration logThrottle = Duration.ofMinutes(1);

    /** Per-rule mode overrides keyed by rule ID (for example {@code GUARD_WRITE_WITHOUT_WHERE}). */
    private Map<String, Mode> rules = new HashMap<>();

    /** Lint-specific thresholds. */
    private Lint lint = new Lint();

    /** Schema metadata extraction and caching settings. */
    private Metadata metadata = new Metadata();

    /** Asynchronous EXPLAIN (FORMAT JSON) settings. */
    private Explain explain = new Explain();

    /** Fintech / banking rule pack settings (legacy namespace; prefer {@code sql-optz.packs.fintech.*}). */
    private Fintech fintech = new Fintech();

    /**
     * Unified configuration map for pluggable {@link io.github.wadiobao.sqloptz.api.pack.RulePack}
     * modules keyed by pack ID (for example {@code sql-optz.packs.saas.*},
     * {@code sql-optz.packs.ai-sandbox.*}, {@code sql-optz.packs.fintech.*}).
     */
    private Map<String, Map<String, Object>> packs = new LinkedHashMap<>();

    /** Structured JSON audit log settings. */
    private Audit audit = new Audit();

    /** SQL parser and Caffeine cache settings. */
    private Parser parser = new Parser();

    /** DataSource proxying and migration compatibility settings. */
    private DataSourceOptions datasource = new DataSourceOptions();

    /** Connection and transaction lifecycle monitor settings (N+1 and long transaction). */
    private Transaction transaction = new Transaction();

    /** Shift-left testing helper settings (e.g. {@code @AssertSqlOptzClean} finding recorder). */
    private Testing testing = new Testing();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Mode getDefaultMode() {
        return defaultMode;
    }

    public void setDefaultMode(Mode defaultMode) {
        this.defaultMode = defaultMode;
    }

    public boolean isDryRun() {
        return dryRun;
    }

    public void setDryRun(boolean dryRun) {
        this.dryRun = dryRun;
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    public void setReadOnly(boolean readOnly) {
        this.readOnly = readOnly;
    }

    public boolean isStrictSemicolon() {
        return strictSemicolon;
    }

    public void setStrictSemicolon(boolean strictSemicolon) {
        this.strictSemicolon = strictSemicolon;
    }

    public Severity getMinSeverity() {
        return minSeverity;
    }

    public void setMinSeverity(Severity minSeverity) {
        this.minSeverity = minSeverity;
    }

    public Duration getLogThrottle() {
        return logThrottle;
    }

    public void setLogThrottle(Duration logThrottle) {
        this.logThrottle = logThrottle;
    }

    public Map<String, Mode> getRules() {
        return rules;
    }

    public void setRules(Map<String, Mode> rules) {
        this.rules = rules;
    }

    public Lint getLint() {
        return lint;
    }

    public void setLint(Lint lint) {
        this.lint = lint;
    }

    public Metadata getMetadata() {
        return metadata;
    }

    public void setMetadata(Metadata metadata) {
        this.metadata = metadata;
    }

    public Explain getExplain() {
        return explain;
    }

    public void setExplain(Explain explain) {
        this.explain = explain;
    }

    public Fintech getFintech() {
        return fintech;
    }

    public void setFintech(Fintech fintech) {
        this.fintech = fintech;
    }

    public Map<String, Map<String, Object>> getPacks() {
        return packs;
    }

    public void setPacks(Map<String, Map<String, Object>> packs) {
        this.packs = packs;
    }

    public Audit getAudit() {
        return audit;
    }

    public void setAudit(Audit audit) {
        this.audit = audit;
    }

    public Parser getParser() {
        return parser;
    }

    public void setParser(Parser parser) {
        this.parser = parser;
    }

    public DataSourceOptions getDatasource() {
        return datasource;
    }

    public void setDatasource(DataSourceOptions datasource) {
        this.datasource = datasource;
    }

    public Transaction getTransaction() {
        return transaction;
    }

    public void setTransaction(Transaction transaction) {
        this.transaction = transaction;
    }

    public Testing getTesting() {
        return testing;
    }

    public void setTesting(Testing testing) {
        this.testing = testing;
    }

    public static class Lint {

        /** Maximum {@code OFFSET} allowed before {@code LINT_LARGE_OFFSET} warns. */
        private long largeOffset = LargeOffsetRule.DEFAULT_MAX_OFFSET;

        /** Minimum estimated table rows before {@code LINT_UNBOUNDED_SELECT} warns. */
        private long unboundedSelectRows = UnboundedSelectRule.DEFAULT_MIN_ESTIMATED_ROWS;

        /** Maximum {@code IN (...)} items allowed before {@code LINT_LARGE_IN_LIST} warns. */
        private int largeInList = LargeInListRule.DEFAULT_MAX_ITEMS;

        public long getLargeOffset() {
            return largeOffset;
        }

        public void setLargeOffset(long largeOffset) {
            this.largeOffset = largeOffset;
        }

        public long getUnboundedSelectRows() {
            return unboundedSelectRows;
        }

        public void setUnboundedSelectRows(long unboundedSelectRows) {
            this.unboundedSelectRows = unboundedSelectRows;
        }

        public int getLargeInList() {
            return largeInList;
        }

        public void setLargeInList(int largeInList) {
            this.largeInList = largeInList;
        }
    }

    public static class Metadata {

        /** Whether to extract PostgreSQL schema/index metadata for index-aware lint rules. */
        private boolean enabled = true;

        /** Cache TTL for extracted table metadata. */
        private Duration cacheTtl = JdbcMetadataExtractor.DEFAULT_CACHE_TTL;

        /** Maximum number of tables cached in memory. */
        private long maxCacheSize = JdbcMetadataExtractor.DEFAULT_MAX_CACHE_SIZE;

        /**
         * When {@code true}, runs a single startup query against {@code pg_catalog.pg_description}
         * to pre-load all {@code @sqloptz:*}-tagged tables into the metadata cache before serving
         * traffic, preventing cold-start fail-open gaps for tag-driven security guards.
         */
        private boolean warmupTaggedTables = false;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getCacheTtl() {
            return cacheTtl;
        }

        public void setCacheTtl(Duration cacheTtl) {
            this.cacheTtl = cacheTtl;
        }

        public long getMaxCacheSize() {
            return maxCacheSize;
        }

        public void setMaxCacheSize(long maxCacheSize) {
            this.maxCacheSize = maxCacheSize;
        }

        public boolean isWarmupTaggedTables() {
            return warmupTaggedTables;
        }

        public void setWarmupTaggedTables(boolean warmupTaggedTables) {
            this.warmupTaggedTables = warmupTaggedTables;
        }
    }

    public static class Explain {

        private static final ExplainConfig DEFAULTS = ExplainConfig.defaults();

        private boolean enabled = DEFAULTS.enabled();
        private int maxConcurrency = DEFAULTS.maxConcurrency();
        private double sampleRate = DEFAULTS.sampleRate();
        private int maxPerMinute = DEFAULTS.maxPerMinute();
        private Duration dedupeTtl = DEFAULTS.dedupeTtl();
        private long minRowsThreshold = DEFAULTS.minRowsThreshold();
        private Duration statementTimeout = DEFAULTS.statementTimeout();
        private double highCostSortThreshold = DEFAULTS.highCostSortThreshold();
        private long nestedLoopMinRows = DEFAULTS.nestedLoopMinRows();
        private double staleStatsDriftFactor = DEFAULTS.staleStatsDriftFactor();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getMaxConcurrency() {
            return maxConcurrency;
        }

        public void setMaxConcurrency(int maxConcurrency) {
            this.maxConcurrency = maxConcurrency;
        }

        public double getSampleRate() {
            return sampleRate;
        }

        public void setSampleRate(double sampleRate) {
            this.sampleRate = sampleRate;
        }

        public int getMaxPerMinute() {
            return maxPerMinute;
        }

        public void setMaxPerMinute(int maxPerMinute) {
            this.maxPerMinute = maxPerMinute;
        }

        public Duration getDedupeTtl() {
            return dedupeTtl;
        }

        public void setDedupeTtl(Duration dedupeTtl) {
            this.dedupeTtl = dedupeTtl;
        }

        public long getMinRowsThreshold() {
            return minRowsThreshold;
        }

        public void setMinRowsThreshold(long minRowsThreshold) {
            this.minRowsThreshold = minRowsThreshold;
        }

        public Duration getStatementTimeout() {
            return statementTimeout;
        }

        public void setStatementTimeout(Duration statementTimeout) {
            this.statementTimeout = statementTimeout;
        }

        public double getHighCostSortThreshold() {
            return highCostSortThreshold;
        }

        public void setHighCostSortThreshold(double highCostSortThreshold) {
            this.highCostSortThreshold = highCostSortThreshold;
        }

        public long getNestedLoopMinRows() {
            return nestedLoopMinRows;
        }

        public void setNestedLoopMinRows(long nestedLoopMinRows) {
            this.nestedLoopMinRows = nestedLoopMinRows;
        }

        public double getStaleStatsDriftFactor() {
            return staleStatsDriftFactor;
        }

        public void setStaleStatsDriftFactor(double staleStatsDriftFactor) {
            this.staleStatsDriftFactor = staleStatsDriftFactor;
        }

        public ExplainConfig toExplainConfig() {
            return new ExplainConfig(
                    enabled,
                    maxConcurrency,
                    sampleRate,
                    maxPerMinute,
                    dedupeTtl,
                    minRowsThreshold,
                    statementTimeout,
                    highCostSortThreshold,
                    nestedLoopMinRows,
                    staleStatsDriftFactor);
        }
    }

    public static class Fintech {

        /** Append-only ledger table names protected against UPDATE/DELETE/TRUNCATE. */
        private List<String> ledgerTables = new ArrayList<>();

        /** Enable PII column access detection. */
        private boolean piiEnabled = false;

        /** When {@code true}, PII access rule acts as a blocking GUARD instead of advisory LINT. */
        private boolean piiBlocking = false;

        /** Custom PII column names or simple {@code *} wildcard globs (empty uses built-in defaults). */
        private List<String> piiColumns = new ArrayList<>();

        public List<String> getLedgerTables() {
            return ledgerTables;
        }

        public void setLedgerTables(List<String> ledgerTables) {
            this.ledgerTables = ledgerTables;
        }

        public boolean isPiiEnabled() {
            return piiEnabled;
        }

        public void setPiiEnabled(boolean piiEnabled) {
            this.piiEnabled = piiEnabled;
        }

        public boolean isPiiBlocking() {
            return piiBlocking;
        }

        public void setPiiBlocking(boolean piiBlocking) {
            this.piiBlocking = piiBlocking;
        }

        public List<String> getPiiColumns() {
            return piiColumns;
        }

        public void setPiiColumns(List<String> piiColumns) {
            this.piiColumns = piiColumns;
        }
    }

    public static class Audit {

        /** Emit structured single-line JSON audit logs for security findings. */
        private boolean enabled = false;

        /** Minimum severity recorded to the audit log. */
        private Severity minSeverity = Severity.ERROR;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Severity getMinSeverity() {
            return minSeverity;
        }

        public void setMinSeverity(Severity minSeverity) {
            this.minSeverity = minSeverity;
        }
    }

    public static class Parser {

        private static final ParserConfig DEFAULTS = ParserConfig.defaults();

        /** Maximum SQL text length accepted by the parser (increase for very large ORM queries). */
        private int maxSqlLength = DEFAULTS.maxSqlLength();

        /** Maximum time budget per SQL parse call. */
        private Duration parseTimeout = DEFAULTS.parseTimeout();

        /** Maximum Caffeine cache weight in SQL characters. */
        private long cacheMaxWeight = DEFAULTS.cacheMaxWeight();

        /** Idle expiration for cached SQL summaries. */
        private Duration cacheExpireAfterAccess = DEFAULTS.cacheExpireAfterAccess();

        /** Additional harmless PostgreSQL functions to add to the pure-function allow-list. */
        private List<String> pureFunctions = new ArrayList<>();

        public int getMaxSqlLength() {
            return maxSqlLength;
        }

        public void setMaxSqlLength(int maxSqlLength) {
            this.maxSqlLength = maxSqlLength;
        }

        public Duration getParseTimeout() {
            return parseTimeout;
        }

        public void setParseTimeout(Duration parseTimeout) {
            this.parseTimeout = parseTimeout;
        }

        public long getCacheMaxWeight() {
            return cacheMaxWeight;
        }

        public void setCacheMaxWeight(long cacheMaxWeight) {
            this.cacheMaxWeight = cacheMaxWeight;
        }

        public Duration getCacheExpireAfterAccess() {
            return cacheExpireAfterAccess;
        }

        public void setCacheExpireAfterAccess(Duration cacheExpireAfterAccess) {
            this.cacheExpireAfterAccess = cacheExpireAfterAccess;
        }

        public List<String> getPureFunctions() {
            return pureFunctions;
        }

        public void setPureFunctions(List<String> pureFunctions) {
            this.pureFunctions = pureFunctions;
        }

        public ParserConfig toParserConfig() {
            ParserConfig base = new ParserConfig(
                    maxSqlLength, parseTimeout, cacheMaxWeight, cacheExpireAfterAccess);
            return pureFunctions.isEmpty() ? base : base.withPureFunctions(pureFunctions);
        }
    }

    public static class DataSourceOptions {

        /** DataSource bean names that must NOT be wrapped by {@code SmartDataSourceProxy}. */
        private List<String> excludeBeanNames = new ArrayList<>(
                List.of("flywayDataSource", "liquibaseDataSource"));

        /**
         * When {@code true}, automatically unwraps {@code SmartDataSourceProxy} for Flyway and
         * Liquibase migrations so startup DDL never trips {@code GUARD_READ_ONLY} or
         * {@code GUARD_MULTI_STATEMENT}.
         */
        private boolean unwrapForMigrations = true;

        public List<String> getExcludeBeanNames() {
            return excludeBeanNames;
        }

        public void setExcludeBeanNames(List<String> excludeBeanNames) {
            this.excludeBeanNames = excludeBeanNames;
        }

        public boolean isUnwrapForMigrations() {
            return unwrapForMigrations;
        }

        public void setUnwrapForMigrations(boolean unwrapForMigrations) {
            this.unwrapForMigrations = unwrapForMigrations;
        }
    }

    public static class Transaction {

        private static final TransactionMonitorConfig DEFAULTS = TransactionMonitorConfig.defaults();

        /** Enable JDBC connection-level N+1 and long-transaction monitoring. */
        private boolean enabled = DEFAULTS.enabled();

        /** Repeated identical SELECT executions per transaction/session before LINT_N_PLUS_ONE fires. */
        private int nPlusOneThreshold = DEFAULTS.nPlusOneThreshold();

        /** Maximum explicit transaction duration before GUARD_LONG_TRANSACTION fires. */
        private Duration maxDuration = DEFAULTS.maxTransactionDuration();

        /** Maximum statements per explicit transaction before GUARD_LONG_TRANSACTION fires. */
        private int maxStatements = DEFAULTS.maxStatementsPerTransaction();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getNPlusOneThreshold() {
            return nPlusOneThreshold;
        }

        public void setNPlusOneThreshold(int nPlusOneThreshold) {
            this.nPlusOneThreshold = nPlusOneThreshold;
        }

        public Duration getMaxDuration() {
            return maxDuration;
        }

        public void setMaxDuration(Duration maxDuration) {
            this.maxDuration = maxDuration;
        }

        public int getMaxStatements() {
            return maxStatements;
        }

        public void setMaxStatements(int maxStatements) {
            this.maxStatements = maxStatements;
        }

        public TransactionMonitorConfig toTransactionMonitorConfig() {
            return new TransactionMonitorConfig(enabled, nPlusOneThreshold, maxDuration, maxStatements);
        }
    }

    public static class Testing {

        /**
         * When {@code true}, auto-registers a {@code SqlOptzFindingRecorder} bean so JUnit 5
         * {@code @AssertSqlOptzClean} can verify zero SQL violations in {@code @SpringBootTest}.
         */
        private boolean recordFindings = false;

        public boolean isRecordFindings() {
            return recordFindings;
        }

        public void setRecordFindings(boolean recordFindings) {
            this.recordFindings = recordFindings;
        }
    }
}

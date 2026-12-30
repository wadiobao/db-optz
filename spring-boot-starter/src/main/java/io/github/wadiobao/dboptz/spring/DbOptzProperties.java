package io.github.wadiobao.dboptz.spring;

import io.github.wadiobao.dboptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.TransactionMonitorConfig;
import io.github.wadiobao.dboptz.sql.api.explain.ExplainConfig;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.rule.lint.LargeInListRule;
import io.github.wadiobao.dboptz.sql.rule.lint.LargeOffsetRule;
import io.github.wadiobao.dboptz.sql.rule.lint.UnboundedSelectRule;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for {@code db-optz} Spring Boot auto-configuration.
 *
 * @since 0.1.0
 */
@ConfigurationProperties(prefix = "db-optz")
public class DbOptzProperties {

    /** Master switch to enable or disable proxies and rules. */
    private boolean enabled = true;

    /**
     * SQL dialect selection ({@code auto}, {@code postgresql}, {@code generic}, or any custom SPI
     * dialect ID). {@code auto} inspects {@code DatabaseMetaData.getDatabaseProductName()} with
     * fallback to the highest-priority discovered dialect on the classpath.
     */
    private String dialect = "auto";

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

    /** Asynchronous EXPLAIN settings. */
    private Explain explain = new Explain();

    /**
     * Unified configuration map for pluggable {@link io.github.wadiobao.dboptz.sql.api.pack.RulePack}
     * modules keyed by pack ID (for example {@code db-optz.packs.saas.*},
     * {@code db-optz.packs.ai-sandbox.*}, {@code db-optz.packs.fintech.*}).
     */
    private Map<String, Map<String, Object>> packs = new LinkedHashMap<>();

    /** Structured JSON audit log settings. */
    private Audit audit = new Audit();

    /** SQL parser and cache settings. */
    private Parser parser = new Parser();

    /** DataSource proxying and migration compatibility settings. */
    private DataSourceOptions datasource = new DataSourceOptions();

    /** Connection and transaction lifecycle monitor settings (N+1 and long transaction). */
    private Transaction transaction = new Transaction();

    /** Shift-left testing helper settings (e.g. {@code @AssertDbOptzClean} finding recorder). */
    private Testing testing = new Testing();

    /** Spring Boot Actuator endpoint ({@code /actuator/dboptz}) security settings. */
    private Actuator actuator = new Actuator();

    /** MongoDB NoSQL adapter ({@code db-optz-mongo}) settings. Pure-JDK types only. */
    private MongoOptions mongo = new MongoOptions();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getDialect() {
        return dialect;
    }

    public void setDialect(String dialect) {
        this.dialect = dialect;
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

    public Actuator getActuator() {
        return actuator;
    }

    public void setActuator(Actuator actuator) {
        this.actuator = actuator;
    }

    public MongoOptions getMongo() {
        return mongo;
    }

    public void setMongo(MongoOptions mongo) {
        this.mongo = mongo;
    }

    public static class Lint {

        private long largeOffset = LargeOffsetRule.DEFAULT_MAX_OFFSET;
        private long unboundedSelectRows = UnboundedSelectRule.DEFAULT_MIN_ESTIMATED_ROWS;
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

        private boolean enabled = true;
        private Duration cacheTtl = JdbcMetadataExtractor.DEFAULT_CACHE_TTL;
        private long maxCacheSize = JdbcMetadataExtractor.DEFAULT_MAX_CACHE_SIZE;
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

    public static class Audit {

        private boolean enabled = false;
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

        private int maxSqlLength = DEFAULTS.maxSqlLength();
        private Duration parseTimeout = DEFAULTS.parseTimeout();
        private long cacheMaxWeight = DEFAULTS.cacheMaxWeight();
        private Duration cacheExpireAfterAccess = DEFAULTS.cacheExpireAfterAccess();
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

        private List<String> excludeBeanNames = new ArrayList<>(
                List.of("flywayDataSource", "liquibaseDataSource"));
        private boolean unwrapForMigrations = true;
        private boolean allowVendorUnwrap = false;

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

        public boolean isAllowVendorUnwrap() {
            return allowVendorUnwrap;
        }

        public void setAllowVendorUnwrap(boolean allowVendorUnwrap) {
            this.allowVendorUnwrap = allowVendorUnwrap;
        }
    }

    public static class Transaction {

        private static final TransactionMonitorConfig DEFAULTS = TransactionMonitorConfig.defaults();

        private boolean enabled = DEFAULTS.enabled();
        private int nPlusOneThreshold = DEFAULTS.nPlusOneThreshold();
        private Duration maxDuration = DEFAULTS.maxTransactionDuration();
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

        private boolean recordFindings = false;

        public boolean isRecordFindings() {
            return recordFindings;
        }

        public void setRecordFindings(boolean recordFindings) {
            this.recordFindings = recordFindings;
        }
    }

    public static class Actuator {

        /**
         * Enables mutating {@code @WriteOperation} calls on {@code /actuator/dboptz} (runtime
         * kill-switch, dry-run toggle, and per-rule mode overrides). Disabled by default so
         * wildcard Actuator exposure does not silently open a runtime security kill-switch.
         */
        private boolean allowWrite = false;

        public boolean isAllowWrite() {
            return allowWrite;
        }

        public void setAllowWrite(boolean allowWrite) {
            this.allowWrite = allowWrite;
        }
    }

    /**
     * Configuration properties for {@code db-optz.mongo.*} (strictly pure-JDK types so SQL-only
     * applications without {@code db-optz-mongo} on the classpath never hit {@code NoClassDefFoundError}).
     */
    public static class MongoOptions {

        private boolean enabled = true;
        private boolean readOnly = false;
        private int maxBsonDepth = 32;
        private int maxBsonNodes = 2_048;
        private int largeSkip = 1_000;
        private int nPlusOneThreshold = 10;
        private MongoTenant tenant = new MongoTenant();
        private MongoAiSandbox aiSandbox = new MongoAiSandbox();
        private MongoExplain explain = new MongoExplain();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isReadOnly() {
            return readOnly;
        }

        public void setReadOnly(boolean readOnly) {
            this.readOnly = readOnly;
        }

        public int getMaxBsonDepth() {
            return maxBsonDepth;
        }

        public void setMaxBsonDepth(int maxBsonDepth) {
            this.maxBsonDepth = maxBsonDepth;
        }

        public int getMaxBsonNodes() {
            return maxBsonNodes;
        }

        public void setMaxBsonNodes(int maxBsonNodes) {
            this.maxBsonNodes = maxBsonNodes;
        }

        public int getLargeSkip() {
            return largeSkip;
        }

        public void setLargeSkip(int largeSkip) {
            this.largeSkip = largeSkip;
        }

        public int getNPlusOneThreshold() {
            return nPlusOneThreshold;
        }

        public void setNPlusOneThreshold(int nPlusOneThreshold) {
            this.nPlusOneThreshold = nPlusOneThreshold;
        }

        public MongoTenant getTenant() {
            return tenant;
        }

        public void setTenant(MongoTenant tenant) {
            this.tenant = tenant;
        }

        public MongoAiSandbox getAiSandbox() {
            return aiSandbox;
        }

        public void setAiSandbox(MongoAiSandbox aiSandbox) {
            this.aiSandbox = aiSandbox;
        }

        public MongoExplain getExplain() {
            return explain;
        }

        public void setExplain(MongoExplain explain) {
            this.explain = explain;
        }
    }

    public static class MongoTenant {

        private boolean enabled = false;
        private String tenantField = "tenantId";
        private List<String> tenantCollections = new ArrayList<>();
        private List<String> exemptCollections = new ArrayList<>();
        private boolean enforceAllCollections = false;
        private boolean forbidTenantFieldUpdate = true;
        private boolean allowMultiTenantIn = true;
        private boolean verifyTenantContext = true;
        private boolean requireTenantContext = false;
        private boolean requireInsertField = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getTenantField() {
            return tenantField;
        }

        public void setTenantField(String tenantField) {
            this.tenantField = tenantField;
        }

        public List<String> getTenantCollections() {
            return tenantCollections;
        }

        public void setTenantCollections(List<String> tenantCollections) {
            this.tenantCollections = tenantCollections == null ? new ArrayList<>() : tenantCollections;
        }

        public List<String> getExemptCollections() {
            return exemptCollections;
        }

        public void setExemptCollections(List<String> exemptCollections) {
            this.exemptCollections = exemptCollections == null ? new ArrayList<>() : exemptCollections;
        }

        public boolean isEnforceAllCollections() {
            return enforceAllCollections;
        }

        public void setEnforceAllCollections(boolean enforceAllCollections) {
            this.enforceAllCollections = enforceAllCollections;
        }

        public boolean isForbidTenantFieldUpdate() {
            return forbidTenantFieldUpdate;
        }

        public void setForbidTenantFieldUpdate(boolean forbidTenantFieldUpdate) {
            this.forbidTenantFieldUpdate = forbidTenantFieldUpdate;
        }

        public boolean isAllowMultiTenantIn() {
            return allowMultiTenantIn;
        }

        public void setAllowMultiTenantIn(boolean allowMultiTenantIn) {
            this.allowMultiTenantIn = allowMultiTenantIn;
        }

        public boolean isVerifyTenantContext() {
            return verifyTenantContext;
        }

        public void setVerifyTenantContext(boolean verifyTenantContext) {
            this.verifyTenantContext = verifyTenantContext;
        }

        public boolean isRequireTenantContext() {
            return requireTenantContext;
        }

        public void setRequireTenantContext(boolean requireTenantContext) {
            this.requireTenantContext = requireTenantContext;
        }

        public boolean isRequireInsertField() {
            return requireInsertField;
        }

        public void setRequireInsertField(boolean requireInsertField) {
            this.requireInsertField = requireInsertField;
        }
    }

    public static class MongoAiSandbox {

        private boolean enabled = false;
        private List<String> allowedCollections = new ArrayList<>();
        private List<String> deniedCollections = new ArrayList<>();
        private List<String> deniedFields = new ArrayList<>(
                List.of("passwordHash", "password_hash", "*_secret", "*Secret", "*_token", "*Token"));
        private int maxRows = 1_000;
        private int maxSkip = 10_000;
        private int maxPipelineStages = 10;
        private int maxLookupStages = 3;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public List<String> getAllowedCollections() {
            return allowedCollections;
        }

        public void setAllowedCollections(List<String> allowedCollections) {
            this.allowedCollections = allowedCollections == null ? new ArrayList<>() : allowedCollections;
        }

        public List<String> getDeniedCollections() {
            return deniedCollections;
        }

        public void setDeniedCollections(List<String> deniedCollections) {
            this.deniedCollections = deniedCollections == null ? new ArrayList<>() : deniedCollections;
        }

        public List<String> getDeniedFields() {
            return deniedFields;
        }

        public void setDeniedFields(List<String> deniedFields) {
            this.deniedFields = deniedFields == null ? new ArrayList<>() : deniedFields;
        }

        public int getMaxRows() {
            return maxRows;
        }

        public void setMaxRows(int maxRows) {
            this.maxRows = maxRows;
        }

        public int getMaxSkip() {
            return maxSkip;
        }

        public void setMaxSkip(int maxSkip) {
            this.maxSkip = maxSkip;
        }

        public int getMaxPipelineStages() {
            return maxPipelineStages;
        }

        public void setMaxPipelineStages(int maxPipelineStages) {
            this.maxPipelineStages = maxPipelineStages;
        }

        public int getMaxLookupStages() {
            return maxLookupStages;
        }

        public void setMaxLookupStages(int maxLookupStages) {
            this.maxLookupStages = maxLookupStages;
        }
    }

    public static class MongoExplain {

        private boolean enabled = false;
        private double sampleRate = 0.1;
        private int maxPerMinute = 60;
        private int maxConcurrent = 2;
        private int queueCapacity = 256;
        private Duration maxTime = Duration.ofMillis(500);
        private Duration dedupeTtl = Duration.ofMinutes(5);
        private long dedupeMaxEntries = 2_000L;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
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

        public int getMaxConcurrent() {
            return maxConcurrent;
        }

        public void setMaxConcurrent(int maxConcurrent) {
            this.maxConcurrent = maxConcurrent;
        }

        public int getQueueCapacity() {
            return queueCapacity;
        }

        public void setQueueCapacity(int queueCapacity) {
            this.queueCapacity = queueCapacity;
        }

        public Duration getMaxTime() {
            return maxTime;
        }

        public void setMaxTime(Duration maxTime) {
            this.maxTime = maxTime;
        }

        public Duration getDedupeTtl() {
            return dedupeTtl;
        }

        public void setDedupeTtl(Duration dedupeTtl) {
            this.dedupeTtl = dedupeTtl;
        }

        public long getDedupeMaxEntries() {
            return dedupeMaxEntries;
        }

        public void setDedupeMaxEntries(long dedupeMaxEntries) {
            this.dedupeMaxEntries = dedupeMaxEntries;
        }
    }
}

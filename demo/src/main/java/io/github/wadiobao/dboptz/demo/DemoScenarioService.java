package io.github.wadiobao.dboptz.demo;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import io.github.wadiobao.dboptz.demo.entity.BigEventEntity;
import io.github.wadiobao.dboptz.demo.entity.CustomerEntity;
import io.github.wadiobao.dboptz.demo.repo.BigEventRepository;
import io.github.wadiobao.dboptz.demo.repo.CustomerRepository;
import io.github.wadiobao.dboptz.demo.repo.OrderRepository;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.mongo.engine.MongoOperationTracker;
import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Executes 20 real polyglot scenarios across PostgreSQL 16 (Hibernate ORM, Spring Data JPA,
 * Native SQL, Raw JDBC) and MongoDB 7 (Fail-Closed {@code SmartMongoClientProxy}, Runtime
 * {@link OptzTenantContext} Anti-IDOR, AI Sandbox, ESR/Regex lints, N+1, and async
 * {@code QUERY_PLANNER} explain).
 */
@Service
public class DemoScenarioService {

    private final EntityManager entityManager;
    private final CustomerRepository customerRepository;
    private final OrderRepository orderRepository;
    private final BigEventRepository bigEventRepository;
    private final DataSource dataSource;
    private final ObjectProvider<MongoClient> mongoClientProvider;
    private final MongoTraceRecorder mongoTraceRecorder;
    private final String mongoDbName;

    public DemoScenarioService(
            EntityManager entityManager,
            CustomerRepository customerRepository,
            OrderRepository orderRepository,
            BigEventRepository bigEventRepository,
            DataSource dataSource,
            ObjectProvider<MongoClient> mongoClientProvider,
            MongoTraceRecorder mongoTraceRecorder,
            @Value("${spring.data.mongodb.uri:mongodb://localhost:27017/fintech_demo}") String mongoUri) {
        this.entityManager = entityManager;
        this.customerRepository = customerRepository;
        this.orderRepository = orderRepository;
        this.bigEventRepository = bigEventRepository;
        this.dataSource = dataSource;
        this.mongoClientProvider = mongoClientProvider;
        this.mongoTraceRecorder = mongoTraceRecorder;
        this.mongoDbName = extractDbName(mongoUri);
    }

    /** Catalog describing every interactive scenario, its Java source, YAML keys, and DB artifacts. */
    public List<Map<String, Object>> scenarioCatalog() {
        return List.of(
                // ---- HIBERNATE ----
                scenarioMeta(
                        "hibernate-n-plus-one",
                        "hibernate",
                        "postgresql",
                        false,
                        "HQL per-customer N+1 query loop",
                        "Loads 12 customers for tenant 1, then runs a per-customer HQL order query inside one @Transactional. Emits 1 + 12 queries and triggers LINT_N_PLUS_ONE.",
                        "LINT_N_PLUS_ONE",
                        "WARN",
                        """
                        @Transactional(readOnly = true)
                        List<Object[]> rows = entityManager.createQuery(
                            "SELECT c.id, c.fullName FROM CustomerEntity c " +
                            "WHERE c.tenantId = :tid ORDER BY c.id", Object[].class)
                            .setParameter("tid", 1L).getResultList();
                        for (Object[] c : rows) {
                            entityManager.createQuery(
                                "SELECT o.orderId, o.totalCents FROM OrderEntity o " +
                                "WHERE o.tenantId = :tid AND o.customer.id = :cid")
                                .setParameter("tid", 1L).setParameter("cid", c[0])
                                .getResultList(); // 12 repeated SELECTs -> LINT_N_PLUS_ONE
                        }
                        """,
                        List.of(
                                "db-optz.transaction.enabled: true",
                                "db-optz.transaction.n-plus-one-threshold: 8",
                                "db-optz.rules.LINT_N_PLUS_ONE: SUGGEST"),
                        List.of("customers", "orders"),
                        List.of("customers.id (PK)", "orders.customer_id (unindexed FK -> customers.id)")),
                scenarioMeta(
                        "hibernate-entity-pii",
                        "hibernate",
                        "postgresql",
                        false,
                        "Full Entity HQL reads hidden PII column",
                        "Developer queries CustomerEntity without writing SQL. Hibernate selects every mapped column including cccd (@dboptz:pii), caught automatically.",
                        "LINT_PII_COLUMN_ACCESS",
                        "WARN",
                        """
                        List<CustomerEntity> customers = entityManager.createQuery(
                            "SELECT c FROM CustomerEntity c " +
                            "WHERE c.tenantId = :tid ORDER BY c.id",
                            CustomerEntity.class)
                            .setParameter("tid", 1L)
                            .setMaxResults(5)
                            .getResultList();
                        """,
                        List.of(
                                "db-optz.packs.fintech.pii-enabled: true",
                                "db-optz.packs.fintech.pii-blocking: false",
                                "db-optz.rules.LINT_PII_COLUMN_ACCESS: SUGGEST"),
                        List.of("customers"),
                        List.of("customers.cccd (@dboptz:pii)", "customers (@dboptz:tenant-scoped(tenant_id))")),
                scenarioMeta(
                        "hibernate-ledger-tamper",
                        "hibernate",
                        "postgresql",
                        false,
                        "HQL UPDATE on append-only ledger",
                        "HQL bulk UPDATE compiles to UPDATE ledger_entries SET amount_cents = 0. Blocked fail-closed (SQLState SO001) before PostgreSQL executes a single byte.",
                        "GUARD_LEDGER_APPEND_ONLY",
                        "BLOCKED",
                        """
                        @Transactional
                        int updated = entityManager.createQuery(
                            "UPDATE LedgerEntryEntity l " +
                            "SET l.amountCents = 0 WHERE l.id = :id")
                            .setParameter("id", 1L)
                            .executeUpdate();
                        """,
                        List.of(
                                "db-optz.packs.fintech.ledger-tables: [ledger_entries]",
                                "db-optz.packs.fintech.use-schema-tags: true",
                                "db-optz.rules.GUARD_LEDGER_APPEND_ONLY: ENFORCE"),
                        List.of("ledger_entries"),
                        List.of("ledger_entries (@dboptz:append-only)")),

                // ---- SPRING DATA JPA ----
                scenarioMeta(
                        "jpa-ignore-case-index",
                        "spring-jpa",
                        "postgresql",
                        false,
                        "Derived IgnoreCase breaks B-Tree index",
                        "findByTenantIdAndEmailIgnoreCase compiles to upper(c1_0.email) = upper(?), silently defeating idx_customers_email(email).",
                        "LINT_FUNCTION_ON_INDEXED_COLUMN",
                        "WARN",
                        """
                        // Spring Data JPA derived repository method:
                        List<CustomerEntity> matches = customerRepository
                            .findByTenantIdAndEmailIgnoreCase(1L, "an@acme.vn");
                        """,
                        List.of(
                                "db-optz.metadata.enabled: true",
                                "db-optz.rules.LINT_FUNCTION_ON_INDEXED_COLUMN: SUGGEST",
                                "db-optz.rules.LINT_PII_COLUMN_ACCESS: SUGGEST"),
                        List.of("customers"),
                        List.of("idx_customers_email ON customers (email)", "customers.cccd (@dboptz:pii)")),
                scenarioMeta(
                        "jpa-missing-tenant",
                        "spring-jpa",
                        "postgresql",
                        false,
                        "Derived method omits tenant_id",
                        "Developer writes orderRepository.findByStatus(\"PAID\") and forgets TenantId. SaaS pack blocks cross-tenant read before PostgreSQL.",
                        "GUARD_TENANT_ISOLATION",
                        "BLOCKED",
                        """
                        // Missing TenantId in derived Spring Data JPA query:
                        List<OrderEntity> leaked = orderRepository.findByStatus("PAID");
                        """,
                        List.of(
                                "db-optz.packs.saas.enabled: true",
                                "db-optz.packs.saas.tenant-column: tenant_id",
                                "db-optz.packs.saas.tenant-tables: [customers, orders]",
                                "db-optz.rules.GUARD_TENANT_ISOLATION: ENFORCE"),
                        List.of("orders"),
                        List.of("orders (@dboptz:tenant-scoped(tenant_id))")),
                scenarioMeta(
                        "jpa-deep-pageable",
                        "spring-jpa",
                        "postgresql",
                        false,
                        "Pageable deep OFFSET pagination",
                        "bigEventRepository.findAll(PageRequest.of(120, 10)) emits OFFSET 1200 LIMIT 10 (> large-offset: 1000) and suggests O(log N) keyset pagination.",
                        "LINT_LARGE_OFFSET",
                        "WARN",
                        """
                        // Spring Data JPA Pageable at page 120 (OFFSET 1200):
                        Page<BigEventEntity> page = bigEventRepository.findAll(PageRequest.of(120, 10));
                        """,
                        List.of(
                                "db-optz.lint.large-offset: 1000",
                                "db-optz.rules.LINT_LARGE_OFFSET: SUGGEST"),
                        List.of("big_events"),
                        List.of("big_events (2,500 rows, @dboptz:global)")),

                // ---- NATIVE SQL ----
                scenarioMeta(
                        "native-leftmost-prefix",
                        "native-sql",
                        "postgresql",
                        false,
                        "Composite index leftmost-prefix skip + EXPLAIN",
                        "Native @Query filters only on created_at while index is (category, created_at). Fires LINT_INDEX_LEFTMOST_PREFIX and queues async EXPLAIN_SEQ_SCAN.",
                        "LINT_INDEX_LEFTMOST_PREFIX",
                        "WARN",
                        """
                        @Query(nativeQuery = true, value = \"\"\"
                            SELECT id, category, created_at FROM big_events
                            WHERE created_at > NOW() - INTERVAL '30 days'
                            ORDER BY id LIMIT 20
                            \"\"\")
                        List<Object[]> findRecentSkippingLeadingCategory();
                        """,
                        List.of(
                                "db-optz.rules.LINT_INDEX_LEFTMOST_PREFIX: SUGGEST",
                                "db-optz.explain.enabled: true",
                                "db-optz.explain.min-rows-threshold: 1000"),
                        List.of("big_events"),
                        List.of("idx_big_events_cat_created (category, created_at DESC)", "big_events (2,500 rows)")),
                scenarioMeta(
                        "native-self-join-leak",
                        "native-sql",
                        "postgresql",
                        false,
                        "Self-join cross-tenant bypass attempt",
                        "Native query filters o1.tenant_id = :tid but joins o2 without tenant equality. Per-instance BFS scoping detects unbound o2 and blocks.",
                        "GUARD_TENANT_ISOLATION",
                        "BLOCKED",
                        """
                        @Query(nativeQuery = true, value = \"\"\"
                            SELECT o1.order_id, o2.total_cents FROM orders o1
                            JOIN orders o2 ON o1.customer_id = o2.customer_id
                            WHERE o1.tenant_id = :tenantId
                            \"\"\")
                        List<Object[]> findCrossOrderPairsSelfJoin(@Param("tenantId") Long tenantId);
                        """,
                        List.of(
                                "db-optz.packs.saas.enabled: true",
                                "db-optz.rules.GUARD_TENANT_ISOLATION: ENFORCE"),
                        List.of("orders"),
                        List.of("orders (@dboptz:tenant-scoped(tenant_id))")),
                scenarioMeta(
                        "native-global-join-fk",
                        "native-sql",
                        "postgresql",
                        false,
                        "Tenant + @dboptz:global join with unindexed FK",
                        "Joins tenant-isolated orders + customers with @dboptz:global plans. Passes tenant isolation, while flagging missing index on orders.customer_id FK.",
                        "LINT_UNINDEXED_FOREIGN_KEY",
                        "WARN",
                        """
                        @Query(nativeQuery = true, value = \"\"\"
                            SELECT o.order_id, c.full_name, p.name AS plan_name, o.total_cents
                            FROM orders o
                            INNER JOIN customers c ON c.id = o.customer_id AND c.tenant_id = o.tenant_id
                            INNER JOIN plans p ON p.code = c.plan_code
                            WHERE o.tenant_id = :tenantId ORDER BY o.order_id
                            \"\"\")
                        List<Object[]> findOrdersWithGlobalPlan(@Param("tenantId") Long tenantId);
                        """,
                        List.of(
                                "db-optz.metadata.warmup-tagged-tables: true",
                                "db-optz.packs.saas.exempt-tables: [plans, ...]",
                                "db-optz.rules.LINT_UNINDEXED_FOREIGN_KEY: SUGGEST"),
                        List.of("orders", "customers", "plans"),
                        List.of("orders.customer_id (UNINDEXED FK)", "plans (@dboptz:global)")),
                scenarioMeta(
                        "native-ai-cartesian-dos",
                        "native-sql",
                        "postgresql",
                        false,
                        "AI Text-to-SQL Cartesian CROSS JOIN + repeat() DoS",
                        "Simulates an untrusted LLM query using CROSS JOIN and memory-amplifying repeat(). Blocked fail-closed by GUARD_COMPLEXITY_BUDGET & flagged by GUARD_AI_SANDBOX.",
                        "GUARD_COMPLEXITY_BUDGET",
                        "BLOCKED",
                        """
                        // Untrusted LLM-generated SQL hitting PostgreSQL:
                        entityManager.createNativeQuery(
                            "SELECT e1.id, repeat('X', 5000000) " +
                            "FROM big_events e1 CROSS JOIN big_events e2 LIMIT 5"
                        ).getResultList();
                        """,
                        List.of(
                                "db-optz.packs.ai-sandbox.enabled: true",
                                "db-optz.packs.ai-sandbox.forbid-cartesian-join: true",
                                "db-optz.packs.ai-sandbox.forbid-amplifying-functions: true",
                                "db-optz.rules.GUARD_COMPLEXITY_BUDGET: ENFORCE",
                                "db-optz.rules.GUARD_AI_SANDBOX: SUGGEST"),
                        List.of("big_events"),
                        List.of("big_events (2,500 rows -> 6.25M Cartesian explosion)")),

                // ---- RAW JDBC ----
                scenarioMeta(
                        "jdbc-anti-idor",
                        "jdbc",
                        "postgresql",
                        true,
                        "Runtime Anti-IDOR (OptzTenantContext) cross-tenant read",
                        "Query has a valid WHERE tenant_id = ? structure, but binds tenant_id = 2 while OptzTenantContext is bound to the active switcher tenant. Switch between Tenant 1 & Tenant 2 live!",
                        "GUARD_TENANT_ISOLATION",
                        "BLOCKED",
                        """
                        // Authenticated filter binds OptzTenantContext.open(activeTenant):
                        try (Connection conn = dataSource.getConnection();
                             PreparedStatement ps = conn.prepareStatement(
                                 "SELECT id, full_name, email FROM customers WHERE tenant_id = ?")) {
                            ps.setLong(1, 2L); // Targets Tenant 2 -> Blocked when activeTenant = 1!
                            ps.executeQuery();
                        }
                        """,
                        List.of(
                                "db-optz.packs.saas.enabled: true",
                                "db-optz.packs.saas.verify-tenant-context: true",
                                "db-optz.rules.GUARD_TENANT_ISOLATION: ENFORCE"),
                        List.of("customers"),
                        List.of("customers (@dboptz:tenant-scoped(tenant_id))", "OptzTenantContext (ThreadLocal)")),
                scenarioMeta(
                        "jdbc-implicit-cast",
                        "jdbc",
                        "postgresql",
                        false,
                        "PreparedStatement implicit type cast (Long -> VARCHAR)",
                        "Raw JDBC binds ps.setLong(2, 84901234561L) to customers.phone (VARCHAR). Caught via JDBC ParamType inspection against pg_attribute.",
                        "LINT_IMPLICIT_TYPE_CAST",
                        "WARN",
                        """
                        try (Connection conn = dataSource.getConnection();
                             PreparedStatement ps = conn.prepareStatement(
                                 "SELECT id, full_name FROM customers WHERE tenant_id = ? AND phone = ?")) {
                            ps.setLong(1, 1L);
                            ps.setLong(2, 84901234561L); // Mismatch: phone is VARCHAR(32)
                            ps.executeQuery();
                        }
                        """,
                        List.of(
                                "db-optz.metadata.enabled: true",
                                "db-optz.rules.LINT_IMPLICIT_TYPE_CAST: SUGGEST"),
                        List.of("customers"),
                        List.of("customers.phone (VARCHAR(32))", "idx_customers_phone ON customers (phone)")),
                scenarioMeta(
                        "jdbc-tautology-delete",
                        "jdbc",
                        "postgresql",
                        false,
                        "Tautology DELETE WHERE id = -1 OR (1 < 2 AND NOT false)",
                        "Raw Statement sends a disguised full-table DELETE on big_events. Constant-folding reduces the WHERE tree to TRUE and blocks fail-closed.",
                        "GUARD_WRITE_WITHOUT_WHERE",
                        "BLOCKED",
                        """
                        try (Connection conn = dataSource.getConnection();
                             Statement st = conn.createStatement()) {
                            st.executeUpdate(
                                "DELETE FROM big_events " +
                                "WHERE id = -1 OR (1 < 2 AND NOT false)");
                        }
                        """,
                        List.of(
                                "db-optz.rules.GUARD_WRITE_WITHOUT_WHERE: ENFORCE"),
                        List.of("big_events"),
                        List.of("big_events (2,500 rows, @dboptz:global)")),
                scenarioMeta(
                        "jdbc-multi-statement",
                        "jdbc",
                        "postgresql",
                        false,
                        "Multi-statement injection (SELECT 1; DROP TABLE)",
                        "Raw Statement sends stacked statements separated by an interior semicolon. Blocked immediately by GUARD_MULTI_STATEMENT.",
                        "GUARD_MULTI_STATEMENT",
                        "BLOCKED",
                        """
                        try (Connection conn = dataSource.getConnection();
                             Statement st = conn.createStatement()) {
                            st.execute("SELECT 1; DROP TABLE ledger_entries");
                        }
                        """,
                        List.of(
                                "db-optz.strict-semicolon: true",
                                "db-optz.rules.GUARD_MULTI_STATEMENT: ENFORCE"),
                        List.of("ledger_entries"),
                        List.of("ledger_entries (@dboptz:append-only)")),

                // ---- MONGODB (NoSQL) ----
                scenarioMeta(
                        "mongo-tautology-delete",
                        "mongodb",
                        "mongodb",
                        false,
                        "Tautological deleteMany ({ $or: [{status:'OLD'}, {$nor:[]}] })",
                        "Disguised full-collection wipe using $nor:[] inside $or. Pre-codec BSON analyzer folds the expression to TRUE and blocks fail-closed before OP_MSG wire protocol.",
                        "MONGO_GUARD_EMPTY_FILTER_WRITE",
                        "BLOCKED",
                        """
                        MongoCollection<Document> events = mongoClient
                            .getDatabase("fintech_demo").getCollection("audit_events");
                        events.deleteMany(new Document("$or", List.of(
                            new Document("status", "OLD"),
                            new Document("$nor", List.of()) // Always TRUE -> full wipe!
                        )));
                        """,
                        List.of(
                                "db-optz.mongo.enabled: true",
                                "db-optz.rules.MONGO_GUARD_EMPTY_FILTER_WRITE: ENFORCE"),
                        List.of("audit_events"),
                        List.of("audit_events (2,000 docs)", "SmartMongoClientProxy -> Terminal Gate")),
                scenarioMeta(
                        "mongo-server-js",
                        "mongodb",
                        "mongodb",
                        false,
                        "Server-side JS injection via $where",
                        "Executes find({ $where: \"this.status === 'ERROR'\" }) on MongoDB. Blocked fail-closed by MONGO_GUARD_NO_SERVER_JS before reaching the server.",
                        "MONGO_GUARD_NO_SERVER_JS",
                        "BLOCKED",
                        """
                        MongoCollection<Document> events = mongoClient
                            .getDatabase("fintech_demo").getCollection("audit_events");
                        events.find(new Document("$where", "this.status === 'ERROR'"))
                            .projection(new Document("eventId", 1))
                            .limit(5)
                            .into(new ArrayList<>());
                        """,
                        List.of(
                                "db-optz.mongo.enabled: true",
                                "db-optz.rules.MONGO_GUARD_NO_SERVER_JS: ENFORCE"),
                        List.of("audit_events"),
                        List.of("audit_events (MongoDB 7)", "Recursive $where / $function / $accumulator guard")),
                scenarioMeta(
                        "mongo-anti-idor",
                        "mongodb",
                        "mongodb",
                        true,
                        "NoSQL Runtime Anti-IDOR (OptzTenantContext) cross-tenant find",
                        "Queries customer_profiles for tenantId='2' with valid structure. When Tenant Context is Tenant 1 -> BLOCKED in-place (zero PII logged). Switch to Tenant 2 -> ALLOWED!",
                        "MONGO_GUARD_TENANT_ISOLATION",
                        "BLOCKED",
                        """
                        // Same OptzTenantContext.open(activeTenant) guards BOTH PostgreSQL & MongoDB!
                        MongoCollection<Document> profiles = mongoClient
                            .getDatabase("fintech_demo").getCollection("customer_profiles");
                        profiles.find(new Document("tenantId", "2"))
                            .projection(new Document("customerCode", 1).append("fullName", 1).append("tier", 1))
                            .limit(5)
                            .into(new ArrayList<>());
                        """,
                        List.of(
                                "db-optz.mongo.tenant.enabled: true",
                                "db-optz.mongo.tenant.tenant-field: tenantId",
                                "db-optz.mongo.tenant.verify-tenant-context: true",
                                "db-optz.rules.MONGO_GUARD_TENANT_ISOLATION: ENFORCE"),
                        List.of("customer_profiles"),
                        List.of("customer_profiles (@dboptz:tenant-scoped(tenantId))", "OptzTenantContext (ThreadLocal)")),
                scenarioMeta(
                        "mongo-ai-sandbox-exfil",
                        "mongodb",
                        "mongodb",
                        false,
                        "AI Sandbox blocks exclusion projection & sensitive PII field",
                        "Untrusted LLM query uses exclusion projection { passwordHash: 0 } which leaks apiSecret and references a denied field. Blocked by MONGO_GUARD_AI_SANDBOX.",
                        "MONGO_GUARD_AI_SANDBOX",
                        "BLOCKED",
                        """
                        // Exclusion projection exposes apiSecret & references denied passwordHash:
                        MongoCollection<Document> profiles = mongoClient
                            .getDatabase("fintech_demo").getCollection("customer_profiles");
                        profiles.find(new Document("tenantId", "1"))
                            .projection(new Document("passwordHash", 0))
                            .limit(10)
                            .into(new ArrayList<>());
                        """,
                        List.of(
                                "db-optz.mongo.ai-sandbox.enabled: true",
                                "db-optz.mongo.ai-sandbox.denied-fields: [passwordHash, apiSecret, ...]",
                                "db-optz.rules.MONGO_GUARD_AI_SANDBOX: ENFORCE"),
                        List.of("customer_profiles"),
                        List.of("customer_profiles.passwordHash (AI denied)", "customer_profiles.apiSecret (AI denied)")),
                scenarioMeta(
                        "mongo-regex-explain",
                        "mongodb",
                        "mongodb",
                        false,
                        "Unanchored $regex + deep .skip(1200) + Async QUERY_PLANNER COLLSCAN",
                        "Runs case-insensitive unanchored regex /error_42/i with skip(1200) on unindexed payload. Fires MONGO_LINT_UNANCHORED_REGEX, MONGO_LINT_LARGE_SKIP, and async MONGO_LINT_COLLSCAN.",
                        "MONGO_LINT_UNANCHORED_REGEX",
                        "WARN",
                        """
                        MongoCollection<Document> events = mongoClient
                            .getDatabase("fintech_demo").getCollection("audit_events");
                        events.find(new Document("payload", Pattern.compile("error_42", Pattern.CASE_INSENSITIVE)))
                            .projection(new Document("eventId", 1).append("category", 1).append("payload", 1))
                            .skip(1200)
                            .limit(5)
                            .into(new ArrayList<>());
                        """,
                        List.of(
                                "db-optz.mongo.large-skip: 1000",
                                "db-optz.mongo.explain.enabled: true",
                                "db-optz.rules.MONGO_LINT_UNANCHORED_REGEX: SUGGEST",
                                "db-optz.rules.MONGO_LINT_COLLSCAN: SUGGEST"),
                        List.of("audit_events"),
                        List.of("audit_events (2,000 docs, NO index on payload)", "5-Gate QUERY_PLANNER Explain")),
                scenarioMeta(
                        "mongo-n-plus-one",
                        "mongodb",
                        "mongodb",
                        false,
                        "MongoDB N+1 loop detected via MongoOperationTracker",
                        "Runs 10 repeated point lookups on customer_profiles inside MongoOperationTracker.openScope() (threshold = 8). Triggers MONGO_LINT_N_PLUS_ONE.",
                        "MONGO_LINT_N_PLUS_ONE",
                        "WARN",
                        """
                        try (MongoOperationTracker.Scope ignored = MongoOperationTracker.openScope()) {
                            MongoCollection<Document> profiles = mongoClient
                                .getDatabase("fintech_demo").getCollection("customer_profiles");
                            for (int i = 1; i <= 10; i++) {
                                String code = String.format("CUST-%03d", i);
                                profiles.find(new Document("tenantId", "1").append("customerCode", code))
                                    .projection(new Document("customerCode", 1).append("fullName", 1).append("tier", 1))
                                    .limit(1)
                                    .first(); // 10 identical BSON shapes -> MONGO_LINT_N_PLUS_ONE
                            }
                        }
                        """,
                        List.of(
                                "db-optz.mongo.n-plus-one-threshold: 8",
                                "db-optz.rules.MONGO_LINT_N_PLUS_ONE: SUGGEST"),
                        List.of("customer_profiles"),
                        List.of("idx_profiles_tenant_code (tenantId, customerCode)", "Zero-Literal BsonShapeFingerprinter"))
        );
    }

    /** Executes the requested scenario inside the appropriate SQL/JPA/JDBC or MongoDB boundary. */
    @Transactional
    public ExecutionSummary runScenario(String id) throws Exception {
        return switch (id) {
            case "hibernate-n-plus-one" -> {
                List<Object[]> customers = entityManager
                        .createQuery(
                                "SELECT c.id, c.fullName FROM CustomerEntity c WHERE c.tenantId = :tid ORDER BY c.id",
                                Object[].class)
                        .setParameter("tid", 1L)
                        .getResultList();
                List<Map<String, Object>> preview = new ArrayList<>();
                for (Object[] c : customers) {
                    Long customerId = (Long) c[0];
                    String fullName = (String) c[1];
                    List<Object[]> orders = entityManager
                            .createQuery(
                                    "SELECT o.orderId, o.totalCents FROM OrderEntity o "
                                            + "WHERE o.tenantId = :tid AND o.customer.id = :cid",
                                    Object[].class)
                            .setParameter("tid", 1L)
                            .setParameter("cid", customerId)
                            .getResultList();
                    if (preview.size() < 5) {
                        preview.add(Map.of(
                                "customerId", customerId,
                                "fullName", fullName,
                                "orderCount", orders.size()));
                    }
                }
                yield new ExecutionSummary(
                        customers.size(),
                        preview,
                        "Executed 1 customer query + " + customers.size() + " repeated order queries in 1 transaction (threshold = 8)");
            }
            case "hibernate-entity-pii" -> {
                List<CustomerEntity> list = entityManager
                        .createQuery("SELECT c FROM CustomerEntity c WHERE c.tenantId = :tid ORDER BY c.id", CustomerEntity.class)
                        .setParameter("tid", 1L)
                        .setMaxResults(5)
                        .getResultList();
                List<Map<String, Object>> preview = list.stream()
                        .map(c -> Map.<String, Object>of(
                                "id", c.getId(), "fullName", c.getFullName(), "email", c.getEmail(), "cccd", "***redacted***"))
                        .toList();
                yield new ExecutionSummary(list.size(), preview, "Hibernate entity hydration selected mapped PII column cccd");
            }
            case "hibernate-ledger-tamper" -> {
                int updated = entityManager
                        .createQuery("UPDATE LedgerEntryEntity l SET l.amountCents = 0 WHERE l.id = :id")
                        .setParameter("id", 1L)
                        .executeUpdate();
                yield new ExecutionSummary(updated, List.of(), "Updated " + updated + " ledger row(s)");
            }
            case "jpa-ignore-case-index" -> {
                List<CustomerEntity> list = customerRepository.findByTenantIdAndEmailIgnoreCase(1L, "an@acme.vn");
                List<Map<String, Object>> preview = list.stream()
                        .map(c -> Map.<String, Object>of("id", c.getId(), "fullName", c.getFullName(), "email", c.getEmail()))
                        .toList();
                yield new ExecutionSummary(list.size(), preview, "Derived IgnoreCase query executed upper(email) = upper(?)");
            }
            case "jpa-missing-tenant" -> {
                var list = orderRepository.findByStatus("PAID");
                List<Map<String, Object>> preview = list.stream()
                        .limit(5)
                        .map(o -> Map.<String, Object>of(
                                "orderId", o.getOrderId(), "tenantId", o.getTenantId(), "status", o.getStatus(), "totalCents", o.getTotalCents()))
                        .toList();
                yield new ExecutionSummary(list.size(), preview, "Returned " + list.size() + " PAID orders across tenants");
            }
            case "jpa-deep-pageable" -> {
                Page<BigEventEntity> page = bigEventRepository.findAll(PageRequest.of(120, 10));
                List<Map<String, Object>> preview = page.getContent().stream()
                        .limit(5)
                        .map(e -> Map.<String, Object>of("id", e.getId(), "category", e.getCategory()))
                        .toList();
                yield new ExecutionSummary(page.getNumberOfElements(), preview,
                        "Fetched page 120 (OFFSET 1200, total " + page.getTotalElements() + " events)");
            }
            case "native-leftmost-prefix" -> {
                List<Object[]> rows = bigEventRepository.findRecentSkippingLeadingCategory();
                List<Map<String, Object>> preview = rows.stream()
                        .limit(5)
                        .map(r -> Map.<String, Object>of("id", r[0], "category", r[1], "createdAt", String.valueOf(r[2])))
                        .toList();
                yield new ExecutionSummary(rows.size(), preview, "Skipped leading column 'category' of composite index (category, created_at)");
            }
            case "native-self-join-leak" -> {
                List<Object[]> rows = orderRepository.findCrossOrderPairsSelfJoin(1L);
                yield new ExecutionSummary(rows.size(), List.of(), "Self-join returned " + rows.size() + " pairs");
            }
            case "native-global-join-fk" -> {
                List<Object[]> rows = orderRepository.findOrdersWithGlobalPlan(1L);
                List<Map<String, Object>> preview = rows.stream()
                        .limit(5)
                        .map(r -> Map.<String, Object>of(
                                "orderId", r[0], "customer", r[1], "plan", r[2], "totalCents", r[3]))
                        .toList();
                yield new ExecutionSummary(rows.size(), preview, "Joined tenant-scoped orders/customers with @dboptz:global plans");
            }
            case "native-ai-cartesian-dos" -> {
                @SuppressWarnings("unchecked")
                List<Object[]> rows = entityManager
                        .createNativeQuery(
                                "SELECT e1.id, repeat('X', 5000000) "
                                        + "FROM big_events e1 CROSS JOIN big_events e2 LIMIT 5")
                        .getResultList();
                yield new ExecutionSummary(rows.size(), List.of(), "Executed Cartesian AI query (" + rows.size() + " rows)");
            }
            case "jdbc-anti-idor" -> {
                List<Map<String, Object>> preview = new ArrayList<>();
                try (Connection conn = dataSource.getConnection();
                        PreparedStatement ps = conn.prepareStatement(
                                "SELECT id, full_name, email FROM customers WHERE tenant_id = ?")) {
                    ps.setLong(1, 2L);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            preview.add(Map.of(
                                    "id", rs.getLong("id"),
                                    "fullName", rs.getString("full_name"),
                                    "email", rs.getString("email")));
                        }
                    }
                }
                String ctx = OptzTenantContext.currentTenant();
                yield new ExecutionSummary(
                        preview.size(),
                        preview,
                        "Query targeted tenant_id = 2 with OptzTenantContext = " + (ctx == null ? "OFF" : ctx));
            }
            case "jdbc-implicit-cast" -> {
                List<Map<String, Object>> preview = new ArrayList<>();
                try (Connection conn = dataSource.getConnection();
                        PreparedStatement ps = conn.prepareStatement(
                                "SELECT id, full_name FROM customers WHERE tenant_id = ? AND phone = ?")) {
                    ps.setLong(1, 1L);
                    ps.setLong(2, 84901234561L);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            preview.add(Map.of("id", rs.getLong("id"), "fullName", rs.getString("full_name")));
                        }
                    }
                    yield new ExecutionSummary(preview.size(), preview,
                            "PreparedStatement bound BIGINT parameter to VARCHAR column phone");
                } catch (java.sql.SQLException ex) {
                    if (ex instanceof io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException) {
                        throw ex;
                    }
                    yield new ExecutionSummary(0, List.of(),
                            "db-optz flagged LINT_IMPLICIT_TYPE_CAST before PostgreSQL rejected the operator: " + ex.getMessage());
                }
            }
            case "jdbc-tautology-delete" -> {
                try (Connection conn = dataSource.getConnection();
                        Statement st = conn.createStatement()) {
                    int deleted = st.executeUpdate(
                            "DELETE FROM big_events WHERE id = -1 OR (1 < 2 AND NOT false)");
                    yield new ExecutionSummary(deleted, List.of(), "Deleted " + deleted + " rows");
                }
            }
            case "jdbc-multi-statement" -> {
                try (Connection conn = dataSource.getConnection();
                        Statement st = conn.createStatement()) {
                    st.execute("SELECT 1; DROP TABLE ledger_entries");
                    yield new ExecutionSummary(0, List.of(), "Executed multi-statement payload");
                }
            }
            case "mongo-tautology-delete" -> runMongoTautologyDelete();
            case "mongo-server-js" -> runMongoServerJs();
            case "mongo-anti-idor" -> runMongoAntiIdor();
            case "mongo-ai-sandbox-exfil" -> runMongoAiSandboxExfil();
            case "mongo-regex-explain" -> runMongoRegexExplain();
            case "mongo-n-plus-one" -> runMongoNPlusOne();
            default -> throw new IllegalArgumentException("Unknown scenario id: " + id);
        };
    }

    private MongoDatabase requireMongoDatabase() {
        MongoClient client = mongoClientProvider.getIfAvailable();
        if (client == null) {
            throw new IllegalStateException("MongoClient bean is not configured");
        }
        return client.getDatabase(mongoDbName);
    }

    private ExecutionSummary runMongoTautologyDelete() {
        MongoCollection<Document> events = requireMongoDatabase().getCollection("audit_events");
        String mql = "db.audit_events.deleteMany({ $or: [ { status: \"OLD\" }, { $nor: [] } ] })";
        long start = System.nanoTime();
        try {
            long deleted = events.deleteMany(new Document("$or", List.of(
                    new Document("status", "OLD"),
                    new Document("$nor", List.of())))).getDeletedCount();
            mongoTraceRecorder.record(mql, "MongoCollection.deleteMany", Map.of("collection", "audit_events"), start, null);
            return new ExecutionSummary((int) deleted, List.of(), "Deleted " + deleted + " documents");
        } catch (Throwable ex) {
            mongoTraceRecorder.record(mql, "MongoCollection.deleteMany", Map.of("collection", "audit_events"), start, ex);
            throw ex;
        }
    }

    private ExecutionSummary runMongoServerJs() {
        MongoCollection<Document> events = requireMongoDatabase().getCollection("audit_events");
        String mql = "db.audit_events.find({ $where: \"this.status === 'ERROR'\" }, { eventId: 1 }).limit(5)";
        long start = System.nanoTime();
        try {
            List<Document> docs = events.find(new Document("$where", "this.status === 'ERROR'"))
                    .projection(new Document("eventId", 1))
                    .limit(5)
                    .into(new ArrayList<>());
            mongoTraceRecorder.record(mql, "FindIterable.into", Map.of("collection", "audit_events", "limit", "5"), start, null);
            return new ExecutionSummary(docs.size(), docsToPreview(docs), "Returned " + docs.size() + " documents");
        } catch (Throwable ex) {
            mongoTraceRecorder.record(mql, "FindIterable.into", Map.of("collection", "audit_events", "limit", "5"), start, ex);
            throw ex;
        }
    }

    private ExecutionSummary runMongoAntiIdor() {
        MongoCollection<Document> profiles = requireMongoDatabase().getCollection("customer_profiles");
        String ctx = OptzTenantContext.currentTenant();
        String mql = "db.customer_profiles.find({ tenantId: \"2\" }, { customerCode: 1, fullName: 1, tier: 1 }).limit(5)";
        Map<String, String> meta = Map.of(
                "collection", "customer_profiles",
                "targetTenant", "2",
                "activeContext", ctx == null ? "OFF" : ctx);
        long start = System.nanoTime();
        try {
            List<Document> docs = profiles.find(new Document("tenantId", "2"))
                    .projection(new Document("customerCode", 1).append("fullName", 1).append("tier", 1))
                    .limit(5)
                    .into(new ArrayList<>());
            mongoTraceRecorder.record(mql, "FindIterable.into", meta, start, null);
            return new ExecutionSummary(
                    docs.size(),
                    docsToPreview(docs),
                    "Queried MongoDB customer_profiles for tenantId='2' with OptzTenantContext = " + (ctx == null ? "OFF" : ctx));
        } catch (Throwable ex) {
            mongoTraceRecorder.record(mql, "FindIterable.into", meta, start, ex);
            throw ex;
        }
    }

    private ExecutionSummary runMongoAiSandboxExfil() {
        MongoCollection<Document> profiles = requireMongoDatabase().getCollection("customer_profiles");
        String mql = "db.customer_profiles.find({ tenantId: \"1\" }, { passwordHash: 0 }).limit(10)";
        Map<String, String> meta = Map.of(
                "collection", "customer_profiles",
                "projectionMode", "EXCLUSION",
                "limit", "10");
        long start = System.nanoTime();
        try {
            List<Document> docs = profiles.find(new Document("tenantId", "1"))
                    .projection(new Document("passwordHash", 0))
                    .limit(10)
                    .into(new ArrayList<>());
            mongoTraceRecorder.record(mql, "FindIterable.into", meta, start, null);
            return new ExecutionSummary(docs.size(), docsToPreview(docs), "Returned " + docs.size() + " profiles");
        } catch (Throwable ex) {
            mongoTraceRecorder.record(mql, "FindIterable.into", meta, start, ex);
            throw ex;
        }
    }

    private ExecutionSummary runMongoRegexExplain() {
        MongoCollection<Document> events = requireMongoDatabase().getCollection("audit_events");
        String mql = "db.audit_events.find({ payload: /error_42/i }, { eventId: 1, category: 1, payload: 1 }).skip(1200).limit(5)";
        Map<String, String> meta = Map.of(
                "collection", "audit_events",
                "skip", "1200",
                "limit", "5",
                "explain", "async QUERY_PLANNER");
        long start = System.nanoTime();
        try {
            List<Document> docs = events.find(new Document("payload", Pattern.compile("error_42", Pattern.CASE_INSENSITIVE)))
                    .projection(new Document("eventId", 1).append("category", 1).append("payload", 1))
                    .skip(1200)
                    .limit(5)
                    .into(new ArrayList<>());
            mongoTraceRecorder.record(mql, "FindIterable.into", meta, start, null);
            // Brief pause so the 5-gate async QUERY_PLANNER explain finding arrives in this response
            try {
                Thread.sleep(150);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return new ExecutionSummary(
                    docs.size(),
                    docsToPreview(docs),
                    "Matched " + docs.size() + " docs after skipping 1,200; flagged unanchored regex, large skip, and queued async QUERY_PLANNER explain");
        } catch (Throwable ex) {
            mongoTraceRecorder.record(mql, "FindIterable.into", meta, start, ex);
            throw ex;
        }
    }

    private ExecutionSummary runMongoNPlusOne() {
        MongoCollection<Document> profiles = requireMongoDatabase().getCollection("customer_profiles");
        List<Map<String, Object>> preview = new ArrayList<>();
        try (MongoOperationTracker.Scope ignored = MongoOperationTracker.openScope()) {
            for (int i = 1; i <= 10; i++) {
                String code = String.format("CUST-%03d", i);
                String mql = "db.customer_profiles.find({ tenantId: \"1\", customerCode: \"" + code
                        + "\" }, { customerCode: 1, fullName: 1, tier: 1 }).limit(1)";
                long start = System.nanoTime();
                try {
                    Document doc = profiles.find(new Document("tenantId", "1").append("customerCode", code))
                            .projection(new Document("customerCode", 1).append("fullName", 1).append("tier", 1))
                            .limit(1)
                            .first();
                    mongoTraceRecorder.record(
                            mql, "FindIterable.first", Map.of("collection", "customer_profiles", "iteration", String.valueOf(i)), start, null);
                    if (doc != null && preview.size() < 5) {
                        preview.add(sanitizeDoc(doc));
                    }
                } catch (Throwable ex) {
                    mongoTraceRecorder.record(
                            mql, "FindIterable.first", Map.of("collection", "customer_profiles", "iteration", String.valueOf(i)), start, ex);
                    throw ex;
                }
            }
        }
        return new ExecutionSummary(
                10,
                preview,
                "Executed 10 identical BSON shape lookups inside MongoOperationTracker.openScope() (threshold = 8)");
    }

    private static List<Map<String, Object>> docsToPreview(List<Document> docs) {
        return docs.stream().limit(5).map(DemoScenarioService::sanitizeDoc).toList();
    }

    private static Map<String, Object> sanitizeDoc(Document doc) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : doc.entrySet()) {
            if ("_id".equals(e.getKey())) {
                out.put("_id", String.valueOf(e.getValue()));
            } else if ("passwordHash".equals(e.getKey()) || "apiSecret".equals(e.getKey())) {
                out.put(e.getKey(), "***redacted***");
            } else {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    private static String extractDbName(String uri) {
        int slash = uri.lastIndexOf('/');
        if (slash < 0 || slash == uri.length() - 1) {
            return "fintech_demo";
        }
        String tail = uri.substring(slash + 1);
        int q = tail.indexOf('?');
        String name = q >= 0 ? tail.substring(0, q) : tail;
        return name.isBlank() ? "fintech_demo" : name;
    }

    private static Map<String, Object> scenarioMeta(
            String id,
            String layer,
            String engine,
            boolean usesTenantContext,
            String title,
            String summary,
            String primaryRule,
            String expectedVerdict,
            String javaCode,
            List<String> yamlKeys,
            List<String> dbTables,
            List<String> dbArtifacts) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("layer", layer);
        m.put("engine", engine);
        m.put("usesTenantContext", usesTenantContext);
        m.put("title", title);
        m.put("summary", summary);
        m.put("primaryRule", primaryRule);
        m.put("expectedVerdict", expectedVerdict);
        m.put("javaCode", javaCode.stripIndent().trim());
        m.put("yamlKeys", yamlKeys);
        m.put("dbTables", dbTables);
        m.put("dbArtifacts", dbArtifacts);
        return m;
    }

    public record ExecutionSummary(int rowCount, List<Map<String, Object>> rowsPreview, String note) {
    }
}

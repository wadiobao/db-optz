package io.github.wadiobao.sqloptz.demo;

import io.github.wadiobao.sqloptz.demo.entity.BigEventEntity;
import io.github.wadiobao.sqloptz.demo.entity.CustomerEntity;
import io.github.wadiobao.sqloptz.demo.repo.BigEventRepository;
import io.github.wadiobao.sqloptz.demo.repo.CustomerRepository;
import io.github.wadiobao.sqloptz.demo.repo.OrderRepository;
import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Executes 12 real PostgreSQL scenarios across Hibernate ({@link EntityManager}/HQL), Spring Data
 * JPA ({@code JpaRepository}), Native SQL ({@code nativeQuery = true}), and raw JDBC
 * ({@link DataSource}/{@link PreparedStatement}/{@link Statement}) so every query passes through
 * {@code SmartDataSourceProxy}.
 */
@Service
public class DemoScenarioService {

    private final EntityManager entityManager;
    private final CustomerRepository customerRepository;
    private final OrderRepository orderRepository;
    private final BigEventRepository bigEventRepository;
    private final DataSource dataSource;

    public DemoScenarioService(
            EntityManager entityManager,
            CustomerRepository customerRepository,
            OrderRepository orderRepository,
            BigEventRepository bigEventRepository,
            DataSource dataSource) {
        this.entityManager = entityManager;
        this.customerRepository = customerRepository;
        this.orderRepository = orderRepository;
        this.bigEventRepository = bigEventRepository;
        this.dataSource = dataSource;
    }

    /** Catalog describing every interactive scenario, its Java source, YAML keys, and DB artifacts. */
    public List<Map<String, Object>> scenarioCatalog() {
        return List.of(
                // ---- HIBERNATE ----
                scenarioMeta(
                        "hibernate-n-plus-one",
                        "hibernate",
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
                                "sql-optz.transaction.enabled: true",
                                "sql-optz.transaction.n-plus-one-threshold: 8",
                                "sql-optz.rules.LINT_N_PLUS_ONE: SUGGEST"),
                        List.of("customers", "orders"),
                        List.of("customers.id (PK)", "orders.customer_id (unindexed FK -> customers.id)")),
                scenarioMeta(
                        "hibernate-entity-pii",
                        "hibernate",
                        "Full Entity HQL reads hidden PII column",
                        "Developer queries CustomerEntity without writing SQL. Hibernate selects every mapped column including cccd (@sqloptz:pii), caught automatically.",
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
                                "sql-optz.packs.fintech.pii-enabled: true",
                                "sql-optz.packs.fintech.pii-blocking: false",
                                "sql-optz.rules.LINT_PII_COLUMN_ACCESS: SUGGEST"),
                        List.of("customers"),
                        List.of("customers.cccd (@sqloptz:pii)", "customers (@sqloptz:tenant-scoped(tenant_id))")),
                scenarioMeta(
                        "hibernate-ledger-tamper",
                        "hibernate",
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
                                "sql-optz.packs.fintech.ledger-tables: [ledger_entries]",
                                "sql-optz.packs.fintech.use-schema-tags: true",
                                "sql-optz.rules.GUARD_LEDGER_APPEND_ONLY: ENFORCE"),
                        List.of("ledger_entries"),
                        List.of("ledger_entries (@sqloptz:append-only)")),

                // ---- SPRING DATA JPA ----
                scenarioMeta(
                        "jpa-ignore-case-index",
                        "spring-jpa",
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
                                "sql-optz.metadata.enabled: true",
                                "sql-optz.rules.LINT_FUNCTION_ON_INDEXED_COLUMN: SUGGEST",
                                "sql-optz.rules.LINT_PII_COLUMN_ACCESS: SUGGEST"),
                        List.of("customers"),
                        List.of("idx_customers_email ON customers (email)", "customers.cccd (@sqloptz:pii)")),
                scenarioMeta(
                        "jpa-missing-tenant",
                        "spring-jpa",
                        "Derived method omits tenant_id",
                        "Developer writes orderRepository.findByStatus(\"PAID\") and forgets TenantId. SaaS pack blocks cross-tenant read before PostgreSQL.",
                        "GUARD_TENANT_ISOLATION",
                        "BLOCKED",
                        """
                        // Missing TenantId in derived Spring Data JPA query:
                        List<OrderEntity> leaked = orderRepository.findByStatus("PAID");
                        """,
                        List.of(
                                "sql-optz.packs.saas.enabled: true",
                                "sql-optz.packs.saas.tenant-column: tenant_id",
                                "sql-optz.packs.saas.tenant-tables: [customers, orders]",
                                "sql-optz.rules.GUARD_TENANT_ISOLATION: ENFORCE"),
                        List.of("orders"),
                        List.of("orders (@sqloptz:tenant-scoped(tenant_id))")),
                scenarioMeta(
                        "jpa-deep-pageable",
                        "spring-jpa",
                        "Pageable deep OFFSET pagination",
                        "bigEventRepository.findAll(PageRequest.of(120, 10)) emits OFFSET 1200 LIMIT 10 (> large-offset: 1000) and suggests O(log N) keyset pagination.",
                        "LINT_LARGE_OFFSET",
                        "WARN",
                        """
                        // Spring Data JPA Pageable at page 120 (OFFSET 1200):
                        Page<BigEventEntity> page = bigEventRepository.findAll(PageRequest.of(120, 10));
                        """,
                        List.of(
                                "sql-optz.lint.large-offset: 1000",
                                "sql-optz.rules.LINT_LARGE_OFFSET: SUGGEST"),
                        List.of("big_events"),
                        List.of("big_events (2,500 rows, @sqloptz:global)")),

                // ---- NATIVE SQL ----
                scenarioMeta(
                        "native-leftmost-prefix",
                        "native-sql",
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
                                "sql-optz.rules.LINT_INDEX_LEFTMOST_PREFIX: SUGGEST",
                                "sql-optz.explain.enabled: true",
                                "sql-optz.explain.min-rows-threshold: 1000"),
                        List.of("big_events"),
                        List.of("idx_big_events_cat_created (category, created_at DESC)", "big_events (2,500 rows)")),
                scenarioMeta(
                        "native-self-join-leak",
                        "native-sql",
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
                                "sql-optz.packs.saas.enabled: true",
                                "sql-optz.rules.GUARD_TENANT_ISOLATION: ENFORCE"),
                        List.of("orders"),
                        List.of("orders (@sqloptz:tenant-scoped(tenant_id))")),
                scenarioMeta(
                        "native-global-join-fk",
                        "native-sql",
                        "Tenant + @sqloptz:global join with unindexed FK",
                        "Joins tenant-isolated orders + customers with @sqloptz:global plans. Passes tenant isolation, while flagging missing index on orders.customer_id FK.",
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
                                "sql-optz.metadata.warmup-tagged-tables: true",
                                "sql-optz.packs.saas.exempt-tables: [plans, ...]",
                                "sql-optz.rules.LINT_UNINDEXED_FOREIGN_KEY: SUGGEST"),
                        List.of("orders", "customers", "plans"),
                        List.of("orders.customer_id (UNINDEXED FK)", "plans (@sqloptz:global)")),

                // ---- RAW JDBC ----
                scenarioMeta(
                        "jdbc-implicit-cast",
                        "jdbc",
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
                                "sql-optz.metadata.enabled: true",
                                "sql-optz.rules.LINT_IMPLICIT_TYPE_CAST: SUGGEST"),
                        List.of("customers"),
                        List.of("customers.phone (VARCHAR(32))", "idx_customers_phone ON customers (phone)")),
                scenarioMeta(
                        "jdbc-tautology-delete",
                        "jdbc",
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
                                "sql-optz.rules.GUARD_WRITE_WITHOUT_WHERE: ENFORCE"),
                        List.of("big_events"),
                        List.of("big_events (2,500 rows, @sqloptz:global)")),
                scenarioMeta(
                        "jdbc-multi-statement",
                        "jdbc",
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
                                "sql-optz.strict-semicolon: true",
                                "sql-optz.rules.GUARD_MULTI_STATEMENT: ENFORCE"),
                        List.of("ledger_entries"),
                        List.of("ledger_entries (@sqloptz:append-only)"))
        );
    }

    /** Executes the requested scenario inside the appropriate Spring/JPA/JDBC boundary. */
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
                yield new ExecutionSummary(rows.size(), preview, "Joined tenant-scoped orders/customers with @sqloptz:global plans");
            }
            case "jdbc-implicit-cast" -> {
                List<Map<String, Object>> preview = new ArrayList<>();
                try (Connection conn = dataSource.getConnection();
                        PreparedStatement ps = conn.prepareStatement(
                                "SELECT id, full_name FROM customers WHERE tenant_id = ? AND phone = ?")) {
                    // Bind Long against VARCHAR column: sql-optz flags ParamType.INTEGER vs VARCHAR immediately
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
                    if (ex instanceof io.github.wadiobao.sqloptz.api.SqlGuardViolationException) {
                        throw ex;
                    }
                    // In SUGGEST mode, sql-optz warns via LINT_IMPLICIT_TYPE_CAST and PostgreSQL rejects the mismatched operator
                    yield new ExecutionSummary(0, List.of(),
                            "sql-optz flagged LINT_IMPLICIT_TYPE_CAST before PostgreSQL rejected the operator: " + ex.getMessage());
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
            default -> throw new IllegalArgumentException("Unknown scenario id: " + id);
        };
    }

    private static Map<String, Object> scenarioMeta(
            String id,
            String layer,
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

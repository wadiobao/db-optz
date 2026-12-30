package io.github.wadiobao.dboptz.demo;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import javax.sql.DataSource;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.orm.jpa.EntityManagerFactoryDependsOnPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/**
 * Idempotent startup bootstrapper allowing {@code db-optz-demo} to connect directly to existing
 * host PostgreSQL and MongoDB instances (zero extra DB Docker images!) and automatically seed
 * demo tables/collections once when empty — strictly via raw unproxied connections so seeding
 * never triggers guard findings or pollutes telemetry.
 */
@Configuration(proxyBeanMethods = false)
public class DemoDataBootstrap {

    private static final Logger LOG = LoggerFactory.getLogger(DemoDataBootstrap.class);

    /** Ensures PostgreSQL schema seeding completes before Hibernate {@code ddl-auto=validate}. */
    @Bean
    public static EntityManagerFactoryDependsOnPostProcessor demoBootstrapJpaDependency() {
        return new EntityManagerFactoryDependsOnPostProcessor("demoDatabaseSeeder");
    }

    /** Seeds PostgreSQL and MongoDB idempotently when {@code demo.auto-seed=true}. */
    @Bean("demoDatabaseSeeder")
    public Object demoDatabaseSeeder(
            DataSource dataSource,
            @Value("${demo.auto-seed:true}") boolean autoSeed,
            @Value("${spring.data.mongodb.uri:mongodb://localhost:27017/fintech_demo}") String mongoUri) {
        if (!autoSeed) {
            LOG.info("Demo auto-seed is disabled (demo.auto-seed=false)");
            return new Object();
        }
        seedPostgresIfEmpty(SqlTraceRecorder.unwrapRaw(dataSource));
        seedMongoIfEmpty(mongoUri);
        return new Object();
    }

    private static void seedPostgresIfEmpty(DataSource rawDataSource) {
        try (Connection conn = rawDataSource.getConnection()) {
            boolean exists;
            try (PreparedStatement ps = conn.prepareStatement("SELECT to_regclass('public.customers')");
                    ResultSet rs = ps.executeQuery()) {
                exists = rs.next() && rs.getString(1) != null;
            }
            if (exists) {
                LOG.info("PostgreSQL demo tables already exist — skipping auto-seed");
                return;
            }
            LOG.info("Seeding PostgreSQL demo schema & sample data from classpath:demo-init.sql ...");
            ScriptUtils.executeSqlScript(conn, new ClassPathResource("demo-init.sql"));
            LOG.info("PostgreSQL demo schema seeded successfully");
        } catch (Exception ex) {
            LOG.warn("PostgreSQL auto-seed skipped/failed: {}", ex.getMessage());
        }
    }

    private static void seedMongoIfEmpty(String mongoUri) {
        String dbName = extractDbName(mongoUri);
        try (MongoClient rawClient = MongoClients.create(mongoUri)) {
            MongoDatabase db = rawClient.getDatabase(dbName);
            MongoCollection<Document> profiles = db.getCollection("customer_profiles");
            if (profiles.estimatedDocumentCount() > 0) {
                LOG.info("MongoDB '{}' demo collections already seeded — skipping auto-seed", dbName);
                return;
            }
            LOG.info("Seeding MongoDB '{}' demo collections & ESR indexes ...", dbName);
            profiles.insertMany(List.of(
                    profile("1", "CUST-001", "Nguyen Van An", "an@acme.vn", "PRO", 450_000L, List.of("vip", "fintech"), "2026-01-10T08:00:00Z"),
                    profile("1", "CUST-002", "Tran Thi Binh", "binh@acme.vn", "PRO", 290_000L, List.of("saas"), "2026-01-12T09:30:00Z"),
                    profile("1", "CUST-003", "Le Minh Cuong", "cuong@acme.vn", "ENTERPRISE", 1_250_000L, List.of("enterprise", "priority"), "2026-01-15T11:15:00Z"),
                    profile("1", "CUST-004", "Pham Gia Dung", "dung@acme.vn", "FREE", 50_000L, List.of("trial"), "2026-01-18T14:00:00Z"),
                    profile("1", "CUST-005", "Hoang Yen Em", "em@acme.vn", "PRO", 310_000L, List.of("saas", "billing"), "2026-01-20T16:45:00Z"),
                    profile("1", "CUST-006", "Vu Quoc Phong", "phong@acme.vn", "PRO", 420_000L, List.of("fintech"), "2026-01-22T07:20:00Z"),
                    profile("1", "CUST-007", "Dang Thu Ha", "ha@acme.vn", "ENTERPRISE", 980_000L, List.of("enterprise"), "2026-01-25T10:10:00Z"),
                    profile("1", "CUST-008", "Bui Anh Khoa", "khoa@acme.vn", "FREE", 15_000L, List.of("trial"), "2026-01-28T13:50:00Z"),
                    profile("1", "CUST-009", "Do Thanh Lan", "lan@acme.vn", "PRO", 610_000L, List.of("vip"), "2026-02-01T09:05:00Z"),
                    profile("1", "CUST-010", "Ngo Duc Minh", "minh@acme.vn", "PRO", 540_000L, List.of("billing"), "2026-02-03T15:30:00Z"),
                    profile("2", "EXT-901", "External Tenant Corp", "ext@other.io", "ENTERPRISE", 9_900_000L, List.of("external", "confidential"), "2026-02-05T12:00:00Z")));

            profiles.createIndex(
                    new Document("tenantId", 1).append("createdAt", -1).append("balanceCents", 1),
                    new IndexOptions().name("idx_profiles_esr_tenant_created_balance"));
            profiles.createIndex(
                    new Document("tenantId", 1).append("customerCode", 1),
                    new IndexOptions().name("idx_profiles_tenant_code").unique(true));

            MongoCollection<Document> catalog = db.getCollection("product_catalog");
            if (catalog.estimatedDocumentCount() == 0) {
                catalog.insertMany(List.of(
                        new Document("sku", "PLAN-FREE").append("name", "Starter Free").append("monthlyCents", 0L).append("active", true),
                        new Document("sku", "PLAN-PRO").append("name", "Business Pro").append("monthlyCents", 4900L).append("active", true),
                        new Document("sku", "PLAN-ENT").append("name", "Enterprise Dedicated").append("monthlyCents", 29900L).append("active", true)));
                catalog.createIndex(new Document("sku", 1), new IndexOptions().name("idx_catalog_sku").unique(true));
            }

            MongoCollection<Document> events = db.getCollection("audit_events");
            if (events.estimatedDocumentCount() == 0) {
                long baseMs = Instant.parse("2026-02-01T00:00:00Z").toEpochMilli();
                List<Document> docs = new ArrayList<>(2_000);
                for (int i = 1; i <= 2_000; i++) {
                    docs.add(new Document("eventId", String.format("EVT-%05d", i))
                            .append("category", "svc_" + (i % 8))
                            .append("status", i % 15 == 0 ? "ERROR" : "OK")
                            .append("payload", (i % 25 == 0 ? "timeout_error_42_gateway_" : "normal_tx_payload_") + i)
                            .append("tags", List.of("k8s", "region-" + (i % 3), "shard-" + (i % 4)))
                            .append("createdAt", new Date(baseMs - i * 60_000L)));
                }
                events.insertMany(docs);
                events.createIndex(
                        new Document("category", 1).append("createdAt", -1),
                        new IndexOptions().name("idx_audit_category_created"));
            }
            LOG.info("MongoDB '{}' demo collections seeded successfully", dbName);
        } catch (Exception ex) {
            LOG.warn("MongoDB auto-seed skipped (MongoDB may not be running locally): {}", ex.getMessage());
        }
    }

    private static Document profile(
            String tenantId,
            String code,
            String fullName,
            String email,
            String tier,
            long balanceCents,
            List<String> tags,
            String createdIso) {
        return new Document("tenantId", tenantId)
                .append("customerCode", code)
                .append("fullName", fullName)
                .append("email", email)
                .append("tier", tier)
                .append("balanceCents", balanceCents)
                .append("passwordHash", "$2a$12$demoRedactedHash_" + code)
                .append("apiSecret", "sk_live_demo_" + code + "_redacted")
                .append("tags", tags)
                .append("createdAt", Date.from(Instant.parse(createdIso)));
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
}

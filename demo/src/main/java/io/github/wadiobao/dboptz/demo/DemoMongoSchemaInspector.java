package io.github.wadiobao.dboptz.demo;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Introspects live MongoDB 7 collections, indexes, document counts, and redacted sample documents
 * using a dedicated unproxied inspection client (never exposed as a Spring bean) so opening the
 * Schema Explorer never pollutes {@code db-optz-mongo} guard metrics or SIEM audit logs.
 */
@Component
public class DemoMongoSchemaInspector {

    private static final Logger LOG = LoggerFactory.getLogger(DemoMongoSchemaInspector.class);
    private static final List<String> DEMO_COLLECTIONS =
            List.of("customer_profiles", "audit_events", "product_catalog");
    private static final Set<String> REDACTED_FIELDS = Set.of("passwordHash", "apiSecret");

    private final MongoClient rawInspectionClient;
    private final String databaseName;

    public DemoMongoSchemaInspector(
            @Value("${spring.data.mongodb.uri:mongodb://localhost:27017/fintech_demo}") String mongoUri) {
        this.rawInspectionClient = MongoClients.create(mongoUri);
        this.databaseName = extractDatabaseName(mongoUri);
    }

    /** Returns live MongoDB collection metadata, indexes, governance policies, and sample docs. */
    public Map<String, Object> inspectMongoSchema() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("database", databaseName);
        try {
            MongoDatabase db = rawInspectionClient.getDatabase(databaseName);
            List<Map<String, Object>> collections = new ArrayList<>();
            for (String collName : DEMO_COLLECTIONS) {
                MongoCollection<Document> coll = db.getCollection(collName);
                long docCount = coll.estimatedDocumentCount();
                List<Map<String, Object>> indexes = new ArrayList<>();
                for (Document idx : coll.listIndexes()) {
                    Document keyDoc = idx.get("key", Document.class);
                    List<String> keys = new ArrayList<>();
                    if (keyDoc != null) {
                        for (Map.Entry<String, Object> entry : keyDoc.entrySet()) {
                            keys.add(entry.getKey() + ": " + entry.getValue());
                        }
                    }
                    Map<String, Object> idxMap = new LinkedHashMap<>();
                    idxMap.put("name", idx.getString("name"));
                    idxMap.put("unique", Boolean.TRUE.equals(idx.getBoolean("unique")));
                    idxMap.put("keys", keys);
                    indexes.add(idxMap);
                }

                List<Map<String, Object>> sampleDocs = new ArrayList<>();
                List<String> discoveredFields = new ArrayList<>();
                for (Document doc : coll.find().limit(5)) {
                    Map<String, Object> sanitized = new LinkedHashMap<>();
                    for (Map.Entry<String, Object> entry : doc.entrySet()) {
                        String key = entry.getKey();
                        if (!discoveredFields.contains(key)) {
                            discoveredFields.add(key);
                        }
                        if (REDACTED_FIELDS.contains(key)) {
                            sanitized.put(key, "***redacted***");
                        } else if ("_id".equals(key)) {
                            sanitized.put(key, String.valueOf(entry.getValue()));
                        } else {
                            sanitized.put(key, entry.getValue());
                        }
                    }
                    sampleDocs.add(sanitized);
                }

                Map<String, Object> collInfo = new LinkedHashMap<>();
                collInfo.put("name", collName);
                collInfo.put("estimatedDocuments", docCount);
                collInfo.put("governanceTags", governanceTagsFor(collName));
                collInfo.put("description", descriptionFor(collName));
                collInfo.put("fields", discoveredFields);
                collInfo.put("deniedAiFields", "customer_profiles".equals(collName)
                        ? List.of("passwordHash", "apiSecret")
                        : List.of());
                collInfo.put("indexes", indexes);
                collInfo.put("sampleDocuments", sampleDocs);
                collections.add(collInfo);
            }
            result.put("available", true);
            result.put("collections", collections);
        } catch (Exception ex) {
            LOG.warn("Unable to introspect MongoDB schema on database '{}': {}", databaseName, ex.getMessage());
            result.put("available", false);
            result.put("error", ex.getMessage());
            result.put("collections", List.of());
        }
        return result;
    }

    private static List<String> governanceTagsFor(String collName) {
        return switch (collName) {
            case "customer_profiles" -> List.of("@dboptz:tenant-scoped(tenantId)", "@dboptz:ai-pii-protected");
            case "product_catalog" -> List.of("@dboptz:global");
            case "audit_events" -> List.of("@dboptz:global", "@dboptz:explain-monitored");
            default -> List.of();
        };
    }

    private static String descriptionFor(String collName) {
        return switch (collName) {
            case "customer_profiles" ->
                    "Multi-tenant customer documents with ESR compound index (tenantId, createdAt, balanceCents) and sensitive passwordHash/apiSecret fields.";
            case "product_catalog" ->
                    "Global SaaS plan catalog exempt from tenant isolation.";
            case "audit_events" ->
                    "2,000 telemetry events with index on (category, createdAt) and intentionally NO index on payload to demonstrate async QUERY_PLANNER COLLSCAN.";
            default -> "";
        };
    }

    private static String extractDatabaseName(String uri) {
        int slash = uri.lastIndexOf('/');
        if (slash < 0 || slash == uri.length() - 1) {
            return "fintech_demo";
        }
        String tail = uri.substring(slash + 1);
        int q = tail.indexOf('?');
        String name = q >= 0 ? tail.substring(0, q) : tail;
        return name.isBlank() ? "fintech_demo" : name;
    }

    @PreDestroy
    public void close() {
        rawInspectionClient.close();
    }
}

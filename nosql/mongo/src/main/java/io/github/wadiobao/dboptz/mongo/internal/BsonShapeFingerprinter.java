package io.github.wadiobao.dboptz.mongo.internal;

import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.bson.Document;

/**
 * Deterministic, literal-free canonical BSON shape fingerprinter.
 *
 * <p>Strips every scalar value (strings, numbers, ObjectIds, dates, binary blobs, regex patterns)
 * and replaces it with a compact type tag while preserving field names, operator structure, and
 * sorted keys. Two queries with different user literals produce the exact same 12-character
 * SHA-256 fingerprint, preventing PII leakage while enabling accurate N+1 and async EXPLAIN
 * deduplication.
 *
 * @since 0.5.0
 */
public final class BsonShapeFingerprinter {

    private static final int MAX_SHAPE_CHARS = 4_096;

    private BsonShapeFingerprinter() {
    }

    /**
     * Computes a literal-free SHA-256 fingerprint for a MongoDB operation and its primary BSON
     * structure(s).
     */
    public static String fingerprint(
            MongoOperationKind kind,
            String database,
            String collection,
            Object primaryBson,
            Object secondaryBson,
            int maxDepth,
            int maxNodes) {
        StringBuilder sb = new StringBuilder(128);
        sb.append(kind.name()).append('|')
                .append(database == null ? "" : database).append('.')
                .append(collection == null ? "" : collection).append('|');
        Budget budget = new Budget(Math.max(1, maxDepth), Math.max(1, maxNodes));
        appendCanonical(sb, primaryBson, 0, budget);
        if (secondaryBson != null && sb.length() < MAX_SHAPE_CHARS) {
            sb.append('|');
            appendCanonical(sb, secondaryBson, 0, budget);
        }
        return Fingerprints.hash(sb.toString());
    }

    private static void appendCanonical(StringBuilder sb, Object value, int depth, Budget budget) {
        if (sb.length() >= MAX_SHAPE_CHARS) {
            return;
        }
        if (value == null) {
            sb.append("?0");
            return;
        }
        if (depth > budget.maxDepth || !budget.consume()) {
            sb.append("?!");
            return;
        }
        if (value instanceof BsonDocument doc) {
            appendBsonDocument(sb, doc, depth, budget);
        } else if (value instanceof BsonArray arr) {
            appendBsonArray(sb, arr, depth, budget);
        } else if (value instanceof BsonValue bv) {
            sb.append(bsonScalarTag(bv));
        } else if (value instanceof Document doc) {
            appendMap(sb, doc, depth, budget);
        } else if (value instanceof Map<?, ?> map) {
            appendMap(sb, map, depth, budget);
        } else if (value instanceof List<?> list) {
            appendList(sb, list, depth, budget);
        } else if (value instanceof CharSequence) {
            sb.append("?s");
        } else if (value instanceof Number) {
            sb.append("?n");
        } else if (value instanceof Boolean) {
            sb.append("?b");
        } else {
            sb.append("?x");
        }
    }

    private static void appendBsonDocument(StringBuilder sb, BsonDocument doc, int depth, Budget budget) {
        int size = doc.size();
        if (size == 0) {
            sb.append("{}");
            return;
        }
        if (size == 1) {
            String key = doc.getFirstKey();
            if ("$comment".equals(key)) {
                sb.append("{}");
                return;
            }
            sb.append('{').append(key).append(':');
            appendCanonical(sb, doc.get(key), depth + 1, budget);
            sb.append('}');
            return;
        }
        if (size == 2) {
            java.util.Iterator<String> it = doc.keySet().iterator();
            String k1 = it.next();
            String k2 = it.next();
            if (k1.compareTo(k2) > 0) {
                String tmp = k1;
                k1 = k2;
                k2 = tmp;
            }
            sb.append('{');
            boolean first = true;
            if (!"$comment".equals(k1)) {
                sb.append(k1).append(':');
                appendCanonical(sb, doc.get(k1), depth + 1, budget);
                first = false;
            }
            if (!"$comment".equals(k2) && sb.length() < MAX_SHAPE_CHARS) {
                if (!first) {
                    sb.append(',');
                }
                sb.append(k2).append(':');
                appendCanonical(sb, doc.get(k2), depth + 1, budget);
            }
            sb.append('}');
            return;
        }
        sb.append('{');
        List<String> keys = new ArrayList<>(doc.keySet());
        Collections.sort(keys);
        boolean first = true;
        for (int i = 0; i < keys.size() && sb.length() < MAX_SHAPE_CHARS; i++) {
            String key = keys.get(i);
            if ("$comment".equals(key)) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(key).append(':');
            appendCanonical(sb, doc.get(key), depth + 1, budget);
        }
        sb.append('}');
    }

    private static void appendBsonArray(StringBuilder sb, BsonArray arr, int depth, Budget budget) {
        sb.append('[');
        if (!arr.isEmpty()) {
            // For arrays of documents (e.g. $and, $or, pipeline stages), include each stage shape;
            // for scalar arrays (e.g. $in: [1, 2, 3]), collapse to single element type so
            // IN-list cardinality does not explode N+1 / EXPLAIN cache keys.
            boolean hasStructured = false;
            for (BsonValue item : arr) {
                if (item != null && (item.isDocument() || item.isArray())) {
                    hasStructured = true;
                    break;
                }
            }
            if (hasStructured) {
                for (int i = 0; i < arr.size() && sb.length() < MAX_SHAPE_CHARS; i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    appendCanonical(sb, arr.get(i), depth + 1, budget);
                }
            } else {
                sb.append(bsonScalarTag(arr.get(0))).append('*');
            }
        }
        sb.append(']');
    }

    private static void appendMap(StringBuilder sb, Map<?, ?> map, int depth, Budget budget) {
        sb.append('{');
        List<String> keys = new ArrayList<>(map.size());
        for (Object k : map.keySet()) {
            if (k != null) {
                keys.add(k.toString());
            }
        }
        Collections.sort(keys);
        boolean first = true;
        for (int i = 0; i < keys.size() && sb.length() < MAX_SHAPE_CHARS; i++) {
            String key = keys.get(i);
            if ("$comment".equals(key)) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(key).append(':');
            appendCanonical(sb, map.get(key), depth + 1, budget);
        }
        sb.append('}');
    }

    private static void appendList(StringBuilder sb, List<?> list, int depth, Budget budget) {
        sb.append('[');
        if (!list.isEmpty()) {
            boolean hasStructured = false;
            for (Object item : list) {
                if (item instanceof BsonDocument || item instanceof Map<?, ?> || item instanceof List<?>
                        || item instanceof BsonArray) {
                    hasStructured = true;
                    break;
                }
            }
            if (hasStructured) {
                for (int i = 0; i < list.size() && sb.length() < MAX_SHAPE_CHARS; i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    appendCanonical(sb, list.get(i), depth + 1, budget);
                }
            } else {
                appendCanonical(sb, list.get(0), depth + 1, budget);
                sb.append('*');
            }
        }
        sb.append(']');
    }

    private static String bsonScalarTag(BsonValue bv) {
        if (bv == null) {
            return "?0";
        }
        return switch (bv.getBsonType()) {
            case STRING -> "?s";
            case INT32, INT64, DOUBLE, DECIMAL128 -> "?n";
            case BOOLEAN -> "?b";
            case OBJECT_ID -> "?o";
            case DATE_TIME, TIMESTAMP -> "?d";
            case REGULAR_EXPRESSION -> "?r";
            case BINARY -> "?y";
            case NULL, UNDEFINED -> "?0";
            case JAVASCRIPT, JAVASCRIPT_WITH_SCOPE -> "?js";
            default -> "?x";
        };
    }

    private static final class Budget {
        final int maxDepth;
        int remainingNodes;

        Budget(int maxDepth, int maxNodes) {
            this.maxDepth = maxDepth;
            this.remainingNodes = maxNodes;
        }

        boolean consume() {
            if (remainingNodes <= 0) {
                return false;
            }
            remainingNodes--;
            return true;
        }
    }
}

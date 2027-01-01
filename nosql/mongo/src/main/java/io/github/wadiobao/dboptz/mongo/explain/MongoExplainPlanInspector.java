package io.github.wadiobao.dboptz.mongo.explain;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonValue;

/**
 * Pure {@link BsonDocument} plan walker inspecting MongoDB {@code QUERY_PLANNER} explain outputs
 * across Classic ({@code winningPlan}), Slot-Based Execution / SBE ({@code winningPlan.queryPlan}),
 * Sharded ({@code shards} / {@code SHARD_MERGE}), and Aggregation
 * ({@code stages[0].$cursor.queryPlanner.winningPlan}) shapes.
 *
 * @since 0.5.0
 */
public final class MongoExplainPlanInspector {

    private static final int MAX_PLAN_DEPTH = 48;
    private static final int MAX_PLAN_NODES = 2_048;

    private MongoExplainPlanInspector() {
    }

    /**
     * Normalized signals extracted from a MongoDB {@code QUERY_PLANNER} explain document.
     *
     * @param hasCollscan          {@code true} when a full collection scan ({@code COLLSCAN}) is chosen
     * @param hasInMemorySort      {@code true} when a blocking in-memory {@code SORT} stage is required
     * @param hasFetchOverIxscan   {@code true} when a filter-less {@code FETCH} stage sits over an {@code IXSCAN}
     * @param hasProjectionCovered {@code true} when MongoDB satisfies the query purely from the index
     *                             ({@code PROJECTION_COVERED})
     * @param ixscanMultiKey       {@code true} when the winning {@code IXSCAN} uses a multikey (array) index,
     *                             which can never satisfy a covered query even with {@code _id: 0}
     * @param ixscanKeyPattern     ordered {@code keyPattern} of the winning {@code IXSCAN} stage (empty if none)
     */
    public record ExplainSignals(
            boolean hasCollscan,
            boolean hasInMemorySort,
            boolean hasFetchOverIxscan,
            boolean hasProjectionCovered,
            boolean ixscanMultiKey,
            Map<String, Integer> ixscanKeyPattern) {

        public static final ExplainSignals CLEAN = new ExplainSignals(false, false, false, false, false, Map.of());

        public ExplainSignals {
            ixscanKeyPattern = ixscanKeyPattern == null || ixscanKeyPattern.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(ixscanKeyPattern));
        }

        /** Backward-compatible 2-arg constructor (v0.5.0). */
        public ExplainSignals(boolean hasCollscan, boolean hasInMemorySort) {
            this(hasCollscan, hasInMemorySort, false, false, false, Map.of());
        }
    }

    /** Inspects a MongoDB explain result document for {@code COLLSCAN}, {@code SORT}, {@code IXSCAN} key order, and covered-query signals. */
    public static ExplainSignals inspect(BsonDocument explainDoc) {
        if (explainDoc == null || explainDoc.isEmpty()) {
            return ExplainSignals.CLEAN;
        }
        State state = new State();

        // 1. Standard find / count / distinct explain: queryPlanner.winningPlan
        if (explainDoc.containsKey("queryPlanner") && explainDoc.get("queryPlanner").isDocument()) {
            inspectQueryPlanner(explainDoc.getDocument("queryPlanner"), 0, state);
        }

        // 2. Aggregation explain: stages[0].$cursor.queryPlanner.winningPlan
        if (explainDoc.containsKey("stages") && explainDoc.get("stages").isArray()) {
            inspectStagesArray(explainDoc.getArray("stages"), 0, state);
        }

        // 3. Top-level sharded aggregation explain: shards.<shardName>.stages / queryPlanner
        if (explainDoc.containsKey("shards") && explainDoc.get("shards").isDocument()) {
            for (BsonValue shardVal : explainDoc.getDocument("shards").values()) {
                if (shardVal.isDocument()) {
                    BsonDocument shardDoc = shardVal.asDocument();
                    if (shardDoc.containsKey("queryPlanner") && shardDoc.get("queryPlanner").isDocument()) {
                        inspectQueryPlanner(shardDoc.getDocument("queryPlanner"), 1, state);
                    }
                    if (shardDoc.containsKey("stages") && shardDoc.get("stages").isArray()) {
                        inspectStagesArray(shardDoc.getArray("stages"), 1, state);
                    }
                }
            }
        }

        return new ExplainSignals(
                state.collscan,
                state.inMemorySort,
                state.fetchOverIxscan,
                state.projectionCovered,
                state.ixscanMultiKey,
                state.ixscanKeyPattern == null ? Map.of() : state.ixscanKeyPattern);
    }

    private static void inspectStagesArray(BsonArray stages, int depth, State state) {
        if (depth > MAX_PLAN_DEPTH) {
            return;
        }
        for (BsonValue stageVal : stages) {
            if (!stageVal.isDocument()) {
                continue;
            }
            BsonDocument stage = stageVal.asDocument();
            if (stage.containsKey("$cursor") && stage.get("$cursor").isDocument()) {
                BsonDocument cursor = stage.getDocument("$cursor");
                if (cursor.containsKey("queryPlanner") && cursor.get("queryPlanner").isDocument()) {
                    inspectQueryPlanner(cursor.getDocument("queryPlanner"), depth + 1, state);
                }
            }
            if (stage.containsKey("$sort")) {
                // An explicit pipeline $sort stage outside $cursor executes in memory on the pipeline stream.
                state.inMemorySort = true;
            }
        }
    }

    private static void inspectQueryPlanner(BsonDocument qp, int depth, State state) {
        if (qp == null || depth > MAX_PLAN_DEPTH) {
            return;
        }
        if (qp.containsKey("winningPlan") && qp.get("winningPlan").isDocument()) {
            inspectPlanNode(qp.getDocument("winningPlan"), depth + 1, state);
        }
    }

    private static void inspectPlanNode(BsonDocument node, int depth, State state) {
        if (node == null || depth > MAX_PLAN_DEPTH || !state.consumeNode()) {
            return;
        }

        // MongoDB 6+/7+/8+ SBE wraps the logical plan under winningPlan.queryPlan.
        if (node.containsKey("queryPlan") && node.get("queryPlan").isDocument()) {
            inspectPlanNode(node.getDocument("queryPlan"), depth + 1, state);
        }

        if (node.containsKey("stage") && node.get("stage").isString()) {
            String stage = node.getString("stage").getValue();
            if ("COLLSCAN".equalsIgnoreCase(stage)) {
                state.collscan = true;
            } else if ("SORT".equalsIgnoreCase(stage) || "SORT_DEFAULT".equalsIgnoreCase(stage)) {
                state.inMemorySort = true;
            } else if ("PROJECTION_COVERED".equalsIgnoreCase(stage)) {
                state.projectionCovered = true;
            } else if ("FETCH".equalsIgnoreCase(stage)) {
                boolean hasResidualFilter = node.containsKey("filter")
                        && node.get("filter").isDocument()
                        && !node.getDocument("filter").isEmpty();
                if (!hasResidualFilter
                        && node.containsKey("inputStage")
                        && node.get("inputStage").isDocument()
                        && containsIxscan(node.getDocument("inputStage"), 0)) {
                    state.fetchOverIxscan = true;
                }
            } else if ("IXSCAN".equalsIgnoreCase(stage)) {
                if (node.containsKey("isMultiKey")
                        && node.get("isMultiKey").isBoolean()
                        && node.getBoolean("isMultiKey").getValue()) {
                    state.ixscanMultiKey = true;
                }
                if (state.ixscanKeyPattern == null
                        && node.containsKey("keyPattern")
                        && node.get("keyPattern").isDocument()) {
                    LinkedHashMap<String, Integer> keys = new LinkedHashMap<>();
                    boolean nonBtreeKey = false;
                    for (Map.Entry<String, BsonValue> e : node.getDocument("keyPattern").entrySet()) {
                        if (e.getKey() == null) {
                            continue;
                        }
                        if (e.getValue().isNumber()) {
                            keys.put(e.getKey(), e.getValue().asNumber().intValue() < 0 ? -1 : 1);
                        } else {
                            // Non-numeric keyPattern entries (e.g. "hashed", "2dsphere", "text") cannot
                            // satisfy B-tree ESR ordering or covered projections.
                            nonBtreeKey = true;
                            break;
                        }
                    }
                    if (!nonBtreeKey && !keys.isEmpty()) {
                        state.ixscanKeyPattern = keys;
                    }
                }
            }
        }

        if (node.containsKey("inputStage") && node.get("inputStage").isDocument()) {
            inspectPlanNode(node.getDocument("inputStage"), depth + 1, state);
        }
        if (node.containsKey("inputStages") && node.get("inputStages").isArray()) {
            for (BsonValue child : node.getArray("inputStages")) {
                if (child.isDocument()) {
                    inspectPlanNode(child.asDocument(), depth + 1, state);
                }
            }
        }
        if (node.containsKey("shards") && node.get("shards").isArray()) {
            for (BsonValue shard : node.getArray("shards")) {
                if (shard.isDocument()) {
                    BsonDocument shardDoc = shard.asDocument();
                    if (shardDoc.containsKey("winningPlan") && shardDoc.get("winningPlan").isDocument()) {
                        inspectPlanNode(shardDoc.getDocument("winningPlan"), depth + 1, state);
                    } else {
                        inspectPlanNode(shardDoc, depth + 1, state);
                    }
                }
            }
        }
        if (node.containsKey("shards") && node.get("shards").isDocument()) {
            for (Map.Entry<String, BsonValue> e : node.getDocument("shards").entrySet()) {
                if (e.getValue().isDocument()) {
                    inspectPlanNode(e.getValue().asDocument(), depth + 1, state);
                }
            }
        }
    }

    private static boolean containsIxscan(BsonDocument node, int depth) {
        if (node == null || depth > 8) {
            return false;
        }
        if (node.containsKey("stage") && node.get("stage").isString()
                && "IXSCAN".equalsIgnoreCase(node.getString("stage").getValue())) {
            return true;
        }
        if (node.containsKey("inputStage") && node.get("inputStage").isDocument()) {
            return containsIxscan(node.getDocument("inputStage"), depth + 1);
        }
        return false;
    }

    private static final class State {
        boolean collscan;
        boolean inMemorySort;
        boolean fetchOverIxscan;
        boolean projectionCovered;
        boolean ixscanMultiKey;
        LinkedHashMap<String, Integer> ixscanKeyPattern;
        int remainingNodes = MAX_PLAN_NODES;

        boolean consumeNode() {
            if (remainingNodes <= 0) {
                return false;
            }
            remainingNodes--;
            return true;
        }
    }
}

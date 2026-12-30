package io.github.wadiobao.dboptz.mongo.explain;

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

    private MongoExplainPlanInspector() {
    }

    /** Normalized signals extracted from a MongoDB {@code QUERY_PLANNER} explain document. */
    public record ExplainSignals(boolean hasCollscan, boolean hasInMemorySort) {
        public static final ExplainSignals CLEAN = new ExplainSignals(false, false);
    }

    /** Inspects a MongoDB explain result document for {@code COLLSCAN} and blocking in-memory {@code SORT}. */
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

        return new ExplainSignals(state.collscan, state.inMemorySort);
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
        if (node == null || depth > MAX_PLAN_DEPTH) {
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

    private static final class State {
        boolean collscan;
        boolean inMemorySort;
    }
}

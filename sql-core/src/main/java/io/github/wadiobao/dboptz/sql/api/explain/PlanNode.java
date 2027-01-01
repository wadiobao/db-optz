package io.github.wadiobao.dboptz.sql.api.explain;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Immutable node in a PostgreSQL {@code EXPLAIN (FORMAT JSON)} plan tree.
 *
 * @param nodeType     PostgreSQL plan node type (for example {@code Seq Scan}, {@code Index Scan})
 * @param relationName target table/relation name if applicable, or {@code null}
 * @param planRows     planner's estimated output rows for this node
 * @param totalCost    planner's estimated total cost for this node
 * @param children     nested child plan nodes; never {@code null}, unmodifiable
 * @param startupCost  planner's estimated startup cost for this node
 * @param planWidth    estimated average row width in bytes
 * @param indexName    index name when scanning an index, or {@code null}
 * @param filter       post-scan filter expression, or {@code null}
 * @param indexCond    index condition expression, or {@code null}
 * @param joinType     join type (for example {@code Inner}, {@code Left}), or {@code null}
 * @param sortKey      sort key expressions on {@code Sort} nodes; never {@code null}, unmodifiable
 * @since 0.1.0
 */
public record PlanNode(
        String nodeType,
        String relationName,
        double planRows,
        double totalCost,
        List<PlanNode> children,
        double startupCost,
        int planWidth,
        String indexName,
        String filter,
        String indexCond,
        String joinType,
        List<String> sortKey) {

    public PlanNode {
        Objects.requireNonNull(nodeType, "nodeType");
        children = List.copyOf(children);
        sortKey = sortKey == null ? List.of() : List.copyOf(sortKey);
    }

    /** Backward-compatible 5-arg constructor (v0.1.0). */
    public PlanNode(
            String nodeType,
            String relationName,
            double planRows,
            double totalCost,
            List<PlanNode> children) {
        this(nodeType, relationName, planRows, totalCost, children, 0.0, 0, null, null, null, null, List.of());
    }

    /**
     * Recursively finds all {@code Seq Scan} nodes whose estimated {@code planRows} meets or
     * exceeds {@code minRowsThreshold}.
     *
     * @param minRowsThreshold minimum estimated row count to flag
     * @return list of matching {@code Seq Scan} nodes (never {@code null})
     */
    public List<PlanNode> findLargeSeqScans(long minRowsThreshold) {
        List<PlanNode> matches = new ArrayList<>();
        collectSeqScans(this, minRowsThreshold, matches);
        return matches;
    }

    /**
     * Recursively finds expensive {@code Sort} or {@code Incremental Sort} nodes whose estimated
     * cost and row count meet the configured thresholds.
     *
     * @param minCostThreshold minimum {@code totalCost} on the sort node
     * @param minRowsThreshold minimum estimated {@code planRows} on the sort node
     * @return list of matching high-cost sort nodes
     * @since 0.3.0
     */
    public List<PlanNode> findHighCostSorts(double minCostThreshold, long minRowsThreshold) {
        List<PlanNode> matches = new ArrayList<>();
        collectHighCostSorts(this, minCostThreshold, minRowsThreshold, matches);
        return matches;
    }

    /**
     * Recursively finds {@code Nested Loop} nodes with large estimated output rows or a large
     * outer input driving a {@code Seq Scan} inner child.
     *
     * @param minOutputRows minimum {@code planRows} on the {@code Nested Loop} node
     * @param minOuterRows  minimum outer child {@code planRows} when inner is a {@code Seq Scan}
     * @return list of matching {@code Nested Loop} nodes
     * @since 0.3.0
     */
    public List<PlanNode> findLargeNestedLoops(long minOutputRows, long minOuterRows) {
        List<PlanNode> matches = new ArrayList<>();
        collectLargeNestedLoops(this, minOutputRows, minOuterRows, matches);
        return matches;
    }

    /**
     * Recursively finds index scan nodes ({@code Index Scan}, {@code Index Only Scan},
     * {@code Bitmap Heap Scan}) that apply a post-index {@code Filter} predicate, indicating a
     * composite or partial index opportunity.
     *
     * @param minRowsThreshold minimum scanned/child row estimate or cost threshold
     * @return list of matching index scan nodes with heavy post-index filtering
     * @since 0.3.0
     */
    public List<PlanNode> findInefficientIndexFilters(long minRowsThreshold) {
        List<PlanNode> matches = new ArrayList<>();
        collectInefficientIndexFilters(this, minRowsThreshold, matches);
        return matches;
    }

    /**
     * Recursively collects all leaf scan nodes referencing a non-null {@code relationName}.
     *
     * @return list of relation-bearing plan nodes
     * @since 0.3.0
     */
    public List<PlanNode> findRelationScans() {
        List<PlanNode> matches = new ArrayList<>();
        collectRelationScans(this, matches);
        return matches;
    }

    /**
     * Recursively finds {@code Sort}, {@code Incremental Sort}, and {@code Hash} nodes whose
     * estimated working set ({@code planRows * planWidth}) exceeds 80% of {@code workMemBytes},
     * indicating high risk of spilling temporary files to disk.
     *
     * @param workMemBytes     database sort/hash memory limit in bytes (must be &gt; 0)
     * @param minRowsThreshold minimum estimated rows before reporting spill risk
     * @return list of matching nodes likely to spill to disk
     * @since 0.6.0
     */
    public List<PlanNode> findDiskSpillCandidates(long workMemBytes, long minRowsThreshold) {
        if (workMemBytes <= 0L) {
            return List.of();
        }
        List<PlanNode> matches = new ArrayList<>();
        double thresholdBytes = workMemBytes * 0.80;
        collectDiskSpillCandidates(this, thresholdBytes, minRowsThreshold, matches);
        return matches;
    }

    /**
     * Recursively finds standard {@code Index Scan} nodes (excluding {@code Index Only Scan})
     * referencing a known relation and index name, used to detect covering-index
     * ({@code INCLUDE}) upgrade opportunities.
     *
     * @return list of matching {@code Index Scan} nodes
     * @since 0.6.0
     */
    public List<PlanNode> findIndexScansWithoutOnly() {
        List<PlanNode> matches = new ArrayList<>();
        collectIndexScansWithoutOnly(this, matches);
        return matches;
    }

    private static void collectSeqScans(PlanNode node, long minRowsThreshold, List<PlanNode> out) {
        if ("Seq Scan".equals(node.nodeType) && node.planRows >= minRowsThreshold) {
            out.add(node);
        }
        for (PlanNode child : node.children) {
            collectSeqScans(child, minRowsThreshold, out);
        }
    }

    private static void collectHighCostSorts(
            PlanNode node, double minCostThreshold, long minRowsThreshold, List<PlanNode> out) {
        if (("Sort".equals(node.nodeType) || "Incremental Sort".equals(node.nodeType))
                && node.totalCost >= minCostThreshold
                && node.planRows >= minRowsThreshold) {
            out.add(node);
        }
        for (PlanNode child : node.children) {
            collectHighCostSorts(child, minCostThreshold, minRowsThreshold, out);
        }
    }

    private static void collectLargeNestedLoops(
            PlanNode node, long minOutputRows, long minOuterRows, List<PlanNode> out) {
        if ("Nested Loop".equals(node.nodeType)) {
            boolean highOutput = node.planRows >= minOutputRows;
            boolean outerDrivesSeqScan = node.children.size() >= 2
                    && node.children.get(0).planRows >= minOuterRows
                    && containsSeqScan(node.children.get(1));
            if (highOutput || outerDrivesSeqScan) {
                out.add(node);
            }
        }
        for (PlanNode child : node.children) {
            collectLargeNestedLoops(child, minOutputRows, minOuterRows, out);
        }
    }

    private static boolean containsSeqScan(PlanNode node) {
        if ("Seq Scan".equals(node.nodeType)) {
            return true;
        }
        for (PlanNode child : node.children) {
            if (containsSeqScan(child)) {
                return true;
            }
        }
        return false;
    }

    private static void collectInefficientIndexFilters(
            PlanNode node, long minRowsThreshold, List<PlanNode> out) {
        boolean hasFilter = node.filter != null && !node.filter.isBlank();
        if (hasFilter) {
            if ("Bitmap Heap Scan".equals(node.nodeType)) {
                double childRows = node.children.stream().mapToDouble(PlanNode::planRows).max().orElse(0.0);
                if (childRows >= minRowsThreshold && childRows >= Math.max(1.0, node.planRows) * 5.0) {
                    out.add(node);
                }
            } else if ("Index Scan".equals(node.nodeType) || "Index Only Scan".equals(node.nodeType)) {
                // High cost relative to few surviving rows signals heavy heap/index post-filtering
                boolean highScanCostForFewRows = node.totalCost >= 100.0
                        && node.totalCost >= Math.max(1.0, node.planRows) * 5.0;
                boolean highFilteredRows = node.planRows >= minRowsThreshold;
                if (highScanCostForFewRows || highFilteredRows) {
                    out.add(node);
                }
            }
        }
        for (PlanNode child : node.children) {
            collectInefficientIndexFilters(child, minRowsThreshold, out);
        }
    }

    private static void collectRelationScans(PlanNode node, List<PlanNode> out) {
        if (node.relationName != null && !node.relationName.isBlank()) {
            out.add(node);
        }
        for (PlanNode child : node.children) {
            collectRelationScans(child, out);
        }
    }

    private static void collectDiskSpillCandidates(
            PlanNode node, double thresholdBytes, long minRowsThreshold, List<PlanNode> out) {
        // Exclude Incremental Sort because it sorts small prefix groups incrementally rather than
        // buffering all `planRows * planWidth` tuples in work_mem simultaneously.
        if (("Sort".equals(node.nodeType) || "Hash".equals(node.nodeType))
                && Double.isFinite(node.planRows)
                && node.planRows >= minRowsThreshold
                && node.planWidth > 0
                && (node.planRows * node.planWidth) > thresholdBytes) {
            out.add(node);
        }
        for (PlanNode child : node.children) {
            collectDiskSpillCandidates(child, thresholdBytes, minRowsThreshold, out);
        }
    }

    private static void collectIndexScansWithoutOnly(PlanNode node, List<PlanNode> out) {
        // A residual heap Filter means PostgreSQL must fetch heap tuples anyway (cannot become Index Only Scan via INCLUDE alone).
        if ("Index Scan".equals(node.nodeType)
                && (node.filter == null || node.filter.isBlank())
                && node.relationName != null && !node.relationName.isBlank()
                && node.indexName != null && !node.indexName.isBlank()) {
            out.add(node);
        }
        for (PlanNode child : node.children) {
            collectIndexScansWithoutOnly(child, out);
        }
    }
}

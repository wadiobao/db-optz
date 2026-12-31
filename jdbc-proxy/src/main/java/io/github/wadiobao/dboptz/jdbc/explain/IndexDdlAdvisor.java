package io.github.wadiobao.dboptz.jdbc.explain;

import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.FunctionOnColumnRef;
import io.github.wadiobao.dboptz.sql.api.OrderByItem;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Synthesizes safe, PostgreSQL-aware ESR (Equality → Sort → Range) and Covering ({@code INCLUDE})
 * index DDL statements from already-parsed {@link StatementInfo} IR and cached {@link TableMetadata}.
 *
 * <p>Built-in guardrails:
 * <ul>
 *   <li><b>B-tree 2,704-byte &amp; TOAST guard:</b> never places {@code text}, {@code jsonb},
 *       {@code json}, {@code bytea}, {@code xml}, {@code tsvector}, arrays, unbounded/wide
 *       {@code varchar(&gt;128)}, or columns with {@code pg_stats.avg_width &gt; 256} into
 *       {@code INCLUDE (...)}.</li>
 *   <li><b>Deduplication &amp; single-column DESC guard:</b> avoids duplicate keys when sort and
 *       range columns overlap, and omits {@code DESC} on single-column sorts (PostgreSQL backward
 *       B-tree scans are free).</li>
 *   <li><b>Redundancy check:</b> suppresses suggestions when a non-partial B-tree index already
 *       covers the leading keys and projected {@code INCLUDE} columns.</li>
 *   <li><b>63-byte PostgreSQL {@code NAMEDATALEN} limit:</b> truncates and appends an 8-hex-char
 *       hash when generated index names exceed 63 ASCII bytes.</li>
 *   <li><b>Partitioned parent table ({@code relkind = 'p'}):</b> avoids invalid
 *       {@code CREATE INDEX CONCURRENTLY} on a partitioned parent and emits the safe
 *       {@code ON ONLY} + per-partition {@code CONCURRENTLY} + {@code ATTACH PARTITION} pattern.</li>
 * </ul>
 *
 * @since 0.6.0
 */
public final class IndexDdlAdvisor {

    private static final int MAX_KEY_COLUMNS = 4;
    private static final int MAX_INCLUDE_COLUMNS = 4;
    private static final int MAX_COVERING_PROJECTION_COLS = 4;
    private static final int MAX_COVERING_MISSING_COLS = 2;
    private static final int MAX_INCLUDE_AVG_WIDTH = 256;
    private static final int MAX_INCLUDE_VARCHAR_LEN = 128;
    private static final int PG_MAX_IDENT_BYTES = 63;

    private static final Set<String> UNSAFE_INCLUDE_TYPES = Set.of(
            "text", "jsonb", "json", "bytea", "xml", "tsvector", "tsquery",
            "geometry", "geography", "citext", "character varying", "varchar");

    private IndexDdlAdvisor() {
    }

    /**
     * Synthesizes a concrete ESR (+ optional covering {@code INCLUDE}) {@code CREATE INDEX}
     * recommendation for {@code relationName}, or {@link Optional#empty()} if no safe/useful
     * index can be derived or an equivalent index already exists.
     */
    public static Optional<String> suggestEsrIndex(
            String relationName,
            StatementInfo stmt,
            TableMetadata tableMeta,
            String dialectId) {
        if (relationName == null || relationName.isBlank() || stmt == null) {
            return Optional.empty();
        }
        String normRel = normalizeIdent(relationName);
        if (normRel.isEmpty()) {
            return Optional.empty();
        }
        QueryScopeInfo scope = findMatchingScope(stmt, normRel);
        if (scope == null) {
            return Optional.empty();
        }

        Set<String> excludedNonSargable = collectExcludedPredicateColumns(stmt, scope, normRel);

        // 1. E (Equality) columns — prioritize single-value '=' strictly before multi-value IN / = ANY(?)
        Set<String> multiValCols = new HashSet<>();
        for (ColumnRef ref : scope.multiValueEqualityColumns()) {
            if (matchesRelation(scope, ref, normRel)) {
                multiValCols.add(normalizeIdent(ref.column()));
            }
        }
        List<String> eqCols = new ArrayList<>();
        for (ColumnRef ref : scope.conjunctiveEqualityColumns()) {
            if (matchesRelation(scope, ref, normRel)) {
                String col = normalizeIdent(ref.column());
                if (!col.isEmpty() && !excludedNonSargable.contains(col) && !eqCols.contains(col)) {
                    eqCols.add(col);
                }
            }
        }
        // Deterministic ordering: single-value tenant/fixed-width '=' first, then multi-value IN/ANY.
        eqCols.sort(Comparator
                .comparingInt((String c) -> equalityPriority(c, tableMeta, multiValCols))
                .thenComparing(Comparator.naturalOrder()));

        // 2. S (Sort) columns (preserve direction only if multi-column mixed or explicit NULLS)
        List<OrderByItem> relOrderItems = new ArrayList<>();
        for (OrderByItem item : scope.orderByItems()) {
            if (matchesOrderRelation(scope, item, normRel)) {
                String col = normalizeIdent(item.column());
                if (!col.isEmpty() && !eqCols.contains(col)) {
                    relOrderItems.add(item);
                }
            }
        }
        boolean emitExplicitDirection = needsExplicitSortDirection(relOrderItems);

        // 3. R (Range) columns
        List<String> rangeCols = new ArrayList<>();
        for (ColumnRef ref : scope.conjunctiveFilterColumns()) {
            if (matchesRelation(scope, ref, normRel)) {
                String col = normalizeIdent(ref.column());
                if (!col.isEmpty()
                        && !excludedNonSargable.contains(col)
                        && !eqCols.contains(col)
                        && !rangeCols.contains(col)) {
                    rangeCols.add(col);
                }
            }
        }
        rangeCols.sort(Comparator.naturalOrder());

        // Assemble ESR ordered key list (deduplicated, capped at MAX_KEY_COLUMNS)
        LinkedHashMap<String, String> keySpecs = new LinkedHashMap<>();
        for (String col : eqCols) {
            if (keySpecs.size() >= MAX_KEY_COLUMNS) {
                break;
            }
            keySpecs.putIfAbsent(col, col);
        }
        for (OrderByItem item : relOrderItems) {
            if (keySpecs.size() >= MAX_KEY_COLUMNS) {
                break;
            }
            String col = normalizeIdent(item.column());
            keySpecs.putIfAbsent(col, formatKeySpec(col, item, emitExplicitDirection));
        }
        for (String col : rangeCols) {
            if (keySpecs.size() >= MAX_KEY_COLUMNS) {
                break;
            }
            keySpecs.putIfAbsent(col, col);
        }

        if (keySpecs.isEmpty()) {
            return Optional.empty();
        }
        List<String> keyColNames = new ArrayList<>(keySpecs.keySet());

        // 4. Optional Covering INCLUDE columns (PostgreSQL only, strictly non-TOAST / small columns)
        boolean isPostgres = "postgresql".equalsIgnoreCase(dialectId);
        List<String> includeCols = List.of();
        if (isPostgres && tableMeta != null && !scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_SELECT_STAR)) {
            List<String> candidates = collectSafeIncludeCandidates(scope, normRel, keyColNames, tableMeta);
            if (!candidates.isEmpty() && candidates.size() <= MAX_INCLUDE_COLUMNS) {
                includeCols = candidates;
            }
        }

        // 5. Redundancy guard: skip if an existing non-partial B-tree index already covers keys, directions & includes
        if (tableMeta != null && alreadyCoveredByExistingIndex(
                tableMeta, keyColNames, new ArrayList<>(keySpecs.values()), emitExplicitDirection, includeCols)) {
            return Optional.empty();
        }

        String ddl = formatCreateIndexDdl(
                normRel, keyColNames, new ArrayList<>(keySpecs.values()), includeCols, tableMeta, isPostgres);
        return Optional.of(ddl);
    }

    /**
     * Checks whether an {@code Index Scan} (not {@code Index Only Scan}) on {@code relationName}
     * using {@code indexName} can be upgraded to a covering index ({@code INCLUDE (...)}) by
     * adding 1–2 small non-TOAST projected columns.
     */
    public static Optional<String> suggestCoveringUpgrade(
            String relationName,
            String indexName,
            StatementInfo stmt,
            TableMetadata tableMeta,
            String dialectId) {
        if (!"postgresql".equalsIgnoreCase(dialectId)
                || relationName == null || indexName == null
                || stmt == null || tableMeta == null) {
            return Optional.empty();
        }
        String normRel = normalizeIdent(relationName);
        QueryScopeInfo scope = findMatchingScope(stmt, normRel);
        if (scope == null || scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_SELECT_STAR)) {
            return Optional.empty();
        }

        IndexMetadata existing = findMatchingBtreeIndex(tableMeta, indexName);
        if (existing == null || existing.partial() || existing.columns().isEmpty()) {
            return Optional.empty();
        }

        Set<String> projectedOnRel = new LinkedHashSet<>();
        for (ColumnRef ref : scope.projectedColumns()) {
            if (matchesRelation(scope, ref, normRel)) {
                String col = normalizeIdent(ref.column());
                if (!col.isEmpty()) {
                    projectedOnRel.add(col);
                }
            }
        }
        if (projectedOnRel.isEmpty() || projectedOnRel.size() > MAX_COVERING_PROJECTION_COLS) {
            return Optional.empty();
        }

        List<String> missing = new ArrayList<>();
        for (String col : projectedOnRel) {
            if (!existing.coversColumn(col)) {
                ColumnMetadata colMeta = tableMeta.columns().get(col);
                if (!isSafeIncludeColumn(colMeta)) {
                    // If ANY missing projected column is TOAST/wide/unknown, INCLUDE cannot make this Index Only.
                    return Optional.empty();
                }
                missing.add(col);
            }
        }
        if (missing.isEmpty() || missing.size() > MAX_COVERING_MISSING_COLS) {
            return Optional.empty();
        }

        List<String> mergedIncludes = new ArrayList<>(existing.includedColumns());
        for (String col : missing) {
            if (!mergedIncludes.contains(col)) {
                mergedIncludes.add(col);
            }
        }
        if (mergedIncludes.size() > MAX_INCLUDE_COLUMNS) {
            return Optional.empty();
        }

        List<String> existingKeySpecs = new ArrayList<>(existing.columns().size());
        for (int i = 0; i < existing.columns().size(); i++) {
            String col = existing.columns().get(i);
            existingKeySpecs.add(existing.isKeyDescending(i) ? col + " DESC" : col);
        }
        String ddl = formatCreateIndexDdl(
                normRel, existing.columns(), existingKeySpecs, mergedIncludes, tableMeta, true);
        return Optional.of(ddl);
    }

    /**
     * Returns {@code true} only when a column has a known, small, non-TOAST data type safe to store
     * inside B-tree leaf pages ({@code INCLUDE (...)}) without risking PostgreSQL's 2,704-byte
     * index tuple limit.
     */
    public static boolean isSafeIncludeColumn(ColumnMetadata colMeta) {
        if (colMeta == null || colMeta.dataType() == null || colMeta.dataType().isBlank()) {
            return false;
        }
        if (colMeta.avgWidth() > MAX_INCLUDE_AVG_WIDTH) {
            return false;
        }
        String raw = colMeta.dataType().trim().toLowerCase(Locale.ROOT);
        if (raw.endsWith("[]")) {
            return false;
        }
        int paren = raw.indexOf('(');
        String base = paren > 0 ? raw.substring(0, paren).trim() : raw;
        if ("character varying".equals(base) || "varchar".equals(base)) {
            if (paren < 0) {
                return false; // unbounded varchar
            }
            int close = raw.indexOf(')', paren + 1);
            if (close < 0) {
                return false;
            }
            try {
                int len = Integer.parseInt(raw.substring(paren + 1, close).trim());
                return len > 0 && len <= MAX_INCLUDE_VARCHAR_LEN;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return !UNSAFE_INCLUDE_TYPES.contains(base);
    }

    /**
     * Builds a valid PostgreSQL index identifier strictly &lt;= 63 ASCII bytes
     * ({@code NAMEDATALEN - 1}), appending a deterministic 8-hex-char SHA-256 suffix when truncated.
     */
    public static String buildBoundedIndexName(String relation, List<String> keyCols, boolean covering) {
        StringBuilder sb = new StringBuilder("idx_").append(relation);
        for (String col : keyCols) {
            sb.append('_').append(col);
        }
        if (covering) {
            sb.append("_cov");
        }
        String full = sb.toString();
        if (full.length() <= PG_MAX_IDENT_BYTES) {
            return full;
        }
        String suffix = "_" + Fingerprints.hash(full).substring(0, 8);
        return full.substring(0, PG_MAX_IDENT_BYTES - suffix.length()) + suffix;
    }

    private static String formatCreateIndexDdl(
            String relation,
            List<String> keyColNames,
            List<String> keySpecs,
            List<String> includeCols,
            TableMetadata tableMeta,
            boolean isPostgres) {
        String idxName = buildBoundedIndexName(relation, keyColNames, !includeCols.isEmpty());
        String keys = String.join(", ", keySpecs);
        String includeClause = includeCols.isEmpty() ? "" : " INCLUDE (" + String.join(", ", includeCols) + ")";
        String hotNote = includeCols.isEmpty()
                ? ""
                : " (avoid INCLUDE on frequently updated columns to preserve PostgreSQL HOT updates)";

        if (isPostgres) {
            if (tableMeta != null && tableMeta.partitioned()) {
                return "CREATE INDEX " + idxName + " ON ONLY " + relation + " (" + keys + ")" + includeClause
                        + "; -- Partitioned parent: create CONCURRENTLY on each partition then ALTER INDEX "
                        + idxName + " ATTACH PARTITION ..." + hotNote;
            }
            return "CREATE INDEX CONCURRENTLY " + idxName + " ON " + relation + " (" + keys + ")"
                    + includeClause + ";" + hotNote;
        }
        return "CREATE INDEX " + idxName + " ON " + relation + " (" + keys + ");";
    }

    private static List<String> collectSafeIncludeCandidates(
            QueryScopeInfo scope, String normRel, List<String> keyCols, TableMetadata tableMeta) {
        Set<String> keySet = new HashSet<>(keyCols);
        List<String> projected = new ArrayList<>();
        for (ColumnRef ref : scope.projectedColumns()) {
            if (matchesRelation(scope, ref, normRel)) {
                String col = normalizeIdent(ref.column());
                if (!col.isEmpty() && !keySet.contains(col) && !projected.contains(col)) {
                    ColumnMetadata colMeta = tableMeta.columns().get(col);
                    if (!isSafeIncludeColumn(colMeta)) {
                        // Bail out on INCLUDE if any projected column cannot safely fit in B-tree leaf pages.
                        return List.of();
                    }
                    projected.add(col);
                }
            }
        }
        projected.sort(Comparator.naturalOrder());
        return projected;
    }

    private static boolean alreadyCoveredByExistingIndex(
            TableMetadata tableMeta,
            List<String> keyCols,
            List<String> keySpecs,
            boolean checkDirections,
            List<String> includeCols) {
        for (IndexMetadata idx : tableMeta.indexes()) {
            if (!"btree".equals(idx.accessMethod()) || idx.partial()) {
                continue;
            }
            if (idx.columns().size() < keyCols.size()) {
                continue;
            }
            boolean prefixMatches = true;
            for (int i = 0; i < keyCols.size(); i++) {
                if (!idx.columns().get(i).equals(keyCols.get(i))) {
                    prefixMatches = false;
                    break;
                }
                if (checkDirections && i < keySpecs.size()) {
                    String spec = keySpecs.get(i);
                    // Non-default NULLS ordering (ASC NULLS FIRST / DESC NULLS LAST) cannot be proven covered by indoption bit 0 alone.
                    if (spec.contains(" ASC NULLS FIRST") || spec.contains(" DESC NULLS LAST")) {
                        prefixMatches = false;
                        break;
                    }
                    if (!idx.descendingKeys().isEmpty()) {
                        boolean wantDesc = spec.contains(" DESC");
                        if (idx.isKeyDescending(i) != wantDesc) {
                            prefixMatches = false;
                            break;
                        }
                    }
                }
            }
            if (!prefixMatches) {
                continue;
            }
            boolean coversAllIncludes = true;
            for (String inc : includeCols) {
                if (!idx.coversColumn(inc)) {
                    coversAllIncludes = false;
                    break;
                }
            }
            if (coversAllIncludes) {
                return true;
            }
        }
        return false;
    }

    private static IndexMetadata findMatchingBtreeIndex(TableMetadata tableMeta, String indexName) {
        String lower = indexName.trim().toLowerCase(Locale.ROOT);
        for (IndexMetadata idx : tableMeta.indexes()) {
            if ("btree".equals(idx.accessMethod()) && idx.name().toLowerCase(Locale.ROOT).equals(lower)) {
                return idx;
            }
        }
        return null;
    }

    /** Walks scopes in reverse order so the outermost SELECT block wins over inner CTEs/subqueries. */
    private static QueryScopeInfo findMatchingScope(StatementInfo stmt, String normRel) {
        List<QueryScopeInfo> scopes = stmt.scopes();
        for (int i = scopes.size() - 1; i >= 0; i--) {
            QueryScopeInfo scope = scopes.get(i);
            for (String tbl : scope.tables()) {
                if (bareTableName(tbl).equals(normRel)) {
                    return scope;
                }
            }
        }
        return null;
    }

    private static Set<String> collectExcludedPredicateColumns(
            StatementInfo stmt, QueryScopeInfo scope, String normRel) {
        Set<String> excluded = new HashSet<>();
        for (ColumnRef ref : stmt.negativeFilterColumns()) {
            if (matchesStatementRelation(ref, normRel, stmt.tables().size() == 1)) {
                excluded.add(normalizeIdent(ref.column()));
            }
        }
        for (ColumnRef ref : stmt.orPredicateColumns()) {
            if (matchesStatementRelation(ref, normRel, stmt.tables().size() == 1)) {
                excluded.add(normalizeIdent(ref.column()));
            }
        }
        for (FunctionOnColumnRef fn : stmt.functionsOnColumns()) {
            if (fn.table() == null || bareTableName(fn.table()).equals(normRel)) {
                excluded.add(normalizeIdent(fn.column()));
            }
        }
        for (FunctionOnColumnRef fn : scope.nonSargableExprColumns()) {
            if (fn.table() == null || bareTableName(fn.table()).equals(normRel)) {
                excluded.add(normalizeIdent(fn.column()));
            }
        }
        return excluded;
    }

    private static boolean matchesStatementRelation(ColumnRef ref, String normRel, boolean singleTable) {
        if (ref == null) {
            return false;
        }
        if (ref.table() == null) {
            return singleTable;
        }
        return bareTableName(ref.table()).equals(normRel);
    }

    private static boolean matchesRelation(QueryScopeInfo scope, ColumnRef ref, String normRel) {
        if (ref == null) {
            return false;
        }
        if (ref.table() == null) {
            return scope.tables().size() == 1;
        }
        String mapped = scope.tableInstances().getOrDefault(ref.table(), ref.table());
        return bareTableName(mapped).equals(normRel);
    }

    private static boolean matchesOrderRelation(QueryScopeInfo scope, OrderByItem item, String normRel) {
        if (item == null) {
            return false;
        }
        if (item.table() == null) {
            return scope.tables().size() == 1;
        }
        String mapped = scope.tableInstances().getOrDefault(item.table(), item.table());
        return bareTableName(mapped).equals(normRel);
    }

    private static boolean needsExplicitSortDirection(List<OrderByItem> items) {
        if (items.isEmpty()) {
            return false;
        }
        boolean hasAsc = false;
        boolean hasDesc = false;
        for (OrderByItem item : items) {
            if (item.nullsOrder() != OrderByItem.NullsOrder.DEFAULT) {
                return true;
            }
            if (item.descending()) {
                hasDesc = true;
            } else {
                hasAsc = true;
            }
        }
        // Single-column DESC or all-DESC can use PostgreSQL Index Scan Backward for free.
        return hasAsc && hasDesc;
    }

    private static String formatKeySpec(String col, OrderByItem item, boolean emitExplicitDirection) {
        if (!emitExplicitDirection) {
            return col;
        }
        StringBuilder sb = new StringBuilder(col);
        sb.append(item.descending() ? " DESC" : " ASC");
        if (item.nullsOrder() == OrderByItem.NullsOrder.FIRST) {
            sb.append(" NULLS FIRST");
        } else if (item.nullsOrder() == OrderByItem.NullsOrder.LAST) {
            sb.append(" NULLS LAST");
        }
        return sb.toString();
    }

    private static int equalityPriority(String col, TableMetadata tableMeta, Set<String> multiValCols) {
        if (multiValCols.contains(col)) {
            return 3;
        }
        if (col.equals("tenant_id") || col.equals("org_id") || col.equals("organization_id")) {
            return 0;
        }
        if (tableMeta != null) {
            ColumnMetadata cm = tableMeta.columns().get(col);
            if (cm != null && cm.avgWidth() > 0 && cm.avgWidth() <= 8) {
                return 1;
            }
        }
        return 2;
    }

    private static String bareTableName(String raw) {
        if (raw == null) {
            return "";
        }
        int dot = raw.lastIndexOf('.');
        String bare = dot >= 0 ? raw.substring(dot + 1) : raw;
        return normalizeIdent(bare);
    }

    /** Strips quotes and keeps strictly safe SQL identifier characters ({@code [a-z0-9_]}), bounded to 63 chars. */
    private static String normalizeIdent(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(Math.min(s.length(), PG_MAX_IDENT_BYTES));
        for (int i = 0; i < s.length() && out.length() < PG_MAX_IDENT_BYTES; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') {
                out.append(c);
            }
        }
        return out.toString();
    }
}

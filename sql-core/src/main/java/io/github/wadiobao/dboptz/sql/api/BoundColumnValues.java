package io.github.wadiobao.dboptz.sql.api;

import java.util.HashSet;
import java.util.Set;

/**
 * Literal-free summary of bound values assigned to or compared against a column within a
 * {@link QueryScopeInfo}, used for runtime anti-IDOR tenant verification against
 * {@link io.github.wadiobao.dboptz.kernel.api.OptzTenantContext}.
 *
 * <p>SQL literal values are stored exclusively as SHA-256 fingerprints
 * ({@link io.github.wadiobao.dboptz.kernel.engine.Fingerprints#hash(String)}) so cached AST
 * summaries never expose raw business literals in public API objects or logs.
 *
 * @param paramIndexes           1-based JDBC {@code ?} parameter indexes bound to this column
 * @param literalHashes          SHA-256 fingerprints of canonical scalar literals bound to this column
 * @param hasUnverifiableBinding {@code true} if the column is bound to a named parameter
 *                               ({@code :tenant}) or expression whose runtime value cannot be
 *                               verified against {@code OptzTenantContext}
 * @since 0.5.0
 */
public record BoundColumnValues(
        Set<Integer> paramIndexes,
        Set<String> literalHashes,
        boolean hasUnverifiableBinding) {

    /** Shared empty instance. */
    public static final BoundColumnValues EMPTY = new BoundColumnValues(Set.of(), Set.of(), false);

    public BoundColumnValues {
        paramIndexes = paramIndexes == null || paramIndexes.isEmpty() ? Set.of() : Set.copyOf(paramIndexes);
        literalHashes = literalHashes == null || literalHashes.isEmpty() ? Set.of() : Set.copyOf(literalHashes);
    }

    /** Returns {@code true} if no parameter index, literal hash, or unverifiable binding is present. */
    public boolean isEmpty() {
        return paramIndexes.isEmpty() && literalHashes.isEmpty() && !hasUnverifiableBinding;
    }

    /** Returns a new {@link BoundColumnValues} merging this instance with {@code other}. */
    public BoundColumnValues merge(BoundColumnValues other) {
        if (other == null || other.isEmpty()) {
            return this;
        }
        if (this.isEmpty()) {
            return other;
        }
        Set<Integer> mergedParams;
        if (this.paramIndexes.isEmpty()) {
            mergedParams = other.paramIndexes;
        } else if (other.paramIndexes.isEmpty()) {
            mergedParams = this.paramIndexes;
        } else {
            mergedParams = new HashSet<>(this.paramIndexes.size() + other.paramIndexes.size());
            mergedParams.addAll(this.paramIndexes);
            mergedParams.addAll(other.paramIndexes);
        }

        Set<String> mergedHashes;
        if (this.literalHashes.isEmpty()) {
            mergedHashes = other.literalHashes;
        } else if (other.literalHashes.isEmpty()) {
            mergedHashes = this.literalHashes;
        } else {
            mergedHashes = new HashSet<>(this.literalHashes.size() + other.literalHashes.size());
            mergedHashes.addAll(this.literalHashes);
            mergedHashes.addAll(other.literalHashes);
        }
        return new BoundColumnValues(
                mergedParams,
                mergedHashes,
                this.hasUnverifiableBinding || other.hasUnverifiableBinding);
    }
}

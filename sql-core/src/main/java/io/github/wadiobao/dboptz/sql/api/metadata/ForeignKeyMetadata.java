package io.github.wadiobao.dboptz.sql.api.metadata;

import java.util.List;
import java.util.Objects;

/**
 * Immutable metadata for a PostgreSQL foreign-key constraint, capturing both the referencing
 * (child) side and the referenced (parent) side together with whether the child columns are
 * backed by a supporting B-tree index prefix.
 *
 * @param constraintName    PostgreSQL constraint name; never {@code null}
 * @param childSchema       referencing table schema (lowercase); never {@code null}
 * @param childTable        referencing table name (lowercase); never {@code null}
 * @param childColumns      ordered referencing column names (lowercase); never {@code null}
 * @param referencedSchema  referenced parent schema (lowercase); never {@code null}
 * @param referencedTable   referenced parent table (lowercase); never {@code null}
 * @param referencedColumns ordered referenced parent columns (lowercase); never {@code null}
 * @param indexedOnChild    {@code true} if a valid B-tree index on the child table has
 *                          {@code childColumns} as its leading key prefix
 * @since 0.3.0
 */
public record ForeignKeyMetadata(
        String constraintName,
        String childSchema,
        String childTable,
        List<String> childColumns,
        String referencedSchema,
        String referencedTable,
        List<String> referencedColumns,
        boolean indexedOnChild) {

    public ForeignKeyMetadata {
        Objects.requireNonNull(constraintName, "constraintName");
        Objects.requireNonNull(childSchema, "childSchema");
        Objects.requireNonNull(childTable, "childTable");
        Objects.requireNonNull(referencedSchema, "referencedSchema");
        Objects.requireNonNull(referencedTable, "referencedTable");
        childColumns = List.copyOf(childColumns);
        referencedColumns = List.copyOf(referencedColumns);
    }
}

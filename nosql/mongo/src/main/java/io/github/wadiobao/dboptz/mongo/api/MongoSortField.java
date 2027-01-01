package io.github.wadiobao.dboptz.mongo.api;

import java.util.Objects;

/**
 * Literal-free MongoDB sort key specification ({@code field -> 1 | -1}) extracted from
 * {@code FindIterable.sort(...)} or an aggregation {@code $sort} stage.
 *
 * @param field     document field path (for example {@code "createdAt"}); never {@code null}
 * @param direction {@code 1} for ascending or {@code -1} for descending
 * @since 0.6.0
 */
public record MongoSortField(String field, int direction) {

    public MongoSortField {
        Objects.requireNonNull(field, "field");
        direction = direction < 0 ? -1 : 1;
    }
}

package io.github.wadiobao.dboptz.mongo.api;

/**
 * Classification of intercepted MongoDB sync-driver operations.
 *
 * @since 0.5.0
 */
public enum MongoOperationKind {

    FIND(false),
    AGGREGATE(false),
    COUNT(false),
    ESTIMATED_COUNT(false),
    DISTINCT(false),
    WATCH(false),
    INSERT_ONE(true),
    INSERT_MANY(true),
    UPDATE_ONE(true),
    UPDATE_MANY(true),
    REPLACE_ONE(true),
    DELETE_ONE(true),
    DELETE_MANY(true),
    FIND_ONE_AND_DELETE(true),
    FIND_ONE_AND_UPDATE(true),
    FIND_ONE_AND_REPLACE(true),
    BULK_WRITE(true),
    DROP_COLLECTION(true),
    DROP_DATABASE(true),
    DDL_WRITE(true),
    MAP_REDUCE(true),
    RUN_COMMAND(false);

    private final boolean writeOperation;

    MongoOperationKind(boolean writeOperation) {
        this.writeOperation = writeOperation;
    }

    /**
     * Returns {@code true} if this operation kind always mutates data or schema. Note that
     * {@link #AGGREGATE} (via {@code $out}/{@code $merge}) and {@link #RUN_COMMAND} may also be
     * writes depending on {@link MongoOperationInfo#isEffectiveWrite()}.
     */
    public boolean isWriteOperation() {
        return writeOperation;
    }
}

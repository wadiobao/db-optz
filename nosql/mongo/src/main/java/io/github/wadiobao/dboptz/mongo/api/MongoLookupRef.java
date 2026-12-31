package io.github.wadiobao.dboptz.mongo.api;

/**
 * Literal-free summary of a MongoDB {@code $lookup} aggregation stage, capturing join fields and
 * sub-pipeline structure for unindexed foreign-field and pipeline-only pushdown checks.
 *
 * @param fromCollection          target joined collection name, or {@code null}
 * @param localField              local join field when equality-form {@code $lookup} is used, or {@code null}
 * @param foreignField            foreign join field when equality-form {@code $lookup} is used, or {@code null}
 * @param asField                 output array field name ({@code as}), or {@code null}
 * @param hasPipeline             {@code true} when {@code $lookup} defines an inner {@code pipeline}
 * @param pipelineStartsWithMatch {@code true} when the inner {@code pipeline} begins with
 *                                {@code $match}, {@code $geoNear}, or {@code $search}
 * @since 0.6.0
 */
public record MongoLookupRef(
        String fromCollection,
        String localField,
        String foreignField,
        String asField,
        boolean hasPipeline,
        boolean pipelineStartsWithMatch) {
}

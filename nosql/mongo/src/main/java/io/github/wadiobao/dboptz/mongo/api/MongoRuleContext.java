package io.github.wadiobao.dboptz.mongo.api;

import io.github.wadiobao.dboptz.kernel.api.Mode;
import java.util.Objects;

/**
 * Immutable evaluation context passed to a {@link MongoRule}.
 *
 * @param operation analyzed literal-free MongoDB operation IR
 * @param mode      effective enforcement mode for this rule
 * @since 0.5.0
 */
public record MongoRuleContext(
        MongoOperationInfo operation,
        Mode mode) {

    public MongoRuleContext {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(mode, "mode");
    }
}

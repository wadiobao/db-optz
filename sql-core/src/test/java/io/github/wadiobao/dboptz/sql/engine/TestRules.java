package io.github.wadiobao.dboptz.sql.engine;

import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

final class TestRules {
    private TestRules() {
    }

    static SqlRule rule(String id, RuleCategory category, int order, Function<RuleContext, RuleResult> fn) {
        return new SqlRule() {
            public String id() {
                return id;
            }

            public RuleCategory category() {
                return category;
            }

            public int order() {
                return order;
            }

            public RuleResult detect(RuleContext c) {
                return fn.apply(c);
            }
        };
    }

    static SqlRule guard(String id, Function<RuleContext, RuleResult> fn) {
        return rule(id, RuleCategory.GUARD, 100, fn);
    }

    static SqlRule lint(String id, Function<RuleContext, RuleResult> fn) {
        return rule(id, RuleCategory.LINT, 100, fn);
    }

    static RuleEngine engine(Mode mode, boolean dryRun, SqlRule... rules) {
        RuleRegistry registry = new RuleRegistry(List.of(rules));
        return new RuleEngine(CachingSqlParser.create(ParserConfig.defaults()), registry,
                new ModeResolver(mode, Map.of()), Clock.systemUTC(), dryRun);
    }
}

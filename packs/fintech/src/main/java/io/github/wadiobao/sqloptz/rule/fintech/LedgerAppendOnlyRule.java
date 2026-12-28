package io.github.wadiobao.sqloptz.rule.fintech;

import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.RuleCategory;
import io.github.wadiobao.sqloptz.api.RuleContext;
import io.github.wadiobao.sqloptz.api.RuleResult;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.api.StatementInfo;
import io.github.wadiobao.sqloptz.api.metadata.SchemaMetadata;
import io.github.wadiobao.sqloptz.api.metadata.TableMetadata;
import io.github.wadiobao.sqloptz.rule.guard.TableColumnAllowlistRule;
import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Enforces append-only immutability on financial ledger tables.
 *
 * <p>Protects both explicitly configured {@code ledgerTables} and any database table carrying the
 * {@code @sqloptz:append-only} semantic tag in PostgreSQL {@code pg_description}. Permits
 * {@code SELECT} and {@code INSERT}, while blocking {@code UPDATE}, {@code DELETE},
 * {@code INSERT ... ON CONFLICT DO UPDATE}, {@code TRUNCATE}, {@code MERGE}, {@code DROP},
 * {@code ALTER}, {@code CREATE TABLE}, {@code SELECT ... INTO}, or opaque statements targeting a
 * ledger table—including writes nested inside {@code WITH} CTEs.
 *
 * <p>This is a fail-closed {@link RuleCategory#GUARD} rule; in {@link Mode#ENFORCE}, unparseable
 * statements are blocked as well.
 *
 * @since 0.1.0
 */
public final class LedgerAppendOnlyRule implements SqlRule {

    /** Semantic table tag enabling append-only protection directly from schema comments. */
    public static final String SEMANTIC_TAG = "append-only";

    private static final int MAX_NAME_LENGTH = 40;

    private final Set<String> ledgerTables;
    private final boolean honorSchemaTags;

    /**
     * Creates a rule protecting the specified append-only ledger table names (plus any table
     * tagged {@code @sqloptz:append-only} in {@link SchemaMetadata}).
     *
     * @param ledgerTables table names (optionally schema-qualified); never {@code null}
     */
    public LedgerAppendOnlyRule(Collection<String> ledgerTables) {
        this(ledgerTables, true);
    }

    /**
     * Creates a rule with explicit control over {@code @sqloptz:append-only} schema-tag matching.
     *
     * @param ledgerTables    explicitly configured table names; never {@code null}
     * @param honorSchemaTags when {@code true}, also protects tables tagged {@code @sqloptz:append-only}
     * @since 0.4.0
     */
    public LedgerAppendOnlyRule(Collection<String> ledgerTables, boolean honorSchemaTags) {
        Objects.requireNonNull(ledgerTables, "ledgerTables");
        Set<String> normalized = new HashSet<>();
        for (String table : ledgerTables) {
            if (table != null && !table.isBlank()) {
                normalized.add(TableColumnAllowlistRule.normalizeIdentifier(table));
            }
        }
        this.ledgerTables = Set.copyOf(normalized);
        this.honorSchemaTags = honorSchemaTags;
    }

    /** Convenience factory accepting varargs table names. */
    public static LedgerAppendOnlyRule of(String... ledgerTables) {
        Objects.requireNonNull(ledgerTables, "ledgerTables");
        return new LedgerAppendOnlyRule(Set.of(ledgerTables), true);
    }

    /** Creates a rule driven exclusively by {@code @sqloptz:append-only} schema comments. */
    public static LedgerAppendOnlyRule fromSchemaTagsOnly() {
        return new LedgerAppendOnlyRule(Set.of(), true);
    }

    @Override
    public String id() {
        return "GUARD_LEDGER_APPEND_ONLY";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.GUARD;
    }

    @Override
    public int order() {
        return 40;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        if (ledgerTables.isEmpty() && !honorSchemaTags) {
            return RuleResult.pass();
        }
        SchemaMetadata schema = context.schemaMetadata();
        for (StatementInfo statement : context.info().statements()) {
            for (String target : statement.modifiedTables()) {
                if (matchesLedger(target, schema)) {
                    return blockLedger(target);
                }
            }
            if (statement.effects().opaque()) {
                for (String table : statement.tables()) {
                    if (matchesLedger(table, schema)) {
                        return blockLedger(table);
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    private boolean matchesLedger(String rawTable, SchemaMetadata schema) {
        String normalized = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
        if (ledgerTables.contains(normalized) || ledgerTables.contains(stripSchema(normalized))) {
            return true;
        }
        if (honorSchemaTags && schema != null && schema != SchemaMetadata.EMPTY) {
            Optional<TableMetadata> meta = schema.findTable(rawTable);
            return meta.isPresent() && meta.get().hasSemanticTag(SEMANTIC_TAG);
        }
        return false;
    }

    private static RuleResult blockLedger(String rawTable) {
        String normalized = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
        String safeName = normalized.length() > MAX_NAME_LENGTH
                ? normalized.substring(0, MAX_NAME_LENGTH) + "..."
                : normalized;
        return RuleResult.block(
                "append-only ledger table cannot be modified or deleted: " + safeName,
                "Post a compensating reversal entry via INSERT instead of mutating ledger history");
    }

    private static String stripSchema(String normalized) {
        int dot = normalized.lastIndexOf('.');
        return dot >= 0 && dot < normalized.length() - 1 ? normalized.substring(dot + 1) : normalized;
    }
}

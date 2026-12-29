package io.github.wadiobao.dboptz.pack.fintech.rule;

import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.rule.guard.TableColumnAllowlistRule;
import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Enforces append-only immutability on financial ledger tables.
 *
 * <p>Protects both explicitly configured {@code ledgerTables} (supporting both bare and
 * schema-qualified names such as {@code public.ledger_entries}) and any database table carrying
 * the {@code @sqloptz:append-only} semantic tag in PostgreSQL {@code pg_description}. Permits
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
    private final Set<String> ledgerBareTables;
    private final boolean honorSchemaTags;

    public LedgerAppendOnlyRule(Collection<String> ledgerTables) {
        this(ledgerTables, true);
    }

    public LedgerAppendOnlyRule(Collection<String> ledgerTables, boolean honorSchemaTags) {
        Objects.requireNonNull(ledgerTables, "ledgerTables");
        Set<String> normalized = new HashSet<>();
        Set<String> bare = new HashSet<>();
        for (String table : ledgerTables) {
            if (table != null && !table.isBlank()) {
                String norm = TableColumnAllowlistRule.normalizeIdentifier(table);
                normalized.add(norm);
                bare.add(stripSchema(norm));
            }
        }
        this.ledgerTables = Set.copyOf(normalized);
        this.ledgerBareTables = Set.copyOf(bare);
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
        if (!ledgerTables.isEmpty()) {
            String normalized = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
            String schemaTable = stripCatalog(normalized);
            String bare = stripSchema(normalized);
            if (ledgerTables.contains(normalized)
                    || ledgerTables.contains(schemaTable)
                    || ledgerTables.contains(bare)
                    || (normalized.indexOf('.') < 0 && ledgerBareTables.contains(bare))) {
                return true;
            }
        }
        if (honorSchemaTags && schema != null && schema != SchemaMetadata.EMPTY) {
            Optional<TableMetadata> meta = schema.findTable(rawTable);
            if (meta.isPresent()) {
                TableMetadata tm = meta.get();
                if (tm.hasSemanticTag(SEMANTIC_TAG)) {
                    return true;
                }
                if (!ledgerTables.isEmpty() && ledgerTables.contains(tm.schema() + "." + tm.tableName())) {
                    return true;
                }
            }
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

    private static String stripCatalog(String normalized) {
        int lastDot = normalized.lastIndexOf('.');
        if (lastDot <= 0) {
            return normalized;
        }
        int prevDot = normalized.lastIndexOf('.', lastDot - 1);
        return prevDot >= 0 && prevDot < lastDot - 1 ? normalized.substring(prevDot + 1) : normalized;
    }

    private static String stripSchema(String normalized) {
        int dot = normalized.lastIndexOf('.');
        return dot >= 0 && dot < normalized.length() - 1 ? normalized.substring(dot + 1) : normalized;
    }
}

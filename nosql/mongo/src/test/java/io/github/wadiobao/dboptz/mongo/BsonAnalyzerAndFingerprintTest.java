package io.github.wadiobao.dboptz.mongo;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.api.MongoTenantMatchState;
import io.github.wadiobao.dboptz.mongo.internal.BsonAnalyzer;
import java.util.List;
import org.bson.BsonDocument;
import org.bson.BsonJavaScript;
import org.bson.BsonRegularExpression;
import org.bson.Document;
import org.junit.jupiter.api.Test;

class BsonAnalyzerAndFingerprintTest {

    private final BsonAnalyzer analyzer = new BsonAnalyzer(MongoConfig.defaults());

    @Test
    void detectsEmptyAndTautologicalFilters() {
        List<Document> tautologies = List.of(
                new Document(),
                new Document("$comment", "bypass attempt"),
                new Document("$and", List.of()),
                new Document("$and", List.of(new Document(), new Document("$comment", "x"))),
                new Document("$nor", List.of()),
                new Document("$or", List.of(new Document(), new Document("tenantId", "t1"))),
                new Document("_id", new Document("$ne", null)),
                new Document("_id", new Document("$exists", true)),
                new Document("$jsonSchema", new Document()),
                new Document("$expr", new Document("$eq", List.of(1, 1))),
                new Document("$expr", new Document("$literal", true)));

        for (Document filter : tautologies) {
            MongoOperationInfo op = analyzer.analyzeFilterOp(
                    MongoOperationKind.DELETE_MANY, "app", "orders", filter, null, null, null, false, null);
            assertThat(op.parsed()).isTrue();
            assertThat(op.effectivelyEmptyFilter())
                    .as("Expected tautology to be detected as empty filter: %s", filter.toJson())
                    .isTrue();
        }

        MongoOperationInfo selective = analyzer.analyzeFilterOp(
                MongoOperationKind.DELETE_MANY, "app", "orders",
                Filters.and(Filters.eq("tenantId", "t1"), Filters.eq("status", "CANCELLED")),
                null, null, null, false, null);
        assertThat(selective.effectivelyEmptyFilter()).isFalse();
    }

    @Test
    void canonicalShapeFingerprintIsLiteralFreeAndDeterministic() {
        MongoOperationInfo op1 = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "orders",
                new Document("status", "PAID").append("tenantId", "secret-tenant-A").append("amount", 100),
                null, null, null, false, null);
        MongoOperationInfo op2 = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "orders",
                new Document("amount", 999999).append("tenantId", "secret-tenant-B").append("status", "REFUNDED")
                        .append("$comment", "ignored"),
                null, null, null, false, null);

        assertThat(op1.shapeFingerprint()).isEqualTo(op2.shapeFingerprint());
        assertThat(op1.shapeFingerprint()).hasSize(12);
        assertThat(op1.shapeFingerprint()).doesNotContain("secret");
    }

    @Test
    void failsClosedWithTooComplexOnDeeplyNestedBsonDos() {
        Document root = new Document("a", 1);
        Document cur = root;
        for (int i = 0; i < 60; i++) {
            Document next = new Document("k", i);
            cur.put("n", next);
            cur = next;
        }
        MongoOperationInfo op = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "orders", root, null, null, null, false, null);
        assertThat(op.parseStatus()).isEqualTo(ParseStatus.TOO_COMPLEX);
        assertThat(op.parsed()).isFalse();
    }

    @Test
    void detectsServerSideJsAcrossNestedOperatorsAndArrayFilters() {
        MongoOperationInfo whereOp = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "orders",
                new Document("$where", "this.a > 1"), null, null, null, false, null);
        assertThat(whereOp.serverJsDetected()).isTrue();

        MongoOperationInfo jsVal = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "orders",
                new BsonDocument("code", new BsonJavaScript("function() { return true; }")),
                null, null, null, false, null);
        assertThat(jsVal.serverJsDetected()).isTrue();

        MongoOperationInfo pipeFunc = analyzer.analyzeAggregateOp(
                "app", "orders",
                List.of(new Document("$facet", new Document("f", List.of(
                        new Document("$addFields", new Document("x", new Document("$function", new Document("body", "...")))))))),
                false, null);
        assertThat(pipeFunc.serverJsDetected()).isTrue();
    }

    @Test
    void detectsUnanchoredMultilineAndCaseInsensitiveRegex() {
        MongoOperationInfo unanchored = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "users",
                new Document("email", new Document("$regex", "gmail.com")), null, null, null, false, null);
        assertThat(unanchored.unanchoredRegexDetected()).isTrue();

        MongoOperationInfo caseInsensitiveNoCollation = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "users",
                new Document("email", new BsonRegularExpression("^alice", "i")), null, null, null, false, null);
        assertThat(caseInsensitiveNoCollation.unanchoredRegexDetected()).isTrue();
        assertThat(caseInsensitiveNoCollation.unanchoredRegexReason()).contains("Collation");

        MongoOperationInfo caseInsensitiveWithCollation = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "users",
                new Document("email", new BsonRegularExpression("^alice", "i")), null, null, null, true, null);
        assertThat(caseInsensitiveWithCollation.unanchoredRegexDetected()).isFalse();

        MongoOperationInfo anchoredClean = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "users",
                new Document("email", new BsonRegularExpression("^alice", "")), null, null, null, false, null);
        assertThat(anchoredClean.unanchoredRegexDetected()).isFalse();
    }

    @Test
    void provesConjunctiveTenantPredicateAndDetectsAntiIdorMismatchInPlace() {
        try (OptzTenantContext.Scope ignored = OptzTenantContext.open("tenant-1")) {
            MongoOperationInfo matched = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND, "app", "orders",
                    Filters.and(Filters.eq("tenantId", "tenant-1"), Filters.eq("id", 42)),
                    null, null, null, false, null);
            assertThat(matched.tenantFilterState()).isEqualTo(MongoTenantMatchState.MATCHED);

            MongoOperationInfo mismatched = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND, "app", "orders",
                    Filters.eq("tenantId", "tenant-2"), null, null, null, false, null);
            assertThat(mismatched.tenantFilterState()).isEqualTo(MongoTenantMatchState.MISMATCHED);

            // $or, $ne, $exists are NOT conjunctive tenant isolation
            MongoOperationInfo orBypass = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND, "app", "orders",
                    Filters.or(Filters.eq("tenantId", "tenant-1"), Filters.eq("public", true)),
                    null, null, null, false, null);
            assertThat(orBypass.tenantFilterState()).isEqualTo(MongoTenantMatchState.NONE);

            MongoOperationInfo neBypass = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND, "app", "orders",
                    Filters.ne("tenantId", "tenant-2"), null, null, null, false, null);
            assertThat(neBypass.tenantFilterState()).isEqualTo(MongoTenantMatchState.NONE);
        }
    }

    @Test
    void detectsTenantTamperingInUpdateOperatorsPipelineUpdatesAndUpsertSetOnInsert() {
        try (OptzTenantContext.Scope ignored = OptzTenantContext.open("tenant-1")) {
            MongoOperationInfo setTamper = analyzer.analyzeUpdateOp(
                    MongoOperationKind.UPDATE_ONE, "app", "orders",
                    Filters.eq("tenantId", "tenant-1"),
                    new Document("$set", new Document("tenantId", "tenant-2")),
                    null, null, false, false, null);
            assertThat(setTamper.tenantFieldTampered()).isTrue();

            MongoOperationInfo pipelineTamper = analyzer.analyzeUpdateOp(
                    MongoOperationKind.UPDATE_ONE, "app", "orders",
                    Filters.eq("tenantId", "tenant-1"),
                    null,
                    List.of(new Document("$unset", "tenantId")),
                    null, false, false, null);
            assertThat(pipelineTamper.tenantFieldTampered()).isTrue();

            MongoOperationInfo upsertBadSetOnInsert = analyzer.analyzeUpdateOp(
                    MongoOperationKind.UPDATE_ONE, "app", "orders",
                    Filters.eq("tenantId", "tenant-1"),
                    new Document("$setOnInsert", new Document("tenantId", "tenant-2")),
                    null, null, true, false, null);
            assertThat(upsertBadSetOnInsert.tenantFieldTampered()).isTrue();

            MongoOperationInfo upsertGoodSetOnInsert = analyzer.analyzeUpdateOp(
                    MongoOperationKind.UPDATE_ONE, "app", "orders",
                    Filters.eq("tenantId", "tenant-1"),
                    new Document("$setOnInsert", new Document("tenantId", "tenant-1")),
                    null, null, true, false, null);
            assertThat(upsertGoodSetOnInsert.tenantFieldTampered()).isFalse();
        }
    }

    @Test
    void classifiesRunCommandInfraSafeVsDestructiveAndExecutionExplain() {
        MongoOperationInfo ping = analyzer.analyzeRunCommand("app", new Document("ping", 1), null);
        assertThat(ping.rawCommandInfraSafe()).isTrue();
        assertThat(ping.isEffectiveWrite()).isFalse();

        MongoOperationInfo drop = analyzer.analyzeRunCommand("app", new Document("drop", "orders"), null);
        assertThat(drop.rawCommandWrite()).isTrue();
        assertThat(drop.effectivelyEmptyFilter()).isTrue();
        assertThat(drop.collection()).isEqualTo("orders");

        MongoOperationInfo evalCmd = analyzer.analyzeRunCommand("app", new Document("eval", "1+1"), null);
        assertThat(evalCmd.serverJsDetected()).isTrue();

        MongoOperationInfo execExplain = analyzer.analyzeRunCommand(
                "app", new Document("explain", new Document("find", "orders")).append("verbosity", "executionStats"), null);
        assertThat(execExplain.rawCommandExecutionExplain()).isTrue();

        MongoOperationInfo aggOut = analyzer.analyzeAggregateOp(
                "app", "orders",
                List.of(Aggregates.match(Filters.eq("tenantId", "t1")), Aggregates.out("stolen")),
                false, null);
        assertThat(aggOut.hasWritePipelineStage()).isTrue();
        assertThat(aggOut.isEffectiveWrite()).isTrue();
        assertThat(aggOut.referencedCollections()).contains("orders", "stolen");
    }
}

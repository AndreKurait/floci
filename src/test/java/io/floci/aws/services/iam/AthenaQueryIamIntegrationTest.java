package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.BatchGetQueryExecutionResponse;
import software.amazon.awssdk.services.athena.model.InvalidRequestException;
import software.amazon.awssdk.services.athena.model.QueryExecution;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A request about a query is one on the workgroup the query ran in, with that workgroup's own tags. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AthenaQueryIamIntegrationTest {

    private static final String BATCH = "\"athena:BatchGetQueryExecution\"";

    @RegisterExtension
    final TestAccount account = new TestAccount();

    enum Action {
        GetQueryExecution, GetQueryResults, StopQueryExecution, ListQueryExecutions, BatchGetQueryExecution;

        String json() {
            return "\"athena:" + this + "\"";
        }

        void call(AthenaClient client, Query query) {
            String id = query.id();
            switch (this) {
                case GetQueryExecution ->
                        assertEquals(id, client.getQueryExecution(r -> r.queryExecutionId(id)).queryExecution()
                                .queryExecutionId());
                case GetQueryResults -> client.getQueryResults(r -> r.queryExecutionId(id));
                case StopQueryExecution -> client.stopQueryExecution(r -> r.queryExecutionId(id));
                case ListQueryExecutions ->
                        assertEquals(List.of(id), client.listQueryExecutions(r -> r.workGroup(query.group()))
                                .queryExecutionIds());
                case BatchGetQueryExecution ->
                        assertEquals(id, batch(client, id).queryExecutions().getFirst().queryExecutionId());
            }
        }
    }

    @ParameterizedTest
    @EnumSource
    void anActionIsAllowedOnTheWorkGroupOfTheQueryAlone(Action action) {
        Query query = query();
        Query other = query();
        AthenaClient caller = caller(IamTestPolicies.allow(action.json(), query.arn()));
        action.call(caller, query);
        assertDenied(() -> action.call(caller, other));
        for (Action different : Action.values()) {
            if (different != action) {
                assertDenied(() -> different.call(caller, query));
            }
        }
        assertEquals(query.execution(), account.client(AthenaClient.builder())
                .getQueryExecution(r -> r.queryExecutionId(query.id())).queryExecution());
    }

    static Stream<Arguments> actionsAndTagValues() {
        return Arrays.stream(Action.values())
                .flatMap(action -> Stream.of("green", "", " ").map(value -> Arguments.of(action, value)));
    }

    @ParameterizedTest
    @MethodSource("actionsAndTagValues")
    void anActionReadsTheTagsTheWorkGroupHasNow(Action action, String value) {
        Query query = query();
        Query other = query();
        tag(query, value);
        tag(other, "other");
        AthenaClient caller = caller(IamTestPolicies.allowIf(owner(value), action.json()));
        action.call(caller, query);
        assertDenied(() -> action.call(caller, other));
        account.client(AthenaClient.builder()).untagResource(r -> r.resourceARN(query.arn()).tagKeys("Owner"));
        assertDenied(() -> action.call(caller, query));
    }

    @ParameterizedTest
    @EnumSource
    void aDenyOfTheWorkGroupWinsAndAnArnOfAnotherAccountRegionOrPartitionAllowsNothing(Action action) {
        Query query = query();
        String everywhere = IamTestPolicies.allow("\"athena:*\"", "*");
        String denied = IamTestPolicies.deny(IamTestPolicies.allow(action.json(), query.arn()));
        for (String policy : List.of(IamTestPolicies.both(everywhere, denied),
                IamTestPolicies.allow(action.json(), query.arn().replace(account.id(), "222222222222")),
                IamTestPolicies.allow(action.json(), query.arn().replace("us-east-1", "us-west-2")),
                IamTestPolicies.allow(action.json(), query.arn().replace("arn:aws:", "arn:aws-cn:")))) {
            AthenaClient caller = caller(policy);
            assertDenied(() -> action.call(caller, query));
        }
    }

    /** Floci's own rule: a query that is not there has no workgroup, so asking for it needs every resource. */
    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "ListQueryExecutions")
    void aQueryThatIsNotThereNeedsTheActionOnEveryResource(Action action) {
        Query query = query();
        Query absent = new Query(query.group(), query.arn(), UUID.randomUUID().toString(), null);
        AthenaClient scoped = caller(IamTestPolicies.allow(action.json(), query.arn()));
        assertDenied(() -> action.call(scoped, absent));
        String everywhere = IamTestPolicies.allow(action.json(), "*");
        AthenaClient wildcard = caller(everywhere);
        assertThrows(InvalidRequestException.class, () -> action.call(wildcard, absent));
        AthenaClient denied = caller(IamTestPolicies.both(everywhere, IamTestPolicies.deny(everywhere)));
        assertDenied(() -> action.call(denied, absent));
    }

    @Test
    void aBatchIsCheckedForEachWorkGroupItReads() {
        Query query = query();
        Query other = query();
        AthenaClient scoped = caller(IamTestPolicies.allow(BATCH, query.arn()));
        assertDenied(() -> batch(scoped, query.id(), other.id()));

        String missing = UUID.randomUUID().toString();
        BatchGetQueryExecutionResponse partial = batch(scoped, query.id(), missing);
        assertEquals(List.of(query.execution()), partial.queryExecutions());
        assertEquals("QUERY_EXECUTION_NOT_FOUND", partial.unprocessedQueryExecutionIds().getFirst().errorCode());
        assertDenied(() -> batch(scoped, other.id(), missing));

        tag(query, "red");
        tag(other, "blue");
        String others = IamTestPolicies.on(other.arn(), IamTestPolicies.allowIf(owner("blue"), BATCH));
        String each = IamTestPolicies.both(
                IamTestPolicies.on(query.arn(), IamTestPolicies.allowIf(owner("red"), BATCH)), others);
        assertEquals(List.of(query.execution(), other.execution()),
                batch(caller(each), query.id(), other.id()).queryExecutions());
        AthenaClient denied = caller(IamTestPolicies.both(each, IamTestPolicies.deny(others)));
        assertDenied(() -> batch(denied, query.id(), other.id()));
        assertEquals(List.of(query.execution()), batch(denied, query.id()).queryExecutions());
    }

    /** The caller may ask, and is told that the batch finds no execution. */
    @Test
    void aBatchFindsNoQueryOfAnotherAccount() {
        AthenaClient foreign = AwsTestClients.create(AthenaClient.builder(), "742449000001", Region.US_EAST_1);
        try (foreign) {
            String id = foreign.startQueryExecution(r -> r.queryString("SELECT 37")).queryExecutionId();
            QueryExecution before = foreign.getQueryExecution(r -> r.queryExecutionId(id)).queryExecution();
            AthenaClient caller = caller(IamTestPolicies.allow(BATCH, "*"));
            assertEquals("At least one valid query execution Id is required.",
                    assertThrows(InvalidRequestException.class, () -> batch(caller, "742449000001/" + id))
                            .awsErrorDetails().errorMessage());
            assertEquals(before, foreign.getQueryExecution(r -> r.queryExecutionId(id)).queryExecution());
            assertEquals(List.of(before), batch(foreign, id).queryExecutions());
        }
    }

    @ParameterizedTest
    @MethodSource(PartitionMatrix.NON_COMMERCIAL_CASES)
    void aWorkGroupIsCheckedByTheArnOfItsPartition(PartitionCase partitionCase) {
        assumeTrue(!AwsPartitions.publishesSomewhere("athena")
                || AwsPartitions.byId(partitionCase.partition()).offersSigningName("athena"));
        Region region = Region.of(partitionCase.region());
        Query query = query(region, partitionCase.partition());
        Action.BatchGetQueryExecution.call(
                account.userClient(AthenaClient.builder(), region, IamTestPolicies.allow(BATCH, query.arn())), query);
        AthenaClient commercial = account.userClient(AthenaClient.builder(), region, IamTestPolicies.allow(BATCH,
                query.arn().replace("arn:" + partitionCase.partition() + ":", "arn:aws:")));
        assertDenied(() -> batch(commercial, query.id()));
    }

    /** A query and the workgroup it ran in. */
    record Query(String group, String arn, String id, QueryExecution execution) {
    }

    private Query query() {
        return query(Region.US_EAST_1, "aws");
    }

    private Query query(Region region, String partition) {
        AthenaClient athena = account.client(AthenaClient.builder(), region);
        String group = "group-" + UUID.randomUUID();
        athena.createWorkGroup(r -> r.name(group));
        String id = athena.startQueryExecution(r -> r.queryString("SELECT 11").workGroup(group)).queryExecutionId();
        return new Query(group,
                "arn:" + partition + ":athena:" + region + ":" + account.id() + ":workgroup/" + group, id,
                athena.getQueryExecution(r -> r.queryExecutionId(id)).queryExecution());
    }

    private void tag(Query query, String owner) {
        account.client(AthenaClient.builder())
                .tagResource(r -> r.resourceARN(query.arn()).tags(t -> t.key("Owner").value(owner)));
    }

    private AthenaClient caller(String policy) {
        return account.userClient(AthenaClient.builder(), policy);
    }

    private static BatchGetQueryExecutionResponse batch(AthenaClient client, String... ids) {
        return client.batchGetQueryExecution(r -> r.queryExecutionIds(ids));
    }

    private static String owner(String value) {
        return IamTestPolicies.equal("aws:ResourceTag/Owner", value);
    }

    private static void assertDenied(Executable call) {
        AwsSdkErrors.assertAwsError("AccessDeniedException", 400, call);
    }
}

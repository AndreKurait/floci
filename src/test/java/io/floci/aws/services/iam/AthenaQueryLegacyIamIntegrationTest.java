package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionState;
import io.floci.aws.services.athena.model.WorkGroup;
import io.floci.aws.services.athena.model.WorkGroupTag;
import io.floci.aws.services.iam.AthenaQueryIamIntegrationTest.Action;
import io.floci.aws.services.iam.AthenaQueryIamIntegrationTest.Query;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LegacyStorageProbe;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.AthenaException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A query and a workgroup that a build before accounts stored are checked like others, and kept when it is refused. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AthenaQueryLegacyIamIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Inject
    StorageFactory factory;
    @Inject
    RegionResolver regionResolver;
    @TestHTTPResource("/")
    URI endpoint;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @EnumSource
    void aRefusedActionLeavesTheOldRecordsAndAnAllowedOneReadsThem(Action action) throws Exception {
        AccountAwareStorageBackend<String> regions = factory.create("athena", "query-regions.json",
                new TypeReference<Map<String, String>>() {});
        LegacyStorageProbe<QueryExecution> queries = LegacyStorageProbe.of(factory.create("athena", "queries.json",
                new TypeReference<Map<String, QueryExecution>>() {}));
        LegacyStorageProbe<WorkGroup> groups = LegacyStorageProbe.of(factory.create("athena", "workgroups.json",
                new TypeReference<Map<String, WorkGroup>>() {}));
        String account = regionResolver.getDefaultAccountId();
        String name = "legacy-" + UUID.randomUUID();
        String groupKey = "us-east-1:" + name;
        Query query = new Query(name, "arn:aws:athena:us-east-1:" + account + ":workgroup/" + name,
                UUID.randomUUID().toString(), null);
        QueryExecution execution = new QueryExecution(query.id(), "SELECT 43", name, null, null);
        execution.getStatus().setState(QueryExecutionState.SUCCEEDED);
        WorkGroup group = new WorkGroup();
        group.setName(name);
        group.setTags(List.of(new WorkGroupTag("Owner", "legacy-owner")));
        JsonNode storedQuery = MAPPER.valueToTree(execution);
        JsonNode storedGroup = MAPPER.valueToTree(group);
        String allowed = IamTestPolicies.on(query.arn(), IamTestPolicies.allowIf(
                IamTestPolicies.equal("aws:ResourceTag/Owner", "legacy-owner"), action.json()));
        try {
            queries.put(query.id(), execution);
            groups.put(groupKey, group);
            try (AthenaClient denied = caller(IamTestPolicies.both(IamTestPolicies.allow("\"athena:*\"", "*"),
                    IamTestPolicies.deny(allowed)), Region.US_EAST_1)) {
                AwsSdkErrors.assertAwsError("AccessDeniedException", 400, () -> action.call(denied, query));
            }
            assertSame(execution, queries.get(query.id()).orElse(null));
            assertTrue(queries.get(account + "/" + query.id()).isEmpty());
            assertTrue(regions.getForAccount(account, query.id()).isEmpty());

            try (AthenaClient caller = caller(allowed, Region.US_EAST_1);
                    AthenaClient elsewhere = caller(allowed, Region.US_WEST_2)) {
                action.call(caller, query);
                action.call(caller, query);
                AthenaException refused = assertThrows(AthenaException.class, () -> action.call(elsewhere, query));
                assertEquals(400, refused.statusCode());
                assertTrue(List.of("AccessDeniedException", "InvalidRequestException")
                        .contains(refused.awsErrorDetails().errorCode()));
            }
            if (action != Action.ListQueryExecutions) {
                assertEquals("us-east-1", regions.getForAccount(account, query.id()).orElseThrow());
                assertTrue(queries.get(query.id()).isEmpty());
                assertSame(execution, queries.get(account + "/" + query.id()).orElseThrow());
            }
            assertSame(group, groups.get(groupKey).orElseThrow());
            assertTrue(groups.get(account + "/" + groupKey).isEmpty());
            assertEquals(storedQuery, MAPPER.valueToTree(execution));
            assertEquals(storedGroup, MAPPER.valueToTree(group));
        } finally {
            regions.deleteForAccount(account, query.id());
            queries.delete(query.id());
            queries.delete(account + "/" + query.id());
            groups.delete(groupKey);
            groups.delete(account + "/" + groupKey);
        }
    }

    /** A user of the default account, whose the records without an account are. */
    private AthenaClient caller(String policy, Region region) {
        String user = "legacy-" + UUID.randomUUID();
        String administrator = EnforcementFixtures.auth("test", "iam");
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), administrator, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), administrator, user, "test", policy);
        return AwsTestClients.create(AthenaClient.builder(), key.accessKeyId(), key.secretAccessKey(), region);
    }
}

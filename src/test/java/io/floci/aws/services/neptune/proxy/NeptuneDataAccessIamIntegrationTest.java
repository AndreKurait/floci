package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.MultiMap;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Neptune's IAM database authentication against Floci's own policy evaluation, IAM enforcement on: the cases AWS's
 * guide sets out for data-access policies, each with a user of the cluster's account signing as a Neptune client does.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class NeptuneDataAccessIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String RESOURCE_ID = "cluster-ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final String CLUSTER_ARN = "arn:aws:neptune-db:" + REGION + ":" + ACCOUNT + ":" + RESOURCE_ID + "/*";

    @Inject
    IamService iamService;

    @Inject
    NeptuneDataAccess dataAccess;

    @Inject
    ObjectMapper mapper;

    @Test
    void theQueryLanguageConditionTakesAwsCasing() {
        String upper = statement("neptune-db:ReadDataViaQuery", CLUSTER_ARN,
                Map.of("StringEquals", Map.of("neptune-db:QueryLanguage", "Gremlin")));
        String lower = statement("neptune-db:ReadDataViaQuery", CLUSTER_ARN,
                Map.of("StringEquals", Map.of("neptune-db:QueryLanguage", "gremlin")));

        assertEquals(Optional.empty(), asUserWith(upper, caller -> refusal(caller, Set.of(NeptuneDataAccess.READ),
                "1.3.2.1")));
        assertTrue(asUserWith(lower, caller -> refusal(caller, Set.of(NeptuneDataAccess.READ), "1.3.2.1"))
                .isPresent(), "a value AWS spells otherwise matches nothing");
    }

    @Test
    void aPropertyStepNeedsDeleteBesidesReadAndWrite() {
        String readWrite = statement(List.of("neptune-db:ReadDataViaQuery", "neptune-db:WriteDataViaQuery"),
                CLUSTER_ARN, null);

        Optional<String> refusal = asUserWith(readWrite, caller -> refusal(caller,
                GremlinRequestGuard.scriptActions("g.V('1').property('k', 'v')"), "1.3.2.1"));

        assertTrue(refusal.orElse("").contains("neptune-db:DeleteDataViaQuery"), String.valueOf(refusal));
        assertEquals(Optional.empty(), asUserWith(readWrite, caller -> refusal(caller,
                GremlinRequestGuard.scriptActions("g.addV('person')"), "1.3.2.1")));
    }

    @Test
    void connectAloneAdmitsAConnectionBefore120AndNoQueryAfter() {
        String connect = statement("neptune-db:connect", CLUSTER_ARN, null);

        assertEquals(Optional.empty(), asUserWith(connect, caller -> refusal(caller,
                NeptuneDataAccess.connectionActions(access("1.1.1.0")), "1.1.1.0")), "connect on a 1.1 engine");
        assertTrue(asUserWith(connect, caller -> refusal(caller, NeptuneDataAccess.queryActions(
                Set.of(NeptuneDataAccess.READ), access("1.2.0.0")), "1.2.0.0")).isPresent(),
                "connect is deprecated from 1.2.0.0: a query needs the query actions");
    }

    @Test
    void aPolicyNamingTheClusterIdentifierRatherThanItsResourceIdMatchesNothing() {
        String byIdentifier = statement("neptune-db:*", "arn:aws:neptune-db:" + REGION + ":" + ACCOUNT
                + ":my-cluster/*", null);
        String byResourceId = statement("neptune-db:*", CLUSTER_ARN, null);

        assertTrue(asUserWith(byIdentifier, caller -> refusal(caller, Set.of(NeptuneDataAccess.READ), "1.3.2.1"))
                .isPresent());
        assertEquals(Optional.empty(), asUserWith(byResourceId, caller -> refusal(caller,
                Set.of(NeptuneDataAccess.READ, NeptuneDataAccess.WRITE, NeptuneDataAccess.DELETE), "1.3.2.1")));
    }

    @Test
    void theLocalTestKeyIsLetInAsItIsForAnRdsIamToken() {
        NeptuneDataAccess.Caller caller = assertInstanceOf(NeptuneDataAccess.Caller.class,
                dataAccess.verify(signed(new NeptuneTestSigner()), access("1.3.2.1")));

        assertEquals(Optional.empty(), refusal(caller.authorization(), Set.of(NeptuneDataAccess.READ,
                NeptuneDataAccess.WRITE, NeptuneDataAccess.DELETE), "1.3.2.1"));
    }

    private Optional<String> refusal(String authorization, Set<String> actions, String engine) {
        return dataAccess.refusal(authorization, actions, "Gremlin", "127.0.0.1", access(engine));
    }

    private static NeptuneAccess access(String engine) {
        return new NeptuneAccess(true, ACCOUNT, REGION, RESOURCE_ID, engine, Set.of("localhost"), 8182);
    }

    /** Runs {@code check} with the {@code Authorization} of a request signed by a new user that has {@code policy}. */
    private Optional<String> asUserWith(String policy, Function<String, Optional<String>> check) {
        String user = "neptune-" + UUID.randomUUID().toString().substring(0, 8);
        return RequestScopes.callAs(ACCOUNT, REGION, () -> {
            iamService.createUser(user, "/");
            AccessKey key = null;
            try {
                iamService.putUserPolicy(user, "data", policy);
                key = iamService.createAccessKey(user);
                NeptuneDataAccess.Caller caller = assertInstanceOf(NeptuneDataAccess.Caller.class,
                        dataAccess.verify(signed(new NeptuneTestSigner().credentials(key.getAccessKeyId(),
                                key.getSecretAccessKey(), null)), access("1.3.2.1")));
                return check.apply(caller.authorization());
            } finally {
                if (key != null) {
                    iamService.deleteAccessKey(user, key.getAccessKeyId());
                }
                iamService.deleteUserPolicy(user, "data");
                iamService.deleteUser(user);
            }
        });
    }

    private static NeptuneDataAccess.SignedRequest signed(NeptuneTestSigner signer) {
        MultiMap headers = MultiMap.caseInsensitiveMultiMap();
        signer.sign("GET", "localhost:8182", "/gremlin", null).forEach(headers::add);
        return new NeptuneDataAccess.SignedRequest("GET", "/gremlin", null, headers,
                NeptuneDataAccess.EMPTY_PAYLOAD_SHA256);
    }

    private String statement(Object action, String resource, Map<String, Object> condition) {
        Map<String, Object> statement = new LinkedHashMap<>();
        statement.put("Effect", "Allow");
        statement.put("Action", action);
        statement.put("Resource", resource);
        if (condition != null) {
            statement.put("Condition", condition);
        }
        return mapper.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", List.of(statement)));
    }
}

package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionUrlAuthType;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code lambda:FunctionArn} holds the ARN of the function an event source mapping is associated with, or a function
 * URL is configured on: "Event source mappings are always associated with a function. You can also use the
 * lambda:FunctionArn condition to restrict actions by associated function"
 * (https://docs.aws.amazon.com/lambda/latest/dg/lambda-api-permissions-ref.html).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaFunctionArnConditionIamIntegrationTest {

    private static final String ACCOUNT = "741681410067";
    private static final Region REGION = Region.US_EAST_1;
    private static final String ACTIONS = "\"lambda:*EventSourceMapping\",\"lambda:*FunctionUrlConfig\"";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private LambdaClient owner;
    private String own;
    private String other;
    private String ownArn;
    private String otherArn;

    @BeforeEach
    void createFunctions() throws Exception {
        owner = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint);
        own = "own-" + UUID.randomUUID();
        other = "other-" + UUID.randomUUID();
        ownArn = function(own);
        otherArn = function(other);
    }

    @AfterEach
    void close() {
        owner.close();
    }

    @Test
    void aMappingIsCreatedForTheFunctionTheRequestNamesInEveryForm() {
        try (LambdaClient caller = caller(allow("StringEquals", ownArn))) {
            for (String named : forms(own)) {
                String uuid = create(caller, named);
                assertEquals(ownArn, owner.getEventSourceMapping(r -> r.uuid(uuid)).functionArn(), named);
            }
            for (String named : forms(other)) {
                denied(() -> create(caller, named));
            }
            // The key of a version or alias is its ARN, which the mapping is stored with.
            denied(() -> create(caller, own + ":live"));
        }
        try (LambdaClient caller = caller(allow("StringEquals", ownArn + ":live"))) {
            for (String named : forms(own + ":live")) {
                String uuid = create(caller, named);
                assertEquals(ownArn + ":live", owner.getEventSourceMapping(r -> r.uuid(uuid)).functionArn(), named);
            }
            denied(() -> create(caller, own));
        }
    }

    @Test
    void aStoredMappingIsReadAndDeletedAsOneOfItsFunction() {
        String ofOwn = create(owner, own);
        String ofOther = create(owner, other);
        String ofAlias = create(owner, own + ":live");
        try (LambdaClient caller = caller(allow("StringEquals", ownArn))) {
            assertEquals(ownArn, caller.getEventSourceMapping(r -> r.uuid(ofOwn)).functionArn());
            for (String refused : List.of(ofOther, ofAlias, UUID.randomUUID().toString())) {
                denied(() -> caller.getEventSourceMapping(r -> r.uuid(refused)));
                denied(() -> caller.deleteEventSourceMapping(r -> r.uuid(refused)));
                denied(() -> caller.updateEventSourceMapping(r -> r.uuid(refused).batchSize(5)));
            }
            caller.updateEventSourceMapping(r -> r.uuid(ofOwn).batchSize(5));
            caller.deleteEventSourceMapping(r -> r.uuid(ofOwn));
        }
        assertThrows(ResourceNotFoundException.class, () -> owner.getEventSourceMapping(r -> r.uuid(ofOwn)));
        assertEquals(otherArn, owner.getEventSourceMapping(r -> r.uuid(ofOther)).functionArn());
    }

    @Test
    void anUpdateMovingAMappingIsCheckedOnBothFunctions() {
        String ofOwn = create(owner, own);
        String ofOther = create(owner, other);
        try (LambdaClient caller = caller(allow("StringEquals", ownArn))) {
            for (String named : forms(other)) {
                denied(() -> caller.updateEventSourceMapping(r -> r.uuid(ofOwn).functionName(named)));
            }
            for (String named : forms(own)) {
                denied(() -> caller.updateEventSourceMapping(r -> r.uuid(ofOther).functionName(named)));
                assertEquals(ownArn, caller.updateEventSourceMapping(r -> r.uuid(ofOwn).functionName(named))
                        .functionArn());
            }
        }
        try (LambdaClient caller = caller(allow("StringEquals", ownArn + "\",\"" + otherArn))) {
            assertEquals(ownArn, caller.updateEventSourceMapping(r -> r.uuid(ofOther).functionName(own)).functionArn());
        }
        try (LambdaClient caller = caller(denyFor(otherArn))) {
            denied(() -> caller.updateEventSourceMapping(r -> r.uuid(ofOwn).functionName(other)));
            assertEquals(ownArn, owner.getEventSourceMapping(r -> r.uuid(ofOwn)).functionArn());
        }
    }

    /** The task's role is checked as the caller of the same request made directly is. */
    @Test
    void aStateMachineUpdatingAMappingIsCheckedOnBothFunctions() throws Exception {
        String ofOwn = create(owner, own);
        String ofOther = create(owner, other);
        StepFunctionsTestClient states = new StepFunctionsTestClient(endpoint.getPort(), cleanup);
        String role = states.role(ACCOUNT, "mapping-", StepFunctionsTestClient.STATES_TRUST,
                document(allow("StringEquals", ownArn)));

        for (Map<String, Object> refused : List.<Map<String, Object>>of(Map.of("Uuid", ofOther, "BatchSize", 5),
                Map.of("Uuid", ofOther, "FunctionName", own), Map.of("Uuid", ofOwn, "FunctionName", other))) {
            assertEquals("Lambda.AccessDeniedException", update(states, role, refused).getString("error"),
                    refused.toString());
        }
        for (Map<String, Object> allowed : List.<Map<String, Object>>of(Map.of("Uuid", ofOwn, "BatchSize", 5),
                Map.of("Uuid", ofOwn, "FunctionName", own))) {
            assertEquals("SUCCEEDED", update(states, role, allowed).getString("status"), allowed.toString());
        }
        assertEquals(ownArn, owner.getEventSourceMapping(r -> r.uuid(ofOwn)).functionArn());
        assertEquals(otherArn, owner.getEventSourceMapping(r -> r.uuid(ofOther)).functionArn());
    }

    @Test
    void aStatementDenyingAFunctionHoldsHoweverTheRequestNamesIt() {
        String ofOther = create(owner, other);
        try (LambdaClient caller = caller(denyFor(otherArn))) {
            for (String named : forms(other)) {
                denied(() -> create(caller, named));
            }
            denied(() -> caller.getEventSourceMapping(r -> r.uuid(ofOther)));
            denied(() -> caller.updateEventSourceMapping(r -> r.uuid(ofOther).functionName(own)));
            denied(() -> caller.deleteEventSourceMapping(r -> r.uuid(ofOther)));
            create(caller, own);
            // Another account's function of the name is not this account's.
            assertThrows(ResourceNotFoundException.class, () -> create(caller, "111122223333:function:" + own));
        }
    }

    @Test
    void aFunctionUrlIsConfiguredOnTheFunctionTheRequestIsCheckedOn() {
        try (LambdaClient caller = caller(allow("StringEquals", ownArn))) {
            caller.createFunctionUrlConfig(r -> r.functionName(own).authType(FunctionUrlAuthType.AWS_IAM));
            assertEquals(ownArn, caller.getFunctionUrlConfig(r -> r.functionName(own)).functionArn());
            caller.updateFunctionUrlConfig(r -> r.functionName(own).authType(FunctionUrlAuthType.AWS_IAM));
            caller.deleteFunctionUrlConfig(r -> r.functionName(own));

            denied(() -> caller.createFunctionUrlConfig(r -> r.functionName(other)
                    .authType(FunctionUrlAuthType.AWS_IAM)));
            denied(() -> caller.getFunctionUrlConfig(r -> r.functionName(other)));
            denied(() -> caller.updateFunctionUrlConfig(r -> r.functionName(other)));
            denied(() -> caller.deleteFunctionUrlConfig(r -> r.functionName(other)));
            denied(() -> caller.getFunctionUrlConfig(r -> r.functionName(own).qualifier("live")));
        }
        try (LambdaClient caller = caller(allow("StringEquals", ownArn + ":live"))) {
            assertEquals(ownArn + ":live", caller.createFunctionUrlConfig(r -> r.functionName(own).qualifier("live")
                    .authType(FunctionUrlAuthType.AWS_IAM)).functionArn());
            caller.deleteFunctionUrlConfig(r -> r.functionName(own).qualifier("live"));
        }
    }

    /** The Service Reference lists the key on none of the tag actions, which an event source mapping takes too. */
    @Test
    void aTagActionOnAMappingCarriesNoFunction() {
        String mapping = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":event-source-mapping:" + create(owner, own);
        try (LambdaClient caller = caller("{\"Effect\":\"Allow\",\"Action\":\"lambda:ListTags\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"lambda:FunctionArn\":\"" + ownArn + "\"}}}")) {
            denied(() -> caller.listTags(r -> r.resource(mapping)));
        }
        try (LambdaClient caller = caller("{\"Effect\":\"Allow\",\"Action\":\"lambda:ListTags\",\"Resource\":\"*\","
                + "\"Condition\":{\"Null\":{\"lambda:FunctionArn\":\"true\"}}}")) {
            assertEquals(Map.of(), caller.listTags(r -> r.resource(mapping)).tags());
        }
    }

    /** A function by its name, its partial ARNs and its ARN. */
    private static List<String> forms(String name) {
        return List.of(name, "function:" + name, ACCOUNT + ":function:" + name,
                "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:" + name);
    }

    private String function(String name) throws Exception {
        String arn = LambdaFunctionUrlFixtures.createFunction(owner, name, ACCOUNT, REGION, endpoint, cleanup);
        owner.publishVersion(r -> r.functionName(name));
        owner.createAlias(r -> r.functionName(name).name("live").functionVersion("1"));
        return arn;
    }

    /** A disabled mapping of the function to a topic of its own, so nothing polls the endpoint. */
    private String create(LambdaClient client, String function) {
        String uuid = client.createEventSourceMapping(r -> r.functionName(function)
                .topics("orders-" + UUID.randomUUID()).enabled(false)
                .selfManagedEventSource(source -> source.endpointsWithStrings(
                        Map.of("KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092"))))).uuid();
        cleanup.register(() -> {
            try (LambdaClient root = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
                root.deleteEventSourceMapping(r -> r.uuid(uuid));
            } catch (ResourceNotFoundException deleted) {
                // The test deleted it.
            }
        });
        return uuid;
    }

    private static JsonPath update(StepFunctionsTestClient states, String role, Map<String, Object> request)
            throws Exception {
        String machine = states.machine(ACCOUNT, "mapping-", Map.of("Type", "Task", "End", true,
                "Resource", "arn:aws:states:::aws-sdk:lambda:updateEventSourceMapping", "Parameters", request), role);
        return states.terminal(ACCOUNT, states.start(ACCOUNT, machine, "{}"), 20).jsonPath();
    }

    private static String document(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    private static String allow(String operator, String functionArn) {
        return "{\"Effect\":\"Allow\",\"Action\":[" + ACTIONS + "],\"Resource\":\"*\",\"Condition\":{\"" + operator
                + "\":{\"lambda:FunctionArn\":[\"" + functionArn + "\"]}}}";
    }

    private static String denyFor(String functionArn) {
        return "{\"Effect\":\"Allow\",\"Action\":\"lambda:*\",\"Resource\":\"*\"},"
                + allow("StringEquals", functionArn).replace("\"Allow\"", "\"Deny\"");
    }

    private LambdaClient caller(String statements) {
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        String user = "function-arn-" + UUID.randomUUID();
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, user, "function",
                document(statements));
        return AwsTestClients.create(LambdaClient.builder(), credentials.accessKeyId(), credentials.secretAccessKey(),
                REGION, endpoint);
    }

    private static void denied(Runnable call) {
        LambdaException refused = assertThrows(LambdaException.class, call::run);
        assertEquals(403, refused.statusCode());
    }
}

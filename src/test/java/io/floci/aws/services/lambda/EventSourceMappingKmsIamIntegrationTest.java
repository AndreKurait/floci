package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.SdkResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.CreateEventSourceMappingRequest;
import software.amazon.awssdk.services.lambda.model.CreateEventSourceMappingResponse;
import software.amazon.awssdk.services.lambda.model.EndPointType;
import software.amazon.awssdk.services.lambda.model.EventSourceMappingConfiguration;
import software.amazon.awssdk.services.lambda.model.EventSourcePosition;
import software.amazon.awssdk.services.lambda.model.Filter;
import software.amazon.awssdk.services.lambda.model.FilterCriteria;
import software.amazon.awssdk.services.lambda.model.FilterCriteriaError;
import software.amazon.awssdk.services.lambda.model.GetEventSourceMappingResponse;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.UpdateEventSourceMappingResponse;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The filter criteria of an event source mapping with a customer managed key, with IAM enforcement on, as the Lambda
 * Developer Guide has them ("Encryption of filter criteria"): {@code kms:GenerateDataKey} and {@code kms:DescribeKey}
 * to encrypt them, {@code kms:Decrypt} to see them in GetEventSourceMapping or DeleteEventSourceMapping, and null in
 * ListEventSourceMappings. The requests carry the ARNs of the function and the event source as their encryption context.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventSourceMappingKmsIamIntegrationTest {

    private static final String ACCOUNT = "741681410041";
    private static final Region REGION = Region.US_EAST_1;
    private static final String STREAM = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders";
    private static final FilterCriteria FILTERS = filters("order");
    private static final String ALLOW_LAMBDA =
            "{\"Effect\":\"Allow\",\"Action\":[\"lambda:*\",\"iam:PassRole\"],\"Resource\":\"*\"}";
    private static final String ALLOW_ALL = ALLOW_LAMBDA + ",{\"Effect\":\"Allow\",\"Action\":\"kms:*\","
            + "\"Resource\":\"*\"}";
    private static final String ALLOWED = policy(ALLOW_ALL);

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String function;
    private String key;

    @BeforeEach
    void createFunctionAndKey() {
        function = function();
        key = key();
    }

    @Test
    void aCallerAllowedTheKeySeesTheCriteriaButForTheList() {
        asUser(ALLOWED, user -> {
            CreateEventSourceMappingResponse created = create(user, key, FILTERS);
            assertEquals(key, created.kmsKeyArn());
            assertEquals(FILTERS, created.filterCriteria());
            assertEquals(FILTERS, get(user, created.uuid()).filterCriteria());

            EventSourceMappingConfiguration listed = user.listEventSourceMappings(r -> r.functionName(function))
                    .eventSourceMappings().getFirst();
            assertEquals(key, listed.kmsKeyArn());
            assertNull(listed.filterCriteria());
            assertNull(listed.filterCriteriaError());

            assertEquals(FILTERS, user.deleteEventSourceMapping(r -> r.uuid(created.uuid())).filterCriteria());
        });
    }

    @Test
    void aCallerNotAllowedToDecryptSeesTheErrorInTheirPlace() {
        String uuid = admin(lambda -> create(lambda, key, FILTERS)).uuid();
        for (String policy : List.of(denied("kms:Decrypt"), policy(ALLOW_LAMBDA))) {
            asUser(policy, user -> {
                assertWithheld(get(user, uuid), "AccessDeniedException", "kms:Decrypt");
                assertWithheld(user.updateEventSourceMapping(r -> r.uuid(uuid).batchSize(5)), "AccessDeniedException",
                        "kms:Decrypt");
            });
        }
        asUser(denied("kms:Decrypt"), user -> {
            assertWithheld(create(user, key, FILTERS), "AccessDeniedException", "kms:Decrypt");
            assertWithheld(user.deleteEventSourceMapping(r -> r.uuid(uuid)), "AccessDeniedException", "kms:Decrypt");
        });
    }

    @Test
    void encryptingNeedsTheKeysDetailsAndADataKey() {
        String plain = admin(lambda -> create(lambda, null, FILTERS)).uuid();
        String keyed = admin(lambda -> create(lambda, key, FILTERS)).uuid();
        for (String action : List.of("kms:DescribeKey", "kms:GenerateDataKey")) {
            asUser(denied(action), user -> {
                assertDenied(() -> create(user, key, FILTERS), action);
                assertDenied(() -> user.updateEventSourceMapping(r -> r.uuid(plain).kmsKeyArn(key)), action);
                assertDenied(() -> user.updateEventSourceMapping(r -> r.uuid(keyed).filterCriteria(filters("other"))),
                        action);
                assertEquals(5, user.updateEventSourceMapping(r -> r.uuid(keyed).batchSize(5)).batchSize());
            });
        }
        assertNull(admin(lambda -> get(lambda, plain)).kmsKeyArn());
        assertEquals(FILTERS, admin(lambda -> get(lambda, keyed)).filterCriteria());
    }

    /** Criteria the update leaves as they are would otherwise be readable by whoever may take their key away. */
    @Test
    void takingTheCriteriaOutOfTheirKeyNeedsDecryptOnIt() {
        String next = key();
        String other = function();
        String uuid = admin(lambda -> create(lambda, key, FILTERS)).uuid();
        asUser(denied("kms:Decrypt"), user -> {
            assertDenied(() -> user.updateEventSourceMapping(r -> r.uuid(uuid).kmsKeyArn("")), "kms:Decrypt");
            assertDenied(() -> user.updateEventSourceMapping(r -> r.uuid(uuid).kmsKeyArn(next)), "kms:Decrypt");
            assertDenied(() -> user.updateEventSourceMapping(r -> r.uuid(uuid).functionName(other)), "kms:Decrypt");
            assertEquals(filters("new"), user.updateEventSourceMapping(r -> r.uuid(uuid).kmsKeyArn("")
                    .filterCriteria(filters("new"))).filterCriteria());
        });
        assertNull(admin(lambda -> get(lambda, uuid)).kmsKeyArn());

        String moved = admin(lambda -> create(lambda, key, FILTERS)).uuid();
        asUser(ALLOWED, user -> {
            assertEquals(next, user.updateEventSourceMapping(r -> r.uuid(moved).kmsKeyArn(next)).kmsKeyArn());
            UpdateEventSourceMappingResponse freed = user.updateEventSourceMapping(r -> r.uuid(moved).kmsKeyArn(""));
            assertNull(freed.kmsKeyArn());
            assertEquals(FILTERS, freed.filterCriteria());
        });
    }

    @Test
    void theRequestCarriesTheFunctionAndTheSourceAsItsEncryptionContext() {
        String arn = admin(lambda -> lambda.getFunctionConfiguration(r -> r.functionName(function)).functionArn());
        String uuid = admin(lambda -> create(lambda, key, FILTERS)).uuid();
        String kafka = admin(lambda -> createForKafka(lambda, key)).uuid();
        String context = "\"kms:EncryptionContext:aws:lambda:";
        asUser(decryptingWhen("{\"StringEquals\":{" + context + "FunctionArn\":\"" + arn + "\"," + context
                + "EventSourceArn\":\"" + STREAM + "\"}}"), user -> {
            assertEquals(FILTERS, get(user, uuid).filterCriteria());
            assertWithheld(get(user, kafka), "AccessDeniedException", "kms:Decrypt");
        });
        asUser(decryptingWhen("{\"StringEquals\":{" + context + "EventSourceArn\":\"" + STREAM + "2\"}}"),
                user -> assertWithheld(get(user, uuid), "AccessDeniedException", "kms:Decrypt"));
        asUser(decryptingWhen("{\"StringEquals\":{" + context + "FunctionArn\":\"" + arn + "\"},\"Null\":{" + context
                + "EventSourceArn\":\"true\"}}"), user -> {
            assertEquals(FILTERS, get(user, kafka).filterCriteria());
            assertWithheld(get(user, uuid), "AccessDeniedException", "kms:Decrypt");
        });
    }

    @Test
    void theRequestIsMadeThroughLambda() {
        String uuid = admin(lambda -> create(lambda, key, FILTERS)).uuid();
        asUser(decryptingWhen("{\"StringEquals\":{\"kms:ViaService\":\"lambda.us-east-1.amazonaws.com\"}}"),
                user -> assertEquals(FILTERS, get(user, uuid).filterCriteria()));
        asUser(decryptingWhen("{\"StringEquals\":{\"kms:ViaService\":\"sqs.us-east-1.amazonaws.com\"}}"),
                user -> assertWithheld(get(user, uuid), "AccessDeniedException", "kms:Decrypt"));
    }

    @Test
    void aKeyKmsDoesNotUseIsRefusedAndWithholdsTheCriteriaFromEveryone() {
        String uuid = admin(lambda -> create(lambda, key, FILTERS)).uuid();
        kms(kms -> kms.disableKey(r -> r.keyId(key)));
        asUser(ALLOWED, user -> {
            assertWithheld(get(user, uuid), "DisabledException", key);
            assertThrows(InvalidParameterValueException.class, () -> create(user, key, FILTERS));
            assertThrows(InvalidParameterValueException.class, () -> create(user,
                    "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/" + UUID.randomUUID(), FILTERS));
            assertEquals(filters("new"), user.updateEventSourceMapping(r -> r.uuid(uuid).kmsKeyArn("")
                    .filterCriteria(filters("new"))).filterCriteria());
        });
    }

    /** An alias pointed at another key later must not release what a deny on the first one keeps. */
    @Test
    void anAliasIsRecordedAsTheKeyItNamed() {
        String alias = "alias/filters-" + suffix();
        kms(kms -> kms.createAlias(r -> r.aliasName(alias).targetKeyId(key)));

        assertEquals(key, admin(lambda -> create(lambda, "arn:aws:kms:us-east-1:" + ACCOUNT + ":" + alias, FILTERS))
                .kmsKeyArn());
    }

    @Test
    void aMappingWithoutAKeyNeedsNoKmsPermission() {
        asUser(policy(ALLOW_LAMBDA), user -> {
            String uuid = create(user, null, FILTERS).uuid();
            assertEquals(FILTERS, get(user, uuid).filterCriteria());
            assertEquals(FILTERS, user.listEventSourceMappings(r -> r.functionName(function)).eventSourceMappings()
                    .getFirst().filterCriteria());
            assertEquals(FILTERS, user.updateEventSourceMapping(r -> r.uuid(uuid).kmsKeyArn("")).filterCriteria());
        });
    }

    private CreateEventSourceMappingResponse create(LambdaClient lambda, String key, FilterCriteria filters) {
        return create(lambda, r -> r.eventSourceArn(STREAM).filterCriteria(filters).kmsKeyArn(key));
    }

    private CreateEventSourceMappingResponse createForKafka(LambdaClient lambda, String key) {
        return create(lambda, r -> r.topics("orders").filterCriteria(FILTERS).kmsKeyArn(key).selfManagedEventSource(
                s -> s.endpoints(Map.of(EndPointType.KAFKA_BOOTSTRAP_SERVERS, List.of("broker.example.com:9092")))));
    }

    private CreateEventSourceMappingResponse create(LambdaClient lambda,
                                                    Consumer<CreateEventSourceMappingRequest.Builder> source) {
        CreateEventSourceMappingResponse created = lambda.createEventSourceMapping(r -> source.accept(
                r.functionName(function).enabled(false).startingPosition(EventSourcePosition.LATEST)));
        cleanup.register(() -> admin(cleaner -> cleaner.listEventSourceMappings().eventSourceMappings().stream()
                .filter(mapping -> created.uuid().equals(mapping.uuid()))
                .map(mapping -> cleaner.deleteEventSourceMapping(r -> r.uuid(mapping.uuid()))).toList()));
        return created;
    }

    private static GetEventSourceMappingResponse get(LambdaClient lambda, String uuid) {
        return lambda.getEventSourceMapping(r -> r.uuid(uuid));
    }

    private static FilterCriteria filters(String type) {
        return FilterCriteria.builder().filters(Filter.builder().pattern("{\"data\":{\"type\":[\"" + type + "\"]}}")
                .build()).build();
    }

    private String function() {
        String name = "kms-filters-" + suffix();
        String role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", name,
                IamTestPolicies.LAMBDA_TRUST_POLICY,
                policy("{\"Effect\":\"Allow\",\"Action\":\"kinesis:*\",\"Resource\":\"*\"}"));
        admin(lambda -> lambda.createFunction(r -> r.functionName(name).runtime("nodejs22.x").handler("index.handler")
                .role(role).code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'ok';"))))));
        cleanup.register(() -> admin(lambda -> lambda.deleteFunction(r -> r.functionName(name))));
        return name;
    }

    private String key() {
        return kms(kms -> kms.createKey(r -> r.description("filter criteria")).keyMetadata().arn());
    }

    private static void assertWithheld(SdkResponse response, String code, String message) {
        assertEquals(Optional.empty(), response.getValueForField("FilterCriteria", FilterCriteria.class));
        FilterCriteriaError error = response.getValueForField("FilterCriteriaError", FilterCriteriaError.class)
                .orElseThrow(() -> new AssertionError(response.toString()));
        assertEquals(code, error.errorCode());
        assertTrue(error.message().contains(message), error.message());
    }

    private static void assertDenied(Runnable call, String action) {
        LambdaException refused = assertThrows(LambdaException.class, call::run);
        assertEquals(403, refused.statusCode());
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(action), refused.awsErrorDetails().errorMessage());
    }

    private static String policy(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    /** Every action of Lambda and KMS allowed, but {@code action} on the key of the test. */
    private String denied(String action) {
        return policy(ALLOW_ALL + ",{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + key + "\"}");
    }

    /** Lambda allowed, and {@code kms:Decrypt} only where {@code condition} holds. */
    private static String decryptingWhen(String condition) {
        return policy(ALLOW_LAMBDA + ",{\"Effect\":\"Allow\",\"Action\":\"kms:Decrypt\",\"Resource\":\"*\","
                + "\"Condition\":" + condition + "}");
    }

    private void asUser(String policy, Consumer<LambdaClient> body) {
        String user = "kms-filters-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, user, "p", policy);
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), REGION, endpoint)) {
            body.accept(lambda);
        }
    }

    private <T> T admin(Function<LambdaClient, T> body) {
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
            return body.apply(lambda);
        }
    }

    private <T> T kms(Function<KmsClient, T> body) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, REGION, endpoint)) {
            return body.apply(kms);
        }
    }
}

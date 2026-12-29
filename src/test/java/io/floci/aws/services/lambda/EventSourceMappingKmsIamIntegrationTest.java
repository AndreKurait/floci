package io.floci.aws.services.lambda;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.ServiceKeyTestSupport;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.SdkResponse;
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

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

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
class EventSourceMappingKmsIamIntegrationTest extends ServiceKeyTestSupport<LambdaClient> {

    private static final FilterCriteria FILTERS = filters("order");

    private final String stream = "arn:aws:kinesis:us-east-1:" + account.id() + ":stream/orders";
    private String function;
    private String key;

    EventSourceMappingKmsIamIntegrationTest() {
        super(LambdaClient::builder, "lambda:*", "iam:PassRole");
    }

    @BeforeEach
    void createFunctionAndKey() {
        function = function();
        key = key();
    }

    @Test
    void aCallerAllowedTheKeySeesTheCriteriaButForTheList() {
        asUser(everything(), user -> {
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
        String uuid = create(admin, key, FILTERS).uuid();
        for (String policy : List.of(denied("kms:Decrypt", key), service())) {
            asUser(policy, user -> {
                assertWithheld(get(user, uuid), "AccessDeniedException", "kms:Decrypt");
                assertWithheld(user.updateEventSourceMapping(r -> r.uuid(uuid).batchSize(5)), "AccessDeniedException",
                        "kms:Decrypt");
            });
        }
        asUser(denied("kms:Decrypt", key), user -> {
            assertWithheld(create(user, key, FILTERS), "AccessDeniedException", "kms:Decrypt");
            assertWithheld(user.deleteEventSourceMapping(r -> r.uuid(uuid)), "AccessDeniedException", "kms:Decrypt");
        });
    }

    @Test
    void encryptingNeedsTheKeysDetailsAndADataKey() {
        String plain = create(admin, null, FILTERS).uuid();
        String keyed = create(admin, key, FILTERS).uuid();
        for (String action : List.of("kms:DescribeKey", "kms:GenerateDataKey")) {
            asUser(denied(action, key), user -> {
                assertDenied(() -> create(user, key, FILTERS), action);
                assertDenied(() -> user.updateEventSourceMapping(r -> r.uuid(plain).kmsKeyArn(key)), action);
                assertDenied(() -> user.updateEventSourceMapping(r -> r.uuid(keyed).filterCriteria(filters("other"))),
                        action);
                assertEquals(5, user.updateEventSourceMapping(r -> r.uuid(keyed).batchSize(5)).batchSize());
            });
        }
        assertNull(get(admin, plain).kmsKeyArn());
        assertEquals(FILTERS, get(admin, keyed).filterCriteria());
    }

    /** Criteria the update leaves as they are would otherwise be readable by whoever may take their key away. */
    @Test
    void takingTheCriteriaOutOfTheirKeyNeedsDecryptOnIt() {
        String next = key();
        String other = function();
        String uuid = create(admin, key, FILTERS).uuid();
        asUser(denied("kms:Decrypt", key), user -> {
            assertDenied(() -> user.updateEventSourceMapping(r -> r.uuid(uuid).kmsKeyArn("")), "kms:Decrypt");
            assertDenied(() -> user.updateEventSourceMapping(r -> r.uuid(uuid).kmsKeyArn(next)), "kms:Decrypt");
            assertDenied(() -> user.updateEventSourceMapping(r -> r.uuid(uuid).functionName(other)), "kms:Decrypt");
            assertEquals(filters("new"), user.updateEventSourceMapping(r -> r.uuid(uuid).kmsKeyArn("")
                    .filterCriteria(filters("new"))).filterCriteria());
        });
        assertNull(get(admin, uuid).kmsKeyArn());

        String moved = create(admin, key, FILTERS).uuid();
        asUser(everything(), user -> {
            assertEquals(next, user.updateEventSourceMapping(r -> r.uuid(moved).kmsKeyArn(next)).kmsKeyArn());
            UpdateEventSourceMappingResponse freed = user.updateEventSourceMapping(r -> r.uuid(moved).kmsKeyArn(""));
            assertNull(freed.kmsKeyArn());
            assertEquals(FILTERS, freed.filterCriteria());
        });
    }

    @Test
    void theRequestCarriesTheFunctionAndTheSourceAsItsEncryptionContext() {
        String arn = admin.getFunctionConfiguration(r -> r.functionName(function)).functionArn();
        String uuid = create(admin, key, FILTERS).uuid();
        String kafka = createForKafka(admin, key).uuid();
        String context = "kms:EncryptionContext:aws:lambda:";
        asUser(service(allowed("kms:Decrypt", "*", equal(context + "FunctionArn", arn),
                equal(context + "EventSourceArn", stream))), user -> {
            assertEquals(FILTERS, get(user, uuid).filterCriteria());
            assertWithheld(get(user, kafka), "AccessDeniedException", "kms:Decrypt");
        });
        asUser(service(allowed("kms:Decrypt", "*", equal(context + "EventSourceArn", stream + "2"))),
                user -> assertWithheld(get(user, uuid), "AccessDeniedException", "kms:Decrypt"));
        asUser(service(allowed("kms:Decrypt", "*", equal(context + "FunctionArn", arn)).replace("\"Condition\":{",
                "\"Condition\":{\"Null\":{" + equal(context + "EventSourceArn", "true") + "},")), user -> {
            assertEquals(FILTERS, get(user, kafka).filterCriteria());
            assertWithheld(get(user, uuid), "AccessDeniedException", "kms:Decrypt");
        });
    }

    @Test
    void theRequestIsMadeThroughLambda() {
        String uuid = create(admin, key, FILTERS).uuid();
        asUser(service(allowed("kms:Decrypt", "*", equal("kms:ViaService", "lambda.us-east-1.amazonaws.com"))),
                user -> assertEquals(FILTERS, get(user, uuid).filterCriteria()));
        asUser(service(allowed("kms:Decrypt", "*", equal("kms:ViaService", "sqs.us-east-1.amazonaws.com"))),
                user -> assertWithheld(get(user, uuid), "AccessDeniedException", "kms:Decrypt"));
    }

    @Test
    void aKeyKmsDoesNotUseIsRefusedAndWithholdsTheCriteriaFromEveryone() {
        String uuid = create(admin, key, FILTERS).uuid();
        kms.disableKey(r -> r.keyId(key));
        asUser(everything(), user -> {
            assertWithheld(get(user, uuid), "DisabledException", key);
            assertThrows(InvalidParameterValueException.class, () -> create(user, key, FILTERS));
            assertThrows(InvalidParameterValueException.class, () -> create(user,
                    "arn:aws:kms:us-east-1:" + account.id() + ":key/" + UUID.randomUUID(), FILTERS));
            assertEquals(filters("new"), user.updateEventSourceMapping(r -> r.uuid(uuid).kmsKeyArn("")
                    .filterCriteria(filters("new"))).filterCriteria());
        });
    }

    /** An alias pointed at another key later must not release what a deny on the first one keeps. */
    @Test
    void anAliasIsRecordedAsTheKeyItNamed() {
        String alias = "alias/filters-" + suffix();
        kms.createAlias(r -> r.aliasName(alias).targetKeyId(key));

        assertEquals(key, create(admin, "arn:aws:kms:us-east-1:" + account.id() + ":" + alias, FILTERS)
                .kmsKeyArn());
    }

    @Test
    void aMappingWithoutAKeyNeedsNoKmsPermission() {
        asUser(service(), user -> {
            String uuid = create(user, null, FILTERS).uuid();
            assertEquals(FILTERS, get(user, uuid).filterCriteria());
            assertEquals(FILTERS, user.listEventSourceMappings(r -> r.functionName(function)).eventSourceMappings()
                    .getFirst().filterCriteria());
            assertEquals(FILTERS, user.updateEventSourceMapping(r -> r.uuid(uuid).kmsKeyArn("")).filterCriteria());
        });
    }

    private CreateEventSourceMappingResponse create(LambdaClient lambda, String key, FilterCriteria filters) {
        return create(lambda, r -> r.eventSourceArn(stream).filterCriteria(filters).kmsKeyArn(key));
    }

    private CreateEventSourceMappingResponse createForKafka(LambdaClient lambda, String key) {
        return create(lambda, r -> r.topics("orders").filterCriteria(FILTERS).kmsKeyArn(key).selfManagedEventSource(
                s -> s.endpoints(Map.of(EndPointType.KAFKA_BOOTSTRAP_SERVERS, List.of("broker.example.com:9092")))));
    }

    private CreateEventSourceMappingResponse create(LambdaClient lambda,
                                                    Consumer<CreateEventSourceMappingRequest.Builder> source) {
        return lambda.createEventSourceMapping(r -> source.accept(
                r.functionName(function).enabled(false).startingPosition(EventSourcePosition.LATEST)));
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
        String role = account.role(IamTestPolicies.LAMBDA_TRUST_POLICY,
                IamTestPolicies.allow("\"kinesis:*\"", "*")).arn();
        admin.createFunction(r -> r.functionName(name).runtime("nodejs22.x").handler("index.handler")
                .role(role).code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'ok';")))));
        return name;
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
}

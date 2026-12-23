package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Webhooks.Answer;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RoleSecretFixture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.CreateEventSourceResponse;
import software.amazon.awssdk.services.eventbridgev2.model.EventBridgeV2Exception;
import software.amazon.awssdk.services.eventbridgev2.model.WebhookAuthConfiguration;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.principalStatement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, whoever creates a webhook event source or rotates its credential needs the Secrets Manager
 * permissions to store it and may have to use its key, and EventBridge reads it as the source's role, answering 403 when the role may not.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeV2WebhookSecretIamIntegrationTest {

    private static final String EVENTS = "events.amazonaws.com";
    private static final String CREATE_SECRET = "secretsmanager:CreateSecret";
    private static final String PUT_SECRET_VALUE = "secretsmanager:PutSecretValue";
    private static final String GET_SECRET_VALUE = "secretsmanager:GetSecretValue";
    private static final String DESCRIBE_KEY = "kms:DescribeKey";
    private static final String GENERATE_DATA_KEY = "kms:GenerateDataKey";
    private static final String DECRYPT = "kms:Decrypt";
    private static final String REGION = "us-east-1";
    private static final String WEBHOOK_SECRETS = "arn:aws:secretsmanager:us-east-1:" + ACCOUNT
            + ":secret:events-webhook!*";
    private static final String TOKEN = "the-webhook-token";

    @Inject
    IamService iam;

    @Inject
    SecretsManagerService secretsManager;

    @Inject
    SsmService ssm;

    @Inject
    KmsService kms;

    @Inject
    EventBridgeV2Webhooks webhooks;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private RoleSecretFixture fixture;
    private EventBridgeV2Client root;
    private SecretsManagerClient secrets;
    private String user;
    private EventBridgeV2Client caller;
    private String bus;

    @BeforeEach
    void setUp() {
        fixture = new RoleSecretFixture(cleanup, iam, secretsManager, ssm);
        root = AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        secrets = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("hook-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(EventBridgeV2Client.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        bus = root.createEventBus(request -> request.name(uniqueName("bus-"))).eventBusArn();
    }

    @AfterEach
    void tearDown() {
        root.listEventSources(request -> request.eventBusArn(bus)).eventSources()
                .forEach(source -> root.deleteEventSource(request -> request.eventSourceArn(source.eventSourceArn())));
        root.deleteEventBus(request -> request.eventBusArn(bus));
        root.close();
        caller.close();
        secrets.close();
    }

    @Test
    void creatingASourceNeedsThePermissionsToStoreItsCredential() {
        String role = fixture.role(EVENTS);
        String create = statement("Allow", CREATE_SECRET, WEBHOOK_SECRETS);
        String put = statement("Allow", PUT_SECRET_VALUE, WEBHOOK_SECRETS);

        allow();
        assertDenied(CREATE_SECRET, () -> create(caller, role, staticToken()));
        allow(create);
        assertDenied(PUT_SECRET_VALUE, () -> create(caller, role, staticToken()));
        allow(put);
        assertDenied(CREATE_SECRET, () -> create(caller, role, staticToken()));
        allow(create, put, statement("Deny", CREATE_SECRET, WEBHOOK_SECRETS));
        assertDenied(CREATE_SECRET, () -> create(caller, role, staticToken()));
        assertTrue(root.listEventSources(request -> request.eventBusArn(bus)).eventSources().isEmpty());

        allow(create, put);
        String secret = create(caller, role, staticToken()).eventSourceDetails().webhookDetails().secretArn();
        assertEquals(TOKEN, value(secret));
    }

    @Test
    void rotatingACredentialNeedsThePermissionToReplaceIt() {
        CreateEventSourceResponse source = create(root, fixture.role(EVENTS), staticToken());
        String secret = source.eventSourceDetails().webhookDetails().secretArn();

        allow();
        assertDenied(PUT_SECRET_VALUE, () -> rotate(source));
        allow(statement("Allow", PUT_SECRET_VALUE, "*"), statement("Deny", PUT_SECRET_VALUE, secret));
        assertDenied(PUT_SECRET_VALUE, () -> rotate(source));
        assertEquals(TOKEN, value(secret));

        allow(statement("Allow", PUT_SECRET_VALUE, secret));
        rotate(source);
        assertTrue(!TOKEN.equals(value(secret)));
    }

    @Test
    void rotatingABasicCredentialAlsoNeedsThePermissionToReadIt() {
        CreateEventSourceResponse source = create(root, fixture.role(EVENTS),
                auth -> auth.basicHttpAuthConfiguration(basic -> basic.username("alice").password("first-password")));
        String secret = source.eventSourceDetails().webhookDetails().secretArn();
        String put = statement("Allow", PUT_SECRET_VALUE, secret);

        allow(put);
        assertDenied(GET_SECRET_VALUE, () -> rotate(source));
        allow(put, statement("Allow", GET_SECRET_VALUE, secret));
        rotate(source);

        assertTrue(value(secret).contains("alice"));
        assertTrue(!value(secret).contains("first-password"));
    }

    @Test
    void creatingASourceUnderACustomerManagedKeyNeedsTheKey() {
        String role = fixture.role(EVENTS);
        String key = key();
        String store = statement("Allow", CREATE_SECRET, WEBHOOK_SECRETS) + ","
                + statement("Allow", PUT_SECRET_VALUE, WEBHOOK_SECRETS);

        allow(store);
        assertDenied(DESCRIBE_KEY, () -> create(caller, role, staticToken(), key));
        for (String action : List.of(DESCRIBE_KEY, GENERATE_DATA_KEY, DECRYPT)) {
            allow(store, statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertDenied(action, () -> create(caller, role, staticToken(), key));
        }
        assertTrue(root.listEventSources(request -> request.eventBusArn(bus)).eventSources().isEmpty());

        allow(store, statement("Allow", DESCRIBE_KEY, key), statement("Allow", GENERATE_DATA_KEY, key),
                statement("Allow", DECRYPT, key));
        assertEquals(TOKEN, value(secretOf(create(caller, role, staticToken(), key))));
    }

    @Test
    void rotatingACredentialUnderACustomerManagedKeyNeedsTheKey() {
        String key = key();
        CreateEventSourceResponse source = create(root, fixture.role(EVENTS), staticToken(), key);
        String put = statement("Allow", PUT_SECRET_VALUE, secretOf(source));
        String generate = statement("Allow", GENERATE_DATA_KEY, key);
        String decrypt = statement("Allow", DECRYPT, key);

        allow(put, generate);
        assertDenied(DECRYPT, () -> rotate(source));
        allow(put, decrypt);
        assertDenied(GENERATE_DATA_KEY, () -> rotate(source));
        assertEquals(TOKEN, value(secretOf(source)));

        allow(put, generate, decrypt);
        rotate(source);
        assertTrue(!TOKEN.equals(value(secretOf(source))));
    }

    @Test
    void movingACredentialToAnotherKeyNeedsThatKey() {
        String role = fixture.role(EVENTS);
        CreateEventSourceResponse source = create(root, role, staticToken());
        String key = key();
        String generate = statement("Allow", GENERATE_DATA_KEY, key);
        String decrypt = statement("Allow", DECRYPT, key);

        allow(decrypt);
        assertDenied(GENERATE_DATA_KEY, () -> moveTo(source, role, key));
        allow(generate);
        assertDenied(DECRYPT, () -> moveTo(source, role, key));
        assertNull(root.describeEventSource(request -> request.eventSourceArn(source.eventSourceArn()))
                .configuration().webhookEventsConfiguration().kmsKeyIdentifier());
        assertNull(keyOf(source));

        allow(generate, decrypt);
        moveTo(source, role, key);
        assertEquals(key, keyOf(source));
    }

    @Test
    void theSourcesRoleReadsTheCredentialItMayRead() {
        String role = fixture.role(EVENTS, statement("Allow", GET_SECRET_VALUE, WEBHOOK_SECRETS));
        CreateEventSourceResponse source = create(root, role, staticToken());

        assertEquals(EventBridgeV2Webhooks.OK, post(source, TOKEN));
        assertEquals(EventBridgeV2Webhooks.FORBIDDEN, post(source, "wrong"));
    }

    @Test
    void aRoleThatMayNotReadTheCredentialRejectsEveryRequest() {
        String allow = statement("Allow", GET_SECRET_VALUE, WEBHOOK_SECRETS);

        assertRejects(fixture.role(EVENTS));
        assertRejects(fixture.role(EVENTS, allow, statement("Deny", GET_SECRET_VALUE, "*")));
        assertRejects(fixture.role("lambda.amazonaws.com", allow));
        assertRejects("arn:aws:iam::" + ACCOUNT + ":role/" + uniqueName("missing-"));

        String role = fixture.role(EVENTS, allow);
        CreateEventSourceResponse source = create(root, role, staticToken());
        assertEquals(EventBridgeV2Webhooks.OK, post(source, TOKEN));
        fixture.secretPolicy(ACCOUNT, source.eventSourceDetails().webhookDetails().secretArn(),
                principalStatement("Deny", role, GET_SECRET_VALUE));
        assertEquals(EventBridgeV2Webhooks.FORBIDDEN, post(source, TOKEN));
    }

    private void assertRejects(String role) {
        assertEquals(EventBridgeV2Webhooks.FORBIDDEN, post(create(root, role, staticToken()), TOKEN));
    }

    private static void assertDenied(String action, Runnable call) {
        EventBridgeV2Exception refused = assertThrows(EventBridgeV2Exception.class, call::run);
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertEquals(403, refused.statusCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(action), refused.getMessage());
    }

    /** Gives the calling user EventBridge's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", "events:*", "*") + "," + statement("Allow", "iam:PassRole", "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "webhook",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }

    private static Consumer<WebhookAuthConfiguration.Builder> staticToken() {
        return auth -> auth.staticTokenAuthConfiguration(token -> token.tokenHttpHeader("X-Token").secretValue(TOKEN));
    }

    private CreateEventSourceResponse create(EventBridgeV2Client client, String role,
                                             Consumer<WebhookAuthConfiguration.Builder> credential) {
        return create(client, role, credential, null);
    }

    private CreateEventSourceResponse create(EventBridgeV2Client client, String role,
                                             Consumer<WebhookAuthConfiguration.Builder> credential, String key) {
        return client.createEventSource(request -> request.name(uniqueName("hook-")).eventBusArn(bus)
                .configuration(configuration -> configuration.webhookEventsConfiguration(webhook -> webhook
                        .roleArn(role).kmsKeyIdentifier(key).authConfiguration(credential))));
    }

    private void moveTo(CreateEventSourceResponse source, String role, String key) {
        caller.updateEventSource(request -> request.eventSourceArn(source.eventSourceArn())
                .configuration(configuration -> configuration.webhookEventsConfiguration(webhook -> webhook
                        .roleArn(role).kmsKeyIdentifier(key).authConfiguration(auth -> auth
                                .staticTokenAuthConfiguration(token -> token.tokenHttpHeader("X-Token"))))));
    }

    private static String secretOf(CreateEventSourceResponse source) {
        return source.eventSourceDetails().webhookDetails().secretArn();
    }

    private void rotate(CreateEventSourceResponse source) {
        caller.rotateWebhookCredentials(request -> request.eventSourceArn(source.eventSourceArn()));
    }

    /** A customer managed key of the account, whose default policy leaves who may use it to IAM policies. */
    private String key() {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> kms.createKey("webhook", REGION).getArn());
    }

    private String keyOf(CreateEventSourceResponse source) {
        return secrets.describeSecret(request -> request.secretId(secretOf(source))).kmsKeyId();
    }

    private String value(String secret) {
        return secrets.getSecretValue(request -> request.secretId(secret)).secretString();
    }

    private Answer post(CreateEventSourceResponse source, String token) {
        URI url = URI.create(source.eventSourceDetails().webhookDetails().webhookUrl());
        String hostId = url.getHost().substring(0, url.getHost().indexOf('.'));
        return webhooks.receive(new EventBridgeV2Webhooks.Request("POST", hostId, url.getPath(),
                Map.of("x-token", token), "{\"n\":1}".getBytes(StandardCharsets.UTF_8), false));
    }
}

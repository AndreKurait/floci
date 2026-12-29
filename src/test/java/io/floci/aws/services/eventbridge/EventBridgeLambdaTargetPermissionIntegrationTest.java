package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.eventbridge.model.PutEventsRequestEntry;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Under IAM enforcement EventBridge invokes a rule's Lambda function target only as the EventBridge user guide allows:
 * through the function's resource-based policy when the target names no execution role, or as the role it names.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeLambdaTargetPermissionIntegrationTest {

    private static final String RULE_ACCOUNT = "121212121213";
    private static final String OTHER_ACCOUNT = "343434343435";
    private static final String REGION = "us-east-1";
    private static final String FUNCTIONS = "/2015-03-31/functions/";
    private static final String EVENTS_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"events.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    private static final String LAMBDA_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    private static final String NOTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"logs:DescribeLogGroups",
              "Resource":"*"}]}""";

    enum Case {
        NO_PERMISSION(RULE_ACCOUNT, false, null, false),
        PERMISSION_FOR_THE_RULE(RULE_ACCOUNT, true, null, true),
        ANOTHER_ACCOUNTS_FUNCTION(OTHER_ACCOUNT, false, null, false),
        ROLE_THAT_MAY_INVOKE(RULE_ACCOUNT, false, "invoke", true),
        ROLE_THAT_MAY_NOT_INVOKE(RULE_ACCOUNT, false, "nothing", false),
        ROLE_THAT_DOES_NOT_TRUST_EVENTBRIDGE(RULE_ACCOUNT, false, "untrusted", false);

        final String functionAccount;
        final boolean permission;
        final String role;
        final boolean invoked;

        Case(String functionAccount, boolean permission, String role, boolean invoked) {
            this.functionAccount = functionAccount;
            this.permission = permission;
            this.role = role;
            this.invoked = invoked;
        }
    }

    @InjectSpy
    LambdaService lambda;

    @Inject
    EventBridgeService eventBridge;

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @EnumSource(Case.class)
    void aLambdaTargetIsInvokedOnlyAsTheGuideAllows(Case scenario) throws Exception {
        String name = "eb-target-" + UUID.randomUUID().toString().substring(0, 8);
        String ruleArn = "arn:aws:events:" + REGION + ":" + RULE_ACCOUNT + ":rule/" + name;
        String functionArn = createFunction(scenario.functionAccount, name);
        if (scenario.permission) {
            lambdaRequest(scenario.functionAccount).body(Map.of("StatementId", "events", "Action",
                    "lambda:InvokeFunction", "Principal", "events.amazonaws.com", "SourceArn", ruleArn))
                    .post(FUNCTIONS + name + "/policy").then().statusCode(201);
        }
        String roleArn = scenario.role == null ? null : createRole(scenario.role, name, functionArn);
        doReturn(new InvokeResult()).when(lambda).invokeArn(eq(functionArn), any(byte[].class),
                eq(InvocationType.Event));

        EventBridgeClient events = EventBridgeClient.builder().endpointOverride(baseUri).region(Region.of(REGION))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(RULE_ACCOUNT, "test")))
                .build();
        cleanup.register(events::close);
        cleanup.register(() -> events.deleteRule(request -> request.name(name)));
        events.putRule(request -> request.name(name).eventPattern("{\"source\":[\"" + name + "\"]}"));
        cleanup.register(() -> events.removeTargets(request -> request.rule(name).ids("receiver")));
        if (scenario == Case.ANOTHER_ACCOUNTS_FUNCTION) {
            EventBridgeException refused = assertThrows(EventBridgeException.class,
                    () -> putTarget(events, name, functionArn, roleArn));
            assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
            assertEquals("RoleArn is required for target " + functionArn + ".",
                    refused.awsErrorDetails().errorMessage());
            // One stored while enforcement was off is still there with it on.
            RequestScopes.runAs(RULE_ACCOUNT, REGION, () -> eventBridge.restoreAcceptedTargets(name, null,
                    List.of(new Target("receiver", functionArn, null, null)), REGION));
        } else {
            putTarget(events, name, functionArn, roleArn);
        }
        events.putEvents(request -> request.entries(PutEventsRequestEntry.builder()
                .source(name).detailType("permission-check").detail("{}").build()));

        verify(lambda, times(scenario.invoked ? 1 : 0)).invokeArn(eq(functionArn), any(byte[].class),
                eq(InvocationType.Event));
    }

    private static void putTarget(EventBridgeClient events, String rule, String arn, String roleArn) {
        events.putTargets(request -> request.rule(rule)
                .targets(target -> target.id("receiver").arn(arn).roleArn(roleArn)));
    }

    private String createFunction(String account, String name) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("index.js"));
            zip.write("exports.handler = async () => ({});".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        String executionRole = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), account, "/",
                name + "-exec", LAMBDA_TRUST, NOTHING);
        cleanup.register(() -> lambdaRequest(account).delete(FUNCTIONS + name).then().statusCode(204));
        lambdaRequest(account).body(Map.of("FunctionName", name, "Runtime", "nodejs20.x", "Handler", "index.handler",
                "Role", executionRole,
                "Code", Map.of("ZipFile", Base64.getEncoder().encodeToString(bytes.toByteArray()))))
                .post(FUNCTIONS).then().statusCode(201);
        return "arn:aws:lambda:" + REGION + ":" + account + ":function:" + name;
    }

    private String createRole(String kind, String name, String functionArn) {
        String invoke = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction",
                  "Resource":"%s"}]}""".formatted(functionArn);
        return switch (kind) {
            case "invoke" -> EnforcementFixtures.createRole(cleanup, baseUri.getPort(), RULE_ACCOUNT, "/",
                    name + "-target", EVENTS_TRUST, invoke);
            case "nothing" -> EnforcementFixtures.createRole(cleanup, baseUri.getPort(), RULE_ACCOUNT, "/",
                    name + "-target", EVENTS_TRUST, NOTHING);
            default -> EnforcementFixtures.createRole(cleanup, baseUri.getPort(), RULE_ACCOUNT, "/",
                    name + "-target", LAMBDA_TRUST, invoke);
        };
    }

    private static RequestSpecification lambdaRequest(String account) {
        return given().header("Authorization", EnforcementFixtures.auth(account, "lambda"))
                .contentType("application/json");
    }
}

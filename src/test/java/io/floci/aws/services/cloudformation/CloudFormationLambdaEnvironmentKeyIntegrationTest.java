package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With IAM enforcement on, a stack sets or removes the customer managed key of a function's environment variables as
 * whoever runs the stack operation, and the key's permissions that Lambda asks of anyone who configures it
 * ({@code kms:CreateGrant} and {@code kms:Encrypt}, and {@code kms:Decrypt} to take the key from a function that keeps
 * its variables) must allow that identity: the stack's own role or, without one, the caller of the operation, whether
 * an IAM user, a federated user or a role session, each with the session policy it signed with. A request signed as
 * the account's root may do anything, so a refusal is the identity's own.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLambdaEnvironmentKeyIntegrationTest {

    private static final String ACCOUNT = "741681410031";
    private static final Region REGION = Region.US_EAST_1;
    private static final String ALLOW_ALL = "{\"Effect\":\"Allow\",\"Action\":[\"cloudformation:*\",\"lambda:*\","
            + "\"kms:*\",\"iam:PassRole\",\"sts:*\"],\"Resource\":\"*\"}";

    /** The stack of a test and the function it holds. */
    private record Deployment(String stack, String function) {
    }

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aUserDeniedTheKeyIsRefusedTheKeyOfAFunctionItsStackCreates() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, functionRole(), key);
        asUser(denied("kms:*", key), cloudFormation -> {
            CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "ROLLBACK_COMPLETE");
            assertRefused(deployment);
        });
        assertNoFunction(deployment);
    }

    @Test
    void aUserAllowedTheKeyCreatesAFunctionWithItThroughItsStack() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, functionRole(), key);
        asUser(policy(ALLOW_ALL), cloudFormation ->
                CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "CREATE_COMPLETE"));
        assertEquals(key, keyOf(deployment));
    }

    @Test
    void aUserDeniedDecryptIsRefusedTakingTheKeyFromAFunctionThatKeepsItsVariables() {
        String key = key();
        String role = functionRole();
        Deployment deployment = rootStack(role, key);
        asUser(denied("kms:Decrypt", key), cloudFormation -> {
            CfnStackWaits.updateStack(cloudFormation, deployment.stack(), template(deployment, role, null),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertRefused(deployment);
        });
        assertEquals(key, keyOf(deployment));
    }

    @Test
    void aUserAllowedTheKeyTakesItFromAFunctionThroughItsStack() {
        String key = key();
        String role = functionRole();
        Deployment deployment = rootStack(role, key);
        asUser(policy(ALLOW_ALL), cloudFormation ->
                CfnStackWaits.updateStack(cloudFormation, deployment.stack(), template(deployment, role, null),
                        "UPDATE_COMPLETE"));
        assertNull(keyOf(deployment));
    }

    @Test
    void aUserDeniedTheKeyIsRefusedSettingItOnAFunctionOfItsStack() {
        String key = key();
        String role = functionRole();
        Deployment deployment = rootStack(role, null);
        asUser(denied("kms:*", key), cloudFormation -> {
            CfnStackWaits.updateStack(cloudFormation, deployment.stack(), template(deployment, role, key),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertRefused(deployment);
        });
        assertNull(keyOf(deployment));
    }

    @Test
    void aFederatedUserWhoseSessionPolicyDeniesTheKeyIsRefusedTheKeyOfAFunctionItsStackCreates() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, functionRole(), key);
        asFederatedUser(denied("kms:*", key), cloudFormation -> {
            CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "ROLLBACK_COMPLETE");
            assertRefused(deployment);
        });
        assertNoFunction(deployment);
    }

    @Test
    void aFederatedUserWhoseSessionPolicyAllowsTheKeyCreatesAFunctionWithItThroughItsStack() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, functionRole(), key);
        asFederatedUser(policy(ALLOW_ALL), cloudFormation ->
                CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "CREATE_COMPLETE"));
        assertEquals(key, keyOf(deployment));
    }

    @Test
    void aRoleSessionWhoseSessionPolicyDeniesTheKeyIsRefusedTheKeyOfAFunctionItsStackCreates() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, functionRole(), key);
        asRoleSession(denied("kms:*", key), cloudFormation -> {
            CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "ROLLBACK_COMPLETE");
            assertRefused(deployment);
        });
        assertNoFunction(deployment);
    }

    @Test
    void aRoleSessionWhoseSessionPolicyDeniesDecryptIsRefusedTakingTheKeyFromAFunctionThatKeepsItsVariables() {
        String key = key();
        String role = functionRole();
        Deployment deployment = rootStack(role, key);
        asRoleSession(denied("kms:Decrypt", key), cloudFormation -> {
            CfnStackWaits.updateStack(cloudFormation, deployment.stack(), template(deployment, role, null),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertRefused(deployment);
        });
        assertEquals(key, keyOf(deployment));
    }

    @Test
    void aRoleSessionWhoseSessionPolicyAllowsTheKeyCreatesAFunctionWithItThroughItsStack() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, functionRole(), key);
        asRoleSession(policy(ALLOW_ALL), cloudFormation ->
                CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "CREATE_COMPLETE"));
        assertEquals(key, keyOf(deployment));
    }

    @Test
    void aStackRoleThatMayNotUseTheKeyIsRefusedTheKeyOfAFunctionItsStackCreates() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, functionRole(), key);
        String stackRole = stackRole(policy("{\"Effect\":\"Allow\",\"Action\":[\"lambda:*\",\"iam:PassRole\"],"
                + "\"Resource\":\"*\"}"));
        asUser(policy(ALLOW_ALL), cloudFormation -> {
            cloudFormation.createStack(request -> request.stackName(deployment.stack()).roleARN(stackRole)
                    .templateBody(template));
            CfnStackWaits.awaitStatus(cloudFormation, deployment.stack(), "ROLLBACK_COMPLETE");
            assertRefused(deployment);
        });
        assertNoFunction(deployment);
    }

    @Test
    void aStackRoleThatMayUseTheKeyCreatesAFunctionWithItWhateverItsCallerMayDo() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, functionRole(), key);
        String stackRole = stackRole(policy(ALLOW_ALL));
        asUser(denied("kms:*", key), cloudFormation -> {
            cloudFormation.createStack(request -> request.stackName(deployment.stack()).roleARN(stackRole)
                    .templateBody(template));
            CfnStackWaits.awaitStatus(cloudFormation, deployment.stack(), "CREATE_COMPLETE");
        });
        assertEquals(key, keyOf(deployment));
    }

    private Deployment deployment() {
        String name = "cfn-lambda-key-" + suffix();
        cleanup.register(() -> cloudFormation(client -> {
            CfnStackWaits.deleteStack(client, name);
            return null;
        }));
        return new Deployment(name, "fn-" + name);
    }

    /** A stack of the account's root holding a function that has {@code key}, if not null. */
    private Deployment rootStack(String role, String key) {
        Deployment deployment = deployment();
        String template = template(deployment, role, key);
        cloudFormation(client -> CfnStackWaits.createStack(client, deployment.stack(), template, "CREATE_COMPLETE"));
        return deployment;
    }

    /** A function of {@code key}, if not null, keeping the same environment variables whatever the key. */
    private static String template(Deployment deployment, String role, String key) {
        return """
                {"Resources": {"Fn": {"Type": "AWS::Lambda::Function", "Properties": {
                  "FunctionName": "%s", "Runtime": "nodejs22.x", "Handler": "index.handler", "Role": "%s",
                  "Code": {"ZipFile": "exports.handler = async () => 'ok';"}, %s
                  "Environment": {"Variables": {"SECRET": "value"}}}}}}
                """.formatted(deployment.function(), role, key == null ? "" : "\"KmsKeyArn\": \"" + key + "\",");
    }

    private void assertRefused(Deployment deployment) {
        String failure = CfnStackWaits.failedResourceReason(deployment.stack(),
                auth(ACCOUNT, REGION.id(), "cloudformation"));
        assertThat(failure, containsString("kms:"));
    }

    private void assertNoFunction(Deployment deployment) {
        lambda(client -> {
            assertThrows(ResourceNotFoundException.class,
                    () -> client.getFunction(request -> request.functionName(deployment.function())));
            return null;
        });
    }

    private String keyOf(Deployment deployment) {
        return lambda(client -> client.getFunctionConfiguration(request -> request.functionName(deployment.function()))
                .kmsKeyArn());
    }

    private String key() {
        return kms(client -> client.createKey(request -> request.description("function key")).keyMetadata().arn());
    }

    private String functionRole() {
        return EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
    }

    /** A role CloudFormation assumes for a stack of the account. */
    private String stackRole(String policy) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                "cfn-lambda-key-role-" + suffix(), "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"cloudformation.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}",
                policy);
    }

    private static String policy(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    /** Every action of CloudFormation, Lambda and KMS allowed, but {@code action} denied on {@code resource}. */
    private static String denied(String action, String resource) {
        return policy(ALLOW_ALL + ",{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource
                + "\"}");
    }

    /** An IAM user holding {@code policy}, who signs the requests of {@code body}. */
    private void asUser(String policy, Consumer<CloudFormationClient> body) {
        UserCredentials user = user(policy);
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), REGION, endpoint)) {
            body.accept(client);
        }
    }

    /** A federated user of an IAM user allowed everything, limited to {@code sessionPolicy}. */
    private void asFederatedUser(String sessionPolicy, Consumer<CloudFormationClient> body) {
        UserCredentials issuer = user(policy(ALLOW_ALL));
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), issuer.accessKeyId(),
                issuer.secretAccessKey(), REGION, endpoint)) {
            asSession(sts.getFederationToken(request -> request.name("fed-" + suffix()).policy(sessionPolicy))
                    .credentials(), body);
        }
    }

    /** A session of a role allowed everything, assumed with {@code sessionPolicy}. */
    private void asRoleSession(String sessionPolicy, Consumer<CloudFormationClient> body) {
        String role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                "cfn-lambda-key-session-" + suffix(), policy(ALLOW_ALL));
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), ACCOUNT, REGION, endpoint)) {
            asSession(sts.assumeRole(request -> request.roleArn(role).roleSessionName("deploy")
                    .policy(sessionPolicy)).credentials(), body);
        }
    }

    private void asSession(Credentials session, Consumer<CloudFormationClient> body) {
        AwsSessionCredentials credentials = AwsSessionCredentials.create(session.accessKeyId(),
                session.secretAccessKey(), session.sessionToken());
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), credentials, REGION,
                endpoint)) {
            body.accept(client);
        }
    }

    private UserCredentials user(String policy) {
        String name = "cfn-lambda-key-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policy);
        return credentials;
    }

    private <T> T cloudFormation(Function<CloudFormationClient, T> body) {
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION,
                endpoint)) {
            return body.apply(client);
        }
    }

    private <T> T lambda(Function<LambdaClient, T> body) {
        try (LambdaClient client = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
            return body.apply(client);
        }
    }

    private <T> T kms(Function<KmsClient, T> body) {
        try (KmsClient client = AwsTestClients.create(KmsClient.builder(), ACCOUNT, REGION, endpoint)) {
            return body.apply(client);
        }
    }
}

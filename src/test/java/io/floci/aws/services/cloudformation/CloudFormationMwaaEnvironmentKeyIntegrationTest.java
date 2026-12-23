package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With IAM enforcement on, a stack names the customer managed key of an Amazon MWAA environment as whoever runs the
 * stack operation, and the key's permissions that Amazon MWAA asks of anyone who creates an environment with one
 * ({@code kms:DescribeKey} and {@code kms:CreateGrant}) must allow that identity: the stack's own role or, without
 * one, the caller of the operation, whether an IAM user, a federated user or a role session, each with the session
 * policy it signed with. They are decided before the key is read or anything is stored, so a refusal leaves no
 * environment and no grant; a key that does not exist is refused as a direct request refuses it. A request signed as
 * the account's root may do anything, so a refusal is the identity's own.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationMwaaEnvironmentKeyIntegrationTest {

    private static final String ACCOUNT = "741681410031";
    private static final Region REGION = Region.US_EAST_1;
    private static final String ALLOW_ALL = "{\"Effect\":\"Allow\",\"Action\":[\"cloudformation:*\",\"airflow:*\","
            + "\"kms:*\",\"iam:PassRole\",\"sts:*\"],\"Resource\":\"*\"}";
    private static final List<String> GRANTS = List.of("mwaa-grant-for-env-mgmt-role-", "mwaa-grant-for-lambda-exec-",
            "mwaa-grant-for-cfn-mgmt-", "mwaa-fargate-access-for-");

    /** The stack of a test and the environment it holds. */
    private record Deployment(String stack, String environment) {
    }

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aUserDeniedTheKeyIsRefusedTheKeyOfAnEnvironmentItsStackCreates() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, executionRole(), key);
        asUser(denied("kms:*", key), cloudFormation -> {
            CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "ROLLBACK_COMPLETE");
            assertRefused(deployment, "kms:DescribeKey");
        });
        assertNoEnvironment(deployment, key);
    }

    @Test
    void aUserDeniedOnlyTheGrantIsRefusedTheKeyOfAnEnvironmentItsStackCreates() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, executionRole(), key);
        asUser(denied("kms:CreateGrant", key), cloudFormation -> {
            CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "ROLLBACK_COMPLETE");
            assertRefused(deployment, "kms:CreateGrant");
        });
        assertNoEnvironment(deployment, key);
    }

    @Test
    void aUserAllowedTheKeyCreatesAnEnvironmentWithItThroughItsStack() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, executionRole(), key);
        asUser(policy(ALLOW_ALL), cloudFormation ->
                CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "CREATE_COMPLETE"));
        assertEnvironmentOf(deployment, key);
    }

    @Test
    void aFederatedUserWhoseSessionPolicyDeniesTheKeyIsRefusedTheKeyOfAnEnvironmentItsStackCreates() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, executionRole(), key);
        asFederatedUser(denied("kms:*", key), cloudFormation -> {
            CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "ROLLBACK_COMPLETE");
            assertRefused(deployment, "kms:DescribeKey");
        });
        assertNoEnvironment(deployment, key);
    }

    @Test
    void aFederatedUserWhoseSessionPolicyAllowsTheKeyCreatesAnEnvironmentWithItThroughItsStack() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, executionRole(), key);
        asFederatedUser(policy(ALLOW_ALL), cloudFormation ->
                CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "CREATE_COMPLETE"));
        assertEnvironmentOf(deployment, key);
    }

    @Test
    void aRoleSessionWhoseSessionPolicyDeniesTheKeyIsRefusedTheKeyOfAnEnvironmentItsStackCreates() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, executionRole(), key);
        asRoleSession(denied("kms:*", key), cloudFormation -> {
            CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "ROLLBACK_COMPLETE");
            assertRefused(deployment, "kms:DescribeKey");
        });
        assertNoEnvironment(deployment, key);
    }

    @Test
    void aRoleSessionWhoseSessionPolicyAllowsTheKeyCreatesAnEnvironmentWithItThroughItsStack() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, executionRole(), key);
        asRoleSession(policy(ALLOW_ALL), cloudFormation ->
                CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "CREATE_COMPLETE"));
        assertEnvironmentOf(deployment, key);
    }

    @Test
    void aStackRoleThatMayNotUseTheKeyIsRefusedTheKeyOfAnEnvironmentItsStackCreates() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, executionRole(), key);
        String stackRole = stackRole(policy("{\"Effect\":\"Allow\",\"Action\":[\"airflow:*\",\"iam:PassRole\"],"
                + "\"Resource\":\"*\"}"));
        asUser(policy(ALLOW_ALL), cloudFormation -> {
            cloudFormation.createStack(request -> request.stackName(deployment.stack()).roleARN(stackRole)
                    .templateBody(template));
            CfnStackWaits.awaitStatus(cloudFormation, deployment.stack(), "ROLLBACK_COMPLETE");
            assertRefused(deployment, "kms:DescribeKey");
        });
        assertNoEnvironment(deployment, key);
    }

    @Test
    void aStackRoleThatMayUseTheKeyCreatesAnEnvironmentWithItWhateverItsCallerMayDo() {
        String key = key();
        Deployment deployment = deployment();
        String template = template(deployment, executionRole(), key);
        String stackRole = stackRole(policy(ALLOW_ALL));
        asUser(denied("kms:*", key), cloudFormation -> {
            cloudFormation.createStack(request -> request.stackName(deployment.stack()).roleARN(stackRole)
                    .templateBody(template));
            CfnStackWaits.awaitStatus(cloudFormation, deployment.stack(), "CREATE_COMPLETE");
        });
        assertEnvironmentOf(deployment, key);
    }

    @Test
    void aKeyThatDoesNotExistIsRefusedAsADirectRequestRefusesIt() {
        String key = "arn:aws:kms:" + REGION.id() + ":" + ACCOUNT + ":key/00000000-0000-4000-8000-000000000000";
        Deployment deployment = deployment();
        String template = template(deployment, executionRole(), key);
        asUser(policy(ALLOW_ALL), cloudFormation -> {
            CfnStackWaits.createStack(cloudFormation, deployment.stack(), template, "ROLLBACK_COMPLETE");
            String failure = CfnStackWaits.failedResourceReason(deployment.stack(),
                    auth(ACCOUNT, REGION.id(), "cloudformation"));
            assertThat(failure, containsString("does not exist"));
        });
        environment(deployment).statusCode(404);
    }

    private Deployment deployment() {
        String name = "cfn-mwaa-key-" + suffix();
        cleanup.register(() -> cloudFormation(client -> {
            CfnStackWaits.deleteStack(client, name);
            return null;
        }));
        return new Deployment(name, "env-" + name);
    }

    /** An environment of the execution role {@code role}, encrypted with {@code key}. */
    private static String template(Deployment deployment, String role, String key) {
        return """
                {"Resources": {"Airflow": {"Type": "AWS::MWAA::Environment", "Properties": {
                  "Name": "%s", "AirflowVersion": "2.10.3", "KmsKey": "%s", "DagS3Path": "dags",
                  "SourceBucketArn": "arn:aws:s3:::mwaa-cfn-key-it", "ExecutionRoleArn": "%s",
                  "NetworkConfiguration": {"SubnetIds": ["subnet-1", "subnet-2"], "SecurityGroupIds": ["sg-1"]}}}}}
                """.formatted(deployment.environment(), key, role);
    }

    /** The refusal names {@code action}, which AWS KMS refuses Amazon MWAA's request on the caller's behalf. */
    private void assertRefused(Deployment deployment, String action) {
        String failure = CfnStackWaits.failedResourceReason(deployment.stack(),
                auth(ACCOUNT, REGION.id(), "cloudformation"));
        assertThat(failure, containsString(action));
    }

    /** The refused stack left nothing behind: no environment, and no grant on {@code key}. */
    private void assertNoEnvironment(Deployment deployment, String key) {
        environment(deployment).statusCode(404);
        assertEquals(List.of(), grantNames(key));
    }

    private void assertEnvironmentOf(Deployment deployment, String key) {
        environment(deployment).statusCode(200).body("Environment.KmsKey", equalTo(key));
        List<String> expected = GRANTS.stream().map(prefix -> prefix + deployment.environment()).sorted().toList();
        assertEquals(expected, grantNames(key));
    }

    private ValidatableResponse environment(Deployment deployment) {
        return given().port(endpoint.getPort()).header("Authorization", auth(ACCOUNT, REGION.id(), "airflow"))
                .contentType("application/json").when().get("/environments/" + deployment.environment()).then();
    }

    private List<String> grantNames(String key) {
        return kms(client -> client.listGrants(request -> request.keyId(key)).grants().stream()
                .map(grant -> grant.name()).sorted().toList());
    }

    private String key() {
        return kms(client -> client.createKey(request -> request.description("environment key")).keyMetadata().arn());
    }

    /** The role Amazon MWAA runs the environment as, which the account's root may assume. */
    private String executionRole() {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", "mwaa-exec-" + suffix(),
                IamTestPolicies.EMPTY_POLICY_DOCUMENT);
    }

    /** A role CloudFormation assumes for a stack of the account. */
    private String stackRole(String policy) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                "cfn-mwaa-key-role-" + suffix(), "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"cloudformation.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}",
                policy);
    }

    private static String policy(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    /** Every action of CloudFormation, Amazon MWAA and KMS allowed, but {@code action} denied on {@code resource}. */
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
                "cfn-mwaa-key-session-" + suffix(), policy(ALLOW_ALL));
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
        String name = "cfn-mwaa-key-" + suffix();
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

    private <T> T kms(Function<KmsClient, T> body) {
        try (KmsClient client = AwsTestClients.create(KmsClient.builder(), ACCOUNT, REGION, endpoint)) {
            return body.apply(client);
        }
    }
}

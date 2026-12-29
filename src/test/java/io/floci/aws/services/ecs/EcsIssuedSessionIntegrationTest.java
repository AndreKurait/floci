package io.floci.aws.services.ecs;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EcsTaskWaits;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.aws.testutil.IssuedSessionProofs;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.common.mapper.TypeRef;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.Compatibility;
import software.amazon.awssdk.services.ecs.model.ContainerDefinition;
import software.amazon.awssdk.services.ecs.model.LaunchType;
import software.amazon.awssdk.services.ecs.model.NetworkConfiguration;
import software.amazon.awssdk.services.ecs.model.NetworkMode;
import software.amazon.awssdk.services.ecs.model.Task;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityResponse;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A peer service verifies a caller that signed with its ECS task role. ECS launches the task, and its session comes
 * from the issuer the task's containers read their credentials from; without Docker, no container asks for it, so the
 * test does.
 */
@QuarkusTest
@TestProfile(EcsIssuedSessionIntegrationTest.Enabled.class)
class EcsIssuedSessionIntegrationTest {

    private static final String BASE = "/_floci/iam/issued-sessions/";
    private static final String ACCOUNT = "246813579013";
    private static final Duration LAUNCH = Duration.ofSeconds(30);
    private static final NetworkConfiguration NETWORK = NetworkConfiguration.builder().awsvpcConfiguration(
            vpc -> vpc.subnets(Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT))).build();

    @TestHTTPResource("/")
    URI endpoint;
    @Inject
    EcsTaskRoleCredentials credentials;
    @Inject
    IamService iamService;

    private final String name = "task-proof-" + UUID.randomUUID().toString().substring(0, 8);
    private final List<String> workloads = new ArrayList<>();
    private IamClient iam;
    private EcsClient ecs;
    private String roleArn;
    private String serviceArn;

    public static class Enabled implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.iam.issued-session-verification-enabled", "true");
        }
    }

    @BeforeEach
    void setUp() {
        iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        ecs = AwsTestClients.create(EcsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        roleArn = createRole();
        ecs.createCluster(r -> r.clusterName(name));
        ecs.registerTaskDefinition(r -> r.family(name).taskRoleArn(roleArn)
                .requiresCompatibilities(Compatibility.FARGATE).networkMode(NetworkMode.AWSVPC).cpu("256").memory("512")
                .containerDefinitions(ContainerDefinition.builder().name("app").image("nginx").build()));
    }

    @AfterEach
    void tearDown() {
        workloads.forEach(credentials::revoke);
        if (serviceArn != null) {
            ecs.deleteService(r -> r.cluster(name).service(name).force(true));
        }
        for (String taskArn : ecs.listTasks(r -> r.cluster(name)).taskArns()) {
            ecs.stopTask(r -> r.cluster(name).task(taskArn));
        }
        ecs.deleteCluster(r -> r.cluster(name));
        ecs.deregisterTaskDefinition(r -> r.taskDefinition(name + ":1"));
        iam.deleteRole(r -> r.roleName(name));
        ecs.close();
        iam.close();
    }

    @Test
    void aServiceTasksProofIsVerifiedUntilTheTaskStops() throws Exception {
        String taskArn = launchServiceTask();
        AwsSessionCredentials session = issue(taskArn, taskId(taskArn));
        GetCallerIdentityResponse caller = callerIdentity(session);

        Map<String, Object> expected = identity("Verify", caller, taskId(taskArn));
        expected.put("ecsServiceArn", serviceArn);
        expected.put("issuedAt", issuedAt(taskArn));
        assertEquals(expected, identityFor("verify", IssuedSessionProofs.signedBy(session, "ecs-proof"), session));

        expected.put("operation", "Lookup");
        expected.remove("issuedAt");
        assertEquals(expected, identityFor("lookup", selector("principalArn", caller.arn()), session));
        assertEquals(expected, identityFor("lookup", selector("principalId", caller.userId()), session));
        expected.put("accessKeyId", session.accessKeyId());
        assertEquals(expected, identityFor("lookup", selector("accessKeyId", session.accessKeyId()), session));

        Map<String, String> tampered = new HashMap<>(IssuedSessionProofs.signedBy(session, "ecs-proof"));
        tampered.put("signature", "0".repeat(64));
        assertRefused("verify", tampered, session);

        ecs.stopTask(r -> r.cluster(name).task(taskArn));
        assertTrue(iamService.findSecretKey(session.accessKeyId(), session.sessionToken()).isPresent(),
                "the session outlives the task here, so only the task's state can refuse it");
        assertRefused("verify", IssuedSessionProofs.signedBy(session, "ecs-proof"), session);
        assertRefused("lookup", selector("accessKeyId", session.accessKeyId()), session);
    }

    @Test
    void aStandaloneTasksProofNamesNoServiceAndEndsWithItsCredentials() throws Exception {
        String taskArn = launchStandaloneTask();
        AwsSessionCredentials session = issue(taskArn, taskId(taskArn));

        Map<String, Object> expected = identity("Verify", callerIdentity(session), taskId(taskArn));
        expected.put("issuedAt", issuedAt(taskArn));
        assertEquals(expected, identityFor("verify", IssuedSessionProofs.signedBy(session, "ecs-proof"), session));

        credentials.revoke(taskArn);
        assertRefused("verify", IssuedSessionProofs.signedBy(session, "ecs-proof"), session);
    }

    @Test
    void aReplacedRolesProofIsRefused() throws Exception {
        String taskArn = launchStandaloneTask();
        AwsSessionCredentials session = issue(taskArn, taskId(taskArn));
        Map<String, String> proof = IssuedSessionProofs.signedBy(session, "ecs-proof");
        identityFor("verify", proof, session);

        iam.deleteRole(r -> r.roleName(name));
        assertRefused("verify", proof, session);
        assertEquals(roleArn, createRole());
        assertRefused("verify", proof, session);
    }

    /** A build's service-role session comes from the same issuer, and IAM stores it as it does a task's. */
    @Test
    void aCodeBuildBuildsProofIsRefused() throws Exception {
        launchStandaloneTask();
        String buildId = UUID.randomUUID().toString();
        AwsSessionCredentials session = issue(
                "arn:aws:codebuild:us-east-1:" + ACCOUNT + ":build/" + name + ":" + buildId, "AWSCodeBuild-" + buildId);
        assertTrue(callerIdentity(session).arn().endsWith("/AWSCodeBuild-" + buildId));

        assertRefused("verify", IssuedSessionProofs.signedBy(session, "build-proof"), session);
        assertRefused("lookup", selector("accessKeyId", session.accessKeyId()), session);
    }

    private String createRole() {
        return iam.createRole(r -> r.roleName(name).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"ecs-tasks.amazonaws.com"},"Action":"sts:AssumeRole"}]}
                """)).role().arn();
    }

    private String launchServiceTask() {
        serviceArn = ecs.createService(r -> r.cluster(name).serviceName(name).taskDefinition(name).desiredCount(1)
                .launchType(LaunchType.FARGATE).networkConfiguration(NETWORK)).service().serviceArn();
        return running(await("the service's task").atMost(LAUNCH).until(
                () -> ecs.listTasks(r -> r.cluster(name).serviceName(name)).taskArns(), hasSize(1)).getFirst());
    }

    private String launchStandaloneTask() {
        return running(ecs.runTask(r -> r.cluster(name).taskDefinition(name).group("service:" + name)
                .launchType(LaunchType.FARGATE).networkConfiguration(NETWORK)).tasks().getFirst().taskArn());
    }

    private String running(String taskArn) {
        return EcsTaskWaits.awaitLastStatus(
                () -> ecs.describeTasks(r -> r.cluster(name).tasks(taskArn)).tasks().getFirst(), Task::lastStatus,
                LAUNCH, "RUNNING").taskArn();
    }

    private static String taskId(String taskArn) {
        return taskArn.substring(taskArn.lastIndexOf('/') + 1);
    }

    /** What the credentials endpoint serves the workload's containers. */
    private AwsSessionCredentials issue(String workloadArn, String sessionName) {
        workloads.add(workloadArn);
        String path = credentials.issue(workloadArn, roleArn, ACCOUNT, sessionName, Instant.now()).orElseThrow();
        SessionCredential session = credentials.resolveByPath(path, Instant.now()).orElseThrow();
        return AwsSessionCredentials.create(session.getAccessKeyId(), session.getSecretAccessKey(),
                session.getSessionToken());
    }

    /** The time of issue that IAM keeps with the task's session. */
    private String issuedAt(String taskArn) {
        return iamService.containerWorkloadSessions(ACCOUNT, taskArn).getLast().getIssuedAt().toString();
    }

    private GetCallerIdentityResponse callerIdentity(AwsSessionCredentials session) {
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), session, Region.US_EAST_1, endpoint)) {
            return sts.getCallerIdentity();
        }
    }

    /** The whole answer but its expiry and its time of issue: a peer service checks the exact members. */
    private Map<String, Object> identity(String operation, GetCallerIdentityResponse caller, String sessionName) {
        String roleId = caller.userId().substring(0, caller.userId().indexOf(':'));
        return new HashMap<>(Map.ofEntries(Map.entry("correlationId", "ecs-proof"), Map.entry("operation", operation),
                Map.entry("kind", "ECS_TASK_ROLE"), Map.entry("accountId", ACCOUNT),
                Map.entry("originAccountId", ACCOUNT), Map.entry("roleArn", roleArn), Map.entry("roleId", roleId),
                Map.entry("roleSessionName", sessionName), Map.entry("principalArn", caller.arn()),
                Map.entry("principalId", roleId + ":" + sessionName), Map.entry("sessionPolicyPresent", false)));
    }

    private static Map<String, String> selector(String name, String value) {
        return Map.of("correlationId", "ecs-proof", name, value);
    }

    /** Answers the identity without its expiry, checked here. Lookup takes only a signed caller; Verify ignores one. */
    private static Map<String, Object> identityFor(String operation, Map<String, String> body,
                                                   AwsSessionCredentials caller) {
        Map<String, Object> identity = given().filter(signer(caller)).contentType("application/json").body(body)
                .post(BASE + operation).then().statusCode(200).header("Cache-Control", "no-store")
                .extract().as(new TypeRef<Map<String, Object>>() {});
        assertTrue(Instant.parse((String) identity.remove("expiresAt")).isAfter(Instant.now()));
        return identity;
    }

    private static void assertRefused(String operation, Map<String, String> body, AwsSessionCredentials caller) {
        given().filter(signer(caller)).contentType("application/json").body(body).post(BASE + operation)
                .then().statusCode(403).body("code", equalTo("IssuedSessionVerificationFailed"));
    }

    private static AwsRequestSigner signer(AwsSessionCredentials caller) {
        return AwsRequestSigner.signedAs(caller.accessKeyId(), caller.secretAccessKey(), "iam")
                .withSessionToken(caller.sessionToken());
    }
}

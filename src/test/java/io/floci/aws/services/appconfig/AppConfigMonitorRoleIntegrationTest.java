package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.StartDeploymentResponse;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.sts.StsClient;

import java.time.Duration;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The role of a monitor needs the right to read its alarm before a deployment starts. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AppConfigMonitorRoleIntegrationTest extends AppConfigMonitorFixture {
    private static final String START = IamTestPolicies.allow("\"appconfig:StartDeployment\"", "*");

    private final String second = marker + "-second";
    private final String user = marker + "-user";
    private Region region = Region.US_EAST_1;
    private AccessKey accessKey;
    private String alarmArn;
    private String boundaryArn;

    @Override
    String accessKey() {
        return "test";
    }

    @AfterEach
    void deleteEverything() {
        deleteApplication();
        strategies.forEach(id -> client.deleteDeploymentStrategy(request -> request.deploymentStrategyId(id)));
        metrics.deleteAlarms(request -> request.alarmNames(alarm, second));
        if (iam.listRolesPaginator().roles().stream().anyMatch(found -> role.equals(found.roleName()))) {
            iam.listRolePolicies(request -> request.roleName(role)).policyNames().forEach(name ->
                    iam.deleteRolePolicy(request -> request.roleName(role).policyName(name)));
            iam.deleteRole(request -> request.roleName(role));
        }
        if (boundaryArn != null) {
            iam.deletePolicy(request -> request.policyArn(boundaryArn));
        }
        iam.deleteAccessKey(request -> request.userName(user).accessKeyId(accessKey.accessKeyId()));
        iam.deleteUserPolicy(request -> request.userName(user).policyName("start"));
        iam.deleteUser(request -> request.userName(user));
    }

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "cn-north-1,aws-cn", "us-gov-west-1,aws-us-gov"})
    void signedCallerUsesTheActualTaggedMetricRoleAndBackgroundMonitoring(String selected, String partition) {
        region = Region.of(selected);
        openClients(region);
        prepare();
        rolePolicy("""
                {"Statement":{"Effect":"Allow","Action":"cloudwatch:DescribeAlarms","Resource":"%s",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"platform",
                "aws:RequestedRegion":"%s","aws:PrincipalArn":"%s"},
                "Null":{"aws:SourceArn":"true","aws:SourceAccount":"true"}}}}"""
                .formatted(alarmArn, selected, roleArn));
        String baking = createBakingStrategy();
        Map<String, AwsResponse> before = snapshot();
        try (AppConfigClient forged = caller("incorrect-secret")) {
            assertEquals(403, attempt(() -> deployCandidate(forged, baking)).status());
        }
        assertEquals(before, snapshot());
        assertEquals("arn:" + partition + ":iam::000000000000:user/" + user, callerArn());
        try (AppConfigClient caller = caller(accessKey.secretAccessKey())) {
            StartDeploymentResponse started = deployCandidate(caller, baking);
            assertEquals("BAKING", started.stateAsString());
            assertEquals(CANDIDATE, content());
            setAlarm("ALARM");
            await().atMost(Duration.ofSeconds(8)).pollInterval(Duration.ofMillis(250))
                    .untilAsserted(() -> assertEquals(ORIGINAL, content()));
            assertEquals("ROLLED_BACK", getDeployment(started.deploymentNumber()).stateAsString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-policy", "explicit-deny", "wrong-resource", "wrong-tag",
            "wrong-trust", "source-required", "boundary-deny", "boundary-missing", "missing-role", "wrong-role-path"})
    void monitorRefusalPreservesTheWholeConfigurationAndDeploymentState(String restriction) {
        prepare();
        restrict(restriction);
        assertRefused(new Outcome(400, "BadRequestException"));
    }

    @Test
    void callerPermissionIsRequiredBeforeAValidMonitorCanStartDeployment() {
        prepare();
        iam.putUserPolicy(request -> request.userName(user).policyName("start")
                .policyDocument(START.replace("StartDeployment", "GetApplication")));
        assertRefused(new Outcome(403, "AccessDeniedException"));
    }

    @Test
    void allMonitorsAreAuthorizedEvenAfterAnEarlierAlarmSuppliesARollbackCause() {
        createMonitorRole();
        alarmArn = watch(alarm);
        watch(second);
        deployOriginal();
        createCaller();
        rolePolicy(readOf(alarmArn));
        setAlarm("ALARM");
        assertRefused(new Outcome(400, "BadRequestException"));
    }

    @Test
    void aCompositeMonitorRequiresWildcardPermissionInsteadOfItsAlarmArn() {
        createMonitorRole();
        metrics.putCompositeAlarm(request -> request.alarmName(alarm).alarmRule("FALSE").actionsEnabled(true));
        alarmArn = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:" + alarm;
        watchArn(alarmArn);
        deployOriginal();
        createCaller();
        rolePolicy(readOf(alarmArn));
        assertRefused(new Outcome(400, "BadRequestException"));
        rolePolicy(READ);
        try (AppConfigClient caller = caller(accessKey.secretAccessKey())) {
            assertEquals("COMPLETE", deployCandidate(caller, strategy).stateAsString());
            assertEquals(CANDIDATE, content());
        }
    }

    private void prepare() {
        createMonitorRole();
        alarmArn = watch(alarm);
        deployOriginal();
        createCaller();
    }

    private void createCaller() {
        iam.createUser(request -> request.userName(user));
        accessKey = iam.createAccessKey(request -> request.userName(user)).accessKey();
        iam.putUserPolicy(request -> request.userName(user).policyName("start").policyDocument(START));
    }

    private AppConfigClient caller(String secret) {
        return AwsTestClients.create(AppConfigClient.builder(), accessKey.accessKeyId(), secret, region);
    }

    private String callerArn() {
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), accessKey.accessKeyId(),
                accessKey.secretAccessKey(), region)) {
            return sts.getCallerIdentity().arn();
        }
    }

    private static String readOf(String resource) {
        return IamTestPolicies.allow("\"cloudwatch:DescribeAlarms\"", resource);
    }

    private void restrict(String restriction) {
        switch (restriction) {
            case "missing-policy" -> iam.deleteRolePolicy(request -> request.roleName(role).policyName("read"));
            case "explicit-deny" -> rolePolicy(READ.replace("Allow", "Deny"));
            case "wrong-resource" -> rolePolicy(readOf(alarmArn + "-other"));
            case "wrong-tag" -> rolePolicy("""
                    {"Statement":{"Effect":"Allow","Action":"cloudwatch:DescribeAlarms","Resource":"*",
                    "Condition":{"StringEquals":{"aws:ResourceTag/team":"other"}}}}""");
            case "wrong-trust" -> trust(TRUST.replace("appconfig.", "lambda."));
            case "source-required" -> trust("""
                    {"Statement":{"Effect":"Allow","Principal":{"Service":"appconfig.amazonaws.com"},
                    "Action":"sts:AssumeRole","Condition":{"Null":{"aws:SourceArn":"false"}}}}""");
            case "boundary-deny" -> boundary(READ.replace("Allow", "Deny"));
            case "boundary-missing" -> boundary(READ.replace("cloudwatch:DescribeAlarms", "s3:GetObject"));
            case "missing-role", "wrong-role-path" -> {
                iam.deleteRolePolicy(request -> request.roleName(role).policyName("read"));
                iam.deleteRole(request -> request.roleName(role));
                if ("wrong-role-path".equals(restriction)) {
                    iam.createRole(request -> request.roleName(role).path("/other/").assumeRolePolicyDocument(TRUST));
                    rolePolicy(READ);
                }
            }
            default -> throw new IllegalArgumentException(restriction);
        }
    }

    private void trust(String policy) {
        iam.updateAssumeRolePolicy(request -> request.roleName(role).policyDocument(policy));
    }

    private void boundary(String policy) {
        boundaryArn = iam.createPolicy(request -> request.policyName(marker + "-boundary").policyDocument(policy))
                .policy().arn();
        iam.putRolePermissionsBoundary(request -> request.roleName(role).permissionsBoundary(boundaryArn));
    }

    private void assertRefused(Outcome expected) {
        String baking = createBakingStrategy();
        Map<String, AwsResponse> before = snapshot();
        assertEquals("arn:aws:iam::000000000000:user/" + user, callerArn());
        try (AppConfigClient caller = caller(accessKey.secretAccessKey())) {
            Outcome result = attempt(() -> deployCandidate(caller, baking));
            assertAll(() -> assertEquals(expected, result), () -> assertEquals(before, snapshot()),
                    () -> assertEquals(ORIGINAL, content()));
        }
    }
}

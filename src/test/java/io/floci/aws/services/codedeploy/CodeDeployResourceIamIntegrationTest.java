package io.floci.aws.services.codedeploy;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.codedeploy.CodeDeployClient;
import software.amazon.awssdk.services.codedeploy.model.CodeDeployException;
import software.amazon.awssdk.services.codedeploy.model.ComputePlatform;
import software.amazon.awssdk.services.codedeploy.model.MinimumHealthyHostsType;
import software.amazon.awssdk.services.codedeploy.model.RevisionLocationType;
import software.amazon.awssdk.services.codedeploy.model.Tag;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * CodeDeploy's operations are checked on the application, deployment group, deployment configuration or on-premises
 * instance they act on, in the formats the Service Authorization Reference gives them.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeDeployResourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.EU_CENTRAL_1;
    private static final String ARNS = "arn:aws:codedeploy:eu-central-1:" + ACCOUNT + ":";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final String own = "own-" + run;
    private final String other = "other-" + run;
    private final String user = "deploying-" + run;
    private String role;
    private CodeDeployClient admin;
    private CodeDeployClient caller;

    @BeforeEach
    void createAUserAndTwoApplications() {
        admin = AwsTestClients.create(CodeDeployClient.builder(), ACCOUNT, REGION, endpoint);
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam(), user);
        caller = AwsTestClients.create(CodeDeployClient.builder(), key.accessKeyId(), key.secretAccessKey(), REGION,
                endpoint);
        role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", "codedeploy-" + run,
                EnforcementFixtures.policyOf("""
                        {"Effect":"Allow","Principal":{"Service":"codedeploy.amazonaws.com"},"Action":"sts:AssumeRole"}"""),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "ec2:*", "*")));
        for (String name : List.of(own, other)) {
            admin.createApplication(r -> r.applicationName(name).computePlatform(ComputePlatform.SERVER));
            cleanup.register(() -> quietly(() -> admin.deleteApplication(r -> r.applicationName(name))));
            group(name, "live");
        }
        policy(allow("application:own-*"), allow("deploymentgroup:own-*/live"), allow("deploymentconfig:own-*"),
                allow("instance:own-*"));
    }

    @Test
    void anApplicationAGroupAndAConfigurationAreCheckedByTheirNames() {
        refused(() -> caller.getApplication(r -> r.applicationName(other)));
        refused(() -> caller.batchGetApplications(r -> r.applicationNames(own, other)));
        refused(() -> caller.deleteApplication(r -> r.applicationName(other)));
        refused(() -> caller.deleteDeploymentGroup(r -> r.applicationName(other).deploymentGroupName("live")));
        caller.getApplication(r -> r.applicationName(own));

        for (String name : List.of(own, other)) {
            admin.createDeploymentConfig(r -> r.deploymentConfigName(name)
                    .minimumHealthyHosts(hosts -> hosts.type(MinimumHealthyHostsType.HOST_COUNT).value(1)));
            cleanup.register(() -> admin.deleteDeploymentConfig(r -> r.deploymentConfigName(name)));
        }
        refused(() -> caller.deleteDeploymentConfig(r -> r.deploymentConfigName(other)));
        caller.deleteDeploymentConfig(r -> r.deploymentConfigName(own));

        caller.deleteDeploymentGroup(r -> r.applicationName(own).deploymentGroupName("live"));
        caller.deleteApplication(r -> r.applicationName(own));
    }

    @Test
    void aRenamedGroupIsCheckedByTheNameItHas() {
        group(own, "spare");
        // The statement names `live`, which one request renames the group to and the other renames it from.
        refused(() -> caller.updateDeploymentGroup(r -> r.applicationName(own).currentDeploymentGroupName("spare")
                .newDeploymentGroupName("live")));
        caller.updateDeploymentGroup(r -> r.applicationName(own).currentDeploymentGroupName("live")
                .newDeploymentGroupName("renamed"));
        assertEquals("renamed", admin.getDeploymentGroup(r -> r.applicationName(own).deploymentGroupName("renamed"))
                .deploymentGroupInfo().deploymentGroupName());
    }

    @Test
    void aDeploymentIsCheckedOnTheGroupItIsIn() {
        String owned = deployment(own);
        String foreign = deployment(other);
        refused(() -> caller.getDeployment(r -> r.deploymentId(foreign)));
        assertEquals(own, caller.getDeployment(r -> r.deploymentId(owned)).deploymentInfo().applicationName());
    }

    @Test
    void anOnPremisesInstanceIsCheckedByItsName() {
        for (String name : List.of(own, other)) {
            admin.registerOnPremisesInstance(r -> r.instanceName(name)
                    .iamUserArn("arn:aws:iam::" + ACCOUNT + ":user/" + name));
            cleanup.register(() -> quietly(() -> admin.deregisterOnPremisesInstance(r -> r.instanceName(name))));
        }
        refused(() -> caller.deregisterOnPremisesInstance(r -> r.instanceName(other)));
        refused(() -> caller.addTagsToOnPremisesInstances(r -> r.instanceNames(own, other).tags(tag())));
        caller.addTagsToOnPremisesInstances(r -> r.instanceNames(own).tags(tag()));
        caller.deregisterOnPremisesInstance(r -> r.instanceName(own));
    }

    @Test
    void aTagCallIsCheckedOnTheResourceAndItsTagsAnswerACondition() {
        refused(() -> caller.tagResource(r -> r.resourceArn(ARNS + "application:" + other).tags(tag())));
        caller.tagResource(r -> r.resourceArn(ARNS + "application:" + own).tags(tag()));
        caller.tagResource(r -> r.resourceArn(ARNS + "deploymentgroup:" + own + "/live").tags(tag()));

        policy("""
                {"Effect":"Allow","Action":"codedeploy:*","Resource":"*","Condition":\
                {"StringEquals":{"aws:ResourceTag/team":"blue"}}}""");
        refused(() -> caller.getApplication(r -> r.applicationName(other)));
        refused(() -> caller.getDeploymentGroup(r -> r.applicationName(other).deploymentGroupName("live")));
        caller.getApplication(r -> r.applicationName(own));
        caller.getDeploymentGroup(r -> r.applicationName(own).deploymentGroupName("live"));
    }

    @Test
    void aTagChangeNamesAnApplicationOrGroupTheCallerHas() {
        String application = ARNS + "application:" + own;
        CodeDeployClient stranger = AwsTestClients.create(CodeDeployClient.builder(), "222222222222", REGION, endpoint);
        CodeDeployClient elsewhere = AwsTestClients.create(CodeDeployClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        for (CodeDeployClient client : List.of(stranger, elsewhere)) {
            assertAwsError("ArnNotSupportedException", 400,
                    () -> client.tagResource(r -> r.resourceArn(application).tags(tag())));
            assertAwsError("ArnNotSupportedException", 400,
                    () -> client.untagResource(r -> r.resourceArn(application).tagKeys("team")));
            assertAwsError("ArnNotSupportedException", 400,
                    () -> client.listTagsForResource(r -> r.resourceArn(application)));
        }
        assertAwsError("ApplicationDoesNotExistException", 400,
                () -> admin.tagResource(r -> r.resourceArn(application + "-later").tags(tag())));
        assertAwsError("DeploymentGroupDoesNotExistException", 400,
                () -> admin.tagResource(r -> r.resourceArn(ARNS + "deploymentgroup:" + own + "/later").tags(tag())));
        assertAwsError("ArnNotSupportedException", 400,
                () -> admin.tagResource(r -> r.resourceArn(ARNS + "deploymentconfig:" + own).tags(tag())));
        assertAwsError("InvalidArnException", 400, () -> admin.tagResource(r -> r.resourceArn(own).tags(tag())));
        assertEquals(List.of(), admin.listTagsForResource(r -> r.resourceArn(application)).tags());
    }

    private void group(String application, String name) {
        admin.createDeploymentGroup(r -> r.applicationName(application).deploymentGroupName(name).serviceRoleArn(role));
    }

    private String deployment(String application) {
        return admin.createDeployment(r -> r.applicationName(application).deploymentGroupName("live")
                .revision(revision -> revision.revisionType(RevisionLocationType.APP_SPEC_CONTENT)
                        .appSpecContent(content -> content.content("{\"version\":\"0.0\"}")))).deploymentId();
    }

    private static Tag tag() {
        return Tag.builder().key("team").value("blue").build();
    }

    private static String allow(String resource) {
        return EnforcementFixtures.statement("Allow", "codedeploy:*", ARNS + resource);
    }

    private void policy(String... statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam(), user, "deploying",
                EnforcementFixtures.policyOf(String.join(",", statements)));
    }

    private static String iam() {
        return EnforcementFixtures.auth(ACCOUNT, "iam");
    }

    private static void refused(Executable call) {
        CodeDeployException refusal = assertThrows(CodeDeployException.class, call);
        assertEquals("AccessDeniedException", refusal.awsErrorDetails().errorCode(), refusal.getMessage());
    }

    private static void quietly(Runnable removal) {
        try {
            removal.run();
        } catch (CodeDeployException absent) {
            // The test deleted it.
        }
    }
}

package io.floci.aws.services.sagemaker;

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
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemaker.model.CreateNotebookInstanceRequest;
import software.amazon.awssdk.services.sagemaker.model.InstanceType;
import software.amazon.awssdk.services.sagemaker.model.NotebookInstanceSummary;
import software.amazon.awssdk.services.sagemaker.model.SageMakerException;
import software.amazon.awssdk.services.sagemaker.model.Tag;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.net.URI;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a caller needs for a notebook instance: the actions of the developer guide's API permissions reference beside
 * SageMaker's own, on the subnet, groups, key and secrets the instance names.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SageMakerNotebookIamIntegrationTest {

    private static final String ACCOUNT = "555566668143";
    private static final Region REGION = Region.EU_WEST_2;
    private static final String NOTEBOOKS = statement("Allow", "sagemaker:*", "*");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final String name = "notebook-" + run;
    private String user;
    private String role;
    private SageMakerClient admin;
    private SageMakerClient caller;
    private Ec2Client ec2;

    @BeforeEach
    void createCaller() {
        user = "notebooks-" + run;
        String iam = EnforcementFixtures.auth(ACCOUNT, "iam");
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, user);
        role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", "notebook-role-" + run, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"sagemaker.amazonaws.com"},"Action":"sts:AssumeRole"}]}""",
                EnforcementFixtures.policyOf(statement("Allow", "s3:GetObject", "*")));
        admin = AwsTestClients.create(SageMakerClient.builder(), ACCOUNT, REGION, endpoint);
        caller = AwsTestClients.create(SageMakerClient.builder(), key.accessKeyId(), key.secretAccessKey(), REGION,
                endpoint);
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION, endpoint);
        cleanup.register(() -> admin.listNotebookInstances(r -> r.nameContains(run)).notebookInstances()
                .forEach(this::remove));
    }

    @Test
    void anInstancePassesItsRole() {
        allow(NOTEBOOKS);
        refused("iam:PassRole", () -> create(r -> { }));
        allow(NOTEBOOKS, passRole());
        create(r -> { });
        caller.stopNotebookInstance(r -> r.notebookInstanceName(name));
        caller.startNotebookInstance(r -> r.notebookInstanceName(name));
    }

    @Test
    void anInstanceInASubnetNeedsTheRightsToItsInterface() {
        Network network = network();
        String vpcLookups = """
                {"Effect": "Allow", "Resource": "*", "Action":
                  ["ec2:DescribeSecurityGroups", "ec2:DescribeSubnets", "ec2:DescribeVpcs"]}""";
        String interfaces = statement("Allow", "ec2:CreateNetworkInterface", "*");
        Consumer<CreateNotebookInstanceRequest.Builder> inside = r -> r.subnetId(network.subnet())
                .securityGroupIds(network.group());
        allow(NOTEBOOKS, passRole(), vpcLookups);
        refused("ec2:CreateNetworkInterface", () -> create(inside));
        allow(NOTEBOOKS, passRole(), interfaces);
        refused("ec2:DescribeSecurityGroups", () -> create(inside));
        // A right to every subnet and group but the one named.
        allow(NOTEBOOKS, passRole(), vpcLookups, interfaces, statement("Deny", "ec2:CreateNetworkInterface",
                arn("ec2", "security-group/" + network.group())));
        refused("ec2:CreateNetworkInterface", () -> create(inside));
        allow(NOTEBOOKS, passRole(), vpcLookups, interfaces);
        create(inside);

        caller.stopNotebookInstance(r -> r.notebookInstanceName(name));
        refused("ec2:DescribeNetworkInterfaces", () -> caller.startNotebookInstance(r -> r
                .notebookInstanceName(name)));
        refused("ec2:DeleteNetworkInterface", () -> caller.deleteNotebookInstance(r -> r
                .notebookInstanceName(name)));
        assertEquals("Stopped", admin.describeNotebookInstance(r -> r.notebookInstanceName(name))
                .notebookInstanceStatusAsString());
        String held = admin.describeNotebookInstance(r -> r.notebookInstanceName(name)).networkInterfaceId();
        allow(NOTEBOOKS, statement("Allow", "ec2:DeleteNetworkInterface", arn("ec2", "network-interface/" + held)));
        caller.deleteNotebookInstance(r -> r.notebookInstanceName(name));
        assertTrue(ec2.describeNetworkInterfaces(r -> r.filters(f -> f.name("subnet-id").values(network.subnet())))
                .networkInterfaces().isEmpty());
    }

    @Test
    void anInstancesKeyIsOneItsCallerMayUse() {
        String key = EnforcementFixtures.createKmsKeyNamed(endpoint.getPort(),
                EnforcementFixtures.auth(ACCOUNT, REGION.id(), "kms"), "alias/notebook-" + run);
        Consumer<CreateNotebookInstanceRequest.Builder> encrypted = r -> r.kmsKeyId(key);
        allow(NOTEBOOKS, passRole());
        refused("kms:DescribeKey", () -> create(encrypted));
        allow(NOTEBOOKS, passRole(), statement("Allow", "kms:DescribeKey", key));
        refused("kms:CreateGrant", () -> create(encrypted));
        allow(NOTEBOOKS, passRole(), statement("Allow", "kms:DescribeKey", key),
                statement("Allow", "kms:CreateGrant", key));
        create(encrypted);
        allow(NOTEBOOKS, passRole());
        caller.stopNotebookInstance(r -> r.notebookInstanceName(name));
        refused("kms:DescribeKey", () -> caller.startNotebookInstance(r -> r.notebookInstanceName(name)));
        refused("kms:DescribeKey", () -> caller.deleteNotebookInstance(r -> r.notebookInstanceName(name)));
    }

    @Test
    void anInstanceReadsNoSecretItsCallerMayNotRead() {
        SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT, REGION,
                endpoint);
        String secret = secrets.createSecret(r -> r.name("git-" + run).secretString("""
                {"username": "someone", "password": "example"}""")).arn();
        cleanup.register(() -> secrets.deleteSecret(r -> r.secretId(secret).forceDeleteWithoutRecovery(true)));
        String repository = "code-" + run;
        admin.createCodeRepository(r -> r.codeRepositoryName(repository).gitConfig(g -> g
                .repositoryUrl("https://github.com/example/private.git").secretArn(secret)));
        cleanup.register(() -> admin.deleteCodeRepository(r -> r.codeRepositoryName(repository)));
        allow(NOTEBOOKS, passRole());
        refused("secretsmanager:GetSecretValue", () -> create(r -> r.defaultCodeRepository(repository)));
        refused("secretsmanager:GetSecretValue", () -> create(r -> r.additionalCodeRepositories(repository)));
        allow(NOTEBOOKS, passRole(), statement("Allow", "secretsmanager:GetSecretValue", secret));
        create(r -> r.defaultCodeRepository(repository));
    }

    /** The developer guide's policy that keeps notebook instances in given subnets, with given groups. */
    @Test
    void anInstanceIsMadeInTheSubnetsAPolicyAllowsAlone() {
        Network network = network();
        Network other = network();
        String locked = """
                {"Effect": "Allow", "Action": "sagemaker:CreateNotebookInstance", "Resource": "*", "Condition": {
                  "ForAllValues:StringEquals": {"sagemaker:VpcSubnets": ["%s"],
                                                "sagemaker:VpcSecurityGroupIds": ["%s"]},
                  "Null": {"sagemaker:VpcSubnets": "false", "sagemaker:VpcSecurityGroupIds": "false"}}}"""
                .formatted(network.subnet(), network.group());
        allow(locked, passRole(), statement("Allow", "ec2:*", "*"));
        refused("sagemaker:CreateNotebookInstance", () -> create(r -> { }));
        refused("sagemaker:CreateNotebookInstance", () -> create(r -> r.subnetId(other.subnet())
                .securityGroupIds(other.group())));
        create(r -> r.subnetId(network.subnet()).securityGroupIds(network.group()));
    }

    @Test
    void anInstanceIsReachedByItsTags() {
        String tagged = """
                {"Effect": "Allow", "Action": ["sagemaker:DescribeNotebookInstance", "sagemaker:AddTags"],
                 "Resource": "*", "Condition": {"StringEquals": {"aws:ResourceTag/team": "data"}}}""";
        String arn = admin.createNotebookInstance(r -> r.notebookInstanceName(name).roleArn(role)
                .instanceType(InstanceType.ML_T3_MEDIUM)).notebookInstanceArn();
        allow(tagged);
        refused("sagemaker:DescribeNotebookInstance", () -> caller.describeNotebookInstance(r -> r
                .notebookInstanceName(name)));
        refused("sagemaker:AddTags", () -> caller.addTags(r -> r.resourceArn(arn).tags(tag("team", "data"))));
        admin.addTags(r -> r.resourceArn(arn).tags(tag("team", "data")));
        caller.describeNotebookInstance(r -> r.notebookInstanceName(name));
        caller.addTags(r -> r.resourceArn(arn).tags(tag("stage", "one")));
    }

    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user,
                "notebooks", EnforcementFixtures.policyOf(String.join(",", statements)));
    }

    private String passRole() {
        return statement("Allow", "iam:PassRole", role);
    }

    private void create(Consumer<CreateNotebookInstanceRequest.Builder> settings) {
        caller.createNotebookInstance(CreateNotebookInstanceRequest.builder().notebookInstanceName(name)
                .instanceType(InstanceType.ML_T3_MEDIUM).roleArn(role).applyMutation(settings).build());
    }

    private void remove(NotebookInstanceSummary notebook) {
        if ("InService".equals(notebook.notebookInstanceStatusAsString())) {
            admin.stopNotebookInstance(r -> r.notebookInstanceName(notebook.notebookInstanceName()));
        }
        admin.deleteNotebookInstance(r -> r.notebookInstanceName(notebook.notebookInstanceName()));
    }

    private Network network() {
        String vpc = ec2.createVpc(r -> r.cidrBlock("10.78.0.0/16")).vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(r -> r.vpcId(vpc)));
        String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.78.1.0/24")).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(r -> r.subnetId(subnet)));
        String group = ec2.createSecurityGroup(r -> r.vpcId(vpc).groupName("notebook-" + run).description("d"))
                .groupId();
        cleanup.register(() -> ec2.deleteSecurityGroup(r -> r.groupId(group)));
        cleanup.register(() -> admin.listNotebookInstances(r -> r.nameContains(run)).notebookInstances()
                .forEach(this::remove));
        return new Network(subnet, group);
    }

    private static String arn(String service, String resource) {
        return "arn:aws:%s:%s:%s:%s".formatted(service, REGION, ACCOUNT, resource);
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    private static void refused(String action, Executable call) {
        SageMakerException refusal = assertThrows(SageMakerException.class, call);
        assertEquals("AccessDeniedException", refusal.awsErrorDetails().errorCode(), refusal::getMessage);
        assertTrue(refusal.awsErrorDetails().errorMessage().contains(action), refusal::getMessage);
    }

    private record Network(String subnet, String group) {
    }
}

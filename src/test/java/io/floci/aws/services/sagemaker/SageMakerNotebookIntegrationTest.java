package io.floci.aws.services.sagemaker;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemaker.model.CodeRepositorySummary;
import software.amazon.awssdk.services.sagemaker.model.CreateNotebookInstanceRequest;
import software.amazon.awssdk.services.sagemaker.model.DescribeCodeRepositoryResponse;
import software.amazon.awssdk.services.sagemaker.model.DescribeNotebookInstanceLifecycleConfigResponse;
import software.amazon.awssdk.services.sagemaker.model.DescribeNotebookInstanceResponse;
import software.amazon.awssdk.services.sagemaker.model.DirectInternetAccess;
import software.amazon.awssdk.services.sagemaker.model.InstanceType;
import software.amazon.awssdk.services.sagemaker.model.ListNotebookInstancesRequest;
import software.amazon.awssdk.services.sagemaker.model.NotebookInstanceLifecycleHook;
import software.amazon.awssdk.services.sagemaker.model.NotebookInstanceStatus;
import software.amazon.awssdk.services.sagemaker.model.NotebookInstanceSummary;
import software.amazon.awssdk.services.sagemaker.model.RootAccess;
import software.amazon.awssdk.services.sagemaker.model.Tag;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Notebook instances and the lifecycle configurations and Git repositories they name, through the AWS SDK. */
@QuarkusTest
class SageMakerNotebookIntegrationTest {

    private static final String ACCOUNT = "555566668142";
    private static final Region REGION = Region.EU_WEST_1;
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/notebooks";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private SageMakerClient sagemaker;
    private Ec2Client ec2;

    @BeforeEach
    void createClients() {
        sagemaker = AwsTestClients.create(SageMakerClient.builder(), ACCOUNT, REGION, endpoint);
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION, endpoint);
    }

    @Test
    void anInstanceIsMadeStoppedChangedStartedAndDeleted() {
        String name = "Life-" + run;
        String arn = create(name, r -> r.volumeSizeInGB(10));
        assertEquals("arn:aws:sagemaker:eu-west-1:" + ACCOUNT + ":notebook-instance/" + name, arn);
        DescribeNotebookInstanceResponse made = describe(name);
        assertEquals(arn, made.notebookInstanceArn());
        assertEquals(NotebookInstanceStatus.IN_SERVICE, made.notebookInstanceStatus());
        assertEquals(InstanceType.ML_T3_MEDIUM, made.instanceType());
        assertEquals(ROLE, made.roleArn());
        assertEquals(10, made.volumeSizeInGB());
        assertEquals(RootAccess.ENABLED, made.rootAccess());
        assertEquals(DirectInternetAccess.ENABLED, made.directInternetAccess());
        assertNull(made.networkInterfaceId());
        assertNull(made.url());

        invalid("Cannot create a duplicate Notebook Instance", () -> create(name, r -> { }));
        invalid("Unable to transition to (Updating)", () -> sagemaker.updateNotebookInstance(r -> r
                .notebookInstanceName(name).instanceType(InstanceType.ML_T3_LARGE)));
        invalid("Unable to transition to (Deleting)", () -> sagemaker.deleteNotebookInstance(r -> r
                .notebookInstanceName(name)));
        invalid("Unable to transition to (Pending)", () -> sagemaker.startNotebookInstance(r -> r
                .notebookInstanceName(name)));

        sagemaker.stopNotebookInstance(r -> r.notebookInstanceName(name));
        assertEquals(NotebookInstanceStatus.STOPPED, describe(name).notebookInstanceStatus());
        invalid("Unable to transition to (Stopping)", () -> sagemaker.stopNotebookInstance(r -> r
                .notebookInstanceName(name)));
        invalid("not decreased", () -> sagemaker.updateNotebookInstance(r -> r.notebookInstanceName(name)
                .volumeSizeInGB(5)));
        sagemaker.updateNotebookInstance(r -> r.notebookInstanceName(name).instanceType(InstanceType.ML_T3_LARGE)
                .volumeSizeInGB(20).rootAccess(RootAccess.DISABLED));
        DescribeNotebookInstanceResponse changed = describe(name);
        assertEquals(InstanceType.ML_T3_LARGE, changed.instanceType());
        assertEquals(20, changed.volumeSizeInGB());
        assertEquals(RootAccess.DISABLED, changed.rootAccess());
        assertEquals(ROLE, changed.roleArn());
        assertTrue(changed.lastModifiedTime().isAfter(changed.creationTime()));

        sagemaker.startNotebookInstance(r -> r.notebookInstanceName(name));
        assertEquals(NotebookInstanceStatus.IN_SERVICE, describe(name).notebookInstanceStatus());
        delete(name);
        invalid("RecordNotFound", () -> describe(name));
    }

    @Test
    void anInstanceInASubnetHoldsANetworkInterfaceThere() {
        String vpc = ec2.createVpc(r -> r.cidrBlock("10.77.0.0/16")).vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(r -> r.vpcId(vpc)));
        String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.77.1.0/24")).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(r -> r.subnetId(subnet)));
        String group = ec2.createSecurityGroup(r -> r.vpcId(vpc).groupName("notebook-" + run).description("d"))
                .groupId();
        cleanup.register(() -> ec2.deleteSecurityGroup(r -> r.groupId(group)));
        String name = "inside-" + run;
        create(name, r -> r.subnetId(subnet).securityGroupIds(group)
                .directInternetAccess(DirectInternetAccess.DISABLED));

        DescribeNotebookInstanceResponse made = describe(name);
        assertEquals(subnet, made.subnetId());
        assertEquals(List.of(group), made.securityGroups());
        assertEquals(DirectInternetAccess.DISABLED, made.directInternetAccess());
        NetworkInterface held = interfacesIn(subnet).getFirst();
        assertEquals(made.networkInterfaceId(), held.networkInterfaceId());
        assertEquals(group, held.groups().getFirst().groupId());
        assertEquals("InvalidParameterValue", errorOf(() -> ec2.deleteNetworkInterface(r -> r
                .networkInterfaceId(held.networkInterfaceId()))).awsErrorDetails().errorCode());

        delete(name);
        assertEquals(List.of(), interfacesIn(subnet));

        invalid("only with a SubnetId", () -> create("outside-" + run, r -> r
                .directInternetAccess(DirectInternetAccess.DISABLED)));
        invalid("sg-0123456789abcdef0", () -> create("outside-" + run, r -> r.subnetId(subnet)
                .securityGroupIds("sg-0123456789abcdef0")));
        assertEquals(List.of(), interfacesIn(subnet));
    }

    @Test
    void aLifecycleConfigurationKeepsTheScriptAnUpdateLeavesOut() {
        String name = "hooks-" + run;
        String arn = sagemaker.createNotebookInstanceLifecycleConfig(r -> r.notebookInstanceLifecycleConfigName(name)
                .onCreate(script("Y3JlYXRl")).onStart(script("c3RhcnQ="))).notebookInstanceLifecycleConfigArn();
        cleanup.register(() -> sagemaker.deleteNotebookInstanceLifecycleConfig(r -> r
                .notebookInstanceLifecycleConfigName(name)));
        assertEquals("arn:aws:sagemaker:eu-west-1:" + ACCOUNT + ":notebook-instance-lifecycle-config/" + name, arn);
        invalid("already exists", () -> sagemaker.createNotebookInstanceLifecycleConfig(r -> r
                .notebookInstanceLifecycleConfigName(name)));
        sagemaker.updateNotebookInstanceLifecycleConfig(r -> r.notebookInstanceLifecycleConfigName(name)
                .onStart(script("YWdhaW4=")));
        DescribeNotebookInstanceLifecycleConfigResponse config = sagemaker
                .describeNotebookInstanceLifecycleConfig(r -> r.notebookInstanceLifecycleConfigName(name));
        assertEquals(List.of(script("Y3JlYXRl")), config.onCreate());
        assertEquals(List.of(script("YWdhaW4=")), config.onStart());

        String notebook = "hooked-" + run;
        create(notebook, r -> r.lifecycleConfigName(name));
        assertEquals(name, describe(notebook).notebookInstanceLifecycleConfigName());
        assertEquals(List.of(notebook), names(r -> r.notebookInstanceLifecycleConfigNameContains("hooks-" + run)));
        sagemaker.stopNotebookInstance(r -> r.notebookInstanceName(notebook));
        sagemaker.updateNotebookInstance(r -> r.notebookInstanceName(notebook).disassociateLifecycleConfig(true));
        assertNull(describe(notebook).notebookInstanceLifecycleConfigName());
    }

    @Test
    void aCodeRepositoryTakesAnotherSecretAndKeepsItsUrl() {
        String name = "code-" + run;
        String url = "https://git-codecommit.eu-west-1.amazonaws.com/v1/repos/" + name;
        String arn = sagemaker.createCodeRepository(r -> r.codeRepositoryName(name).gitConfig(g -> g
                .repositoryUrl(url).branch("main"))).codeRepositoryArn();
        cleanup.register(() -> sagemaker.deleteCodeRepository(r -> r.codeRepositoryName(name)));
        assertEquals("arn:aws:sagemaker:eu-west-1:" + ACCOUNT + ":code-repository/" + name, arn);
        invalid("already existing CodeRepository", () -> sagemaker.createCodeRepository(r -> r
                .codeRepositoryName(name).gitConfig(g -> g.repositoryUrl(url))));
        String secret = "arn:aws:secretsmanager:eu-west-1:" + ACCOUNT + ":secret:git-AbCdEf";
        sagemaker.updateCodeRepository(r -> r.codeRepositoryName(name).gitConfig(g -> g.secretArn(secret)));
        DescribeCodeRepositoryResponse repository = sagemaker.describeCodeRepository(r -> r.codeRepositoryName(name));
        assertEquals(url, repository.gitConfig().repositoryUrl());
        assertEquals("main", repository.gitConfig().branch());
        assertEquals(secret, repository.gitConfig().secretArn());
        assertEquals(List.of(name), sagemaker.listCodeRepositories(r -> r.nameContains(name))
                .codeRepositorySummaryList().stream().map(CodeRepositorySummary::codeRepositoryName).toList());

        String notebook = "cloned-" + run;
        String other = "https://github.com/example/other.git";
        create(notebook, r -> r.defaultCodeRepository(name).additionalCodeRepositories(other));
        assertEquals(List.of(notebook), names(r -> r.defaultCodeRepositoryContains(name)));
        assertEquals(List.of(notebook), names(r -> r.additionalCodeRepositoryEquals(other).nameContains(run)));
    }

    @Test
    void listsFilterSortAndPage() {
        for (String name : List.of("b-", "c-", "a-")) {
            create(name + run, r -> { });
        }
        sagemaker.stopNotebookInstance(r -> r.notebookInstanceName("c-" + run));
        assertEquals(List.of("a-" + run, "b-" + run, "c-" + run), names(r -> r.nameContains(run)));
        assertEquals(List.of("a-" + run, "c-" + run, "b-" + run), names(r -> r.nameContains(run)
                .sortBy("CreationTime").sortOrder("Descending")));
        assertEquals(List.of("c-" + run), names(r -> r.nameContains(run).statusEquals("Stopped")));
        assertEquals(List.of("c-" + run, "b-" + run, "a-" + run), sagemaker.listNotebookInstancesPaginator(r -> r
                        .nameContains(run).sortOrder("Descending").maxResults(1)).notebookInstances().stream()
                .map(NotebookInstanceSummary::notebookInstanceName).toList());
        String token = sagemaker.listNotebookInstances(r -> r.nameContains(run).maxResults(1)).nextToken();
        invalid("NextToken", () -> sagemaker.listNotebookInstances(r -> r.nameContains("other").maxResults(1)
                .nextToken(token)));
    }

    @Test
    void anInstanceNamesOnlyWhatThereIs() {
        String name = "lost-" + run;
        invalid("Unable to describe Notebook Instance Lifecycle Config 'none'", () -> create(name, r -> r
                .lifecycleConfigName("none")));
        invalid("Cannot find CodeRepository", () -> create(name, r -> r.defaultCodeRepository("none")));
        invalid("Cannot find CodeRepository", () -> create(name, r -> r.additionalCodeRepositories("none")));
        invalid("instanceType", () -> create(name, r -> r.instanceType("ml.none")));
        assertEquals(List.of(), names(r -> r.nameContains(name)));
    }

    @Test
    void tagsAreKeptWithTheResourceTheyAreGivenTo() {
        String name = "tagged-" + run;
        String arn = create(name, r -> r.tags(tag("team", "data"), tag("stage", "one")));
        sagemaker.addTags(r -> r.resourceArn(arn).tags(tag("stage", "two")));
        sagemaker.deleteTags(r -> r.resourceArn(arn).tagKeys("team"));
        assertEquals(List.of(tag("stage", "two")), sagemaker.listTags(r -> r.resourceArn(arn)).tags());
        delete(name);
        assertEquals("ResourceNotFound", errorOf(() -> sagemaker.listTags(r -> r.resourceArn(arn)))
                .awsErrorDetails().errorCode());
    }

    private String create(String name, Consumer<CreateNotebookInstanceRequest.Builder> settings) {
        String arn = sagemaker.createNotebookInstance(CreateNotebookInstanceRequest.builder()
                .notebookInstanceName(name).instanceType(InstanceType.ML_T3_MEDIUM).roleArn(ROLE)
                .applyMutation(settings).build()).notebookInstanceArn();
        cleanup.register(() -> {
            if (!names(r -> r.nameContains(name)).isEmpty()) {
                delete(name);
            }
        });
        return arn;
    }

    private void delete(String name) {
        if (describe(name).notebookInstanceStatus() == NotebookInstanceStatus.IN_SERVICE) {
            sagemaker.stopNotebookInstance(r -> r.notebookInstanceName(name));
        }
        sagemaker.deleteNotebookInstance(r -> r.notebookInstanceName(name));
    }

    private DescribeNotebookInstanceResponse describe(String name) {
        return sagemaker.describeNotebookInstance(r -> r.notebookInstanceName(name));
    }

    private List<String> names(Consumer<ListNotebookInstancesRequest.Builder> filters) {
        return sagemaker.listNotebookInstances(filters).notebookInstances().stream()
                .map(NotebookInstanceSummary::notebookInstanceName).toList();
    }

    private List<NetworkInterface> interfacesIn(String subnet) {
        return ec2.describeNetworkInterfaces(r -> r.filters(f -> f.name("subnet-id").values(subnet)))
                .networkInterfaces();
    }

    private static NotebookInstanceLifecycleHook script(String content) {
        return NotebookInstanceLifecycleHook.builder().content(content).build();
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    private static void invalid(String part, Executable call) {
        AwsServiceException error = errorOf(call);
        assertEquals("ValidationException", error.awsErrorDetails().errorCode(), error::getMessage);
        assertTrue(error.awsErrorDetails().errorMessage().contains(part), error::getMessage);
        assertFalse(error.awsErrorDetails().errorMessage().contains("null"), error::getMessage);
    }

    private static AwsServiceException errorOf(Executable call) {
        return assertThrows(AwsServiceException.class, call);
    }
}

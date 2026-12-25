package io.floci.aws.services.sagemaker;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemaker.model.CrossAccountFilterOption;
import software.amazon.awssdk.services.sagemaker.model.DescribeModelPackageGroupResponse;
import software.amazon.awssdk.services.sagemaker.model.ModelPackageGroupStatus;
import software.amazon.awssdk.services.sagemaker.model.ModelPackageGroupSummary;
import software.amazon.awssdk.services.sagemaker.model.SageMakerException;
import software.amazon.awssdk.services.sagemaker.model.Tag;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Model package groups with their resource policies, through the AWS SDK. */
@QuarkusTest
class SageMakerModelPackageGroupIntegrationTest {

    private static final String ACCOUNT = "555566668144";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"123456789012"},\
            "Action":"sagemaker:DescribeModelPackageGroup","Resource":"*"}]}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private SageMakerClient sagemaker;

    @BeforeEach
    void createClient() {
        sagemaker = AwsTestClients.create(SageMakerClient.builder(), ACCOUNT, Region.EU_WEST_1, endpoint);
    }

    @Test
    void aGroupIsDescribedByItsNameOrArn() {
        String name = "Models-" + run;
        String arn = create(name);
        assertEquals("arn:aws:sagemaker:eu-west-1:" + ACCOUNT + ":model-package-group/" + name, arn);
        for (String named : List.of(name, arn)) {
            DescribeModelPackageGroupResponse group = sagemaker.describeModelPackageGroup(r -> r
                    .modelPackageGroupName(named));
            assertEquals(name, group.modelPackageGroupName());
            assertEquals(arn, group.modelPackageGroupArn());
            assertEquals("made by a test", group.modelPackageGroupDescription());
            assertEquals(ModelPackageGroupStatus.COMPLETED, group.modelPackageGroupStatus());
        }
        invalid("already exists", () -> sagemaker.createModelPackageGroup(r -> r.modelPackageGroupName(name)));
        assertEquals(List.of(Tag.builder().key("team").value("data").build()),
                sagemaker.listTags(r -> r.resourceArn(arn)).tags());
        sagemaker.deleteModelPackageGroup(r -> r.modelPackageGroupName(arn));
        invalid("does not exist", () -> sagemaker.describeModelPackageGroup(r -> r.modelPackageGroupName(name)));
    }

    @Test
    void aGroupHoldsOneResourcePolicy() {
        String name = "shared-" + run;
        String arn = create(name);
        cleanup.register(() -> sagemaker.deleteModelPackageGroup(r -> r.modelPackageGroupName(name)));
        invalid("Cannot find Model Package Group Policy", () -> sagemaker.getModelPackageGroupPolicy(r -> r
                .modelPackageGroupName(name)));
        invalid("not a valid policy document", () -> sagemaker.putModelPackageGroupPolicy(r -> r
                .modelPackageGroupName(name).resourcePolicy("none")));
        assertEquals(arn, sagemaker.putModelPackageGroupPolicy(r -> r.modelPackageGroupName(name)
                .resourcePolicy(POLICY)).modelPackageGroupArn());
        assertEquals(POLICY, sagemaker.getModelPackageGroupPolicy(r -> r.modelPackageGroupName(name))
                .resourcePolicy());
        sagemaker.deleteModelPackageGroupPolicy(r -> r.modelPackageGroupName(name));
        invalid("Cannot find Model Package Group Policy", () -> sagemaker.getModelPackageGroupPolicy(r -> r
                .modelPackageGroupName(name)));
    }

    @Test
    void groupsAreListedInTheOrderTheyWereMadeIn() {
        for (String name : List.of("b-" + run, "a-" + run)) {
            create(name);
            cleanup.register(() -> sagemaker.deleteModelPackageGroup(r -> r.modelPackageGroupName(name)));
        }
        assertEquals(List.of("b-" + run, "a-" + run), sagemaker.listModelPackageGroupsPaginator(r -> r
                        .nameContains(run).maxResults(1)).modelPackageGroupSummaryList().stream()
                .map(ModelPackageGroupSummary::modelPackageGroupName).toList());
        assertEquals(List.of("a-" + run, "b-" + run), sagemaker.listModelPackageGroups(r -> r.nameContains(run)
                        .sortBy("Name")).modelPackageGroupSummaryList().stream()
                .map(ModelPackageGroupSummary::modelPackageGroupName).toList());
        assertEquals(List.of(), sagemaker.listModelPackageGroups(r -> r
                .crossAccountFilterOption(CrossAccountFilterOption.CROSS_ACCOUNT)).modelPackageGroupSummaryList());
    }

    private String create(String name) {
        return sagemaker.createModelPackageGroup(r -> r.modelPackageGroupName(name)
                .modelPackageGroupDescription("made by a test").tags(Tag.builder().key("team").value("data").build()))
                .modelPackageGroupArn();
    }

    private static void invalid(String part, Executable call) {
        SageMakerException error = assertThrows(SageMakerException.class, call);
        assertEquals("ValidationException", error.awsErrorDetails().errorCode(), error::getMessage);
        assertTrue(error.awsErrorDetails().errorMessage().contains(part), error::getMessage);
    }
}

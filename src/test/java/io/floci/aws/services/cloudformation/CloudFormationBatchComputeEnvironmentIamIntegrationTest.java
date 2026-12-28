package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.ComputeEnvironmentDetail;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Who may have a stack make a Batch compute environment, tag its instances and replace it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationBatchComputeEnvironmentIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CREATE = "batch:CreateComputeEnvironment";
    private static final String UPDATE = "batch:UpdateComputeEnvironment";
    private static final String DELETE = "batch:DeleteComputeEnvironment";
    private static final String TAG_INSTANCES = "batch:SetCapacityTags";

    private BatchClient batch;

    @BeforeEach
    void open() {
        batch = AwsTestClients.create(BatchClient.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        batch.close();
    }

    @Test
    void theTagsOfItsInstancesNeedTheirOwnAction() {
        String noTagging = allow(CREATE, UPDATE, DELETE);
        assertCreateRefused(caller(STACKS_ONLY, noTagging), environment("subnet-a", "red"), TAG_INSTANCES, "");
        deleteStack(root);
        assertEquals(List.of(), environments());

        deploy("CreateStack", caller(STACKS_ONLY, noTagging, allow(TAG_INSTANCES)), environment("subnet-a", "red"),
                "CREATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, noTagging), environment("subnet-a", "blue"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + TAG_INSTANCES));
        assertEquals(Map.of("Team", "red"), environments().getFirst().computeResources().capacityTags());
        deploy("UpdateStack", caller(STACKS_ONLY, noTagging, allow(TAG_INSTANCES)), environment("subnet-a", "blue"),
                "UPDATE_COMPLETE");
        assertEquals(Map.of("Team", "blue"), environments().getFirst().computeResources().capacityTags());
    }

    @Test
    void aReplacementNeedsTheActionsThatMakeAndDeleteAnEnvironment() {
        deploy("CreateStack", root, environment("subnet-a", "red"), "CREATE_COMPLETE");
        String first = environments().getFirst().computeEnvironmentArn();

        deploy("UpdateStack", caller(STACKS_ONLY, allow(UPDATE, DELETE, TAG_INSTANCES)),
                environment("subnet-b", "red"), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + CREATE));
        assertEquals(List.of(first), environments().stream()
                .map(ComputeEnvironmentDetail::computeEnvironmentArn).toList());

        deploy("UpdateStack", caller(STACKS_ONLY, allow(CREATE, UPDATE, DELETE, TAG_INSTANCES)),
                environment("subnet-b", "red"), "UPDATE_COMPLETE");
        ComputeEnvironmentDetail second = environments().getFirst();
        assertNotEquals(first, second.computeEnvironmentArn());
        assertEquals(List.of("subnet-b"), second.computeResources().subnets());
    }

    private List<ComputeEnvironmentDetail> environments() {
        return batch.describeComputeEnvironments(all -> { }).computeEnvironments();
    }

    private static String environment(String subnet, String team) {
        return resource("AWS::Batch::ComputeEnvironment", """
                "Type": "MANAGED", "ComputeResources": {"Type": "EC2", "MaxvCpus": 4, "Subnets": ["%s"],
                  "CapacityTags": {"Team": "%s"}}""".formatted(subnet, team));
    }
}

package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateVpcResponse;
import software.amazon.awssdk.services.ec2.model.InstanceType;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@code ec2:Region}, which "is specific to Amazon EC2 and is supported by all Amazon EC2 API actions", in the EC2 user
 * guide's example policies that restrict access to a Region.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2RegionKeyIamIntegrationTest {

    private static final String DENY_ELSEWHERE = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":["ec2:*","s3:ListAllMyBuckets"],"Resource":"*"},
              {"Effect":"Deny","Action":"ec2:*","Resource":"*",
               "Condition":{"StringNotEquals":{"ec2:Region":"eu-central-1"}}}]}""";
    private static final String ALLOW_THERE = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"ec2:*","Resource":"*",
               "Condition":{"StringEquals":{"ec2:Region":"eu-central-1"}}}]}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void everyKindOfRequestIsKeptToTheRegionOfThePolicy() throws Exception {
        for (String policy : List.of(DENY_ELSEWHERE, ALLOW_THERE)) {
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "region-key", "inline", policy);
                    Ec2Client there = client(user, Region.EU_CENTRAL_1);
                    Ec2Client elsewhere = client(user, Region.US_EAST_1)) {
                assertFalse(there.describeVpcs().vpcs().isEmpty());
                CreateVpcResponse vpc = there.createVpc(r -> r.cidrBlock("10.9.0.0/16").tagSpecifications(tags ->
                        tags.resourceType("vpc").tags(tag -> tag.key("team").value("red"))));
                there.modifyVpcAttribute(r -> r.vpcId(vpc.vpc().vpcId()).enableDnsHostnames(host -> host.value(true)));
                there.createPlacementGroup(r -> r.groupName("region-key").strategy("spread"));
                there.deletePlacementGroup(r -> r.groupName("region-key"));
                there.deleteVpc(r -> r.vpcId(vpc.vpc().vpcId()));
                allowed(() -> launch(there));

                refused(elsewhere::describeVpcs);
                refused(() -> elsewhere.createVpc(r -> r.cidrBlock("10.9.0.0/16")));
                refused(() -> elsewhere.createPlacementGroup(r -> r.groupName("region-key").strategy("spread")));
                refused(elsewhere::describePlacementGroups);
                refused(() -> launch(elsewhere));
            }
        }
    }

    private Ec2Client client(SignedIamUsers.User user, Region region) {
        return AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(), user.secretAccessKey(), region,
                endpoint);
    }

    private static void launch(Ec2Client caller) {
        caller.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType(InstanceType.T3_MICRO).minCount(1)
                .maxCount(1).dryRun(true));
    }

    private static void allowed(Runnable call) {
        assertAwsError("DryRunOperation", 412, call::run);
    }

    private static void refused(Runnable call) {
        assertAwsError("UnauthorizedOperation", 403, call::run);
    }
}

package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tags of an IPAM are those CreateTags changes, DescribeIpams returns and a policy's condition reads. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2IpamTagsIamIntegrationTest {

    private static final String NOT_THE_RED_ONES = """
            {"Version": "2012-10-17", "Statement": [
              {"Effect": "Allow", "Action": "ec2:ModifyIpam", "Resource": "*"},
              {"Effect": "Deny", "Action": "ec2:ModifyIpam", "Resource": "*",
               "Condition": {"StringEquals": {"aws:ResourceTag/team": "red"}}}]}""";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aPolicyReadsTheTagsAnIpamHasNow() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
                SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "ipam-", "ipam", NOT_THE_RED_ONES);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String id = admin.createIpam(request -> request.tagSpecifications(tags -> tags
                    .resourceType(ResourceType.IPAM).tags(tag("red")))).ipam().ipamId();
            try {
                assertEquals(List.of(tag("red")), tagsOf(admin, id));
                AwsSdkErrors.assertAwsError("UnauthorizedOperation", 403,
                        () -> caller.modifyIpam(request -> request.ipamId(id).description("changed")));

                admin.createTags(request -> request.resources(id).tags(tag("blue")));
                assertEquals(List.of(tag("blue")), tagsOf(admin, id));
                caller.modifyIpam(request -> request.ipamId(id).description("changed"));

                admin.deleteTags(request -> request.resources(id).tags(tag("blue")));
                assertEquals(List.of(), tagsOf(admin, id));
            } finally {
                admin.deleteIpam(request -> request.ipamId(id));
            }
        }
    }

    private static List<Tag> tagsOf(Ec2Client ec2, String id) {
        return ec2.describeIpams(request -> request.ipamIds(id)).ipams().getFirst().tags();
    }

    private static Tag tag(String team) {
        return Tag.builder().key("team").value(team).build();
    }
}

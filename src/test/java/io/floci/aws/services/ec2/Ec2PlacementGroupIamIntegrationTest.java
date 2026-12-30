package io.floci.aws.services.ec2;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.PlacementGroup;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class Ec2PlacementGroupIamIntegrationTest extends Ec2IamFixture {

    private static final String CREATE = "ec2:CreatePlacementGroup";
    private static final String DELETE = "ec2:DeletePlacementGroup";
    private static final String DESCRIBE = "ec2:DescribePlacementGroups";
    private static final String OWNER = "aws:ResourceTag/audit-owner";
    private static final String NAME = "group";
    private static final String SIBLING = "sibling";
    private static final String MARKER = "marker";

    private final String arn = arn("us-east-1", NAME);
    private final AccessKey key = account.user(IamTestPolicies.EMPTY_POLICY_DOCUMENT);
    private final Ec2Client user = account.client(Ec2Client.builder(), key);
    private final Ec2Client adminWest = account.client(Ec2Client.builder(), Region.US_WEST_2);

    @Test
    void taggedCreateNeedsBothExactNamePermissionsAndCreateAction() {
        String create = allow(CREATE, arn, Map.of("ec2:PlacementGroupName", NAME, "ec2:PlacementGroupStrategy",
                "cluster", "ec2:Region", "us-east-1", "aws:RequestTag/audit-owner", MARKER));
        may(create);
        denied(arn, false, "ec2:CreateTags", () -> create(MARKER));
        assertAbsent(admin, NAME);
        may(create, allow("ec2:CreateTags", arn + "-sibling"));
        denied(arn, false, "ec2:CreateTags", () -> create(MARKER));
        assertAbsent(admin, NAME);
        may(create, allow("ec2:CreateTags", arn,
                Map.of("ec2:CreateAction", "CreatePlacementGroup", "aws:RequestTag/audit-owner", MARKER)));
        PlacementGroup created = create(MARKER);
        assertEquals(arn, created.groupArn());
        assertEquals(created, described(NAME));
    }

    @Test
    void suppliedStrategyAndRequestTagsCannotBypassCreateConditions() {
        may(allow(CREATE, arn, Map.of("ec2:PlacementGroupStrategy", "cluster", "aws:RequestTag/audit-owner", MARKER)),
                allow("ec2:CreateTags", arn));
        denied(arn, false, CREATE, () -> user.createPlacementGroup(r -> r.groupName(NAME).strategy("partition")
                .partitionCount(2).tagSpecifications(tags(MARKER))));
        assertAbsent(admin, NAME);
        denied(arn, false, CREATE, () -> create("other"));
        assertAbsent(admin, NAME);
        assertEquals(NAME, create(MARKER).groupName());
    }

    @Test
    void explicitTagDenialAndDeniedDryRunLeaveNoGroup() {
        String both = allow(each(CREATE, "ec2:CreateTags"), arn);
        may(both, deny("ec2:CreateTags", arn));
        denied(arn, true, "ec2:CreateTags", () -> create(MARKER));
        denied(arn, true, "ec2:CreateTags", () -> user.createPlacementGroup(r -> r.groupName(NAME)
                .strategy("cluster").tagSpecifications(tags(MARKER)).dryRun(true)));
        assertAbsent(admin, NAME);
        may(both);
        assertEquals(NAME, create(MARKER).groupName());
    }

    @Test
    void untaggedCreateUsesItsLiteralNameAndRefusesSiblingAndForeignArn() {
        may(allow(CREATE, arn.replace(account.id(), "222222222222")));
        denied(arn, false, CREATE, () -> untagged(user, NAME));
        assertAbsent(admin, NAME);
        may(allow(CREATE, arn));
        denied(arn("us-east-1", SIBLING), false, CREATE, () -> untagged(user, SIBLING));
        assertAbsent(admin, SIBLING);
        PlacementGroup created = untagged(user, NAME);
        assertEquals(arn, created.groupArn());
        assertTrue(created.tags().isEmpty());
    }

    @Test
    void namePermissionCannotCreateInAnotherSigningRegion() {
        String arnWest = arn("us-west-2", NAME);
        may(allow(CREATE, arn));
        denied(arnWest, false, CREATE, () -> untagged(userWest(), NAME));
        assertAbsent(adminWest, NAME);
        may(allow(CREATE, arnWest));
        assertEquals(NAME, untagged(userWest(), NAME).groupName());
    }

    @Test
    void describeRequiresWildcardPermissionAndHonorsRegionCondition() {
        PlacementGroup original = untagged(admin, NAME);
        may(allow(DESCRIBE, arn));
        denied("*", false, DESCRIBE, () -> user.describePlacementGroups(r -> r.groupNames(NAME)));
        may(allow(DESCRIBE, "*", Map.of("ec2:Region", "us-east-1")));
        assertEquals(List.of(original), user.describePlacementGroups(r -> r.groupNames(NAME)).placementGroups());
        denied("*", false, DESCRIBE, () -> found(userWest(), NAME));
    }

    @Test
    void deleteUsesStoredTagAliasesAndDryRunPreservesThatGeneration() {
        PlacementGroup original = admin.createPlacementGroup(r -> r.groupName(NAME).strategy("cluster")
                .tagSpecifications(tags(MARKER))).placementGroup();
        may(allow(DELETE, arn, Map.of(OWNER, "wrong")));
        denied(arn, false, DELETE, () -> user.deletePlacementGroup(r -> r.groupName(NAME)));
        denied(arn, false, DELETE, () -> user.deletePlacementGroup(r -> r.groupName(NAME).dryRun(true)));
        assertEquals(original, described(NAME));
        may(allow(DELETE, arn, Map.of(OWNER, MARKER, "ec2:ResourceTag/audit-owner", MARKER,
                "ec2:PlacementGroupName", NAME, "ec2:PlacementGroupStrategy", "cluster")));
        allowed(() -> user.deletePlacementGroup(r -> r.groupName(NAME).dryRun(true)));
        assertEquals(original, described(NAME));
        user.deletePlacementGroup(r -> r.groupName(NAME));
        assertAbsent(admin, NAME);
    }

    @Test
    void deleteReadsTheTagsTheGroupHasNow() {
        String id = admin.createPlacementGroup(r -> r.groupName(NAME).strategy("cluster")
                .tagSpecifications(tags("former"))).placementGroup().groupId();
        may(allow(DELETE, arn, Map.of(OWNER, "former")));
        admin.createTags(r -> r.resources(id).tags(tag("now")));
        denied(arn, false, DELETE, () -> user.deletePlacementGroup(r -> r.groupName(NAME)));

        may(allow(DELETE, arn, Map.of(OWNER, "now")));
        user.deletePlacementGroup(r -> r.groupName(NAME));
        assertAbsent(admin, NAME);
    }

    /** CreateTags and DeleteTags name the group by its ID, and are checked on its ARN, which ends in its name. */
    @Test
    void tagChangesAreCheckedOnTheArnOfTheGroupTheIdNames() {
        String openId = untagged(admin, NAME).groupId();
        String keptId = untagged(admin, SIBLING).groupId();
        String kept = arn("us-east-1", SIBLING);
        may(allow(each("ec2:CreateTags", "ec2:DeleteTags"), arn));

        denied(kept, false, "ec2:CreateTags", () -> user.createTags(r -> r.resources(keptId).tags(tag("now"))));
        denied(kept, false, "ec2:DeleteTags", () -> user.deleteTags(r -> r.resources(keptId).tags(tag("now"))));
        user.createTags(r -> r.resources(openId).tags(tag("now")));
        assertEquals(List.of(tag("now")), described(NAME).tags());
        user.deleteTags(r -> r.resources(openId).tags(tag("now")));
        assertTrue(described(NAME).tags().isEmpty());
    }

    /** Gives the user {@code statements} in place of what it had. */
    private void may(String... statements) {
        account.setPolicy(key, policy(statements));
    }

    private void denied(String resource, boolean explicitDeny, String action, Executable call) {
        // EC2's own envelope, which the EC2 SDK decodes: UnauthorizedOperation, with its message and request id.
        String reason = explicitDeny ? " with an explicit deny in an identity-based policy"
                : " because no identity-based policy allows the " + action + " action";
        AwsServiceException refusal = assertAwsError("UnauthorizedOperation", 403, "You are not authorized to perform"
                + " this operation. User: arn:aws:iam::" + account.id() + ":user/" + key.userName()
                + " is not authorized to perform: " + action + " on resource: " + resource + reason, call);
        assertNotNull(refusal.requestId());
        assertFalse(refusal.requestId().isBlank());
    }

    private String arn(String region, String name) {
        return "arn:aws:ec2:" + region + ":" + account.id() + ":placement-group/" + name;
    }

    private static TagSpecification tags(String owner) {
        return TagSpecification.builder().resourceType("placement-group").tags(tag(owner)).build();
    }

    private static Tag tag(String owner) {
        return Tag.builder().key("audit-owner").value(owner).build();
    }

    private Ec2Client userWest() {
        return account.client(Ec2Client.builder(), Region.US_WEST_2,
                AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey()));
    }

    private PlacementGroup create(String owner) {
        return user.createPlacementGroup(r -> r.groupName(NAME).strategy("cluster").tagSpecifications(tags(owner)))
                .placementGroup();
    }

    private static PlacementGroup untagged(Ec2Client client, String name) {
        return client.createPlacementGroup(r -> r.groupName(name).strategy("cluster")).placementGroup();
    }

    private PlacementGroup described(String name) {
        List<PlacementGroup> groups = admin.describePlacementGroups(r -> r.groupNames(name)).placementGroups();
        assertEquals(1, groups.size());
        return groups.getFirst();
    }

    private static List<PlacementGroup> found(Ec2Client client, String name) {
        return client.describePlacementGroups(r -> r.filters(filter -> filter.name("group-name").values(name)))
                .placementGroups();
    }

    private static void assertAbsent(Ec2Client client, String name) {
        assertEquals(List.of(), found(client, name));
    }
}

package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AddPrefixListEntry;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;
import software.amazon.awssdk.services.ram.RamClient;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A member of an organization that reads a prefix list another member shares with it is checked on the ARN of the
 * owner's list, the account that owns it, as a resource policy of the owner would name it, and on the tags of the
 * owner's list, which the member does not see: a Deny on the owner's ARN refuses, one on the ARN of the same id in the
 * member's own account does not, and an Allow is the owner's ARN too.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class Ec2RamSharedPrefixListIamIntegrationTest {

    /** Its own management account, so no other class meets this organization. */
    private static final String OWNER = "939393939301";
    private static final String REGION = "us-east-1";
    private static final String ALLOWED = statement("Allow", "ec2:*", "Resource", "*", null);
    private static final String READ = "ec2:GetManagedPrefixListEntries";
    private static final String ANSWER_REFUSED = "UnauthorizedOperation";
    private static final String ANSWER_READ = "read";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private String member;
    private String list;

    /** An organization of its own with a tagged prefix list of the owner's shared with its member. */
    @BeforeEach
    void aPrefixListSharedWithAMember() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        organizations.request(OWNER, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}").post("/").then()
                .statusCode(200);
        cleanup.register(organizations::cleanup);
        member = organizations.createAccount(OWNER, "member@example.com", "member");
        Ec2Client ownerEc2 = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.US_EAST_1);
        RamClient ownerRam = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1);
        cleanup.register(() -> {
            ownerEc2.close();
            ownerRam.close();
        });
        ownerRam.enableSharingWithAwsOrganization();

        list = ownerEc2.createManagedPrefixList(request -> request.prefixListName("shared-" + UUID.randomUUID())
                .addressFamily("IPv4").maxEntries(5)
                .entries(AddPrefixListEntry.builder().cidr("10.0.0.0/8").description("corporate").build())
                .tagSpecifications(TagSpecification.builder().resourceType(ResourceType.PREFIX_LIST)
                        .tags(Tag.builder().key("env").value("prod").build()).build()))
                .prefixList().prefixListId();
        cleanup.register(() -> ownerEc2.deleteManagedPrefixList(request -> request.prefixListId(list)));
        String share = ownerRam.createResourceShare(request -> request.name("pl-" + UUID.randomUUID())
                .principals(member).resourceArns(arn(OWNER)).allowExternalPrincipals(false))
                .resourceShare().resourceShareArn();
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
    }

    @Test
    void aDenyOnTheOwnersListRefusesItsEntriesAndOneOnTheMembersOwnArnDoesNot() {
        assertEquals(ANSWER_REFUSED, read(user(ALLOWED, deny(READ, arn(OWNER)))));
        assertEquals(ANSWER_READ, read(user(ALLOWED, deny(READ, arn(member)))));
    }

    @Test
    void anAllowOnTheOwnersListIsWhatReadingItNeeds() {
        String others = statement("Allow", "ec2:*", "NotResource", "arn:aws:ec2:*:*:prefix-list/*", null);

        assertEquals(ANSWER_REFUSED, read(user(others)));
        assertEquals(ANSWER_REFUSED, read(user(others, allow(READ, arn(member)))));
        assertEquals(ANSWER_READ, read(user(others, allow(READ, arn(OWNER)))));
    }

    @Test
    void theTagsTheOwnerKeepsOnTheListAreWhatAPolicyOfTheMemberReads() {
        String lists = "arn:aws:ec2:*:*:prefix-list/*";
        assertEquals(ANSWER_REFUSED, read(user(ALLOWED, denyWhenEquals(READ, lists, "ec2:ResourceTag/env", "prod"))));
        assertEquals(ANSWER_READ, read(user(ALLOWED, denyWhenEquals(READ, lists, "ec2:ResourceTag/env", "test"))));
    }

    /** What reading the entries of the list as {@code user} comes to: its error code, or {@value #ANSWER_READ}. */
    private String read(Ec2Client user) {
        try {
            user.getManagedPrefixListEntries(request -> request.prefixListId(list));
            return ANSWER_READ;
        } catch (Ec2Exception refused) {
            return refused.awsErrorDetails().errorCode();
        }
    }

    /** A user of the member's account holding {@code statements}, and its client. */
    private Ec2Client user(String... statements) {
        String name = EnforcementFixtures.uniqueName("ram-user");
        EnforcementFixtures.UserCredentials key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                auth(member, "iam"), name);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(member, "iam"), name, "p",
                EnforcementFixtures.policyOf(String.join(",", statements)));
        Ec2Client client = AwsTestClients.create(Ec2Client.builder(), key.accessKeyId(), key.secretAccessKey(),
                Region.US_EAST_1);
        cleanup.register(client::close);
        return client;
    }

    /** The ARN of the list as {@code account} would own it. */
    private String arn(String account) {
        return AwsArnUtils.Arn.of("ec2", REGION, account, "prefix-list/" + list).toString();
    }

    private static String allow(String action, String resource) {
        return statement("Allow", action, "Resource", resource, null);
    }

    private static String deny(String action, String resource) {
        return statement("Deny", action, "Resource", resource, null);
    }

    private static String denyWhenEquals(String action, String resource, String key, String value) {
        return statement("Deny", action, "Resource", resource,
                "{\"StringEquals\":{\"" + key + "\":\"" + value + "\"}}");
    }

    private static String statement(String effect, String action, String element, String resource, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"" + element + "\":\"" + resource + "\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}";
    }
}

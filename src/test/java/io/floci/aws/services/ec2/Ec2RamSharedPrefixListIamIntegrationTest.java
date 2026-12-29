package io.floci.aws.services.ec2;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AddPrefixListEntry;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A member of an organization that reads a prefix list another member shares with it is checked on the ARN of the
 * owner's list, the account that owns it, as a resource policy of the owner would name it, and on the tags of the
 * owner's list, which the member does not see: a Deny on the owner's ARN refuses, one on the ARN of the same id in the
 * member's own account does not, and an Allow is the owner's ARN too.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class Ec2RamSharedPrefixListIamIntegrationTest extends RamSharedIamFixture {

    private static final String READ = "ec2:GetManagedPrefixListEntries";
    private static final String ANSWER_READ = "read";

    private String list;

    @BeforeEach
    void aTaggedPrefixListSharedWithTheMember() {
        list = ownerEc2.createManagedPrefixList(request -> request.prefixListName("shared-" + UUID.randomUUID())
                .addressFamily("IPv4").maxEntries(5)
                .entries(AddPrefixListEntry.builder().cidr("10.0.0.0/8").description("corporate").build())
                .tagSpecifications(TagSpecification.builder().resourceType(ResourceType.PREFIX_LIST)
                        .tags(Tag.builder().key("env").value("prod").build()).build()))
                .prefixList().prefixListId();
        cleanup.register(() -> ownerEc2.deleteManagedPrefixList(request -> request.prefixListId(list)));
        share(member, false, arn(OWNER));
    }

    @Test
    void aDenyOnTheOwnersListRefusesItsEntriesAndOneOnTheMembersOwnArnDoesNot() {
        assertEquals(REFUSED, read(user(ALLOWED, deny(READ, arn(OWNER)))));
        assertEquals(ANSWER_READ, read(user(ALLOWED, deny(READ, arn(member)))));
    }

    @Test
    void anAllowOnTheOwnersListIsWhatReadingItNeeds() {
        String others = statement("Allow", "ec2:*", "NotResource", "arn:aws:ec2:*:*:prefix-list/*", null);

        assertEquals(REFUSED, read(user(others)));
        assertEquals(REFUSED, read(user(others, allow(READ, arn(member)))));
        assertEquals(ANSWER_READ, read(user(others, allow(READ, arn(OWNER)))));
    }

    @Test
    void theTagsTheOwnerKeepsOnTheListAreWhatAPolicyOfTheMemberReads() {
        String lists = "arn:aws:ec2:*:*:prefix-list/*";
        assertEquals(REFUSED, read(user(ALLOWED, denyWhenEquals(READ, lists, "ec2:ResourceTag/env", "prod"))));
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

    /** The ARN of the list as {@code account} would own it. */
    private String arn(String account) {
        return arn(account, "prefix-list", list);
    }
}

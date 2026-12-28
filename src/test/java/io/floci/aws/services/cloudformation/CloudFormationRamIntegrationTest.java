package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.organizations.OrganizationsClient;
import software.amazon.awssdk.services.ram.RamClient;
import software.amazon.awssdk.services.ram.model.Principal;
import software.amazon.awssdk.services.ram.model.ResourceOwner;
import software.amazon.awssdk.services.ram.model.ResourceShare;
import software.amazon.awssdk.services.ram.model.ResourceShareAssociation;
import software.amazon.awssdk.services.ram.model.ResourceShareAssociationType;
import software.amazon.awssdk.services.ram.model.ResourceShareInvitation;
import software.amazon.awssdk.services.ram.model.ResourceShareInvitationStatus;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::RAM::ResourceShare} and the associations of a resource and of a principal with it. */
@QuarkusTest
class CloudFormationRamIntegrationTest {

    private static final String SUBNET = "arn:aws:ec2:us-east-1:000000000000:subnet/subnet-";
    private static final String ROLE = "arn:aws:iam::000000000000:role/";
    private static final String KEPT = """
            {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ram");

    private RamClient ram;

    @BeforeEach
    void connect() {
        ram = stack.client(RamClient.builder());
    }

    @AfterEach
    void disconnect() {
        ram.close();
    }

    @Test
    void aShareAndItsAssociationsFollowTheTemplate() {
        Stack created = stack.create(template("old", listed("111111111111", "one"), ROLE + "old", ""));
        String share = output(created, "Share");
        assertEquals(share, output(created, "Arn"));
        assertEquals(share + "|" + SUBNET + "own", output(created, "Resource"));
        assertEquals(share + "|" + ROLE + "old", output(created, "Principal"));
        assertEquals("ACTIVE", output(created, "Status"));
        assertShare(share, "old", true, Set.of("111111111111", ROLE + "old"), Set.of("one", "own"));

        stack.update(template("new", listed(ROLE + "two", "two"), ROLE + "new",
                CfnStackWaits.failingResourceAfter("Principal")), "UPDATE_ROLLBACK_COMPLETE");
        assertShare(share, "old", true, Set.of("111111111111", ROLE + "old"), Set.of("one", "own"));

        Stack updated = stack.update(template("new", listed(ROLE + "two", "two"), ROLE + "new", ""),
                "UPDATE_COMPLETE");
        assertEquals(share + "|" + ROLE + "new", output(updated, "Principal"));
        assertShare(share, "new", false, Set.of(ROLE + "two", ROLE + "new"), Set.of("two", "own"));

        stack.update(template("new", "", ROLE + "new", ""), "UPDATE_COMPLETE");
        assertShare(share, "new", false, Set.of(ROLE + "new"), Set.of("own"));

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertEquals("DELETED", held(share).statusAsString());
    }

    @Test
    void aRolledBackUpdateLeavesNoInvitationOfTheAccountItAddedAndInvitesTheOneItTookOffAnew() {
        String account = "481516234202";
        String another = "481516234203";
        try (RamClient first = AwsTestClients.create(RamClient.builder(), account, Region.US_EAST_1);
                RamClient second = AwsTestClients.create(RamClient.builder(), another, Region.US_EAST_1)) {
            String share = output(stack.create(template("old", listed(account, "one"), ROLE + "old", "")), "Share");
            String accepted = invitations(first, share).getFirst().resourceShareInvitationArn();
            first.acceptResourceShareInvitation(r -> r.resourceShareInvitationArn(accepted));

            stack.update(template("old", listed(another, "one"), ROLE + "old",
                    CfnStackWaits.failingResourceAfter("Principal")), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(Set.of(account, ROLE + "old"), associated(share, ResourceShareAssociationType.PRINCIPAL));
            assertEquals(List.of(), invitations(second, share));
            List<ResourceShareInvitation> again = invitations(first, share);
            assertEquals(List.of(ResourceShareInvitationStatus.PENDING),
                    again.stream().map(ResourceShareInvitation::status).toList());
            assertNotEquals(accepted, again.getFirst().resourceShareInvitationArn());
        }
    }

    private static List<ResourceShareInvitation> invitations(RamClient receiver, String share) {
        return receiver.getResourceShareInvitations(r -> r.resourceShareArns(share)).resourceShareInvitations();
    }

    @Test
    void whatTheShareHasAlreadyIsNotTakenOver() {
        String share = ram.createResourceShare(r -> r.name(stack.name()).principals("111111111111"))
                .resourceShare().resourceShareArn();
        stack.create(KEPT);
        stack.update("""
                {"Resources": {"Principal": {"Type": "AWS::RAM::PrincipalAssociation", "Properties": {
                   "ResourceShareArn": "%s", "Principal": "111111111111"}}}}""".formatted(share),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("already exists"));
        assertEquals(Set.of("111111111111"), associated(share, ResourceShareAssociationType.PRINCIPAL));
        ram.deleteResourceShare(r -> r.resourceShareArn(share));
    }

    // Catches: a share or an association that takes a principal outside the organization though the share allows none,
    // and a stack stuck, or left with the setting it failed to change to, by an account that left the organization.
    @Test
    void aShareTakesNoPrincipalOutsideTheOrganizationAndOneWithAnAccountThatLeftItIsPutBack() {
        String owner = "481516234201";
        try (OrganizationsClient organizations =
                        AwsTestClients.create(OrganizationsClient.builder(), owner, Region.US_EAST_1);
                CloudFormationClient stacks =
                        AwsTestClients.create(CloudFormationClient.builder(), owner, Region.US_EAST_1);
                RamClient shares = AwsTestClients.create(RamClient.builder(), owner, Region.US_EAST_1)) {
            organizations.createOrganization(r -> r.featureSet("ALL"));
            String member = organizations.createAccount(r -> r.accountName("member").email("member@example.com"))
                    .createAccountStatus().accountId();
            String template = """
                    {"Resources": {"Share": {"Type": "AWS::RAM::ResourceShare", "Properties": {"Name": "%s",
                      "AllowExternalPrincipals": false, "Principals": ["%s"]}}}}""".formatted(stack.name(), member);
            CfnStackWaits.createStack(stacks, stack.name(), template, "CREATE_COMPLETE");

            for (String outside : List.of(template.replace("[\"" + member, "[\"222222222222\", \"" + member),
                    template.replace("}}}}", """
                            }}, "Principal": {"Type": "AWS::RAM::PrincipalAssociation", "Properties": {
                              "ResourceShareArn": {"Ref": "Share"}, "Principal": "222222222222"}}}}"""))) {
                CfnStackWaits.updateStack(stacks, stack.name(), outside, "UPDATE_ROLLBACK_COMPLETE");
                assertThat(CfnStackWaits.failedResourceReason(stack.name(), auth(owner, "cloudformation")),
                        containsString("Principal 222222222222 is not in your AWS organization"));
                assertOrganizationShare(shares, member);
            }
            organizations.removeAccountFromOrganization(r -> r.accountId(member));

            String fails = CfnStackWaits.failingResourceAfter("Share");
            for (String changed : List.of(template.replace("false", "true"),
                    template.replace("false, \"Principals\": [\"" + member + "\"]", "true"))) {
                CfnStackWaits.updateStack(stacks, stack.name(), changed.replace("}}}}", "}}" + fails + "}}"),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertOrganizationShare(shares, member);
            }
            CfnStackWaits.updateStack(stacks, stack.name(), template.replace("\"Name\": \"", "\"Name\": \"new-"),
                    "UPDATE_COMPLETE");
            CfnStackWaits.deleteStack(stacks, stack.name());
        }
    }

    private void assertOrganizationShare(RamClient shares, String principal) {
        ResourceShare share = shares.getResourceShares(r -> r.resourceOwner(ResourceOwner.SELF).name(stack.name()))
                .resourceShares().getFirst();
        assertFalse(share.allowExternalPrincipals());
        assertEquals(List.of(principal), shares.listPrincipals(r -> r.resourceOwner(ResourceOwner.SELF)
                .resourceShareArns(share.resourceShareArn())).principals().stream().map(Principal::id).toList());
    }

    /** Floci has no permissions of an account, so a share that needs one would allow more than its template says. */
    @Test
    void aPermissionOfAnAccountFails() {
        stack.create(KEPT);
        stack.update("""
                {"Resources": {"Share": {"Type": "AWS::RAM::ResourceShare", "Properties": {
                   "Name": "%s", "PermissionArns": ["arn:aws:ram:us-east-1:000000000000:permission/read"]}}}}"""
                .formatted(stack.name()), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("permission/read does not exist"));
        assertTrue(ram.getResourceShares(r -> r.resourceOwner(ResourceOwner.SELF).name(stack.name()))
                .resourceShares().isEmpty());
    }

    private void assertShare(String arn, String stage, boolean external, Set<String> principals,
                             Set<String> subnets) {
        ResourceShare share = held(arn);
        assertEquals(stack.name() + "-" + stage, share.name());
        assertEquals(external, share.allowExternalPrincipals());
        assertTrue(share.tags().stream().anyMatch(tag -> "stage".equals(tag.key()) && stage.equals(tag.value())));
        assertEquals(principals, associated(arn, ResourceShareAssociationType.PRINCIPAL));
        assertEquals(subnets.stream().map(SUBNET::concat).collect(Collectors.toSet()),
                associated(arn, ResourceShareAssociationType.RESOURCE));
    }

    private ResourceShare held(String arn) {
        return ram.getResourceShares(r -> r.resourceOwner(ResourceOwner.SELF).resourceShareArns(arn))
                .resourceShares().getFirst();
    }

    private Set<String> associated(String arn, ResourceShareAssociationType type) {
        return ram.getResourceShareAssociations(r -> r.associationType(type).resourceShareArns(arn))
                .resourceShareAssociations().stream().map(ResourceShareAssociation::associatedEntity)
                .collect(Collectors.toSet());
    }

    private static String listed(String principal, String subnet) {
        return """
                "Principals": ["%s"], "ResourceArns": ["%s"],""".formatted(principal, SUBNET + subnet);
    }

    private String template(String stage, String listed, String principal, String more) {
        String external = "old".equals(stage) ? "" : "\"AllowExternalPrincipals\": false,";
        return """
                {"Resources": {
                  "Share": {"Type": "AWS::RAM::ResourceShare", "Properties": {"Name": "%1$s-%2$s", %3$s %4$s
                    "PermissionArns": ["arn:aws:ram::aws:permission/AWSRAMDefaultPermissionSubnet"],
                    "Tags": [{"Key": "stage", "Value": "%2$s"}]}},
                  "Resource": {"Type": "AWS::RAM::ResourceAssociation", "Properties": {
                    "ResourceShareArn": {"Ref": "Share"}, "ResourceArn": "%5$sown"}},
                  "Principal": {"Type": "AWS::RAM::PrincipalAssociation", "DependsOn": "Resource", "Properties": {
                    "ResourceShareArn": {"Fn::GetAtt": ["Share", "Arn"]}, "Principal": "%6$s"}}%7$s},
                 "Outputs": {
                   "Share": {"Value": {"Ref": "Share"}}, "Arn": {"Value": {"Fn::GetAtt": ["Share", "Arn"]}},
                   "Resource": {"Value": {"Ref": "Resource"}}, "Principal": {"Value": {"Ref": "Principal"}},
                   "Status": {"Value": {"Fn::GetAtt": ["Share", "Status"]}}}}
                """.formatted(stack.name(), stage, external, listed, SUBNET, principal, more);
    }
}

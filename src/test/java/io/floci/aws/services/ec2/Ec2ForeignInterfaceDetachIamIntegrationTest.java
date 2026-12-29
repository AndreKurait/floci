package io.floci.aws.services.ec2;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InterfacePermissionType;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.TagDescription;

import java.time.Duration;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DetachNetworkInterface of another account's interface, attached under an {@code INSTANCE-ATTACH} permission to an
 * instance of the caller's, is checked on that instance and interface as the caller's own attachment is: a Deny on
 * the instance's ARN refuses it, where the request was once checked on {@code instance/*} and
 * {@code network-interface/*} and the Deny never matched. A request to tag such an
 * interface is decided on the tags the caller's own account gave it.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2ForeignInterfaceDetachIamIntegrationTest extends Ec2IamFixture {

    private static final String DETACH = "ec2:DetachNetworkInterface";
    private static final String TAGGING = each("ec2:CreateTags", "ec2:DeleteTags");

    @RegisterExtension
    final TestAccount interfaceAccount = new TestAccount();

    private final Ec2Client owner = interfaceAccount.client(Ec2Client.builder());
    private String instanceId;
    private String interfaceId;
    private String interfaceArn;
    private String attachmentId;

    /**
     * An instance of the account with an interface of the other's attached at device index 1, under the permission the
     * interface's owner granted.
     */
    @BeforeEach
    void attach() {
        instanceId = instance(launch -> { });
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals("running", described().state().nameAsString()));
        String zone = described().placement().availabilityZone();
        String vpc = owner.describeVpcs(r -> r.filters(filter -> filter.name("is-default").values("true"))).vpcs()
                .getFirst().vpcId();
        String subnet = owner.describeSubnets(r -> r.filters(filter -> filter.name("vpc-id").values(vpc),
                filter -> filter.name("availability-zone").values(zone))).subnets().getFirst().subnetId();
        interfaceId = owner.createNetworkInterface(r -> r.subnetId(subnet)).networkInterface().networkInterfaceId();
        interfaceArn = arn("network-interface/" + interfaceId);
        owner.createNetworkInterfacePermission(r -> r.networkInterfaceId(interfaceId).awsAccountId(account.id())
                .permission(InterfacePermissionType.INSTANCE_ATTACH));
        attachmentId = admin.attachNetworkInterface(r -> r.networkInterfaceId(interfaceId).instanceId(instanceId)
                .deviceIndex(1)).attachmentId();
    }

    @Test
    void aDenyOnTheGranteesOwnInstanceRefusesTheDetachOfAForeignInterface() {
        Ec2Client caller = user(allow(DETACH), deny(DETACH, arn("instance/" + instanceId)));
        refused(() -> caller.detachNetworkInterface(r -> r.attachmentId(attachmentId)));
        assertAttached();
    }

    @Test
    void theGranteeAllowedOnEveryResourceDetachesAForeignInterface() {
        assertTrue(user(allow(DETACH)).detachNetworkInterface(r -> r.attachmentId(attachmentId)).sdkHttpResponse()
                .isSuccessful());
        NetworkInterface detached = ownersInterface();
        assertNull(detached.attachment());
        assertEquals("available", detached.statusAsString());
        assertTrue(described().networkInterfaces().stream()
                .noneMatch(eni -> interfaceId.equals(eni.networkInterfaceId())));
    }

    /**
     * Until INSTANCE-ATTACH is modelled as the resource-side grant, an interface owner cannot detach its interface from
     * another account's instance under IAM enforcement: the request is checked on that instance's ARN, in an account
     * that grants the owner nothing. This fails closed, and the test records it so that a change to it is deliberate.
     */
    @Test
    void theInterfaceOwnerCannotYetDetachItsInterfaceFromAnotherAccountsInstance() {
        Ec2Client user = interfaceAccount.userClient(Ec2Client.builder(), policy(allow("*")));
        refused(() -> user.detachNetworkInterface(r -> r.attachmentId(attachmentId)));
        assertAttached();
    }

    /**
     * "For tag-based access control to shared resources, each AWS account must assign its own set of tags to control
     * access to the resource" (Tag your Amazon EC2 resources, EC2 User Guide).
     */
    @Test
    void anAllowByTagOfAForeignInterfaceReadsTheGranteesOwnTags() {
        tag(owner, "team", "network");
        Ec2Client caller = user(allow(TAGGING, interfaceArn, "StringEquals", "aws:ResourceTag/team", "network"));
        refused(() -> tag(caller, "stage", "test"));
        refused(() -> untag(caller, "team"));

        tag(admin, "team", "network");
        tag(caller, "stage", "test");
        untag(caller, "stage");
        assertEquals(List.of("team"), tagKeys(admin));
        assertEquals(List.of("team"), tagKeys(owner));
    }

    @Test
    void aDenyByTagOfAForeignInterfaceReadsTheGranteesOwnTags() {
        tag(owner, "locked", "true");
        Ec2Client caller = user(allow(TAGGING, interfaceArn),
                deny(TAGGING, interfaceArn, "StringEquals", "aws:ResourceTag/locked", "true"));
        tag(caller, "stage", "test");
        assertEquals(List.of("stage"), tagKeys(admin));
        assertEquals(List.of("locked"), tagKeys(owner));

        tag(admin, "locked", "true");
        refused(() -> tag(caller, "stage", "changed"));
        refused(() -> untag(caller, "stage"));
        refused(() -> untag(caller, "locked"));
        assertEquals(List.of("locked", "stage"), tagKeys(admin));
    }

    @Test
    void aGranteeAllowedOnAnotherInterfaceOnlyCannotTagAForeignOne() {
        tag(admin, "team", "network");
        Ec2Client caller = user(allow(TAGGING, arn("network-interface/eni-0123456789abcdef0")));
        refused(() -> tag(caller, "stage", "test"));
        refused(() -> untag(caller, "team"));
        assertEquals(List.of("team"), tagKeys(admin));
    }

    private String arn(String resource) {
        return "arn:aws:ec2:us-east-1:" + account.id() + ":" + resource;
    }

    private void untag(Ec2Client client, String key) {
        client.deleteTags(r -> r.resources(interfaceId).tags(tag -> tag.key(key)));
    }

    private void tag(Ec2Client client, String key, String value) {
        client.createTags(r -> r.resources(interfaceId).tags(tag -> tag.key(key).value(value)));
    }

    private List<String> tagKeys(Ec2Client client) {
        return client.describeTags(r -> r.filters(filter -> filter.name("resource-id").values(interfaceId))).tags()
                .stream().map(TagDescription::key).sorted().toList();
    }

    private NetworkInterface ownersInterface() {
        return owner.describeNetworkInterfaces(r -> r.networkInterfaceIds(interfaceId)).networkInterfaces().getFirst();
    }

    private void assertAttached() {
        assertEquals(attachmentId, ownersInterface().attachment().attachmentId());
        assertTrue(described().networkInterfaces().stream()
                .anyMatch(eni -> interfaceId.equals(eni.networkInterfaceId())));
    }

    private Instance described() {
        return admin.describeInstances(r -> r.instanceIds(instanceId)).reservations().getFirst().instances().getFirst();
    }
}

package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.InterfacePermissionType;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagDescription;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
class Ec2ForeignInterfaceDetachIamIntegrationTest {

    private static final String INSTANCE_OWNER = "000000000000";
    private static final String INTERFACE_OWNER = "000000004811";
    private static final String ALLOW_EVERYTHING =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}]}";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @Test
    void aDenyOnTheGranteesOwnInstanceRefusesTheDetachOfAForeignInterface() throws Exception {
        try (Ec2Client admin = admin(); Ec2Client owner = interfaceOwner(); Attachment fixture = attach(admin, owner)) {
            String instanceArn = AwsArnUtils.Arn.of("ec2", "us-east-1", INSTANCE_OWNER,
                    "instance/" + fixture.instanceId()).toString();
            String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[" + statement("Allow", "*") + ","
                    + statement("Deny", instanceArn) + "]}";
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "detach-foreign-deny-", "detach", policy);
                    Ec2Client caller = caller(user)) {
                Ec2Exception error = assertThrows(Ec2Exception.class,
                        () -> caller.detachNetworkInterface(r -> r.attachmentId(fixture.attachmentId())));
                assertEquals(403, error.statusCode());
                assertEquals("UnauthorizedOperation", error.awsErrorDetails().errorCode());
                fixture.assertAttached();
            }
        }
    }

    @Test
    void theGranteeAllowedOnEveryResourceDetachesAForeignInterface() throws Exception {
        try (Ec2Client admin = admin(); Ec2Client owner = interfaceOwner(); Attachment fixture = attach(admin, owner)) {
            String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[" + statement("Allow", "*") + "]}";
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "detach-foreign-", "detach", policy);
                    Ec2Client caller = caller(user)) {
                assertTrue(caller.detachNetworkInterface(r -> r.attachmentId(fixture.attachmentId()))
                        .sdkHttpResponse().isSuccessful());
                NetworkInterface detached = fixture.ownersInterface();
                assertNull(detached.attachment());
                assertEquals("available", detached.statusAsString());
                assertTrue(instance(admin, fixture.instanceId()).networkInterfaces().stream()
                        .noneMatch(eni -> fixture.interfaceId().equals(eni.networkInterfaceId())));
            }
        }
    }

    /**
     * Until INSTANCE-ATTACH is modelled as the resource-side grant, an interface owner cannot detach its interface from
     * another account's instance under IAM enforcement: the request is checked on that instance's ARN, in an account
     * that grants the owner nothing. This fails closed, and the test records it so that a change to it is deliberate.
     */
    @Test
    void theInterfaceOwnerCannotYetDetachItsInterfaceFromAnotherAccountsInstance() throws Exception {
        try (Ec2Client admin = admin(); Ec2Client owner = interfaceOwner(); Attachment fixture = attach(admin, owner)) {
            Ec2Exception error = assertThrows(Ec2Exception.class,
                    () -> owner.detachNetworkInterface(r -> r.attachmentId(fixture.attachmentId())));
            assertEquals(403, error.statusCode());
            assertEquals("UnauthorizedOperation", error.awsErrorDetails().errorCode());
            fixture.assertAttached();
        }
    }

    /**
     * "For tag-based access control to shared resources, each AWS account must assign its own set of tags to control
     * access to the resource" (Tag your Amazon EC2 resources, EC2 User Guide).
     */
    @Test
    void anAllowByTagOfAForeignInterfaceReadsTheGranteesOwnTags() throws Exception {
        try (Ec2Client admin = admin(); Ec2Client owner = interfaceOwner(); Attachment fixture = attach(admin, owner)) {
            String policy = policy(tagStatement("Allow", fixture.interfaceId(), "team", "network"));
            tag(owner, fixture, "team", "network");
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "tag-foreign-allow-", "tag", policy);
                    Ec2Client caller = caller(user)) {
                assertRefused(() -> tag(caller, fixture, "stage", "test"));
                assertRefused(() -> untag(caller, fixture, "team"));

                tag(admin, fixture, "team", "network");
                tag(caller, fixture, "stage", "test");
                untag(caller, fixture, "stage");
            }
            assertEquals(List.of("team"), tagKeys(admin, fixture));
            assertEquals(List.of("team"), tagKeys(owner, fixture));
        }
    }

    @Test
    void aDenyByTagOfAForeignInterfaceReadsTheGranteesOwnTags() throws Exception {
        try (Ec2Client admin = admin(); Ec2Client owner = interfaceOwner(); Attachment fixture = attach(admin, owner)) {
            String policy = policy(tagStatement("Allow", fixture.interfaceId(), null, null) + ","
                    + tagStatement("Deny", fixture.interfaceId(), "locked", "true"));
            tag(owner, fixture, "locked", "true");
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "tag-foreign-deny-", "tag", policy);
                    Ec2Client caller = caller(user)) {
                tag(caller, fixture, "stage", "test");
                assertEquals(List.of("stage"), tagKeys(admin, fixture));
                assertEquals(List.of("locked"), tagKeys(owner, fixture));

                tag(admin, fixture, "locked", "true");
                assertRefused(() -> tag(caller, fixture, "stage", "changed"));
                assertRefused(() -> untag(caller, fixture, "stage"));
                assertRefused(() -> untag(caller, fixture, "locked"));
            }
            assertEquals(List.of("locked", "stage"), tagKeys(admin, fixture));
        }
    }

    @Test
    void aGranteeAllowedOnAnotherInterfaceOnlyCannotTagAForeignOne() throws Exception {
        try (Ec2Client admin = admin(); Ec2Client owner = interfaceOwner(); Attachment fixture = attach(admin, owner)) {
            String policy = policy(tagStatement("Allow", "eni-0123456789abcdef0", null, null));
            tag(admin, fixture, "team", "network");
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "tag-foreign-other-", "tag", policy);
                    Ec2Client caller = caller(user)) {
                assertRefused(() -> tag(caller, fixture, "stage", "test"));
                assertRefused(() -> untag(caller, fixture, "team"));
            }
            assertEquals(List.of("team"), tagKeys(admin, fixture));
        }
    }

    private static void assertRefused(Executable request) {
        Ec2Exception error = assertThrows(Ec2Exception.class, request);
        assertEquals(403, error.statusCode());
        assertEquals("UnauthorizedOperation", error.awsErrorDetails().errorCode());
    }

    private static String policy(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    /** On the interface's ARN in the grantee's account; with {@code tagKey} only where the interface has that tag. */
    private static String tagStatement(String effect, String interfaceId, String tagKey, String tagValue) {
        String interfaceArn = AwsArnUtils.Arn.of("ec2", "us-east-1", INSTANCE_OWNER,
                "network-interface/" + interfaceId).toString();
        String condition = tagKey == null ? "" : ",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/" + tagKey
                + "\":\"" + tagValue + "\"}}";
        return "{\"Effect\":\"" + effect + "\",\"Action\":[\"ec2:CreateTags\",\"ec2:DeleteTags\"],\"Resource\":\""
                + interfaceArn + "\"" + condition + "}";
    }

    private static void untag(Ec2Client client, Attachment fixture, String key) {
        client.deleteTags(r -> r.resources(fixture.interfaceId()).tags(Tag.builder().key(key).build()));
    }

    private static void tag(Ec2Client client, Attachment fixture, String key, String value) {
        client.createTags(r -> r.resources(fixture.interfaceId()).tags(Tag.builder().key(key).value(value).build()));
    }

    private static List<String> tagKeys(Ec2Client client, Attachment fixture) {
        return client.describeTags(r -> r.filters(Filter.builder().name("resource-id").values(fixture.interfaceId())
                .build())).tags().stream().map(TagDescription::key).sorted().toList();
    }

    /**
     * An instance of {@link #INSTANCE_OWNER} with an interface of {@link #INTERFACE_OWNER}'s attached at device index
     * 1, under the permission the interface's owner granted.
     */
    private Attachment attach(Ec2Client admin, Ec2Client owner) {
        String instanceId = admin.runInstances(r -> r.imageId("ami-1234567890abcdef0")
                .instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1)).instances().getFirst().instanceId();
        Attachment fixture = new Attachment(admin, owner, instanceId, null, null);
        try {
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertEquals("running", instance(admin, instanceId).state().nameAsString()));
            String zone = instance(admin, instanceId).placement().availabilityZone();
            String vpc = owner.describeVpcs(r -> r.filters(Filter.builder().name("is-default").values("true").build()))
                    .vpcs().getFirst().vpcId();
            String subnet = owner.describeSubnets(r -> r.filters(Filter.builder().name("vpc-id").values(vpc).build(),
                    Filter.builder().name("availability-zone").values(zone).build())).subnets().getFirst().subnetId();
            String interfaceId = owner.createNetworkInterface(r -> r.subnetId(subnet)).networkInterface()
                    .networkInterfaceId();
            fixture = new Attachment(admin, owner, instanceId, interfaceId, null);
            owner.createNetworkInterfacePermission(r -> r.networkInterfaceId(interfaceId)
                    .awsAccountId(INSTANCE_OWNER).permission(InterfacePermissionType.INSTANCE_ATTACH));
            String attachmentId = admin.attachNetworkInterface(r -> r.networkInterfaceId(interfaceId)
                    .instanceId(instanceId).deviceIndex(1)).attachmentId();
            return new Attachment(admin, owner, instanceId, interfaceId, attachmentId);
        } catch (RuntimeException | AssertionError failure) {
            try {
                fixture.close();
            } catch (RuntimeException | AssertionError cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private record Attachment(Ec2Client admin, Ec2Client owner, String instanceId, String interfaceId,
                              String attachmentId) implements AutoCloseable {
        NetworkInterface ownersInterface() {
            return owner.describeNetworkInterfaces(r -> r.networkInterfaceIds(interfaceId)).networkInterfaces().getFirst();
        }

        void assertAttached() {
            assertEquals(attachmentId, ownersInterface().attachment().attachmentId());
            assertTrue(instance(admin, instanceId).networkInterfaces().stream()
                    .anyMatch(eni -> interfaceId.equals(eni.networkInterfaceId())));
        }

        @Override
        public void close() {
            if (attachmentId != null && ownersInterface().attachment() != null) {
                admin.detachNetworkInterface(r -> r.attachmentId(attachmentId));
            }
            admin.terminateInstances(r -> r.instanceIds(instanceId));
            if (interfaceId != null) {
                owner.deleteNetworkInterface(r -> r.networkInterfaceId(interfaceId));
            }
        }
    }

    private Ec2Client admin() {
        return AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
    }

    /** A client of the interface's owner, through an IAM user of that account allowed everything. */
    private Ec2Client interfaceOwner() {
        AccessKey key = SignedIamUsers.createUser(iam, cleanup, INTERFACE_OWNER,
                "eni-owner-" + UUID.randomUUID().toString().substring(0, 8), "everything", ALLOW_EVERYTHING);
        return AwsTestClients.create(Ec2Client.builder(), key.getAccessKeyId(), key.getSecretAccessKey(),
                Region.US_EAST_1, endpoint);
    }

    private Ec2Client caller(SignedIamUsers.User user) {
        return AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(), user.secretAccessKey(),
                Region.US_EAST_1, endpoint);
    }

    private static Instance instance(Ec2Client client, String id) {
        return client.describeInstances(r -> r.instanceIds(id)).reservations().getFirst().instances().getFirst();
    }

    private static String statement(String effect, String resource) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"ec2:DetachNetworkInterface\",\"Resource\":\""
                + resource + "\"}";
    }
}

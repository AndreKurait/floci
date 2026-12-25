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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CapacityReservationInstancePlatform;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.IpamPool;
import software.amazon.awssdk.services.ram.RamClient;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A request on a resource another account shares through AWS RAM is checked on the resource's own ARN, which names the
 * account that owns it, not on one of that ID in the caller's account, where nothing is held under it.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2SharedResourceIamIntegrationTest {

    private static final String OWNER = "555566668181";
    private static final String CONSUMER = "555566668182";
    private static final String ALLOWED = statement("Allow", "Resource", "*");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    /** A type that can be shared, with a request of the consumer's that uses one. */
    private enum Shared {
        IPAM_POOL(Ec2ResourceType.IPAM_POOL) {
            @Override
            String create(Ec2Client owner) {
                String scope = owner.createIpam(request -> request.operatingRegions(region -> region
                        .regionName("us-east-1"))).ipam().privateDefaultScopeId();
                IpamPool pool = owner.createIpamPool(request -> request.ipamScopeId(scope).locale("us-east-1")
                        .addressFamily("ipv4")).ipamPool();
                owner.provisionIpamPoolCidr(request -> request.ipamPoolId(pool.ipamPoolId()).cidr("10.90.0.0/16"));
                return pool.ipamPoolId();
            }

            @Override
            void use(Ec2Client consumer, String id) {
                consumer.allocateIpamPoolCidr(request -> request.ipamPoolId(id).netmaskLength(24));
            }
        },
        IPAM_POOL_OF_ELASTIC_IPS(Ec2ResourceType.IPAM_POOL) {
            @Override
            String create(Ec2Client owner) {
                String scope = owner.createIpam(request -> request.operatingRegions(region -> region
                        .regionName("us-east-1"))).ipam().publicDefaultScopeId();
                IpamPool pool = owner.createIpamPool(request -> request.ipamScopeId(scope).locale("us-east-1")
                        .addressFamily("ipv4").awsService("ec2")).ipamPool();
                owner.provisionIpamPoolCidr(request -> request.ipamPoolId(pool.ipamPoolId()).cidr("130.137.247.0/24"));
                return pool.ipamPoolId();
            }

            @Override
            void use(Ec2Client consumer, String id) {
                consumer.allocateAddress(request -> request.ipamPoolId(id));
            }
        },
        TRANSIT_GATEWAY(Ec2ResourceType.TRANSIT_GATEWAY) {
            @Override
            String create(Ec2Client owner) {
                return owner.createTransitGateway(request -> request.description("shared")).transitGateway()
                        .transitGatewayId();
            }

            @Override
            void use(Ec2Client consumer, String id) {
                String vpc = consumer.createVpc(request -> request.cidrBlock("10.91.0.0/16")).vpc().vpcId();
                String subnet = consumer.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.91.1.0/24")).subnet()
                        .subnetId();
                consumer.createTransitGatewayVpcAttachment(request -> request.transitGatewayId(id).vpcId(vpc)
                        .subnetIds(subnet));
            }
        },
        CAPACITY_RESERVATION(Ec2ResourceType.CAPACITY_RESERVATION) {
            @Override
            String create(Ec2Client owner) {
                return owner.createCapacityReservation(request -> request.instanceType("t3.micro").instanceCount(1)
                        .instancePlatform(CapacityReservationInstancePlatform.LINUX_UNIX)
                        .availabilityZone("us-east-1a")).capacityReservation().capacityReservationId();
            }

            /** A dry run, as only the permission counts here: one that is given answers DryRunOperation. */
            @Override
            void use(Ec2Client consumer, String id) {
                Ec2Exception answer = assertThrows(Ec2Exception.class, () -> consumer.runInstances(request -> request
                        .imageId("ami-1234567890abcdef0").instanceType("t3.micro").minCount(1).maxCount(1).dryRun(true)
                        .capacityReservationSpecification(wanted -> wanted.capacityReservationTarget(target -> target
                                .capacityReservationId(id)))));
                if (!"DryRunOperation".equals(answer.awsErrorDetails().errorCode())) {
                    throw answer;
                }
            }
        };

        final Ec2ResourceType type;

        Shared(Ec2ResourceType type) {
            this.type = type;
        }

        abstract String create(Ec2Client owner);

        abstract void use(Ec2Client consumer, String id);

        String arn(String account, String id) {
            // The ARN of an IPAM pool names no Region.
            return type == Ec2ResourceType.IPAM_POOL
                    ? AwsArnUtils.Arn.global("aws", "ec2", account, type.prefix() + id).toString()
                    : AwsArnUtils.Arn.of("ec2", "us-east-1", account, type.prefix() + id).toString();
        }

        /** Everything but the resources of this type. */
        String othersAllowed() {
            return statement("Allow", "NotResource", "arn:aws:ec2:*:*:" + type.prefix() + "*");
        }
    }

    @ParameterizedTest
    @EnumSource(Shared.class)
    void aDenyOnTheOwnersArnRefusesTheRequest(Shared shared) {
        String id = sharedWithTheConsumer(shared);
        assertRefused(shared, id, ALLOWED, statement("Deny", "Resource", shared.arn(OWNER, id)));
    }

    @ParameterizedTest
    @EnumSource(Shared.class)
    void anAllowOnTheOwnersArnIsWhatTheRequestNeeds(Shared shared) {
        String id = sharedWithTheConsumer(shared);
        assertRefused(shared, id, shared.othersAllowed());
        assertRefused(shared, id, shared.othersAllowed(), statement("Allow", "Resource", shared.arn(CONSUMER, id)));
        assertDoesNotThrow(() -> shared.use(consumer(shared.othersAllowed(),
                statement("Allow", "Resource", shared.arn(OWNER, id))), id));
    }

    @ParameterizedTest
    @EnumSource(Shared.class)
    void theResourcesAccountIsTheOwners(Shared shared) {
        String id = sharedWithTheConsumer(shared);
        assertRefused(shared, id, ALLOWED, """
                {"Effect": "Deny", "Action": "ec2:*", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:ResourceAccount": "%s"}}}""".formatted(OWNER));
    }

    @Test
    void theKeysOfASharedGatewayAreItsOwn() {
        String id = sharedWithTheConsumer(Shared.TRANSIT_GATEWAY);
        assertRefused(Shared.TRANSIT_GATEWAY, id, ALLOWED, """
                {"Effect": "Deny", "Action": "ec2:*", "Resource": "arn:aws:ec2:*:*:transit-gateway/*",
                 "Condition": {"StringEquals": {"ec2:transitGatewayId": "%s"}}}""".formatted(id));
    }

    /** RAM takes any ARN, so the owner of a share can name an ID of the consumer's under its own account. */
    @Test
    void aForgedShareLeavesTheCallersOwnResourceItsArn() {
        Ec2Client admin = ec2(administrator(CONSUMER));
        String own = Shared.TRANSIT_GATEWAY.create(admin);
        share(Shared.TRANSIT_GATEWAY.arn(OWNER, own));
        assertRefused(Shared.TRANSIT_GATEWAY, own, ALLOWED,
                statement("Deny", "Resource", Shared.TRANSIT_GATEWAY.arn(CONSUMER, own)));
    }

    /** Without a share the ID is checked in the caller's account, and EC2 then answers that there is no such one. */
    @Test
    void aGatewayThatIsNotSharedIsNotFound() {
        String id = Shared.TRANSIT_GATEWAY.create(ec2(administrator(OWNER)));
        Ec2Exception unknown = assertThrows(Ec2Exception.class,
                () -> Shared.TRANSIT_GATEWAY.use(consumer(ALLOWED), id));
        assertEquals("InvalidTransitGatewayID.NotFound", unknown.awsErrorDetails().errorCode());
    }

    private String sharedWithTheConsumer(Shared shared) {
        String id = shared.create(ec2(administrator(OWNER)));
        share(shared.arn(OWNER, id));
        return id;
    }

    /** The owner shares {@code arn}, and the consumer accepts. */
    private void share(String arn) {
        try (RamClient owner = ram(administrator(OWNER)); RamClient consumer = ram(administrator(CONSUMER))) {
            String share = owner.createResourceShare(request -> request.name("shared-" + UUID.randomUUID())
                    .principals(CONSUMER).resourceArns(arn).allowExternalPrincipals(true)).resourceShare()
                    .resourceShareArn();
            String invitation = consumer.getResourceShareInvitations(request -> request.resourceShareArns(share))
                    .resourceShareInvitations().getFirst().resourceShareInvitationArn();
            consumer.acceptResourceShareInvitation(request -> request.resourceShareInvitationArn(invitation));
        }
    }

    private void assertRefused(Shared shared, String id, String... statements) {
        Ec2Exception refused = assertThrows(Ec2Exception.class, () -> shared.use(consumer(statements), id));
        assertEquals("UnauthorizedOperation", refused.awsErrorDetails().errorCode());
    }

    private Ec2Client consumer(String... statements) {
        return ec2(user(CONSUMER, statements));
    }

    private AccessKey administrator(String account) {
        return user(account, "{\"Effect\": \"Allow\", \"Action\": \"*\", \"Resource\": \"*\"}");
    }

    private AccessKey user(String account, String... statements) {
        return SignedIamUsers.createUser(iam, cleanup, account, "shared-" + UUID.randomUUID().toString().substring(0, 8),
                "policy", "{\"Version\": \"2012-10-17\", \"Statement\": [" + String.join(",", statements) + "]}");
    }

    private static String statement(String effect, String element, String resource) {
        return "{\"Effect\": \"" + effect + "\", \"Action\": \"ec2:*\", \"" + element + "\": \"" + resource + "\"}";
    }

    private Ec2Client ec2(AccessKey key) {
        Ec2Client client = AwsTestClients.create(Ec2Client.builder(), key.getAccessKeyId(), key.getSecretAccessKey(),
                Region.US_EAST_1, endpoint);
        cleanup.register(client::close);
        return client;
    }

    private RamClient ram(AccessKey key) {
        return AwsTestClients.create(RamClient.builder(), key.getAccessKeyId(), key.getSecretAccessKey(),
                Region.US_EAST_1, endpoint);
    }
}

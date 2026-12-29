package io.floci.aws.services.ec2;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AllocateAddressResponse;
import software.amazon.awssdk.services.ec2.model.CreateKeyPairResponse;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;

import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;

/**
 * The condition keys of a key pair, a security group, an Elastic IP address and a placement group that no member of
 * theirs is named as, and the instance profile a request gives an instance.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2NamedKeysIamIntegrationTest extends Ec2ConditionKeysFixture {

    private static final String EQUALS = "StringEquals";

    /** A key pair by the name and the type it has, a new one by the type its request gives, else {@code rsa}. */
    @Test
    void aKeyPairIsCheckedOnItsNameAndItsType() throws Exception {
        CreateKeyPairResponse curve = keyPair("ed25519");
        CreateKeyPairResponse plain = keyPair("rsa");
        String type = "ec2:KeyPairType";
        as(launchAllowedBut("key-pair/*", "StringNotEquals", type, "ed25519"), caller -> {
            allowed(() -> launch(caller, launch -> launch.keyName(curve.keyName())));
            refused(() -> launch(caller, launch -> launch.keyName(plain.keyName())));
        });
        as(launchAllowedBut("key-pair/*", EQUALS, "ec2:KeyPairName", plain.keyName()), caller -> {
            allowed(() -> launch(caller, launch -> launch.keyName(curve.keyName())));
            refused(() -> launch(caller, launch -> launch.keyName(plain.keyName())));
        });
        as(policy(allow("ec2:DeleteKeyPair", "key-pair/*", EQUALS, type, "ed25519")), caller -> {
            allowed(() -> caller.deleteKeyPair(r -> r.keyName(curve.keyName()).dryRun(true)));
            allowed(() -> caller.deleteKeyPair(r -> r.keyPairId(curve.keyPairId()).dryRun(true)));
            refused(() -> caller.deleteKeyPair(r -> r.keyName(plain.keyName()).dryRun(true)));
            refused(() -> caller.deleteKeyPair(r -> r.keyPairId(plain.keyPairId()).dryRun(true)));
        });
        as(policy(allow("ec2:CreateKeyPair"),
                deny("ec2:CreateKeyPair", "key-pair/*", EQUALS, type, "rsa")), caller -> {
            String name = "named-keys-" + UUID.randomUUID();
            allowed(() -> caller.createKeyPair(r -> r.keyName(name).keyType("ed25519").dryRun(true)));
            refused(() -> caller.createKeyPair(r -> r.keyName(name).keyType("rsa").dryRun(true)));
            refused(() -> caller.createKeyPair(r -> r.keyName(name).dryRun(true)));
        });
    }

    @Test
    void aSecurityGroupIsCheckedOnItsId() throws Exception {
        String own = securityGroup();
        String other = securityGroup();
        as(launchAllowedBut("security-group/*", "StringNotEquals", "ec2:SecurityGroupID", own), caller -> {
            allowed(() -> launch(caller, launch -> launch.securityGroupIds(own)));
            refused(() -> launch(caller, launch -> launch.securityGroupIds(other)));
            refused(() -> launch(caller, launch -> launch.securityGroupIds(own, other)));
        });
        as(policy(allow("ec2:DeleteSecurityGroup", "security-group/*", EQUALS, "ec2:SecurityGroupID", own)),
                caller -> {
                    allowed(() -> caller.deleteSecurityGroup(r -> r.groupId(own).dryRun(true)));
                    refused(() -> caller.deleteSecurityGroup(r -> r.groupId(other).dryRun(true)));
                });
    }

    /** By the address it was allocated with also while it is associated with an instance. */
    @Test
    void anElasticIpAddressIsCheckedOnItsAllocationItsDomainAndItsAddress() throws Exception {
        AllocateAddressResponse own = address();
        AllocateAddressResponse other = address();
        String instance = instance(launch -> { });
        for (int round = 0; round < 2; round++) {
            for (String[] condition : new String[][] {{"ec2:AllocationId", own.allocationId()},
                    {"ec2:PublicIpAddress", own.publicIp()}}) {
                as(policy(allow("ec2:AssociateAddress"),
                        deny("ec2:AssociateAddress", "elastic-ip/*", EQUALS, condition[0], condition[1])), caller -> {
                    refused(() -> caller.associateAddress(r -> r.allocationId(own.allocationId())
                            .instanceId(instance).dryRun(true)));
                    allowed(() -> caller.associateAddress(r -> r.allocationId(other.allocationId())
                            .instanceId(instance).dryRun(true)));
                });
            }
            if (round == 0) {
                String association = admin.associateAddress(r -> r.allocationId(own.allocationId())
                        .instanceId(instance)).associationId();
                cleanup.register(() -> admin.disassociateAddress(r -> r.associationId(association)));
            }
        }
        as(policy(allow("ec2:ReleaseAddress", "elastic-ip/*", EQUALS, "ec2:Domain", "vpc")), caller ->
                allowed(() -> caller.releaseAddress(r -> r.allocationId(other.allocationId()).dryRun(true))));
        as(policy(allow("ec2:ReleaseAddress", "elastic-ip/*", EQUALS, "ec2:Domain", "standard")), caller ->
                refused(() -> caller.releaseAddress(r -> r.allocationId(other.allocationId()).dryRun(true))));
    }

    @Test
    void aPlacementGroupIsCheckedOnItsName() throws Exception {
        String own = placementGroup();
        String other = placementGroup();
        as(launchAllowedBut("placement-group/*", "StringNotEquals", "ec2:PlacementGroupName", own), caller -> {
            allowed(() -> launch(caller, launch -> launch.placement(placed -> placed.groupName(own))));
            refused(() -> launch(caller, launch -> launch.placement(placed -> placed.groupName(other))));
        });
    }

    /** By the profile a request names by its name or its ARN, whatever the instance has. */
    @Test
    void anInstanceIsCheckedOnTheProfileTheRequestGivesIt() throws Exception {
        String web = profile("web");
        String other = profile("other");
        String instance = instance(launch -> { });
        String association = admin.associateIamInstanceProfile(r -> r.instanceId(instance(launch -> { }))
                .iamInstanceProfile(profile -> profile.arn(other))).iamInstanceProfileAssociation().associationId();
        String associate = "ec2:AssociateIamInstanceProfile";
        String replace = "ec2:ReplaceIamInstanceProfileAssociation";
        as(policy(allow("iam:PassRole"),
                allow(associate, "instance/*", "ArnEquals", "ec2:NewInstanceProfile", web),
                allow(replace, "instance/*", "ArnEquals", "ec2:NewInstanceProfile", web)), caller -> {
            caller.replaceIamInstanceProfileAssociation(r -> r.associationId(association)
                    .iamInstanceProfile(profile -> profile.name(name(web))));
            refused(() -> caller.replaceIamInstanceProfileAssociation(r -> r.associationId(association)
                    .iamInstanceProfile(profile -> profile.arn(other))));
            refused(() -> caller.associateIamInstanceProfile(r -> r.instanceId(instance)
                    .iamInstanceProfile(profile -> profile.name(name(other)))));
            caller.associateIamInstanceProfile(r -> r.instanceId(instance)
                    .iamInstanceProfile(profile -> profile.arn(web)));
        });
    }

    private static void allowed(Runnable dryRun) {
        assertAwsError("DryRunOperation", 412, dryRun::run);
    }

    private static void refused(Runnable call) {
        assertAwsError("UnauthorizedOperation", 403, call::run);
    }

    private static void launch(Ec2Client caller, Consumer<RunInstancesRequest.Builder> with) {
        caller.runInstances(dryRun(with));
    }

    private static String launchAllowedBut(String resource, String operator, String key, String value) {
        return policy(allow("ec2:RunInstances"),
                deny("ec2:RunInstances", resource, operator, key, value));
    }

    private CreateKeyPairResponse keyPair(String type) {
        CreateKeyPairResponse made = admin.createKeyPair(r -> r.keyName("named-keys-" + UUID.randomUUID())
                .keyType(type));
        cleanup.register(() -> admin.deleteKeyPair(r -> r.keyPairId(made.keyPairId())));
        return made;
    }

    private String securityGroup() {
        String vpc = admin.describeVpcs(r -> r.filters(filter -> filter.name("is-default").values("true"))).vpcs()
                .getFirst().vpcId();
        String made = admin.createSecurityGroup(r -> r.groupName("named-keys-" + UUID.randomUUID())
                .description("named keys").vpcId(vpc)).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(r -> r.groupId(made)));
        return made;
    }

    private AllocateAddressResponse address() {
        AllocateAddressResponse made = admin.allocateAddress(r -> r.domain("vpc"));
        cleanup.register(() -> admin.releaseAddress(r -> r.allocationId(made.allocationId())));
        return made;
    }

    private String placementGroup() {
        String name = "named-keys-" + UUID.randomUUID();
        admin.createPlacementGroup(r -> r.groupName(name).strategy("spread"));
        cleanup.register(() -> admin.deletePlacementGroup(r -> r.groupName(name)));
        return name;
    }
}

package io.floci.aws.services.efs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.efs.EfsClientAccess.Client;
import io.floci.aws.services.efs.EfsClientAccess.MountRefusedException;
import io.floci.aws.services.efs.model.CreateAccessPointRequest;
import io.floci.aws.services.efs.model.CreateFileSystemRequest;
import io.floci.aws.services.efs.model.CreateMountTargetRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** With IAM enforcement on, the policy of a file system and the client's role decide who may mount it and write to it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EfsClientAccessIntegrationTest {

    private static final String ACCOUNT = "468024680246";
    private static final String OTHER_ACCOUNT = "579135791357";
    private static final String REGION = "us-east-1";
    private static final String DENIED = "mount.nfs4: access denied by server while mounting 127.0.0.1:/";
    private static final String CLIENT_ACTIONS = "elasticfilesystem:Client*";
    private static final String READS = "reads";
    private static final String WRITES = "writes";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    EfsClientAccess access;

    @Inject
    EfsService efs;

    @Inject
    Ec2Service ec2;

    @Inject
    IamService iam;

    private final String name = uniqueName("efs-client");
    private String fileSystem;
    private String arn;

    @BeforeEach
    void aFileSystem() {
        fileSystem = fileSystem();
        arn = "arn:aws:elasticfilesystem:" + REGION + ":" + ACCOUNT + ":file-system/" + fileSystem;
    }

    /** "grants full access to any anonymous client that can connect to the file system using a mount target" */
    @Test
    void theDefaultPolicyLetsEveryClientInThatNothingDenies() {
        assertEquals(WRITES, mount(anonymous(false), null));
        assertEquals(WRITES, mount(as(role("none", null)), null));
        assertEquals(READS, mount(as(role("reader", policyOf(
                statement("Deny", "elasticfilesystem:ClientWrite", arn)))), null));
        assertEquals(DENIED, mount(as(role("denied", policyOf(
                statement("Deny", "elasticfilesystem:ClientMount", arn)))), null));
    }

    /** "The permission does not need to be granted in both an identity and a resource policy." */
    @Test
    void aFileSystemPolicyLetsInWhomItOrTheRolesPolicyNames() {
        String reader = role("reader", null);
        String writer = role("writer", policyOf(statement("Allow", CLIENT_ACTIONS, arn)));
        String elsewhere = role("elsewhere", policyOf(statement("Allow", CLIENT_ACTIONS, arn + "0")));
        policy(allow("{\"AWS\":\"" + reader + "\"}", "elasticfilesystem:ClientMount", ""));

        assertEquals(READS, mount(as(reader), null));
        assertEquals(WRITES, mount(as(writer), null));
        assertEquals(DENIED, mount(as(elsewhere), null));
        assertEquals(DENIED, mount(anonymous(true), null));
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', value = {"*", "{\"AWS\":\"*\"}"})
    void aPolicyForEveryoneLetsAnonymousClientsInAsItsConditionsSay(String principal) {
        String everyone = principal.startsWith("{") ? principal : "\"" + principal + "\"";
        policy(allow(everyone, "elasticfilesystem:ClientMount", ",\"Condition\":{\"Bool\":"
                + "{\"elasticfilesystem:AccessedViaMountTarget\":\"true\"}}")
                + ",{\"Effect\":\"Deny\",\"Principal\":" + everyone + ",\"Action\":\"*\",\"Condition\":{\"Bool\":"
                + "{\"aws:SecureTransport\":\"false\"}}}");

        assertEquals(READS, mount(anonymous(true), null));
        assertEquals(DENIED, mount(anonymous(false), null));
        assertEquals(READS, mount(as(role("none", null)), null));

        policy(allow(everyone, "elasticfilesystem:ClientMount", ",\"Condition\":{\"Bool\":"
                + "{\"elasticfilesystem:AccessedViaRegionalEndpoint\":\"true\"}}"));
        assertEquals(DENIED, mount(anonymous(true), null));
    }

    @Test
    void aConditionOnTheAccessPointHoldsForTheOneTheClientMountsThrough() {
        String given = accessPoint(fileSystem);
        String other = accessPoint(fileSystem);
        String role = role("none", null);
        policy(allow("{\"AWS\":\"" + role + "\"}", CLIENT_ACTIONS, ",\"Condition\":{\"StringEquals\":"
                + "{\"elasticfilesystem:AccessPointArn\":\"" + accessPointArn(given) + "\"}}"));

        assertEquals(WRITES, mount(as(role), given));
        assertEquals(DENIED, mount(as(role), other));
        assertEquals(DENIED, mount(as(role), null));
        assertEquals(WRITES, answer(() -> access.require(as(role), accessPointArn(given))));
        assertEquals(DENIED, answer(() -> access.require(as(role), accessPointArn(other))));
    }

    @Test
    void whatIsNotThereIsNotMounted() {
        String elsewhere = accessPoint(fileSystem());
        assertEquals(DENIED, mount(anonymous(true), elsewhere));
        assertEquals(DENIED, mount(anonymous(true), "fsap-00000000000000000"));
        assertEquals(DENIED, answer(() -> access.require(anonymous(true), accessPointArn("fsap-0000"))));
        assertEquals("mount.nfs4: Failed to resolve server fs-0000.efs.us-east-1.amazonaws.com: Name or service not "
                + "known.", answer(() -> access.require(anonymous(true), "fs-0000", null)));
    }

    @Test
    void aClientWithIamAuthorizationNeedsARoleOfItsAccount() {
        assertEquals(DENIED, mount(as(null), null));
        assertEquals(DENIED, mount(as("arn:aws:iam::" + ACCOUNT + ":role/" + name + "-absent"), null));
        assertEquals(DENIED, mount(as(role(OTHER_ACCOUNT, "foreign", null)), null));
    }

    /** "file system and mount target DNS names are not resolvable from outside the VPC where they exist" */
    @Test
    void aClientOfAnotherAccountReachesItFromAVpcWithAMountTargetOnly() {
        Subnet subnet = RequestScopes.callAs(ACCOUNT, REGION,
                () -> ec2.describeSubnets(REGION, List.of(), Map.of()).getFirst());
        CreateMountTargetRequest target = new CreateMountTargetRequest();
        target.setFileSystemId(fileSystem);
        target.setSubnetId(subnet.getSubnetId());
        String unresolved = "mount.nfs4: Failed to resolve server " + fileSystem
                + ".efs.us-east-1.amazonaws.com: Name or service not known.";
        assertEquals(unresolved, mount(stranger(subnet.getVpcId(), null), null));

        String mountTarget = RequestScopes.callAs(ACCOUNT, REGION,
                () -> efs.createMountTarget(target, REGION).getMountTargetId());
        cleanup.register(() -> RequestScopes.runAs(ACCOUNT, REGION, () -> efs.deleteMountTarget(REGION, mountTarget)));

        assertEquals(unresolved, mount(stranger("vpc-0123456789abcdef0", null), null));
        assertEquals(unresolved, mount(stranger(null, null), null));
        assertEquals(WRITES, mount(stranger(subnet.getVpcId(), null), null));

        String allowed = role(OTHER_ACCOUNT, "allowed", policyOf(statement("Allow", CLIENT_ACTIONS, arn)));
        String silent = role(OTHER_ACCOUNT, "silent", null);
        String reader = role(OTHER_ACCOUNT, "reader",
                policyOf(statement("Deny", "elasticfilesystem:ClientWrite", arn)));
        String denied = role(OTHER_ACCOUNT, "denied", policyOf(statement("Deny", "elasticfilesystem:*", arn)));
        assertEquals(WRITES, mount(stranger(subnet.getVpcId(), allowed), null));
        assertEquals(WRITES, mount(stranger(subnet.getVpcId(), silent), null));
        assertEquals(READS, mount(stranger(subnet.getVpcId(), reader), null));
        assertEquals(DENIED, mount(stranger(subnet.getVpcId(), denied), null));
        assertEquals(DENIED, mount(stranger(subnet.getVpcId(), "arn:aws:iam::" + OTHER_ACCOUNT + ":role/" + name
                + "-absent"), null));

        policy(allow("{\"AWS\":\"" + OTHER_ACCOUNT + "\"}", "elasticfilesystem:ClientMount", ""));
        assertEquals(DENIED, mount(stranger(subnet.getVpcId(), null), null));
        assertEquals(READS, mount(stranger(subnet.getVpcId(), allowed), null));
        assertEquals(DENIED, mount(stranger(subnet.getVpcId(), silent), null));
    }

    /** The default policy speaks of clients only, so it gives no call of the API. */
    @Test
    void theFileSystemPolicyDecidesTheCallsOfTheApiToo() {
        String user = "arn:aws:iam::" + ACCOUNT + ":user/" + name;
        String key = SignedIamUsers.createUser(iam, cleanup, ACCOUNT, name, "own",
                policyOf(statement("Allow", "elasticfilesystem:DescribeMountTargets", "*"))).getAccessKeyId();
        assertEquals(403, describePolicy(key));

        policy(allow("{\"AWS\":\"" + user + "\"}", "elasticfilesystem:DescribeFileSystemPolicy", ""));
        assertEquals(200, describePolicy(key));

        RequestScopes.runAs(ACCOUNT, () -> iam.putUserPolicy(name, "own",
                policyOf(statement("Allow", "elasticfilesystem:*", "*"))));
        policy("{\"Effect\":\"Deny\",\"Principal\":{\"AWS\":\"" + user
                + "\"},\"Action\":\"elasticfilesystem:DescribeFileSystemPolicy\"}");
        assertEquals(403, describePolicy(key));
    }

    private int describePolicy(String accessKeyId) {
        return given().header("Authorization", auth(accessKeyId, REGION, "elasticfilesystem"))
                .get("/2015-02-01/file-systems/" + fileSystem + "/policy").statusCode();
    }

    private interface Mounting {
        EfsClientAccess.Mount get() throws MountRefusedException;
    }

    private String mount(Client client, String accessPoint) {
        return answer(() -> access.require(client, fileSystem, accessPoint));
    }

    /** What the client may do, or the words it is refused in. */
    private static String answer(Mounting mounting) {
        try {
            return mounting.get().writable() ? WRITES : READS;
        } catch (MountRefusedException refused) {
            return refused.getMessage();
        }
    }

    private static Client anonymous(boolean tls) {
        return new Client(ACCOUNT, REGION, EfsClientAccessIntegrationTest::notAsked, tls, false, null);
    }

    private static Client as(String role) {
        return new Client(ACCOUNT, REGION, EfsClientAccessIntegrationTest::notAsked, true, true, role);
    }

    private static Client stranger(String vpcId, String role) {
        return new Client(OTHER_ACCOUNT, REGION, () -> vpcId, true, role != null, role);
    }

    private static String notAsked() {
        throw new AssertionError("a client of the file system's own account is asked for its VPC");
    }

    private String role(String suffix, String policy) {
        return role(ACCOUNT, suffix, policy);
    }

    private String role(String account, String suffix, String policy) {
        String roleName = name + "-" + suffix;
        String role = RequestScopes.callAs(account, () -> iam.createRole(roleName, "/",
                serviceTrust("ecs-tasks.amazonaws.com"), null, 3600, null).getArn());
        cleanup.register(() -> RequestScopes.runAs(account, () -> iam.deleteRole(roleName)));
        if (policy != null) {
            RequestScopes.runAs(account, () -> iam.putRolePolicy(roleName, "own", policy));
            cleanup.register(() -> RequestScopes.runAs(account, () -> iam.deleteRolePolicy(roleName, "own")));
        }
        return role;
    }

    /** As AWS's own examples, a statement of a file system policy may leave its resource out. */
    private static String allow(String principal, String action, String condition) {
        return "{\"Effect\":\"Allow\",\"Principal\":" + principal + ",\"Action\":\"" + action + "\"" + condition + "}";
    }

    private void policy(String statements) {
        RequestScopes.runAs(ACCOUNT, REGION, () -> efs.putFileSystemPolicy(REGION, fileSystem, policyOf(statements)));
    }

    private String fileSystem() {
        String id = RequestScopes.callAs(ACCOUNT, REGION,
                () -> efs.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId());
        cleanup.register(() -> RequestScopes.runAs(ACCOUNT, REGION, () -> efs.deleteFileSystem(REGION, id)));
        return id;
    }

    private String accessPoint(String of) {
        CreateAccessPointRequest request = new CreateAccessPointRequest();
        request.setFileSystemId(of);
        return RequestScopes.callAs(ACCOUNT, REGION, () -> efs.createAccessPoint(REGION, request).getAccessPointId());
    }

    private static String accessPointArn(String id) {
        return AwsArnUtils.Arn.of("elasticfilesystem", REGION, ACCOUNT, EfsResourceType.ACCESS_POINT.resource(id))
                .toString();
    }
}

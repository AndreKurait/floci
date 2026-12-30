package io.floci.aws.services.lambda;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.Ec2Requests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.VpcConfig;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Lambda guide's own example policies on the condition keys of VPC settings ("Using IAM condition keys for VPC
 * settings"). The guide says VPC ID is not an input parameter of CreateFunction or UpdateFunctionConfiguration, and
 * that Lambda retrieves it from the subnet and security group parameters, so lambda:VpcIds is the VPC the request's
 * subnets are in. The examples are the guide's statements, with this test's VPC ids. The guide does not describe an
 * update that names no VPC configuration, nor a detach: Floci reads the first as the function's stored VPC, as the
 * guide's tip allows that update for a function already in a VPC, and the second as no VPC at all.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaVpcIdsIamIntegrationTest {

    private static final String ACCOUNT = "741681410004";
    private static final Region REGION = Region.US_EAST_1;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** The account's own client, which reads and deletes what the tests create. */
    private LambdaClient owner;

    @BeforeEach
    void ownerClient() {
        owner = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint);
        cleanup.register(owner::close);
    }

    /** Example 1 of the guide: a function must be connected to a VPC, so a create or update with no VPC is refused. */
    @Test
    void theEnforceVpcExampleRefusesAFunctionWithoutASubnetAndAllowsOneInAVpc() throws Exception {
        Network defaults = defaultNetwork();
        UserCredentials credentials = user("enforce", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:CreateFunction","lambda:UpdateFunctionConfiguration",
                    "iam:PassRole"],"Resource":"*"},
                  {"Effect":"Deny","Action":["lambda:CreateFunction","lambda:UpdateFunctionConfiguration"],
                    "Resource":"*","Condition":{"Null":{"lambda:VpcIds":"true"}}}]}""");
        try (LambdaClient caller = caller(credentials)) {
            denied(() -> create(caller, "outside-" + suffix(), null, null));
            String name = create(caller, "inside-" + suffix(), defaults.subnet(), defaults.group());
            assertEquals(defaults.vpc(), vpcOf(owner, name));
        }
    }

    /** Example 2 of the guide: a deny on named VPCs refuses a function in them, and no other. */
    @Test
    void theDenyOfNamedVpcsRefusesAFunctionInThemAndNoOther() throws Exception {
        Network defaults = defaultNetwork();
        Network other = otherNetwork();
        UserCredentials credentials = user("named-deny", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:CreateFunction","lambda:UpdateFunctionConfiguration",
                    "iam:PassRole"],"Resource":"*"},
                  {"Effect":"Deny","Action":["lambda:CreateFunction","lambda:UpdateFunctionConfiguration"],
                    "Resource":"*","Condition":{"StringEquals":{"lambda:VpcIds":["%s"]}}}]}"""
                .formatted(defaults.vpc()));
        try (LambdaClient caller = caller(credentials)) {
            denied(() -> create(caller, "named-" + suffix(), defaults.subnet(), defaults.group()));
            String name = create(caller, "elsewhere-" + suffix(), other.subnet(), other.group());
            assertEquals(other.vpc(), vpcOf(owner, name));
        }
    }

    /** Example 3 of the guide: an allow on named VPCs lets a function in them, and refuses one in any other. */
    @Test
    void theAllowOfNamedVpcsAllowsAFunctionInThemAndNoOther() throws Exception {
        Network defaults = defaultNetwork();
        Network other = otherNetwork();
        UserCredentials credentials = user("named-allow", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"iam:PassRole","Resource":"*"},
                  {"Effect":"Allow","Action":["lambda:CreateFunction","lambda:UpdateFunctionConfiguration"],
                    "Resource":"*",
                    "Condition":{"StringEquals":{"lambda:VpcIds":["%s"]}}}]}""".formatted(defaults.vpc()));
        try (LambdaClient caller = caller(credentials)) {
            String name = create(caller, "allowed-" + suffix(), defaults.subnet(), defaults.group());
            assertEquals(defaults.vpc(), vpcOf(owner, name));
            denied(() -> create(caller, "other-" + suffix(), other.subnet(), other.group()));
        }
    }

    /**
     * The guide's tip: "If your function already includes a VPC configuration from a previous API request, you can send
     * an UpdateFunctionConfiguration request without the VPC configuration." The update carries the function's stored
     * VPC, so the deny on that VPC refuses it, and example 1 lets it through.
     */
    @Test
    void anUpdateNamingNoVpcConfigurationCarriesTheStoredVpc() throws Exception {
        Network defaults = defaultNetwork();
        String name = "stored-" + suffix();
        create(owner, name, defaults.subnet(), defaults.group());
        UserCredentials credentials = user("stored", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:UpdateFunctionConfiguration","iam:PassRole"],"Resource":"*"},
                  {"Effect":"Deny","Action":"lambda:UpdateFunctionConfiguration","Resource":"*",
                    "Condition":{"StringEquals":{"lambda:VpcIds":["%s"]}}}]}""".formatted(defaults.vpc()));
        try (LambdaClient caller = caller(credentials)) {
            denied(() -> caller.updateFunctionConfiguration(request -> request.functionName(name).memorySize(256)));
        }
        UserCredentials connected = user("connected", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:UpdateFunctionConfiguration","iam:PassRole"],"Resource":"*"},
                  {"Effect":"Deny","Action":["lambda:CreateFunction","lambda:UpdateFunctionConfiguration"],
                    "Resource":"*","Condition":{"Null":{"lambda:VpcIds":"true"}}}]}""");
        try (LambdaClient caller = caller(connected)) {
            assertEquals(256, caller.updateFunctionConfiguration(request -> request.functionName(name).memorySize(256))
                    .memorySize());
        }
    }

    /**
     * A VPC configuration naming no subnet detaches the function: the key is absent, so example 1 refuses the update
     * that would leave it in no VPC.
     */
    @Test
    void aDetachIsRefusedByTheEnsureVpcExample() throws Exception {
        Network defaults = defaultNetwork();
        String name = "detach-" + suffix();
        create(owner, name, defaults.subnet(), defaults.group());
        UserCredentials credentials = user("detach", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:UpdateFunctionConfiguration","iam:PassRole"],"Resource":"*"},
                  {"Effect":"Deny","Action":["lambda:CreateFunction","lambda:UpdateFunctionConfiguration"],
                    "Resource":"*","Condition":{"Null":{"lambda:VpcIds":"true"}}}]}""");
        try (LambdaClient caller = caller(credentials)) {
            denied(() -> caller.updateFunctionConfiguration(request -> request.functionName(name)
                    .vpcConfig(VpcConfig.builder().subnetIds().securityGroupIds().build())));
        }
    }

    /**
     * Subnets in two VPCs, or a subnet the caller does not know, give the request no key; the request then fails for
     * its own reason, the one the handler gives, and creates no function. Nothing here is refused by the key.
     */
    @Test
    void subnetsInTwoVpcsOrUnknownToTheCallerFailForTheirOwnReasonAndCreateNothing() throws Exception {
        Network defaults = defaultNetwork();
        Network other = otherNetwork();
        UserCredentials credentials = user("two-vpcs", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:CreateFunction","iam:PassRole"],"Resource":"*"}]}""");
        try (LambdaClient caller = caller(credentials)) {
            String twoVpcs = "two-vpcs-" + suffix();
            LambdaException mixed = assertThrows(LambdaException.class, () -> caller.createFunction(request -> request
                    .functionName(twoVpcs).runtime("nodejs22.x").handler("index.handler")
                    .role(EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), ACCOUNT))
                    .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                            "exports.handler = async () => 'ok';"))))
                    .vpcConfig(VpcConfig.builder().subnetIds(defaults.subnet(), other.subnet())
                            .securityGroupIds(defaults.group()).build())));
            assertEquals(400, mixed.statusCode());
            assertTrue(mixed.awsErrorDetails().errorMessage().contains("must belong to the same VPC"),
                    mixed.awsErrorDetails().errorMessage());
            String unknown = "unknown-" + suffix();
            LambdaException missing = assertThrows(LambdaException.class, () -> caller.createFunction(request -> request
                    .functionName(unknown).runtime("nodejs22.x").handler("index.handler")
                    .role(EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), ACCOUNT))
                    .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                            "exports.handler = async () => 'ok';"))))
                    .vpcConfig(VpcConfig.builder().subnetIds("subnet-00000000000000000")
                            .securityGroupIds(defaults.group()).build())));
            assertEquals(400, missing.statusCode());
            assertTrue(missing.awsErrorDetails().errorMessage().contains("do not exist"),
                    missing.awsErrorDetails().errorMessage());
            assertEquals(404, assertThrows(LambdaException.class, () -> owner.getFunction(r -> r.functionName(twoVpcs)))
                    .statusCode());
            assertEquals(404, assertThrows(LambdaException.class, () -> owner.getFunction(r -> r.functionName(unknown)))
                    .statusCode());
        }
    }

    /**
     * A subnet that does not exist counts as one in no VPC: its ID is the value beside the known VPCs, so an Allow that
     * names VPCs with ForAllValues refuses a create that names it beside a known subnet, and nothing is made.
     */
    @Test
    void anAllowOfNamedVpcsRefusesAnUnknownSubnetBesideAKnownOne() throws Exception {
        Network defaults = defaultNetwork();
        UserCredentials credentials = user("unknown-allow", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"iam:PassRole","Resource":"*"},
                  {"Effect":"Allow","Action":"lambda:CreateFunction","Resource":"*",
                    "Condition":{"ForAllValues:StringEquals":{"lambda:VpcIds":["%s"]}}}]}"""
                .formatted(defaults.vpc()));
        String name = "unknown-allow-" + suffix();
        try (LambdaClient caller = caller(credentials)) {
            denied(() -> createWith(caller, name, subnets(defaults.subnet(), UNKNOWN_SUBNET), defaults.group()));
        }
        assertNotStored(name);
    }

    /**
     * A deny that names no VPC but the known subnet's refuses a create that names the unknown subnet beside it: the
     * unknown subnet's ID is a value of the key, and it is none of the named VPCs.
     */
    @Test
    void aDenyOnTheKnownSubnetsVpcRefusesAnUnknownSubnetBesideIt() throws Exception {
        Network defaults = defaultNetwork();
        UserCredentials credentials = user("unknown-deny", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:CreateFunction","iam:PassRole"],"Resource":"*"},
                  {"Effect":"Deny","Action":"lambda:CreateFunction","Resource":"*",
                    "Condition":{"ForAnyValue:StringNotEquals":{"lambda:VpcIds":["%s"]}}}]}"""
                .formatted(defaults.vpc()));
        String name = "unknown-deny-" + suffix();
        try (LambdaClient caller = caller(credentials)) {
            denied(() -> createWith(caller, name, subnets(defaults.subnet(), UNKNOWN_SUBNET), defaults.group()));
        }
        assertNotStored(name);
        UserCredentials onVpc = user("unknown-deny-on-vpc", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:CreateFunction","iam:PassRole"],"Resource":"*"},
                  {"Effect":"Deny","Action":"lambda:CreateFunction","Resource":"*",
                    "Condition":{"ForAnyValue:StringEquals":{"lambda:VpcIds":["%s"]}}}]}"""
                .formatted(defaults.vpc()));
        String named = "unknown-deny-on-vpc-" + suffix();
        try (LambdaClient caller = caller(onVpc)) {
            denied(() -> createWith(caller, named, subnets(defaults.subnet(), UNKNOWN_SUBNET), defaults.group()));
        }
        assertNotStored(named);
    }

    /**
     * A deny on another VPC does not match the unknown subnet's value, so IAM passes the create. The handler then
     * refuses it for the subnet that does not exist, and nothing is made.
     */
    @Test
    void aDenyOfAnotherVpcPassesAnUnknownSubnetToTheHandler() throws Exception {
        Network defaults = defaultNetwork();
        Network other = otherNetwork();
        UserCredentials credentials = user("unknown-other", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:CreateFunction","iam:PassRole"],"Resource":"*"},
                  {"Effect":"Deny","Action":"lambda:CreateFunction","Resource":"*",
                    "Condition":{"ForAnyValue:StringEquals":{"lambda:VpcIds":["%s"]}}}]}"""
                .formatted(other.vpc()));
        String name = "unknown-other-" + suffix();
        try (LambdaClient caller = caller(credentials)) {
            notExisting(() -> createWith(caller, name, subnets(defaults.subnet(), UNKNOWN_SUBNET),
                    defaults.group()));
        }
        assertNotStored(name);
    }

    /** A policy that does not name the key gets the handler's own error for the subnet that does not exist. */
    @Test
    void aPolicyNotNamingTheKeyGetsTheHandlersErrorForAnUnknownSubnet() throws Exception {
        Network defaults = defaultNetwork();
        UserCredentials credentials = user("unknown-plain", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:CreateFunction","iam:PassRole"],"Resource":"*"}]}""");
        String name = "unknown-plain-" + suffix();
        try (LambdaClient caller = caller(credentials)) {
            notExisting(() -> createWith(caller, name, subnets(defaults.subnet(), UNKNOWN_SUBNET), defaults.group()));
        }
        assertNotStored(name);
    }

    /**
     * The subnet and group keys, which the table already reads: a deny on a subnet refuses a function in it, and a
     * request with no VpcConfig leaves the key out, so such a deny does not refuse it.
     */
    @Test
    void theSubnetAndSecurityGroupKeysAreTheOnesTheRequestNames() throws Exception {
        Network defaults = defaultNetwork();
        Network other = otherNetwork();
        UserCredentials credentials = user("subnets", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:CreateFunction","iam:PassRole"],"Resource":"*"},
                  {"Effect":"Deny","Action":"lambda:CreateFunction","Resource":"*",
                    "Condition":{"ForAnyValue:StringEquals":{"lambda:SubnetIds":["%s"]}}}]}"""
                .formatted(defaults.subnet()));
        try (LambdaClient caller = caller(credentials)) {
            denied(() -> create(caller, "subnet-" + suffix(), defaults.subnet(), defaults.group()));
            create(caller, "no-vpc-" + suffix(), null, null);
            create(caller, "other-vpc-" + suffix(), other.subnet(), other.group());
        }
    }

    /** What the Ec2 subnets and groups of one VPC are, as the test names them. */
    private record Network(String vpc, String subnet, String group) {
    }

    private Network defaultNetwork() {
        String vpc = Ec2Service.defaultVpcId(REGION.id(), ACCOUNT);
        return new Network(vpc, Ec2Service.defaultSubnetId(REGION.id(), "a", ACCOUNT),
                Ec2Service.defaultSecurityGroupId(REGION.id(), ACCOUNT));
    }

    /**
     * A second VPC of the account, with one subnet and one group of its own. Cleanup runs in reverse: the deletes
     * first, then the client's close, which is registered before them.
     */
    private Network otherNetwork() {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION, endpoint);
        cleanup.register(ec2::close);
        String vpc = Ec2Requests.createVpc(ACCOUNT, "10.99.0.0/16");
        String subnet = Ec2Requests.createSubnet(ACCOUNT, vpc, "10.99.1.0/24");
        String group = ec2.createSecurityGroup(r -> r.groupName("vpcids-" + suffix())
                .description("lambda vpc ids").vpcId(vpc)).groupId();
        cleanup.register(() -> {
            ec2.deleteSecurityGroup(r -> r.groupId(group));
            ec2.deleteSubnet(r -> r.subnetId(subnet));
            ec2.deleteVpc(r -> r.vpcId(vpc));
        });
        return new Network(vpc, subnet, group);
    }

    private UserCredentials user(String name, String policy) {
        String user = name + "-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, user, "vpc-ids", policy);
        return credentials;
    }

    private LambdaClient caller(UserCredentials credentials) {
        LambdaClient caller = AwsTestClients.create(LambdaClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), REGION, endpoint);
        cleanup.register(caller::close);
        return caller;
    }

    /** Creates a function, with a VpcConfig only when it names subnets; registers its deletion. */
    private String create(LambdaClient client, String name, String subnet, String group) {
        String role = subnet == null ? EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), ACCOUNT)
                : EnforcementFixtures.createVpcLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
        client.createFunction(r -> {
            r.functionName(name).runtime("nodejs22.x").handler("index.handler").role(role)
                    .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                            "exports.handler = async () => 'ok';"))));
            if (subnet != null) {
                r.vpcConfig(VpcConfig.builder().subnetIds(subnet).securityGroupIds(group).build());
            }
        });
        cleanup.register(() -> owner.deleteFunction(r -> r.functionName(name)));
        return name;
    }

    private static String vpcOf(LambdaClient client, String name) {
        return client.getFunctionConfiguration(r -> r.functionName(name)).vpcConfig().vpcId();
    }

    private static final String UNKNOWN_SUBNET = "subnet-00000000000000000";

    private static VpcConfig subnets(String first, String second) {
        return VpcConfig.builder().subnetIds(first, second).build();
    }

    private void createWith(LambdaClient caller, String name, VpcConfig vpcConfig, String group) {
        caller.createFunction(r -> r.functionName(name).runtime("nodejs22.x").handler("index.handler")
                .role(EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), ACCOUNT))
                .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                        "exports.handler = async () => 'ok';"))))
                .vpcConfig(VpcConfig.builder().subnetIds(vpcConfig.subnetIds())
                        .securityGroupIds(group).build()));
    }

    private static void notExisting(Runnable call) {
        LambdaException e = assertThrows(LambdaException.class, call::run);
        assertEquals(400, e.statusCode());
        assertTrue(e.awsErrorDetails().errorMessage().contains("do not exist"), e.awsErrorDetails().errorMessage());
    }

    private void assertNotStored(String name) {
        assertEquals(404, assertThrows(LambdaException.class, () -> owner.getFunction(r -> r.functionName(name)))
                .statusCode());
    }

    private static void denied(Runnable call) {
        LambdaException e = assertThrows(LambdaException.class, call::run);
        assertEquals(403, e.statusCode());
    }
}

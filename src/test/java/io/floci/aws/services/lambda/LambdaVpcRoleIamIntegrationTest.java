package io.floci.aws.services.lambda;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.CreateFunctionRequest;
import software.amazon.awssdk.services.lambda.model.GetFunctionConfigurationResponse;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambda.model.VpcConfig;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, Lambda connects a function to a VPC only when the function's execution role may make the
 * network interfaces for it, and answers and stores what AWS's evaluation suite records. A function that is connected
 * stays so whatever its role may do later.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaVpcRoleIamIntegrationTest {

    private static final String ACCOUNT = "585858585877";
    private static final Region REGION = Region.US_EAST_1;
    private static final String REFUSED =
            "The provided execution role does not have permissions to call CreateNetworkInterface on EC2";
    private static final String MANAGED = "arn:aws:iam::aws:policy/service-role/AWSLambdaVPCAccessExecutionRole";
    private static final String MAKE = "ec2:CreateNetworkInterface";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("vpc-role");
    private final String subnet = Ec2Service.defaultSubnetId(REGION.id(), "a", ACCOUNT);
    private final String otherSubnet = Ec2Service.defaultSubnetId(REGION.id(), "b", ACCOUNT);
    private final String group = Ec2Service.defaultSecurityGroupId(REGION.id(), ACCOUNT);
    private String role;
    private IamClient iam;
    private LambdaClient lambda;

    @BeforeEach
    void createRole() {
        role = createRole(name);
        iam = client(IamClient.builder());
        lambda = client(LambdaClient.builder());
    }

    @Test
    void aFunctionIsMadeInAVpcOnlyForARoleThatMayMakeItsInterfaces() {
        assertRefused(() -> create(subnet));
        assertThrows(ResourceNotFoundException.class, this::stored);

        iam.attachRolePolicy(r -> r.roleName(name).policyArn(MANAGED));
        cleanup.register(() -> iam.detachRolePolicy(r -> r.roleName(name).policyArn(MANAGED)));
        create(subnet);
        assertEquals(List.of(subnet), stored().vpcConfig().subnetIds());
    }

    /** The role is asked for an interface in each subnet, on what the same request made directly needs. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', textBlock = """
            true  | Allow | subnet/* security-group/* network-interface/* | |
            true  | Allow | * | Deny | instance/*
            true  | Allow | * | Deny | subnet/subnet-0123456789abcdef0
            false | Allow | network-interface/* security-group/* | |
            false | Allow | subnet/* network-interface/* | |
            false | Allow | subnet/{subnet} security-group/* network-interface/* | |
            false | Allow | * | Deny | subnet/{other}
            false | Allow | * | Deny | security-group/{group}
            """)
    void eachInterfaceIsDecidedOnWhatItIsMadeOf(boolean allowed, String effect, String resources, String second,
                                                String secondResources) {
        allow(statements(effect, resources) + (second == null ? "" : "," + statements(second, secondResources)));

        if (allowed) {
            create(subnet, otherSubnet);
            assertEquals(List.of(subnet, otherSubnet), stored().vpcConfig().subnetIds());
        } else {
            assertRefused(() -> create(subnet, otherSubnet));
            assertThrows(ResourceNotFoundException.class, this::stored);
        }
    }

    /** The Lambda guide's policy against EC2 calls of the function's own code lets Lambda make the interfaces. */
    @Test
    void theDenyForTheFunctionsCodeIsNoneForLambda() {
        allow(statement("Allow", MAKE, "*") + """
                ,{"Effect":"Deny","Action":["ec2:CreateNetworkInterface","ec2:DeleteNetworkInterface"],"Resource":["*"],
                  "Condition":{"ArnEquals":{"lambda:SourceFunctionArn":["arn:aws:lambda:%s:%s:function:%s"]}}}"""
                .formatted(REGION.id(), ACCOUNT, name));

        create(subnet);

        assertEquals(List.of(subnet), stored().vpcConfig().subnetIds());
    }

    @Test
    void anUpdateIsRefusedAndChangesNothingWhereItConnectsTheFunctionAnew() {
        create();
        assertRefused(() -> connect(subnet));
        assertRefused(() -> lambda.updateFunctionConfiguration(r -> r.functionName(name).description("changed")
                .vpcConfig(vpc(subnet))));
        assertTrue(stored().description() == null || stored().description().isEmpty());
        assertTrue(stored().vpcConfig() == null || stored().vpcConfig().subnetIds().isEmpty());

        allow(statement("Allow", MAKE, "*"));
        connect(subnet);
        assertEquals(List.of(subnet), stored().vpcConfig().subnetIds());

        allow(statement("Allow", "logs:PutLogEvents", "*"));
        assertRefused(() -> connect(subnet, otherSubnet));
        String other = createRole(name + "-other");
        assertRefused(() -> lambda.updateFunctionConfiguration(r -> r.functionName(name).role(other)));
        assertEquals(role, stored().role());
        assertEquals(List.of(subnet), stored().vpcConfig().subnetIds());
    }

    /** What keeps the role and the VPC, or leaves the VPC, makes no interface. */
    @Test
    void aConnectedFunctionStaysSoWhateverItsRoleMayDoLater() {
        allow(statement("Allow", MAKE, "*"));
        create(subnet, otherSubnet);
        allow(statement("Allow", "logs:PutLogEvents", "*"));

        lambda.updateFunctionConfiguration(r -> r.functionName(name).memorySize(256));
        lambda.updateFunctionConfiguration(r -> r.functionName(name).role(role).timeout(9)
                .vpcConfig(vpc(otherSubnet, subnet)));
        assertEquals(256, stored().memorySize());
        assertEquals(9, stored().timeout());
        lambda.publishVersion(r -> r.functionName(name));

        connect();
        assertTrue(stored().vpcConfig() == null || stored().vpcConfig().subnetIds().isEmpty());
    }

    /** A stack asks the role too; one that fails puts the VPC back before the role has its grant again. */
    @Test
    void aStackConnectsAFunctionAsARequestDoesAndPutsItBackWithoutAsking() {
        CloudFormationClient stacks = client(CloudFormationClient.builder());
        cleanup.register(() -> CfnStackWaits.deleteStack(stacks, name));
        CfnStackWaits.createStack(stacks, name, stack(subnet, subnet, ""), "CREATE_COMPLETE");
        assertEquals(List.of(subnet), stored().vpcConfig().subnetIds());

        CfnStackWaits.updateStack(stacks, name, stack(otherSubnet, otherSubnet,
                CfnStackWaits.failingResourceAfter("Fn")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(subnet), stored().vpcConfig().subnetIds());

        CfnStackWaits.updateStack(stacks, name, stack(subnet, otherSubnet, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(stacks.describeStackEvents(r -> r.stackName(name)).stackEvents().stream()
                .anyMatch(event -> event.resourceStatusReason() != null
                        && event.resourceStatusReason().contains(REFUSED)));
        assertEquals(List.of(subnet), stored().vpcConfig().subnetIds());
    }

    /** A function in {@code subnetId} whose role may make interfaces in {@code granted} alone. */
    private String stack(String granted, String subnetId, String more) {
        return """
                {"Resources": {
                  "Role": {"Type": "AWS::IAM::Role", "Properties": {"AssumeRolePolicyDocument": %s, "Policies": [
                    {"PolicyName": "connect", "PolicyDocument": %s}]}},
                  "Fn": {"Type": "AWS::Lambda::Function", "Properties": {"FunctionName": "%s",
                    "Runtime": "nodejs22.x", "Handler": "index.handler", "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                    "Code": {"ZipFile": "exports.handler = async () => 'ok';"},
                    "VpcConfig": {"SubnetIds": ["%s"], "SecurityGroupIds": ["%s"]}}}%s}}
                """.formatted(IamTestPolicies.LAMBDA_TRUST_POLICY, policyOf(statements("Allow",
                "subnet/" + granted + " security-group/* network-interface/*")), name, subnetId, group, more);
    }

    private void create(String... subnets) {
        CreateFunctionRequest.Builder request = CreateFunctionRequest.builder().functionName(name)
                .runtime("nodejs22.x").handler("index.handler").role(role).code(code -> code.zipFile(
                        SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'ok';"))));
        if (subnets.length > 0) {
            request.vpcConfig(vpc(subnets));
        }
        lambda.createFunction(request.build());
        cleanup.register(() -> lambda.deleteFunction(r -> r.functionName(name)));
    }

    private void connect(String... subnets) {
        lambda.updateFunctionConfiguration(r -> r.functionName(name).vpcConfig(vpc(subnets)));
    }

    private VpcConfig vpc(String... subnets) {
        return VpcConfig.builder().subnetIds(subnets)
                .securityGroupIds(subnets.length == 0 ? List.of() : List.of(group)).build();
    }

    private GetFunctionConfigurationResponse stored() {
        return lambda.getFunctionConfiguration(r -> r.functionName(name));
    }

    private static void assertRefused(Runnable call) {
        InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class, call::run);
        assertEquals(400, refused.statusCode());
        assertEquals(REFUSED, refused.awsErrorDetails().errorMessage());
    }

    /** A statement of {@code effect} on interfaces for each of {@code resources} of the account, or on everything. */
    private String statements(String effect, String resources) {
        return String.join(",", List.of(resources.split(" ")).stream().map(resource -> statement(effect, MAKE,
                "*".equals(resource) ? "*" : "arn:aws:ec2:" + REGION.id() + ":" + ACCOUNT + ":"
                        + resource.replace("{subnet}", subnet).replace("{other}", otherSubnet)
                                .replace("{group}", group))).toList());
    }

    private void allow(String statements) {
        iam.putRolePolicy(r -> r.roleName(name).policyName("p").policyDocument(policyOf(statements)));
    }

    private String createRole(String roleName) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", roleName,
                IamTestPolicies.LAMBDA_TRUST_POLICY, IamTestPolicies.EMPTY_POLICY_DOCUMENT);
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkAutoCloseable> C client(
            B builder) {
        C client = AwsTestClients.create(builder, ACCOUNT, REGION, endpoint);
        cleanup.register(client::close);
        return client;
    }
}

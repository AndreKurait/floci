package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a stack that gives an RDS resource a role needs {@code iam:PassRole} on it: of its execution
 * role, or of whoever runs the operation when it has none, for whom CloudFormation makes the request.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationRdsRolePassIamIntegrationTest {

    /** What the resources need beside their role: a proxy's stack makes its subnets too. */
    private static final String DATABASES = statement("Allow", "rds:*", "*") + "," + statement("Allow", "ec2:*", "*");
    private static final String STACKS = statement("Allow", "cloudformation:*", "*") + "," + DATABASES;

    enum Resource {
        MONITORED_INSTANCE("""
                "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                  "DBInstanceClass": "db.t4g.small", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                  "MasterUserPassword": "password123", "MonitoringInterval": 60, "MonitoringRoleArn": "%s"}}"""),
        INSTANCE_WITH_A_ROLE("""
                "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                  "DBInstanceClass": "db.t4g.small", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                  "MasterUserPassword": "password123",
                  "AssociatedRoles": [{"FeatureName": "s3Import", "RoleArn": "%s"}]}}"""),
        CLUSTER("""
                "Db": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                  "AssociatedRoles": [{"FeatureName": "s3Import", "RoleArn": "%s"}]}}"""),
        PROXY("""
                "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.45.0.0/16"}},
                "A": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.45.0.0/24",
                  "AvailabilityZone": "us-east-1a"}},
                "B": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.45.1.0/24",
                  "AvailabilityZone": "us-east-1b"}},
                "Proxy": {"Type": "AWS::RDS::DBProxy", "Properties": {"DBProxyName": {"Ref": "AWS::StackName"},
                  "EngineFamily": "POSTGRESQL", "DefaultAuthScheme": "IAM_AUTH", "RoleArn": "%s",
                  "VpcSubnetIds": [{"Ref": "A"}, {"Ref": "B"}]}}"""),
        OPTION_GROUP("""
                "Options": {"Type": "AWS::RDS::OptionGroup", "Properties": {"EngineName": "sqlserver-se",
                  "MajorEngineVersion": "15.00", "OptionGroupDescription": "native backups", "OptionConfigurations": [
                    {"OptionName": "SQLSERVER_BACKUP_RESTORE",
                     "OptionSettings": [{"Name": "IAM_ROLE_ARN", "Value": "%s"}]}]}}""");

        private final String resources;

        Resource(String resources) {
            this.resources = resources;
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final List<String> stacks = new ArrayList<>();
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private String user;
    private String passed;

    @BeforeEach
    void setUp() {
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("cfn-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        passed = role("rds", STACKS);
    }

    @AfterEach
    void tearDown() {
        for (String stack : stacks) {
            CfnStackWaits.deleteStack(root, stack);
        }
        root.close();
        caller.close();
    }

    @ParameterizedTest
    @EnumSource(Resource.class)
    void withoutAnExecutionRoleTheCallerPassesTheRoleThroughCloudFormation(Resource resource) {
        allow(STACKS);
        assertRefused(resource, null);
        allow(STACKS, passRole("\"Bool\": {\"aws:ViaAWSService\": \"false\"}"));
        assertRefused(resource, null);

        allow(STACKS, passRole("""
                "StringEquals": {"iam:PassedToService": "rds.amazonaws.com"},
                "ForAnyValue:StringEquals": {"aws:CalledVia": "cloudformation.amazonaws.com"}"""));
        assertComplete(resource, null);
    }

    @ParameterizedTest
    @EnumSource(Resource.class)
    void withAnExecutionRoleTheRoleAlonePassesIt(Resource resource) {
        allow(statement("Allow", "*", "*"));

        assertRefused(resource, role("cloudformation", DATABASES));
        assertComplete(resource, role("cloudformation", DATABASES + ","
                + passRole("\"Bool\": {\"aws:ViaAWSService\": \"false\"}")));
    }

    private void assertComplete(Resource resource, String executionRole) {
        CfnStackWaits.awaitStatus(root, create(resource, executionRole), "CREATE_COMPLETE");
    }

    private void assertRefused(Resource resource, String executionRole) {
        String stack = create(resource, executionRole);
        CfnStackWaits.awaitStatus(root, stack, "ROLLBACK_COMPLETE");
        String reasons = root.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .map(event -> String.valueOf(event.resourceStatusReason())).collect(Collectors.joining("\n"));
        assertTrue(reasons.contains("iam:PassRole") && reasons.contains(passed), reasons);
    }

    private String create(Resource resource, String executionRole) {
        String stack = uniqueName("role-pass");
        caller.createStack(request -> request.stackName(stack).roleARN(executionRole)
                .templateBody("{\"Resources\": {" + resource.resources.formatted(passed) + "}}"));
        stacks.add(stack);
        return stack;
    }

    private String passRole(String condition) {
        return """
                {"Effect": "Allow", "Action": "iam:PassRole", "Resource": "%s", "Condition": {%s}}"""
                .formatted(passed, condition);
    }

    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "stacks",
                policyOf(String.join(",", statements)));
    }

    private String role(String service, String statements) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/", uniqueName("role-pass"), """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                 "Principal": {"Service": "%s.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
                """.formatted(service), policyOf(statements));
    }
}

package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.invocation.InvocationOnMock;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.InternetGatewayAttachment;
import software.amazon.awssdk.services.elasticache.ElastiCacheClient;
import software.amazon.awssdk.services.elasticache.model.Subnet;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.Parameter;
import software.amazon.awssdk.services.rds.model.Tag;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * An update that fails, and whose undo a service refuses, ends in UPDATE_ROLLBACK_FAILED with the reason, and not in
 * UPDATE_ROLLBACK_COMPLETE with the resource changed. ContinueUpdateRollback then puts the resource back.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRefusedUndoIntegrationTest {

    private static final String REFUSAL = "Refused by the test";
    private static final String GATEWAYS = """
            "Net": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.77.0.0/16"}},
            "One": {"Type": "AWS::EC2::InternetGateway"},
            "Two": {"Type": "AWS::EC2::InternetGateway"},
            "Subject": {"Type": "AWS::EC2::VPCGatewayAttachment", "Properties": {"VpcId": {"Ref": "Net"},
              "InternetGatewayId": {"Ref": "%s"}}}""";

    @InjectSpy
    Ec2Service ec2;

    @InjectSpy
    LambdaService lambda;

    @InjectSpy
    RdsService rds;

    @InjectSpy
    SecretsManagerService secrets;

    @InjectSpy
    ElastiCacheService elastiCache;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("refused-undo");

    /** What each next call of the update and its rollback gets: {@code +} for its answer, {@code -} for a refusal. */
    private String plan = "";

    @Test
    void aGatewayIsAttachedAgain() {
        failToSwapTheGateways();
        assertEquals(List.of(), networksOf("One"));

        continueRollback();
        assertEquals(List.of(physicalId("Net")), networksOf("One"));
        assertEquals(List.of(), networksOf("Two"));
    }

    @Test
    void aGatewayThatSomeoneAttachedMeanwhileIsLeft() {
        failToSwapTheGateways();
        ec2.attachInternetGateway("us-east-1", physicalId("One"), physicalId("Net"));

        continueRollback();
        assertEquals(List.of(physicalId("Net")), networksOf("One"));
    }

    /** The rollback leaves a resource out that it is told to skip, and nothing changed it since. */
    @Test
    void theNextUpdateAttachesAGatewayThatTheRollbackSkipped() {
        failToSwapTheGateways();
        CfnStackWaits.continueUpdateRollback(stack.name(), null, "Subject");
        CfnStackWaits.awaitStatus(stack.name(), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(), networksOf("One"));

        stack.update("{\"Resources\": {" + GATEWAYS.formatted("One") + ", \"More\": {\"Type\": \"AWS::SQS::Queue\"}}}",
                "UPDATE_COMPLETE");
        assertEquals(List.of(physicalId("Net")), networksOf("One"));
    }

    private void failToSwapTheGateways() {
        doAnswer(this::asPlanned).when(ec2).attachInternetGateway(any(), any(), any());
        // Attaching the second gateway, attaching the first again, and the same once more by the stack's rollback.
        failToRollBack(GATEWAYS.formatted("One"), GATEWAYS.formatted("Two"), "---");
    }

    @Test
    void aFunctionGetsItsStatementBack() {
        doAnswer(this::asPlanned).when(lambda).addPermission(any(), any(), any(), any());
        doAnswer(this::asPlanned).when(lambda).restorePermissionStatement(any(), any(), any());
        String resources = """
                "Function": {"Type": "AWS::Lambda::Function", "Properties": {"Runtime": "python3.13",
                  "Handler": "index.handler", "Role": "arn:aws:iam::000000000000:role/refused-undo",
                  "Code": {"ZipFile": "def handler(event, context): return 1"}}},
                "Subject": {"Type": "AWS::Lambda::Permission", "Properties": {"FunctionName": {"Ref": "Function"},
                  "Action": "lambda:InvokeFunction", "Principal": "%s.amazonaws.com"}}""";

        failToRollBack(resources.formatted("s3"), resources.formatted("sns"), "---");
        continueRollback();

        String policy = stack.client(LambdaClient.builder())
                .getPolicy(request -> request.functionName(physicalId("Function"))).policy();
        assertTrue(policy.contains("s3.amazonaws.com") && !policy.contains("sns.amazonaws.com"), policy);
    }

    /** The update sets the tags and then the parameters, and undoes them the other way round. */
    @ParameterizedTest
    @CsvSource({"AWS::RDS::DBParameterGroup, postgres16, +----", "AWS::RDS::DBParameterGroup, postgres16, +-+--",
        "AWS::RDS::DBClusterParameterGroup, aurora-postgresql16, +----",
        "AWS::RDS::DBClusterParameterGroup, aurora-postgresql16, +-+--"})
    void aParameterGroupGetsItsParametersAndTagsBack(String type, String family, String calls) {
        doAnswer(this::asPlanned).when(rds).replaceTags(any(), any(), any());
        doAnswer(this::asPlanned).when(rds).modifyDbParameterGroup(any(), any(), any(), any());
        doAnswer(this::asPlanned).when(rds).modifyDbClusterParameterGroup(any(), any(), any(), any());
        String resources = """
                "Subject": {"Type": "%s", "Properties": {"Description": "refused undo", "Family": "%s",
                  "Parameters": {"log_statement": "%%s"}, "Tags": [{"Key": "stage", "Value": "%%s"}]}}"""
                .formatted(type, family);

        failToRollBack(resources.formatted("ddl", "one"), resources.formatted("all", "two"), calls);
        continueRollback();

        String name = physicalId("Subject");
        RdsClient client = stack.client(RdsClient.builder());
        boolean cluster = type.contains("Cluster");
        List<Parameter> parameters = cluster ? client.describeDBClusterParametersPaginator(
                request -> request.dbClusterParameterGroupName(name)).parameters().stream().toList()
                : client.describeDBParametersPaginator(request -> request.dbParameterGroupName(name)).parameters()
                        .stream().toList();
        assertEquals(List.of("ddl"), parameters.stream()
                .filter(parameter -> "log_statement".equals(parameter.parameterName()))
                .map(Parameter::parameterValue).toList());
        assertEquals(Map.of("stage", "one"), tags((cluster ? "cluster-pg:" : "pg:") + name));
    }

    /**
     * The update gives the stack other tags, too. Its rollback takes them from the group again, or the next update
     * where the rollback skipped the group.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aParameterGroupLosesTheTagsOfTheStacksFailedUpdate(boolean skipped) {
        doAnswer(this::asPlanned).when(rds).replaceTags(any(), any(), any());
        doAnswer(this::asPlanned).when(rds).modifyDbParameterGroup(any(), any(), any(), any());
        String resources = """
                {"Resources": {"Subject": {"Type": "AWS::RDS::DBParameterGroup", "Properties": {
                  "Description": "refused undo", "Family": "postgres16", "Parameters": {"log_statement": "%s"}}}%s}}""";
        stack.create(resources.formatted("ddl", ""), Map.of("team", "one"));
        String group = "pg:" + physicalId("Subject");
        assertEquals(Map.of("team", "one"), tags(group));

        synchronized (this) {
            plan = "+----";
        }
        stack.update(resources.formatted("all", ""), Map.of("team", "two", "zone", "a"), "UPDATE_ROLLBACK_FAILED");
        assertEquals(Map.of("team", "two", "zone", "a"), tags(group));

        if (skipped) {
            CfnStackWaits.continueUpdateRollback(stack.name(), null, "Subject");
            CfnStackWaits.awaitStatus(stack.name(), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(Map.of("team", "two", "zone", "a"), tags(group));
            stack.update(resources.formatted("ddl", ", \"More\": {\"Type\": \"AWS::SQS::Queue\"}"), "UPDATE_COMPLETE");
        } else {
            continueRollback();
        }
        assertEquals(Map.of("team", "one"), tags(group));
    }

    /** The tags of what has the ARN of {@code resource}, but those CloudFormation gives itself. */
    private Map<String, String> tags(String resource) {
        return stack.client(RdsClient.builder()).listTagsForResource(request -> request
                .resourceName("arn:aws:rds:us-east-1:000000000000:" + resource)).tagList().stream()
                .filter(tag -> !tag.key().startsWith("aws:")).collect(Collectors.toMap(Tag::key, Tag::value));
    }

    /** What the secret got from others meanwhile, as the password of a rotation, stays. */
    @Test
    void aSecretLosesTheConnectionDataOfTheDatabase() {
        doAnswer(this::asPlanned).when(secrets).putSecretValue(any(), any(), any(), any(), any(), any());
        String resources = """
                "Database": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "database-password",
                  "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20}},
                "One": {"Type": "AWS::SecretsManager::Secret", "Properties": {
                  "SecretString": "{\\"username\\":\\"one\\"}"}},
                "Two": {"Type": "AWS::SecretsManager::Secret", "Properties": {
                  "SecretString": "{\\"username\\":\\"two\\",\\"password\\":\\"first\\",\\"host\\":\\"own.test\\"}"}},
                "Subject": {"Type": "AWS::SecretsManager::SecretTargetAttachment", "Properties": {
                  "SecretId": {"Ref": "%s"}, "TargetType": "AWS::RDS::DBInstance", "TargetId": {"Ref": "Database"}}}""";

        // The second secret gets the data, the first keeps its own, and the second is not put back, twice.
        failToRollBack(resources.formatted("One"), resources.formatted("Two"), "+---");
        String two = physicalId("Two");
        JsonNode attached = secret(two);
        assertEquals(physicalId("Database"), attached.path("dbInstanceIdentifier").asString());
        stack.client(SecretsManagerClient.builder()).putSecretValue(request -> request.secretId(two)
                .secretString(attached.toString().replace("first", "rotated")));

        continueRollback();
        assertEquals(JacksonConfig.jsonMapper().readTree(
                "{\"username\": \"two\", \"password\": \"rotated\", \"host\": \"own.test\"}"), secret(two));
        assertEquals(physicalId("Database"), secret(physicalId("One")).path("dbInstanceIdentifier").asString());
    }

    @Test
    void aCacheUserGetsItsAccessBack() {
        doAnswer(this::asPlanned).when(elastiCache).modifyUser(any(), any(), any(), any(), any(), any());
        String resources = """
                "Subject": {"Type": "AWS::ElastiCache::User", "Properties": {"UserId": "%s", "Engine": "redis",
                  "UserName": "refused-undo", "NoPasswordRequired": true, "AccessString": "%%s"}}"""
                .formatted(stack.name());

        failToRollBack(resources.formatted("off -@all"), withLater(resources.formatted("on ~* +@all")), "+-");
        continueRollback();

        assertEquals("off -@all", stack.client(ElastiCacheClient.builder())
                .describeUsers(request -> request.userId(stack.name())).users().getFirst().accessString());
    }

    @Test
    void aCacheUserGroupGetsItsMembersBack() {
        doAnswer(this::asPlanned).when(elastiCache).setUserGroupMembers(any(), any(), any());
        String resources = """
                "Member": {"Type": "AWS::ElastiCache::User", "Properties": {"UserId": "%1$s",
                    "UserName": "refused-undo",
                  "Engine": "redis", "NoPasswordRequired": true, "AccessString": "on ~* +@all"}},
                "Subject": {"Type": "AWS::ElastiCache::UserGroup", "Properties": {"UserGroupId": "%1$s",
                  "Engine": "redis", "UserIds": ["default"%%s]}}""".formatted(stack.name());

        failToRollBack(resources.formatted(""), withLater(resources.formatted(", {\"Ref\": \"Member\"}")), "+-");
        continueRollback();

        assertEquals(List.of("default"), stack.client(ElastiCacheClient.builder())
                .describeUserGroups(request -> request.userGroupId(stack.name())).userGroups().getFirst().userIds());
    }

    @Test
    void aCacheSubnetGroupGetsItsSubnetBack() {
        doAnswer(this::asPlanned).when(elastiCache).modifyCacheSubnetGroup(any(), any(), any(), any());
        String resources = """
                "Net": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.79.0.0/16"}},
                "One": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Net"},
                  "CidrBlock": "10.79.1.0/24"}},
                "Two": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Net"},
                  "CidrBlock": "10.79.2.0/24"}},
                "Subject": {"Type": "AWS::ElastiCache::SubnetGroup", "Properties": {"Description": "refused undo",
                  "SubnetIds": [{"Ref": "%s"}]}}""";

        failToRollBack(resources.formatted("One"), withLater(resources.formatted("Two")), "+-");
        continueRollback();

        String group = physicalId("Subject");
        assertEquals(List.of(physicalId("One")), stack.client(ElastiCacheClient.builder())
                .describeCacheSubnetGroups(request -> request.cacheSubnetGroupName(group)).cacheSubnetGroups()
                .getFirst().subnets().stream().map(Subnet::subnetIdentifier).toList());
    }

    private Object asPlanned(InvocationOnMock call) throws Throwable {
        synchronized (this) {
            boolean refuses = plan.startsWith("-");
            plan = plan.isEmpty() ? plan : plan.substring(1);
            if (refuses) {
                throw new AwsException("InvalidParameterValue", REFUSAL, 400);
            }
        }
        return call.callRealMethod();
    }

    private static String withLater(String resources) {
        return resources + CfnStackWaits.failingResourceAfter("Subject");
    }

    private void failToRollBack(String before, String after, String calls) {
        stack.create("{\"Resources\": {" + before + "}}");
        synchronized (this) {
            plan = calls;
        }
        stack.update("{\"Resources\": {" + after + "}}", "UPDATE_ROLLBACK_FAILED");
        synchronized (this) {
            assertEquals("", plan, "every call that was planned was made");
        }
        StackResourceDetail subject = stack.client(CloudFormationClient.builder()).describeStackResource(request ->
                request.stackName(stack.name()).logicalResourceId("Subject")).stackResourceDetail();
        assertEquals("UPDATE_FAILED", subject.resourceStatusAsString());
        assertEquals(REFUSAL, subject.resourceStatusReason());
    }

    private void continueRollback() {
        CloudFormationClient client = stack.client(CloudFormationClient.builder());
        client.continueUpdateRollback(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(client, stack.name(), "UPDATE_ROLLBACK_COMPLETE");
    }

    private String physicalId(String logicalId) {
        return CfnRequests.physicalIdUnauthenticated(stack.name(), logicalId);
    }

    private List<String> networksOf(String gateway) {
        String id = physicalId(gateway);
        return stack.client(Ec2Client.builder()).describeInternetGateways(request -> request.internetGatewayIds(id))
                .internetGateways().stream().flatMap(each -> each.attachments().stream())
                .map(InternetGatewayAttachment::vpcId).toList();
    }

    private JsonNode secret(String id) {
        return JacksonConfig.jsonMapper().readTree(stack.client(SecretsManagerClient.builder())
                .getSecretValue(request -> request.secretId(id)).secretString());
    }
}

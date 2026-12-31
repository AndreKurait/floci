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
import io.floci.aws.testing.StubbedMocks;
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
import software.amazon.awssdk.services.rds.model.DbParameterGroupNotFoundException;
import software.amazon.awssdk.services.rds.model.Parameter;
import software.amazon.awssdk.services.rds.model.Tag;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
    private static final String GROUP = """
            "Subject": {"Type": "AWS::RDS::DBParameterGroup", "Properties": {"Description": "refused undo",
              "Family": "postgres16", "Parameters": {"log_statement": "%s"},
              "Tags": [{"Key": "stage", "Value": "%s"}]}}""";
    private static final String ATTACHMENT = """
            "Database": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
              "MasterUsername": "dbadmin", "MasterUserPassword": "database-password",
              "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20}},
            "One": {"Type": "AWS::SecretsManager::Secret", "Properties": {
              "SecretString": "{\\"username\\":\\"one\\",\\"password\\":\\"own\\"}"}},
            "Two": {"Type": "AWS::SecretsManager::Secret", "Properties": {
              "SecretString": "{\\"username\\":\\"two\\",\\"password\\":\\"first\\",\\"host\\":\\"own.test\\"}"}},
            "Subject": {"Type": "AWS::SecretsManager::SecretTargetAttachment", "Properties": {
              "SecretId": {"Ref": "%s"}, "TargetType": "AWS::RDS::DBInstance", "TargetId": {"Ref": "Database"}}}""";
    private static final String QUEUE = ", \"More\": {\"Type\": \"AWS::SQS::Queue\"}";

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
        skip();
        assertEquals(List.of(), networksOf("One"));

        stack.update("{\"Resources\": {" + GATEWAYS.formatted("One") + ", \"More\": {\"Type\": \"AWS::SQS::Queue\"}}}",
                "UPDATE_COMPLETE");
        assertEquals(List.of(physicalId("Net")), networksOf("One"));
    }

    private void failToSwapTheGateways() {
        ec2 = StubbedMocks.installSpy(Ec2Service.class, ec2, spy ->
                doAnswer(this::asPlanned).when(spy).attachInternetGateway(any(), any(), any()));
        // Attaching the second gateway, attaching the first again, and the same once more by the stack's rollback.
        failToRollBack(GATEWAYS.formatted("One"), GATEWAYS.formatted("Two"), "---");
    }

    @Test
    void aFunctionGetsItsStatementBack() {
        lambda = StubbedMocks.installSpy(LambdaService.class, lambda, spy -> {
            doAnswer(this::asPlanned).when(spy).addPermission(any(), any(), any(), any());
            doAnswer(this::asPlanned).when(spy).restorePermissionStatement(any(), any(), any());
        });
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
        planTheGroup();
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
        planTheGroup();
        String resources = """
                {"Resources": {"Subject": {"Type": "AWS::RDS::DBParameterGroup", "Properties": {
                  "Description": "refused undo", "Family": "postgres16", "Parameters": {"log_statement": "%s"}}}%s}}""";
        stack.create(resources.formatted("ddl", ""), Map.of("team", "one"));
        String group = "pg:" + physicalId("Subject");
        assertEquals(Map.of("team", "one"), tags(group));

        plan("+----");
        stack.update(resources.formatted("all", ""), Map.of("team", "two", "zone", "a"), "UPDATE_ROLLBACK_FAILED");
        assertEquals(Map.of("team", "two", "zone", "a"), tags(group));

        if (skipped) {
            skip();
            assertEquals(Map.of("team", "two", "zone", "a"), tags(group));
            stack.update(resources.formatted("ddl", ", \"More\": {\"Type\": \"AWS::SQS::Queue\"}"), "UPDATE_COMPLETE");
        } else {
            continueRollback();
        }
        assertEquals(Map.of("team", "one"), tags(group));
    }

    /** The next update puts right what the rollback skipped, or the one after it where that one is undone. */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void anUpdateThatIsUndoneLeavesASkippedGroupToTheNext(int undone) {
        skipTheGroup();
        for (int i = 0; i < undone; i++) {
            failAfterTheGroup();
            assertEquals("two", stage());
        }

        stack.update(template(GROUP.formatted("ddl", "one") + QUEUE), "UPDATE_COMPLETE");
        assertEquals("one", stage());

        long events = eventsOfTheGroup();
        stack.update(template(GROUP.formatted("ddl", "one")), "UPDATE_COMPLETE");
        assertEquals(events, eventsOfTheGroup());
    }

    /** The second update got through the group, so all that tells of the first is what the group owed before. */
    @Test
    void aGroupSkippedTwiceIsPutRightByTheNextUpdate() {
        skipTheGroup();
        plan("+-");
        stack.update(template(withLater(GROUP.formatted("ddl", "three"))), "UPDATE_ROLLBACK_FAILED");
        assertPlanned();
        skip();
        assertEquals("three", stage());

        stack.update(template(GROUP.formatted("ddl", "one") + QUEUE), "UPDATE_COMPLETE");

        assertEquals("one", stage());
    }

    @Test
    void aGroupThatTheRollbackPutBackIsNotWrittenAgain() {
        failToChangeTheGroup();
        continueRollback();
        assertEquals("one", stage());
        long events = eventsOfTheGroup();

        failAfterTheGroup();
        stack.update(template(GROUP.formatted("ddl", "one") + QUEUE), "UPDATE_COMPLETE");

        assertEquals("one", stage());
        assertEquals(events, eventsOfTheGroup());
    }

    /** The rollback to the last stable state is refused, too, before it is continued. */
    @Test
    void rollbackStackPutsAGroupRightThatAnUpdateWithoutRollbackLeft() {
        planTheGroup();
        stack.create(template(GROUP.formatted("ddl", "one")));
        updateWithoutRollback("+----");
        assertEquals("two", stage());

        rollBack("-", "UPDATE_ROLLBACK_FAILED");
        assertEquals("two", stage());
        continueRollback();

        assertEquals("one", stage());
    }

    @Test
    void rollbackStackPutsAGroupRightThatAnEarlierRollbackSkipped() {
        skipTheGroup();
        updateWithoutRollback("+-");
        assertEquals("two", stage());

        rollBack("", "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("one", stage());
    }

    @Test
    void aStackIsDeletedWithAGroupThatIsStillToBePutRight() {
        skipTheGroup();
        failAfterTheGroup();
        String group = physicalId("Subject");

        CfnStackWaits.deleteStack(stack.name());

        RdsClient client = stack.client(RdsClient.builder());
        assertThrows(DbParameterGroupNotFoundException.class,
                () -> client.describeDBParameterGroups(request -> request.dbParameterGroupName(group)));
    }

    /** The group keeps the tag of the update that failed, as the rollback is told to skip it. */
    private void skipTheGroup() {
        failToChangeTheGroup();
        skip();
        assertEquals("two", stage());
    }

    private void skip() {
        CfnStackWaits.continueUpdateRollback(stack.name(), null, "Subject");
        CfnStackWaits.awaitStatus(stack.name(), "UPDATE_ROLLBACK_COMPLETE");
    }

    private void failToChangeTheGroup() {
        planTheGroup();
        // The tags are changed. The parameters are not, and neither is the tags' undo, twice.
        failToRollBack(GROUP.formatted("ddl", "one"), GROUP.formatted("all", "two"), "+----");
    }

    private void planTheGroup() {
        rds = StubbedMocks.installSpy(RdsService.class, rds, spy -> {
            doAnswer(this::asPlanned).when(spy).replaceTags(any(), any(), any());
            doAnswer(this::asPlanned).when(spy).modifyDbParameterGroup(any(), any(), any(), any());
            doAnswer(this::asPlanned).when(spy).modifyDbClusterParameterGroup(any(), any(), any(), any());
        });
    }

    /** An update that does nothing to the group but what is still to be done, and fails after that. */
    private void failAfterTheGroup() {
        stack.update(template(withLater(GROUP.formatted("ddl", "one"))), "UPDATE_ROLLBACK_COMPLETE");
    }

    private void updateWithoutRollback(String calls) {
        plan(calls);
        CloudFormationClient client = stack.client(CloudFormationClient.builder());
        client.updateStack(request -> request.stackName(stack.name()).disableRollback(true)
                .templateBody(template(GROUP.formatted("all", "two"))));
        CfnStackWaits.awaitStatus(client, stack.name(), "UPDATE_FAILED");
        assertPlanned();
    }

    private void rollBack(String calls, String expectedStatus) {
        plan(calls);
        CloudFormationClient client = stack.client(CloudFormationClient.builder());
        client.rollbackStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(client, stack.name(), expectedStatus);
        assertPlanned();
    }

    private String stage() {
        return tags("pg:" + physicalId("Subject")).get("stage");
    }

    private long eventsOfTheGroup() {
        return stack.client(CloudFormationClient.builder())
                .describeStackEventsPaginator(request -> request.stackName(stack.name())).stackEvents().stream()
                .filter(event -> "Subject".equals(event.logicalResourceId())).count();
    }

    private static String template(String resources) {
        return "{\"Resources\": {" + resources + "}}";
    }

    /** The tags of what has the ARN of {@code resource}, but those CloudFormation gives itself. */
    private Map<String, String> tags(String resource) {
        return stack.client(RdsClient.builder()).listTagsForResource(request -> request
                .resourceName("arn:aws:rds:us-east-1:000000000000:" + resource)).tagList().stream()
                .filter(tag -> !tag.key().startsWith("aws:")).collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private void planTheSecrets() {
        secrets = StubbedMocks.installSpy(SecretsManagerService.class, secrets, spy ->
                doAnswer(this::asPlanned).when(spy).putSecretValue(any(), any(), any(), any(), any(), any()));
    }

    /** What the secret got from others meanwhile, as the password of a rotation, stays. */
    @Test
    void aSecretLosesTheConnectionDataOfTheDatabase() {
        planTheSecrets();
        // The second secret gets the data, the first keeps its own, and the second is not put back, twice.
        failToRollBack(ATTACHMENT.formatted("One"), ATTACHMENT.formatted("Two"), "+---");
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

    /** Nothing is written while the former secret has another attachment or is to be deleted. */
    @Test
    void aMovedAttachmentComesBackOnceItsFormerSecretIsFree() {
        planTheSecrets();
        SecretsManagerClient client = stack.client(SecretsManagerClient.builder());
        // Both secrets are written, and the first one does not get its connection data back.
        failToRollBack(ATTACHMENT.formatted("One"), withLater(ATTACHMENT.formatted("Two")), "++-");
        String one = physicalId("One");
        String two = physicalId("Two");
        JsonNode moved = secret(two);
        assertEquals(physicalId("Database"), moved.path("dbInstanceIdentifier").asString());
        client.putSecretValue(request -> request.secretId(one)
                .secretString("{\"username\":\"one\",\"password\":\"rotated\"}"));

        secrets.claimTargetAttachment(one, "other/Attachment", "us-east-1");
        failToContinue("A target is already attached to secret " + one + ".");
        assertEquals(moved, secret(two));
        secrets.releaseTargetAttachment(one, "other/Attachment", "us-east-1");

        client.deleteSecret(request -> request.secretId(one));
        failToContinue("You can't perform this operation on the secret because it was marked for deletion.");
        assertEquals(moved, secret(two));
        client.restoreSecret(request -> request.secretId(one));

        continueRollback();
        assertEquals(JacksonConfig.jsonMapper().readTree(
                "{\"username\": \"two\", \"password\": \"first\", \"host\": \"own.test\"}"), secret(two));
        JsonNode back = secret(one);
        assertEquals("rotated", back.path("password").asString());
        for (String key : List.of("engine", "host", "port", "dbInstanceIdentifier")) {
            assertEquals(moved.path(key), back.path(key), key);
        }
        assertEquals(one, physicalId("Subject"));
    }

    @Test
    void aCacheUserGetsItsAccessBack() {
        elastiCache = StubbedMocks.installSpy(ElastiCacheService.class, elastiCache, spy ->
                doAnswer(this::asPlanned).when(spy).modifyUser(any(), any(), any(), any(), any(), any()));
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
        elastiCache = StubbedMocks.installSpy(ElastiCacheService.class, elastiCache, spy ->
                doAnswer(this::asPlanned).when(spy).setUserGroupMembers(any(), any(), any()));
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
        elastiCache = StubbedMocks.installSpy(ElastiCacheService.class, elastiCache, spy ->
                doAnswer(this::asPlanned).when(spy).modifyCacheSubnetGroup(any(), any(), any()));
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

    private synchronized void plan(String calls) {
        plan = calls;
    }

    private synchronized void assertPlanned() {
        assertEquals("", plan, "every call that was planned was made");
    }

    private static String withLater(String resources) {
        return resources + CfnStackWaits.failingResourceAfter("Subject");
    }

    private void failToRollBack(String before, String after, String calls) {
        stack.create("{\"Resources\": {" + before + "}}");
        plan(calls);
        stack.update("{\"Resources\": {" + after + "}}", "UPDATE_ROLLBACK_FAILED");
        assertPlanned();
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

    private void failToContinue(String reason) {
        CfnStackWaits.continueUpdateRollback(stack.name(), null);
        CfnStackWaits.awaitStatus(stack.name(), "UPDATE_ROLLBACK_FAILED");
        assertEquals(reason, stack.reasonOf(stack.name(), "Subject"));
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

package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DynamoDbCapacityTargetFixture.Target;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.RegisterScalableTargetRequest;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughput;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(DynamoDbRegistrationIamIntegrationTest.Profile.class)
@Timeout(120)
class DynamoDbRegistrationIamIntegrationTest {
    private static final Region HOME = Region.of("cn-north-1");
    private static final String TABLE = "capacity";
    private static final String OTHER_TABLE = "capacity-other";
    private static final String USER = "registrar";
    private static final String REGISTER = "application-autoscaling:RegisterScalableTarget";
    private static final String LINKED_ROLE = "AWSServiceRoleForApplicationAutoScaling_DynamoDBTable";

    public static class Profile extends IamEnforcementProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> values = new HashMap<>(super.getConfigOverrides());
            values.put("floci.default-region", HOME.id());
            return values;
        }
    }

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount otherAccount = new TestAccount();
    private final IamClient iam = account.client(IamClient.builder(), HOME);
    private DynamoDbClient tables;
    private DynamoDbClient otherOwner;
    private DynamoDbClient otherPlace;
    private ApplicationAutoScalingClient root;

    @ParameterizedTest
    @EnumSource(Target.class)
    void registrationUsesStoredTargetPermissionWithoutGrantingDynamoDbUpdate(Target target) {
        exercise(target, HOME);
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void unknownRegionNewTargetUsesTheDeploymentPartition(Target target) {
        exercise(target, Region.of("ddb-local-region-1"));
    }

    private void exercise(Target target, Region region) {
        tables = account.client(DynamoDbClient.builder(), region);
        otherOwner = otherAccount.client(DynamoDbClient.builder(), region);
        otherPlace = account.client(DynamoDbClient.builder(), Region.of("cn-northwest-1"));
        root = account.client(ApplicationAutoScalingClient.builder(), region);
        create(tables, TABLE);
        create(tables, OTHER_TABLE);
        create(otherOwner, TABLE);
        create(otherPlace, TABLE);
        String roleArn = iam.createRole(request -> request.roleName("scaling").assumeRolePolicyDocument(
                EnforcementFixtures.serviceTrust("dynamodb.application-autoscaling.amazonaws.com"))).role().arn();
        iam.createUser(request -> request.userName(USER));
        AccessKey key = iam.createAccessKey(request -> request.userName(USER)).accessKey();
        try (ApplicationAutoScalingClient user = AwsTestClients.create(ApplicationAutoScalingClient.builder(),
                key.accessKeyId(), key.secretAccessKey(), region)) {
            exercise(user, target, roleArn, "arn:aws-cn:application-autoscaling:" + region.id() + ":" + account.id()
                    + ":scalable-target/");
        }
    }

    private void exercise(ApplicationAutoScalingClient user, Target target, String roleArn, String targetPrefix) {
        allow(statement("Allow", REGISTER, targetPrefix.replace("arn:aws-cn:", "arn:aws:") + "*"));
        Snapshot before = snapshot();
        assertDenied(user, bounds(target, TABLE, 7, 12));
        assertEquals(before, snapshot());

        allow(statement("Allow", REGISTER, targetPrefix + "*"));
        for (int maximum : List.of(5, 0)) {
            assertZeroRefused(user, bounds(target, TABLE, 0, maximum));
            assertEquals(before, snapshot());
        }
        String targetArn = user.registerScalableTarget(bounds(target, TABLE, 7, 12)).scalableTargetARN();
        assertTrue(targetArn.startsWith(targetPrefix));
        assertEquals(7, capacity(target));
        assertEquals(before.others(), snapshot().others());

        allow(statement("Allow", REGISTER, targetArn));
        Snapshot registered = snapshot();
        assertZeroRefused(user, bounds(target, TABLE, 0, null));
        assertEquals(registered, snapshot());
        user.registerScalableTarget(bounds(target, TABLE, 9, null));
        assertEquals(9, capacity(target));
        Snapshot restricted = snapshot();
        assertDenied(user, bounds(target, OTHER_TABLE, 7, 12));
        assertDenied(user, bounds(Target.values()[target.ordinal() ^ 1], TABLE, 7, 12));
        assertDenied(user, bounds(target, TABLE, 10, null).andThen(request -> request.roleARN(roleArn)));
        assertEquals(restricted, snapshot());

        String passRole = statement("Allow", "iam:PassRole", roleArn);
        allow(statement("Allow", REGISTER, targetArn) + "," + passRole);
        user.registerScalableTarget(bounds(target, TABLE, 10, null).andThen(request -> request.roleARN(roleArn)));
        assertEquals(10, capacity(target));
        String linkedRoleArn = "arn:aws-cn:iam::" + account.id() + ":role/aws-service-role/"
                + "dynamodb.application-autoscaling.amazonaws.com/" + LINKED_ROLE;
        assertEquals(linkedRoleArn, iam.getRole(request -> request.roleName(LINKED_ROLE)).role().arn());
        assertEquals(linkedRoleArn, root.describeScalableTargets(request -> request.serviceNamespace("dynamodb")
                .resourceIds(target.resource(TABLE)).scalableDimension(target.dimension()))
                .scalableTargets().getFirst().roleARN());

        Snapshot untagged = snapshot();
        Map<String, String> tags = Map.of("change", "allowed");
        assertDenied(user, bounds(target, TABLE, 11, null).andThen(request -> request.tags(tags)));
        assertEquals(untagged, snapshot());
        assertEquals(Map.of(), root.listTagsForResource(request -> request.resourceARN(targetArn)).tags());
        allow(statement("Allow", List.of(REGISTER, "application-autoscaling:TagResource"), targetArn) + "," + passRole);
        user.registerScalableTarget(bounds(target, TABLE, 11, null).andThen(request -> request.tags(tags)));
        assertEquals(11, capacity(target));
        assertEquals(tags, root.listTagsForResource(request -> request.resourceARN(targetArn)).tags());
    }

    /** Gives the user {@code statements} in place of what it was allowed before. */
    private void allow(String statements) {
        iam.putUserPolicy(request -> request.userName(USER).policyName("registration")
                .policyDocument(EnforcementFixtures.policyOf(statements)));
    }

    private static Consumer<RegisterScalableTargetRequest.Builder> bounds(Target target, String table, Integer minimum,
                                                                          Integer maximum) {
        return request -> request.serviceNamespace("dynamodb").resourceId(target.resource(table))
                .scalableDimension(target.dimension()).minCapacity(minimum).maxCapacity(maximum);
    }

    /** The JSON 1.1 envelope keeps 400 for a denial. */
    private static void assertDenied(ApplicationAutoScalingClient user,
                                     Consumer<RegisterScalableTargetRequest.Builder> request) {
        assertAwsError("AccessDeniedException", 400, () -> user.registerScalableTarget(request));
    }

    private static void assertZeroRefused(ApplicationAutoScalingClient user,
                                          Consumer<RegisterScalableTargetRequest.Builder> request) {
        assertAwsError("ValidationException", 400, "Minimum capacity cannot be less than 1",
                () -> user.registerScalableTarget(request));
    }

    private long capacity(Target target) {
        TableDescription table = describe(tables, TABLE);
        if (target.index()) {
            return target.read() ? table.globalSecondaryIndexes().getFirst().provisionedThroughput().readCapacityUnits()
                    : table.globalSecondaryIndexes().getFirst().provisionedThroughput().writeCapacityUnits();
        }
        return target.read() ? table.provisionedThroughput().readCapacityUnits()
                : table.provisionedThroughput().writeCapacityUnits();
    }

    private record Snapshot(TableDescription selected, List<TableDescription> others, List<ScalableTarget> targets) {
    }

    private Snapshot snapshot() {
        return new Snapshot(describe(tables, TABLE), List.of(describe(tables, OTHER_TABLE),
                describe(otherOwner, TABLE), describe(otherPlace, TABLE)),
                root.describeScalableTargets(request -> request.serviceNamespace("dynamodb")).scalableTargets());
    }

    private static TableDescription describe(DynamoDbClient client, String table) {
        return client.describeTable(request -> request.tableName(table)).table();
    }

    private static void create(DynamoDbClient client, String name) {
        KeySchemaElement key = KeySchemaElement.builder().attributeName("pk").keyType("HASH").build();
        ProvisionedThroughput throughput = ProvisionedThroughput.builder()
                .readCapacityUnits(3L).writeCapacityUnits(3L).build();
        client.createTable(request -> request.tableName(name).billingMode("PROVISIONED").keySchema(key)
                .attributeDefinitions(AttributeDefinition.builder().attributeName("pk").attributeType("S").build())
                .provisionedThroughput(throughput)
                .globalSecondaryIndexes(index -> index.indexName("selected-index").keySchema(key)
                        .projection(projection -> projection.projectionType("ALL"))
                        .provisionedThroughput(throughput)));
    }
}

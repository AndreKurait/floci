package io.floci.aws.services.appconfig;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.CreateApplicationResponse;
import software.amazon.awssdk.services.appconfig.model.CreateDeploymentStrategyResponse;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * A create with tags needs {@code appconfig:TagResource} next to its own action, on the type of resource it makes in
 * the account, Region and partition of the request.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AppConfigTagOnCreateIntegrationTest {

    private static final Map<String, String> OWNED = Map.of("audit", "owned");

    @RegisterExtension
    final TestAccount account = new TestAccount();

    @ParameterizedTest
    @CsvSource({"CreateApplication,application", "CreateDeploymentStrategy,deploymentstrategy"})
    void taggedCreatesRequirePermissionOnTheirMintedResourceType(String operation, String type) {
        Creation creation = new Creation(account, operation, Region.US_EAST_1);
        String prefix = "arn:aws:appconfig:us-east-1:" + account.id() + ":";
        String resource = prefix + type + "/*";
        creation.refused(OWNED, creation.own());
        creation.refused(OWNED, creation.own(), tagging("Allow", prefix + "environment/*"));
        creation.refused(OWNED, creation.own(), tagging("Allow", resource), tagging("Deny", resource));
        creation.allowed(OWNED, creation.own(), tagging("Allow", resource));
    }

    @ParameterizedTest
    @CsvSource({"CreateApplication,application,us-east-1,aws",
            "CreateDeploymentStrategy,deploymentstrategy,us-east-1,aws",
            "CreateApplication,application,cn-north-1,aws-cn",
            "CreateDeploymentStrategy,deploymentstrategy,cn-north-1,aws-cn",
            "CreateApplication,application,us-gov-west-1,aws-us-gov",
            "CreateDeploymentStrategy,deploymentstrategy,us-gov-west-1,aws-us-gov"})
    void secondaryGrantUsesOnlyTheCreatedTypeInTheRequestScope(String operation, String type, String region,
                                                               String partition) {
        grantUsesOnlyTheCreatedTypeInTheRequestScope(account, operation, type, region, partition);
    }

    static void grantUsesOnlyTheCreatedTypeInTheRequestScope(TestAccount account, String operation, String type,
                                                             String region, String partition) {
        Creation creation = new Creation(account, operation, Region.of(region));
        String arn = "arn:%s:appconfig:%s:%s:%s/*";
        String resource = arn.formatted(partition, region, account.id(), type);
        String otherType = "application".equals(type) ? "deploymentstrategy" : "application";
        for (String other : List.of(arn.formatted(partition, region, account.id(), otherType),
                arn.formatted(partition, region, "999999999999", type),
                arn.formatted(partition, "eu-west-1", account.id(), type),
                arn.formatted("aws".equals(partition) ? "aws-cn" : "aws", region, account.id(), type))) {
            creation.refused(OWNED, creation.own(), tagging("Allow", other));
        }
        creation.allowed(OWNED, creation.own(), tagging("Allow", resource));
        creation.refused(OWNED, creation.own(), tagging("Allow", "*"), tagging("Deny", resource));
    }

    @ParameterizedTest
    @CsvSource({"CreateApplication,application", "CreateDeploymentStrategy,deploymentstrategy"})
    void requestTagsAndTagKeysConstrainBothRequiredActions(String operation, String type) {
        Creation creation = new Creation(account, operation, Region.US_EAST_1);
        String tagging = tagging("Allow", "arn:aws:appconfig:us-east-1:" + account.id() + ":" + type + "/*");
        for (List<String> policy : List.of(List.of(ifOwned(creation.own()), tagging),
                List.of(creation.own(), ifOwned(tagging)))) {
            String[] statements = policy.toArray(String[]::new);
            creation.allowed(OWNED, statements);
            creation.refused(Map.of("audit", "different"), statements);
            creation.refused(Map.of("audit", "owned", "extra", "value"), statements);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateApplication", "CreateDeploymentStrategy"})
    void anUntaggedCreateNeedsOnlyItsPrimaryAction(String operation) {
        Creation creation = new Creation(account, operation, Region.US_EAST_1);
        creation.allowed(Map.of(), creation.own());
    }

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "cn-north-1,aws-cn", "us-gov-west-1,aws-us-gov"})
    void storedApplicationTagsEnforceSignedReadDenialsAndRevocation(String regionName, String partition) {
        Region region = Region.of(regionName);
        AppConfigClient admin = account.client(AppConfigClient.builder(), region);
        String id = admin.createApplication(request -> request.name("stored-tags")).id();
        String arn = "arn:%s:appconfig:%s:%s:application/%s".formatted(partition, regionName, account.id(), id);
        admin.tagResource(request -> request.resourceArn(arn).tags(Map.of("protected", "true")));
        assertEquals(Map.of("protected", "true"),
                admin.listTagsForResource(request -> request.resourceArn(arn)).tags());
        AppConfigClient caller = account.userClient(AppConfigClient.builder(), region, policyOf("""
                {"Effect":"Allow","Action":"appconfig:GetApplication","Resource":"%1$s"},
                {"Effect":"Deny","Action":"appconfig:GetApplication","Resource":"%1$s",
                 "Condition":{"StringEquals":{"aws:ResourceTag/protected":"true"}}}""".formatted(arn)));
        denied(() -> caller.getApplication(request -> request.applicationId(id)));
        admin.untagResource(request -> request.resourceArn(arn).tagKeys("protected"));
        assertEquals(id, caller.getApplication(request -> request.applicationId(id)).id());
        admin.tagResource(request -> request.resourceArn(arn).tags(Map.of("protected", "true")));
        denied(() -> caller.getApplication(request -> request.applicationId(id)));
    }

    private static String tagging(String effect, String resource) {
        return statement(effect, "appconfig:TagResource", resource);
    }

    /** {@code statement} for requests whose only tag is {@link #OWNED}. */
    private static String ifOwned(String statement) {
        return statement.substring(0, statement.lastIndexOf('}')) + """
                ,"Condition":{"StringEquals":{"aws:RequestTag/audit":"owned"},
                              "ForAllValues:StringEquals":{"aws:TagKeys":["audit"]}}}""";
    }

    private static void denied(Executable call) {
        assertAwsError("AccessDeniedException", 403, call);
    }

    /** An operation of a user that has the statements of the case alone, and all the account has before and after. */
    private static final class Creation {
        private final TestAccount account;
        private final String operation;
        private final Region region;
        private final AppConfigClient admin;

        private Creation(TestAccount account, String operation, Region region) {
            this.account = account;
            this.operation = operation;
            this.region = region;
            admin = account.client(AppConfigClient.builder(), region);
        }

        private String own() {
            return statement("Allow", "appconfig:" + operation, "*");
        }

        private void refused(Map<String, String> tags, String... statements) {
            Map<String, Object> before = stored();
            denied(() -> create(tags, statements));
            assertEquals(before, stored());
        }

        private void allowed(Map<String, String> tags, String... statements) {
            Map<String, Object> before = stored();
            String id = create(tags, statements);
            Map<String, Object> after = stored();
            assertNotNull(after.remove(id));
            assertEquals(before, after);
        }

        private String create(Map<String, String> tags, String... statements) {
            AppConfigClient caller = account.userClient(AppConfigClient.builder(), region,
                    policyOf(String.join(",", statements)));
            String name = "tagged-" + UUID.randomUUID();
            if ("CreateApplication".equals(operation)) {
                CreateApplicationResponse created = caller.createApplication(request -> request.name(name).tags(tags));
                assertEquals(201, created.sdkHttpResponse().statusCode());
                return "application " + created.id();
            }
            CreateDeploymentStrategyResponse created = caller.createDeploymentStrategy(request -> request.name(name)
                    .deploymentDurationInMinutes(0).finalBakeTimeInMinutes(0).growthFactor(100.0f)
                    .growthType("LINEAR").replicateTo("NONE").tags(tags));
            assertEquals(201, created.sdkHttpResponse().statusCode());
            return "strategy " + created.id();
        }

        private Map<String, Object> stored() {
            Map<String, Object> stored = new HashMap<>();
            admin.listApplications(request -> { }).items().forEach(
                    item -> stored.put("application " + item.id(), item));
            admin.listDeploymentStrategies(request -> { }).items().forEach(
                    item -> stored.put("strategy " + item.id(), item));
            return stored;
        }
    }
}

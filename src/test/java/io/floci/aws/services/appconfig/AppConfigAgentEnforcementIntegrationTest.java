package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under IAM enforcement the AppConfig agent reads as the function's execution role session: a read needs
 * {@code appconfig:StartConfigurationSession} and then {@code appconfig:GetLatestConfiguration} on the configuration
 * the request names, decided by the session's own policies, and a refused read is answered 403 with nothing read.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AppConfigAgentEnforcementIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    AppConfigAgent agent;

    @Inject
    Clock clock;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    private String account;
    private String name;
    private String application;
    private String environment;
    private String settings;
    private String other;

    @BeforeEach
    void deployTwoProfiles() {
        account = Long.toString(ThreadLocalRandom.current().nextLong(790000000000L, 799999999999L));
        name = "agent-iam-" + UUID.randomUUID();
        try (AppConfigClient client = AwsTestClients.create(AppConfigClient.builder(), account, Region.US_EAST_1)) {
            application = client.createApplication(request -> request.name(name)).id();
            environment = client.createEnvironment(request -> request.applicationId(application).name("prod")).id();
            String strategy = client.createDeploymentStrategy(request -> request.name(name)
                    .deploymentDurationInMinutes(0).finalBakeTimeInMinutes(0).growthFactor(100.0F)
                    .growthType("LINEAR").replicateTo("NONE")).id();
            settings = deploy(client, strategy, "settings", "{\"limit\":7}");
            other = deploy(client, strategy, "other", "{\"limit\":9}");
        }
    }

    private String deploy(AppConfigClient client, String strategy, String profileName, String content) {
        String profile = client.createConfigurationProfile(request -> request.applicationId(application)
                .name(profileName).locationUri("hosted").type("AWS.Freeform")).id();
        int version = client.createHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(profile).contentType("application/json")
                .content(SdkBytes.fromString(content, StandardCharsets.UTF_8))).versionNumber();
        client.startDeployment(request -> request.applicationId(application).environmentId(environment)
                .configurationProfileId(profile).configurationVersion(Integer.toString(version))
                .deploymentStrategyId(strategy));
        return profile;
    }

    @Test
    void aSessionAllowedBothActionsOnTheConfigurationReadsIt() {
        AppConfigAgent.Scope function = functionWith(policy(configuration(settings), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));

        assertReads(function, "settings", "{\"limit\":7}");
    }

    @Test
    void aSessionAllowedOnlyToGetTheLatestConfigurationIsRefusedWithNothingRead() {
        AppConfigAgent.Scope function = functionWith(policy(configuration(settings), "appconfig:GetLatestConfiguration"));

        assertRefused(function, "settings");
    }

    @Test
    void aSessionAllowedOnlyOnAnotherProfileIsRefused() {
        AppConfigAgent.Scope function = functionWith(policy(configuration(other), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));

        assertRefused(function, "settings");
        assertReads(function, "other", "{\"limit\":9}");
    }

    // Catches: the agent handing out what is deployed under a key the role that reads it may not decrypt with.
    @Test
    void whatIsDeployedUnderAKeyIsReadByTheRoleThatMayDecryptIt() {
        String key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), EnforcementFixtures.auth(account, "kms"),
                "alias/" + name);
        try (AppConfigClient client = AwsTestClients.create(AppConfigClient.builder(), account, Region.US_EAST_1)) {
            client.startDeployment(request -> request.applicationId(application).environmentId(environment)
                    .configurationProfileId(settings).configurationVersion("1")
                    .deploymentStrategyId("AppConfig.AllAtOnce").kmsKeyIdentifier(key));
        }
        String reads = EnforcementFixtures.statement("Allow", "appconfig:*", configuration(settings));
        String decrypts = EnforcementFixtures.statement("Allow", "kms:Decrypt", key);
        String function = accountOf(1);
        String without = readerTrusting(function, "", EnforcementFixtures.policyOf(reads));
        AppConfigAgent.Scope through = functionIn(function, policy(without, "sts:AssumeRole"),
                Map.of("AWS_APPCONFIG_EXTENSION_ROLE_ARN", without));

        for (AppConfigAgent.Scope refused : List.of(functionWith(EnforcementFixtures.policyOf(reads)), through)) {
            AppConfigAgent.Answer answer = agent.get(refused, name, "prod", "settings", List.of(), null);
            String text = new String(answer.body(), StandardCharsets.UTF_8);
            assertEquals(400, answer.status(), text);
            assertTrue(text.contains("is not authorized to perform: kms:Decrypt on resource: " + key), text);
        }
        assertReads(functionWith(EnforcementFixtures.policyOf(reads + "," + decrypts)), "settings", "{\"limit\":7}");
        iam(account, "PutRolePolicy", "RoleName", "reader", "PolicyName", "decrypts", "PolicyDocument",
                EnforcementFixtures.policyOf(decrypts));
        assertReads(through, "settings", "{\"limit\":7}");
    }

    @Test
    void aSessionWhosePolicyIsRemovedIsRefused() {
        String roleName = "agent-" + UUID.randomUUID().toString().substring(0, 8);
        AppConfigAgent.Scope function = functionWith(roleName, policy(configuration(settings), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));
        assertReads(function, "settings", "{\"limit\":7}");

        EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(account, "iam"), "DeleteRolePolicy",
                "RoleName", roleName, "PolicyName", "p").statusCode(200);

        assertRefused(function, "settings");
    }

    @Test
    void aSessionWhoseRoleIsDeletedIsRefused() {
        String roleName = "agent-" + UUID.randomUUID().toString().substring(0, 8);
        AppConfigAgent.Scope function = functionWith(roleName, policy(configuration(settings), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));
        assertReads(function, "settings", "{\"limit\":7}");

        EnforcementFixtures.removeRole(baseUri.getPort(), EnforcementFixtures.auth(account, "iam"), roleName);

        assertRefused(function, "settings");
    }

    @Test
    void theRoleTheVariablesNameReadsInItsAccountWhenTheFunctionsRoleMayAssumeIt() {
        String function = accountOf(1);
        String reader = readerTrusting(function, "", readsSettings());
        Map<String, String> variables = Map.of("AWS_APPCONFIG_EXTENSION_ROLE_ARN", reader);

        assertReads(functionIn(function, policy(reader, "sts:AssumeRole"), variables), "settings", "{\"limit\":7}");
        assertRefused(functionIn(function, policy(reader, "sts:AssumeRole"), variables), "other");
        assertRefused(functionIn(function, readsSettings(), variables), "settings");
        assertRefused(functionIn(accountOf(2), policy(reader, "sts:AssumeRole"), variables), "settings");
    }

    @Test
    void theRolesTrustPolicySeesTheExternalIdAndTheSessionNameOfTheVariables() {
        String function = accountOf(1);
        String reader = readerTrusting(function, """
                ,"Condition":{"StringEquals":{"sts:ExternalId":"given","sts:RoleSessionName":"agent"}}""", readsSettings());
        String may = policy(reader, "sts:AssumeRole");

        assertRefused(functionIn(function, may, Map.of("AWS_APPCONFIG_EXTENSION_ROLE_ARN", reader)), "settings");
        assertReads(functionIn(function, may, Map.of("AWS_APPCONFIG_EXTENSION_ROLE_ARN", reader,
                "AWS_APPCONFIG_EXTENSION_ROLE_EXTERNAL_ID", "given",
                "AWS_APPCONFIG_EXTENSION_ROLE_SESSION_NAME", "agent")), "settings", "{\"limit\":7}");
    }

    @Test
    void aManifestsRoleIsAssumedAsTheRoleForEveryReadAndForItsConfigurationAlone() {
        String function = accountOf(1);
        String between = accountOf(2);
        String reader = readerTrusting(between, "", readsSettings());
        String first = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), between, "/", "first",
                trust(function, ""), policy(reader, "sts:AssumeRole"));
        String manifest = """
                {"%s:prod:settings":{"credentials":{"roleArn":"%s","roleExternalId":""}}}""".formatted(name, reader);
        String may = policy("*", "sts:AssumeRole");
        AppConfigAgent.Scope both = functionIn(function, may, Map.of("AWS_APPCONFIG_EXTENSION_ROLE_ARN", first,
                "AWS_APPCONFIG_EXTENSION_MANIFEST", manifest));

        assertReads(both, "settings", "{\"limit\":7}");
        assertRefused(both, "other");
        assertRefused(functionIn(function, may, Map.of("AWS_APPCONFIG_EXTENSION_MANIFEST", manifest)), "settings");
    }

    @Test
    void aDenyOfOlderSessionsStopsAReadThroughARoleAsItStopsOneWithout() {
        String function = accountOf(1);
        String reader = readerTrusting(function, "", readsSettings());
        Map<String, String> through = Map.of("AWS_APPCONFIG_EXTENSION_ROLE_ARN", reader);
        Instant yesterday = clock.instant().minus(1, ChronoUnit.DAYS);
        Instant tomorrow = clock.instant().plus(1, ChronoUnit.DAYS);

        assertRefused(functionWith(denyingSessionsBefore(tomorrow, readsSettings())), "settings");
        assertReads(functionWith(denyingSessionsBefore(yesterday, readsSettings())), "settings", "{\"limit\":7}");

        String may = policy(reader, "sts:AssumeRole");
        assertRefused(functionIn(function, denyingSessionsBefore(tomorrow, may), through), "settings");
        assertReads(functionIn(function, denyingSessionsBefore(yesterday, may), through), "settings", "{\"limit\":7}");
    }

    /** The second role is assumed with credentials the first gave just now, not with the function's older ones. */
    @Test
    void onlyTheFirstRoleIsAssumedWithTheFunctionsOwnSession() {
        String function = accountOf(1);
        String between = accountOf(2);
        String reader = readerTrusting(between, "", readsSettings());
        AppConfigAgent.Scope both = functionIn(function, policy("*", "sts:AssumeRole"),
                Map.of("AWS_APPCONFIG_EXTENSION_ROLE_ARN", "arn:aws:iam::" + between + ":role/first",
                        "AWS_APPCONFIG_EXTENSION_MANIFEST", """
                                {"%s:prod:settings":{"credentials":{"roleArn":"%s"}}}""".formatted(name, reader)));
        EnforcementFixtures.createRole(cleanup, baseUri.getPort(), between, "/", "first", trust(function, ""),
                denyingSessionsBefore(clock.instant(), policy(reader, "sts:AssumeRole")));

        assertReads(both, "settings", "{\"limit\":7}");
    }

    /** {@code policy} with the statement IAM adds to a role to revoke its sessions issued before {@code time}. */
    private static String denyingSessionsBefore(Instant time, String policy) {
        return policy.replace("\"Statement\":[", """
                "Statement":[{"Effect":"Deny","Action":"*","Resource":"*",
                  "Condition":{"DateLessThan":{"aws:TokenIssueTime":"%s"}}},""".formatted(time));
    }

    @Test
    void theFunctionsRoleMayAssumeByAManagedPolicyOfItsOwnAccount() {
        String function = accountOf(1);
        String reader = readerTrusting(function, "", readsSettings());
        String role = roleOf(function, readsSettings());
        iam(function, "AttachRolePolicy", "RoleName", role, "PolicyArn",
                managedPolicy(function, policy(reader, "sts:AssumeRole")));

        assertReads(sessionOf(function, role, Map.of("AWS_APPCONFIG_EXTENSION_ROLE_ARN", reader)), "settings",
                "{\"limit\":7}");
    }

    @Test
    void aManagedBoundaryOfTheFunctionsRoleThatLeavesOutTheAssumptionIsRefused() {
        String function = accountOf(1);
        String reader = readerTrusting(function, "", readsSettings());
        String role = roleOf(function, policy(reader, "sts:AssumeRole"));
        iam(function, "PutRolePermissionsBoundary", "RoleName", role, "PermissionsBoundary",
                managedPolicy(function, readsSettings()));

        assertRefused(sessionOf(function, role, Map.of("AWS_APPCONFIG_EXTENSION_ROLE_ARN", reader)), "settings");
    }

    private void iam(String owner, String action, String... parameters) {
        EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(owner, "iam"), action, parameters)
                .statusCode(200);
    }

    private String managedPolicy(String owner, String document) {
        String authorization = EnforcementFixtures.auth(owner, "iam");
        String name = "agent-" + UUID.randomUUID().toString().substring(0, 8);
        String arn = EnforcementFixtures.query(baseUri.getPort(), authorization, "CreatePolicy", "PolicyName", name,
                "PolicyDocument", document).statusCode(200).extract()
                .path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(), authorization, arn));
        return arn;
    }

    /** An account of this test other than the one that holds the configurations. */
    private String accountOf(int number) {
        return Long.toString(Long.parseLong(account) - 10_000_000_000L * number);
    }

    private static String trust(String trusted, String condition) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                  "Action":"sts:AssumeRole"%s}]}""".formatted(trusted, condition);
    }

    private String readsSettings() {
        return policy(configuration(settings), "appconfig:StartConfigurationSession", "appconfig:GetLatestConfiguration");
    }

    /** A role of the configurations' account that {@code trusted} may assume, with {@code policy}. */
    private String readerTrusting(String trusted, String condition, String policy) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), account, "/", "reader",
                trust(trusted, condition), policy);
    }

    /** A function of {@code functionAccount} whose execution role holds {@code policy}, set up by {@code variables}. */
    private AppConfigAgent.Scope functionIn(String functionAccount, String policy, Map<String, String> variables) {
        return sessionOf(functionAccount, roleOf(functionAccount, policy), variables);
    }

    /** The name of a new execution role of {@code owner} that holds {@code policy} inline. */
    private String roleOf(String owner, String policy) {
        String name = "agent-" + UUID.randomUUID().toString().substring(0, 8);
        EnforcementFixtures.createRole(cleanup, baseUri.getPort(), owner, "/", name, policy);
        return name;
    }

    private AppConfigAgent.Scope sessionOf(String owner, String roleName, Map<String, String> variables) {
        return new AppConfigAgent.Scope(owner, REGION, "arn:aws:lambda:" + REGION + ":" + owner + ":function:reader",
                EnforcementFixtures.assumeRole(baseUri.getPort(), owner, "arn:aws:iam::" + owner + ":role/" + roleName)
                        .accessKeyId(), variables);
    }

    @Test
    void aFunctionWithNoExecutionRoleSessionIsRefusedBeforeAnyRead() {
        AppConfigAgent.Scope function = function(null);

        assertRefused(function, "settings");
    }

    private String configuration(String profile) {
        return "arn:aws:appconfig:" + REGION + ":" + account + ":application/" + application + "/environment/"
                + environment + "/configuration/" + profile;
    }

    private static String policy(String resource, String... actions) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["%s"],"Resource":"%s"}]}"""
                .formatted(String.join("\",\"", actions), resource);
    }

    private AppConfigAgent.Scope functionWith(String policy) {
        return functionWith("agent-" + UUID.randomUUID().toString().substring(0, 8), policy);
    }

    /** A function whose execution role {@code roleName} holds {@code policy}, in a session of it. */
    private AppConfigAgent.Scope functionWith(String roleName, String policy) {
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), account, "/", roleName, policy);
        return function(EnforcementFixtures.assumeRole(baseUri.getPort(), account, roleArn).accessKeyId());
    }

    private AppConfigAgent.Scope function(String accessKeyId) {
        return new AppConfigAgent.Scope(account, REGION, "arn:aws:lambda:" + REGION + ":" + account + ":function:reader",
                accessKeyId);
    }

    private void assertReads(AppConfigAgent.Scope function, String profile, String expected) {
        AppConfigAgent.Answer answer = agent.get(function, name, "prod", profile, List.of(), null);
        assertEquals("200 " + expected, answer.status() + " " + new String(answer.body(), StandardCharsets.UTF_8));
    }

    private void assertRefused(AppConfigAgent.Scope function, String profile) {
        AppConfigAgent.Answer answer = agent.get(function, name, "prod", profile, List.of(), null);
        assertEquals("403 ", answer.status() + " " + new String(answer.body(), StandardCharsets.UTF_8));
    }
}

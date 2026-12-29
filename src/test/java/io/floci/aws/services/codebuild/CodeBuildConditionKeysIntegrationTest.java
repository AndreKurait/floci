package io.floci.aws.services.codebuild;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * What a policy says of the settings of a build and of its project: the examples of the AWS CodeBuild user guide's page
 * on condition keys, and one of each kind of setting. A build is asked for on a project that is not there, so a request
 * the policy allows is answered without one and starts none.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeBuildConditionKeysIntegrationTest {

    private static final String ACCOUNT = "868799000004";

    @TestHTTPResource
    URI baseUri;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** "This policy does not allow the caller to override the buildspec in the buildspecOverride field." */
    @Test
    void aCallerThatMayNotOverrideTheBuildspecStartsTheProjectsOwnBuildAlone() {
        CodeBuildRequests caller = caller(statement("Allow", "codebuild:StartBuild", "*"),
                deny("StartBuild", "{\"Null\": {\"codebuild:source.buildspec\": \"false\"}}"));

        assertRefused(caller, "\"buildspecOverride\": \"version: 0.2\"");
        assertRefused(caller, "\"buildspecOverride\": \"other.yml\", \"imageOverride\": \"a\"");
        assertAllowed(caller, "\"imageOverride\": \"a\"");
        assertAllowed(caller, "\"buildspecOverride\": \"\"");
    }

    /**
     * "This policy allows the caller to override the STAGE environment variable to be either BETA or GAMMA. It also
     * explicitly denies overriding STAGE to be PRODUCTION".
     */
    @Test
    void aCallerSetsAVariableToTheValuesItsPolicyNamesAlone() {
        CodeBuildRequests caller = caller("""
                {"Effect": "Allow", "Action": ["codebuild:StartBuild"], "Resource": "*",
                 "Condition": {"ForAnyValue:StringEquals": {
                   "codebuild:environment.environmentVariables/STAGE.value": ["BETA", "GAMMA"]}}}""", """
                {"Effect": "Deny", "Action": ["codebuild:StartBuild"], "Resource": "*",
                 "Condition": {"StringEquals": {
                     "codebuild:environment.environmentVariables/STAGE.value": "PRODUCTION"},
                   "ForAnyValue:StringEquals": {
                     "codebuild:environment.environmentVariables.name": ["MY_APP_VERSION"]}}}""");

        assertAllowed(caller, variables("STAGE", "BETA"));
        assertRefused(caller, variables("STAGE", "PRODUCTION"));
        assertRefused(caller, variables("OTHER", "BETA"));
        assertRefused(caller, "\"imageOverride\": \"a\"");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Bool | environment.privilegedMode | true | "privilegedModeOverride": true | "privilegedModeOverride": false
            StringLike | environment.image | *denied | "imageOverride": "denied" | "imageOverride": "a"
            StringLike | environment.type | WINDOWS* | "environmentTypeOverride": "WINDOWS_CONTAINER" \
            | "environmentTypeOverride": "LINUX_CONTAINER"
            StringLike | serviceRole | *denied | "serviceRoleOverride": "arn:aws:iam::868799000004:role/denied" \
            | "serviceRoleOverride": ""
            StringLike | source.location | *denied* | "sourceLocationOverride": "https://github.com/denied/a.git" \
            | "sourceLocationOverride": "https://github.com/a/a.git"
            StringLike | source.auth.type | OAUTH | "sourceAuthOverride": {"type": "OAUTH"} \
            | "sourceTypeOverride": "GITHUB"
            StringLike | artifacts.location | denied | "artifactsOverride": {"type": "S3", "location": "denied"} \
            | "artifactsOverride": {"type": "S3", "location": "a"}
            StringLike | logsConfig.s3Logs.location | denied* \
            | "logsConfigOverride": {"s3Logs": {"status": "ENABLED", "location": "denied/logs"}} \
            | "logsConfigOverride": {"s3Logs": {"status": "ENABLED", "location": "a/logs"}}
            StringLike | secondarySources/second.location | *denied | "secondarySourcesOverride": \
            [{"type": "S3", "sourceIdentifier": "second", "location": "denied"}] | "secondarySourcesOverride": \
            [{"type": "S3", "sourceIdentifier": "third", "location": "denied"}]
            Null | secondarySources.buildspec | false | "secondarySourcesOverride": \
            [{"type": "S3", "sourceIdentifier": "a", "location": "a"}, \
            {"type": "S3", "sourceIdentifier": "b", "location": "b", "buildspec": "b.yml"}] | \
            "secondarySourcesOverride": [{"type": "S3", "sourceIdentifier": "a", "location": "a"}]
            Null | logsConfig | false | "logsConfigOverride": {} | "sourceVersion": "main"
            Null | source | false | "insecureSslOverride": false | "sourceVersion": "main"
            Null | environment | false | "privilegedModeOverride": false | "sourceVersion": "main"
            """)
    void aSettingThatABuildOverridesIsCheckedAsTheProjectsIs(String operator, String key, String value,
                                                             String refused, String allowed) {
        CodeBuildRequests caller = caller(statement("Allow", "codebuild:StartBuild", "*"),
                deny("StartBuild", "{\"" + operator + "\": {\"codebuild:" + key + "\": \"" + value + "\"}}"));

        assertRefused(caller, refused);
        assertAllowed(caller, allowed);
    }

    /** The guide's "Prevent unauthorized modifications to project buildspec", of the project itself. */
    @Test
    void aProjectIsMadeAndChangedWithTheRoleAndWithoutTheBuildspecItsPolicyNames() {
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                EnforcementFixtures.uniqueName("codebuild-keys-"), serviceTrust("codebuild.amazonaws.com"),
                policyOf(statement("Allow", "logs:*", "*")));
        CodeBuildRequests caller = caller(statement("Allow", "iam:PassRole", "*"), """
                {"Effect": "Allow", "Action": ["codebuild:CreateProject", "codebuild:UpdateProject"], "Resource": "*",
                 "Condition": {"StringEquals": {"codebuild:serviceRole": "%s"}}}""".formatted(role),
                deny("*Project", "{\"Null\": {\"codebuild:source.buildspec\": \"false\"}}"));
        String name = EnforcementFixtures.uniqueName("keys-");
        String project = """
                {"name": "%s", "serviceRole": "%s", "source": {"type": "NO_SOURCE"%s},
                 "artifacts": {"type": "NO_ARTIFACTS"}, "environment": {"type": "LINUX_CONTAINER",
                 "image": "aws/codebuild/standard:7.0", "computeType": "BUILD_GENERAL1_SMALL"}}""";
        String buildspec = ", \"buildspec\": \"version: 0.2\"";

        cleanup.register(() -> CodeBuildRequests.of(ACCOUNT).call("DeleteProject", "{\"name\": \"" + name + "\"}"));

        for (String action : new String[] {"CreateProject", "UpdateProject"}) {
            assertRefused(caller.call(action, project.formatted(name, role, buildspec)), action);
            assertRefused(caller.call(action, project.formatted(name, role + "-other", "")), action);
            caller.call(action, project.formatted(name, role, "")).statusCode(200);
        }
        assertRefused(caller.call("UpdateProject", "{\"name\": \"" + name + "\"}"), "UpdateProject");
    }

    /** A policy that requires a setting requires it of a stack's project, when it is made and when it is updated. */
    @Test
    void aStackMakesAndUpdatesAProjectOnlyWithTheSettingItsPolicyRequires() {
        String authorization = auth(user(statement("Allow", "cloudformation:*", "*"),
                statement("Allow", "iam:PassRole", "*"), statement("Allow", "codebuild:DeleteProject", "*"), """
                {"Effect": "Allow", "Action": ["codebuild:CreateProject", "codebuild:UpdateProject"], "Resource": "*",
                 "Condition": {"Null": {"codebuild:cache": "false"}}}"""), "cloudformation");
        String cached = "\"Cache\": {\"Type\": \"LOCAL\", \"Modes\": [\"LOCAL_SOURCE_CACHE\"]}, ";
        String without = EnforcementFixtures.uniqueName("no-cache-");
        String with = EnforcementFixtures.uniqueName("cache-");
        for (String stack : new String[] {without, with}) {
            cleanup.register(() -> CfnStackWaits.deleteStack(stack, auth(ACCOUNT, "cloudformation")));
        }

        CfnRequests.deploy("CreateStack", without, project(""), authorization, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(without, authorization),
                containsString("is not authorized to perform: codebuild:CreateProject"));

        CfnRequests.deploy("CreateStack", with, project(cached), authorization, "CREATE_COMPLETE");
        CfnRequests.deploy("UpdateStack", with, project(cached + "\"Description\": \"a\", "), authorization,
                "UPDATE_COMPLETE");
        CfnRequests.deploy("UpdateStack", with, project("\"Description\": \"a\", "), authorization,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(with, authorization),
                containsString("is not authorized to perform: codebuild:UpdateProject"));
    }

    private static String project(String settings) {
        return """
                {"Resources": {"Project": {"Type": "AWS::CodeBuild::Project", "Properties": {%s
                 "ServiceRole": "arn:aws:iam::%s:role/build", "Artifacts": {"Type": "NO_ARTIFACTS"},
                 "Source": {"Type": "NO_SOURCE", "BuildSpec": "version: 0.2"},
                 "Environment": {"Type": "LINUX_CONTAINER", "Image": "aws/codebuild/standard:7.0",
                 "ComputeType": "BUILD_GENERAL1_SMALL"}}}}}"""
                .formatted(settings, ACCOUNT);
    }

    private static String variables(String name, String value) {
        return "\"environmentVariablesOverride\": [{\"name\": \"" + name + "\", \"value\": \"" + value + "\"}]";
    }

    private static String deny(String action, String condition) {
        return "{\"Effect\": \"Deny\", \"Action\": \"codebuild:" + action + "\", \"Resource\": \"*\", \"Condition\": "
                + condition + "}";
    }

    private CodeBuildRequests caller(String... statements) {
        return CodeBuildRequests.of(user(statements));
    }

    /** The access key of a new user with {@code statements}. */
    private String user(String... statements) {
        String name = EnforcementFixtures.uniqueName("codebuild-keys-");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), name, "inline",
                policyOf(String.join(",", statements)));
        return key;
    }

    private static ValidatableResponse start(CodeBuildRequests caller, String overrides) {
        return caller.call("StartBuild", "{\"projectName\": \"no-such-project\", " + overrides + "}");
    }

    private static void assertRefused(CodeBuildRequests caller, String overrides) {
        assertRefused(start(caller, overrides), "StartBuild");
    }

    private static void assertRefused(ValidatableResponse response, String action) {
        response.statusCode(400).body(containsString("is not authorized to perform: codebuild:" + action));
    }

    private static void assertAllowed(CodeBuildRequests caller, String overrides) {
        start(caller, overrides).statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
    }
}

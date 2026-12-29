package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.LambdaFunctionFixtures;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackResourceSummary;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionConfiguration;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CFN version deletion reaches native qualified deletion while preserving unrelated functions and versions. */
@QuarkusTest
@Timeout(120)
class CloudFormationLambdaVersionDeletionSdkTest {
    private static final String STACK = "lambda-version";
    private static final String FUNCTION = "versioned";
    private static final String CHILD = "versioned-child";
    private static final String VERSION = """
            "Version":{"Type":"AWS::Lambda::Version",%s"Properties":{"FunctionName":"versioned"}}""";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount otherAccount = new TestAccount();

    @ParameterizedTest
    @ValueSource(strings = {"", "\"DeletionPolicy\":\"Delete\",\"UpdateReplacePolicy\":\"Retain\","})
    void deletionRemovesOnlyTheStackVersionFromAnExternalFunction(String policy) {
        Scope scope = scope();
        String other = scope.seedVersion();
        scope.alias("keep", other);
        String version = scope.createVersion(policy);
        assertNotEquals(other, version);
        FunctionConfiguration latest = scope.configuration("$LATEST");
        FunctionConfiguration kept = scope.configuration(other);

        scope.delete();

        scope.assertVersionMissing(FUNCTION, version);
        assertEquals(latest, scope.configuration("$LATEST"));
        assertEquals(kept, scope.configuration(other));
        assertEquals(other, scope.aliasedVersion("keep"));
    }

    @Test
    void retainedParentFunctionSurvivesWhileItsDefaultDeleteVersionIsRemoved() {
        Scope scope = scope();
        scope.create("""
                {"Resources":{
                  "Function":{"Type":"AWS::Lambda::Function","DeletionPolicy":"Retain","Properties":{
                    "FunctionName":"%s","Runtime":"python3.12","Handler":"index.handler","Role":"%s",
                    "Code":{"ZipFile":"def handler(event, context):\\n    return 'owned'\\n"}}},
                  "Version":{"Type":"AWS::Lambda::Version","Properties":{"FunctionName":{"Ref":"Function"}}}}}
                """.formatted(CHILD, scope.role()), "CREATE_COMPLETE");
        String version = scope.version();
        FunctionConfiguration latest = scope.configuration(CHILD, "$LATEST");

        assertEvent(scope.delete(), "Function", "DELETE_SKIPPED");

        scope.assertVersionMissing(CHILD, version);
        assertEquals(latest, scope.configuration(CHILD, "$LATEST"));
    }

    @Test
    void retainedVersionStaysPublishedAfterStackDeletion() {
        Scope scope = scope();
        String version = scope.createVersion("\"DeletionPolicy\":\"Retain\",");
        FunctionConfiguration before = scope.configuration(version);

        assertEvent(scope.delete(), "Version", "DELETE_SKIPPED");

        assertEquals(before, scope.configuration(version));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\"DeletionPolicy\":\"Retain\","})
    void removingTheVersionFromTheTemplateHonorsItsDeletionPolicy(String policy) {
        Scope scope = scope();
        String anchor = """
                "Anchor":{"Type":"AWS::Lambda::Alias","Properties":{
                "FunctionName":"%s","Name":"anchor","FunctionVersion":"%s"}}""".formatted(FUNCTION, scope.seedVersion());
        scope.create(template(VERSION.formatted(policy), anchor), "CREATE_COMPLETE");
        String version = scope.version();
        FunctionConfiguration before = scope.configuration(version);

        String stackId = CfnStackWaits.updateStack(scope.cfn(), STACK, template(anchor), "UPDATE_COMPLETE").stackId();

        if (policy.isEmpty()) {
            scope.assertVersionMissing(FUNCTION, version);
        } else {
            assertEquals(before, scope.configuration(version));
        }
        assertEvent(scope.events(stackId), "Version", policy.isEmpty() ? "DELETE_COMPLETE" : "DELETE_SKIPPED");
        assertEquals(List.of("Anchor"), scope.cfn().listStackResources(request -> request.stackName(stackId))
                .stackResourceSummaries().stream().map(StackResourceSummary::logicalResourceId).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\"DeletionPolicy\":\"RetainExceptOnCreate\","})
    void failedCreateRollsBackThePublishedVersion(String policy) {
        Scope scope = scope();
        Set<String> versions = scope.versions(FUNCTION);

        List<StackEvent> events = scope.create(template(VERSION.formatted(policy), """
                "Failure":{"Type":"AWS::Logs::LogStream","DependsOn":"Version","Properties":{
                "LogGroupName":"/missing","LogStreamName":"missing"}}"""), "ROLLBACK_COMPLETE");

        assertEvent(events, "Version", "CREATE_COMPLETE");
        assertEvent(events, "Failure", "CREATE_FAILED");
        assertEvent(events, "Version", "DELETE_COMPLETE");
        assertEquals(versions, scope.versions(FUNCTION), "Rollback must remove its published version");
    }

    @Test
    void stackAliasIsDeletedBeforeTheVersionItReferences() {
        Scope scope = scope();
        scope.create(template(VERSION.formatted(""), """
                "Alias":{"Type":"AWS::Lambda::Alias","Properties":{"FunctionName":"%s","Name":"stack-alias",
                "FunctionVersion":{"Fn::GetAtt":["Version","Version"]}}}""".formatted(FUNCTION)), "CREATE_COMPLETE");
        String version = scope.version();
        assertEquals(version, scope.aliasedVersion("stack-alias"));

        List<StackEvent> deleted = scope.delete();

        // The newest event is the first one.
        assertTrue(assertEvent(deleted, "Alias", "DELETE_COMPLETE")
                > assertEvent(deleted, "Version", "DELETE_IN_PROGRESS"), deleted.toString());
        AwsSdkErrors.assertAwsError("ResourceNotFoundException", 404, () -> scope.aliasedVersion("stack-alias"));
        scope.assertVersionMissing(FUNCTION, version);
        scope.configuration(scope.seedVersion());
    }

    @Test
    void externalAliasBlocksNativeAndStackDeletionUntilTheAliasIsRemoved() {
        Scope scope = scope();
        String version = scope.createVersion("");
        scope.alias("external", version);
        FunctionConfiguration before = scope.configuration(version);
        AwsSdkErrors.assertAwsError("ResourceConflictException", 409, () -> scope.deleteVersion(version));

        scope.cfn().deleteStack(request -> request.stackName(STACK));
        String stackId = CfnStackWaits.awaitStatus(scope.cfn(), STACK, "DELETE_FAILED").stackId();

        assertEvent(scope.events(stackId), "Version", "DELETE_FAILED");
        assertEquals(before, scope.configuration(version));
        assertEquals(version, scope.aliasedVersion("external"));
        scope.lambda().deleteAlias(request -> request.functionName(FUNCTION).name("external"));
        scope.delete();
        scope.assertVersionMissing(FUNCTION, version);
    }

    @Test
    void anAlreadyDeletedVersionAllowsIdempotentStackDeletion() {
        Scope scope = scope();
        String version = scope.createVersion("");
        scope.deleteVersion(version);
        scope.assertVersionMissing(FUNCTION, version);

        scope.delete();

        assertEquals(Set.of("$LATEST", scope.seedVersion()), scope.versions(FUNCTION));
    }

    @Test
    void sameNamedFunctionsAndVersionsInOtherAccountsAndRegionsRemainUnchanged() {
        Scope owner = scope();
        String version = owner.createVersion("");
        List<Scope> others = List.of(scope(otherAccount, Region.US_EAST_1), scope(account, Region.US_WEST_2));
        others.forEach(other -> assertEquals(version, other.createVersion("")));
        List<FunctionConfiguration> before = others.stream().map(other -> other.configuration(version)).toList();

        owner.delete();

        owner.assertVersionMissing(FUNCTION, version);
        assertEquals(before, others.stream().map(other -> other.configuration(version)).toList());
    }

    private static String template(String... resources) {
        return "{\"Resources\":{" + String.join(",", resources) + "}}";
    }

    /** The place of the event in {@code events}. */
    private static int assertEvent(List<StackEvent> events, String logical, String status) {
        for (int index = 0; index < events.size(); index++) {
            StackEvent event = events.get(index);
            if (logical.equals(event.logicalResourceId()) && status.equals(event.resourceStatusAsString())) {
                return index;
            }
        }
        throw new AssertionError("Missing " + logical + " " + status + ": " + events);
    }

    private Scope scope() {
        return scope(account, Region.US_EAST_1);
    }

    /** An account's Region with the function, a version of its first code, and other code in $LATEST. */
    private static Scope scope(TestAccount account, Region region) {
        LambdaClient lambda = account.client(LambdaClient.builder(), region);
        String role = account.client(IamClient.builder(), region).createRole(request -> request
                .roleName(FUNCTION + "-" + region.id())
                .assumeRolePolicyDocument(IamTestPolicies.LAMBDA_TRUST_POLICY)).role().arn();
        LambdaFunctionFixtures.createNodeJsFunction(lambda, FUNCTION, role, "exports.handler = async () => 'seed';");
        awaitReady(lambda);
        String seed = lambda.publishVersion(request -> request.functionName(FUNCTION)).version();
        lambda.updateFunctionCode(request -> request.functionName(FUNCTION).zipFile(SdkBytes.fromByteArray(
                LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'stack';"))));
        awaitReady(lambda);
        return new Scope(account.client(CloudFormationClient.builder(), region), lambda, role, seed);
    }

    private static void awaitReady(LambdaClient lambda) {
        await().until(() -> lambda.getFunction(request -> request.functionName(FUNCTION)).configuration(),
                current -> "Active".equals(current.stateAsString())
                        && !"InProgress".equals(current.lastUpdateStatusAsString()));
    }

    private record Scope(CloudFormationClient cfn, LambdaClient lambda, String role, String seedVersion) {

        /** Creates the stack with the version alone and returns the version's number. */
        private String createVersion(String policy) {
            create(template(VERSION.formatted(policy)), "CREATE_COMPLETE");
            return version();
        }

        private List<StackEvent> create(String template, String expected) {
            return events(CfnStackWaits.createStack(cfn, STACK, template, expected).stackId());
        }

        private List<StackEvent> delete() {
            String stackId = cfn.describeStacks(request -> request.stackName(STACK)).stacks().getFirst().stackId();
            CfnStackWaits.deleteStack(cfn, STACK);
            await().untilAsserted(() -> assertEquals("Stack with id " + STACK + " does not exist",
                    AwsSdkErrors.assertAwsError("ValidationError", 400, () ->
                            cfn.describeStacks(request -> request.stackName(STACK))).awsErrorDetails().errorMessage()));
            return events(stackId);
        }

        private List<StackEvent> events(String stackId) {
            return cfn.describeStackEventsPaginator(request -> request.stackName(stackId)).stackEvents().stream().toList();
        }

        /** The number of the version the stack published. */
        private String version() {
            String arn = cfn.describeStackResource(request -> request.stackName(STACK).logicalResourceId("Version"))
                    .stackResourceDetail().physicalResourceId();
            assertTrue(arn.matches("arn:.*:lambda:.*:[0-9]+"), arn);
            return arn.substring(arn.lastIndexOf(':') + 1);
        }

        private void alias(String name, String version) {
            lambda.createAlias(request -> request.functionName(FUNCTION).name(name).functionVersion(version));
        }

        private String aliasedVersion(String alias) {
            return lambda.getAlias(request -> request.functionName(FUNCTION).name(alias)).functionVersion();
        }

        private void deleteVersion(String version) {
            lambda.deleteFunction(request -> request.functionName(FUNCTION).qualifier(version));
        }

        private FunctionConfiguration configuration(String version) {
            return configuration(FUNCTION, version);
        }

        private FunctionConfiguration configuration(String function, String version) {
            return lambda.getFunction(request -> request.functionName(function).qualifier(version)).configuration();
        }

        private Set<String> versions(String function) {
            return lambda.listVersionsByFunctionPaginator(request -> request.functionName(function)).versions()
                    .stream().map(FunctionConfiguration::version).collect(Collectors.toSet());
        }

        private void assertVersionMissing(String function, String version) {
            AwsSdkErrors.assertAwsError("ResourceNotFoundException", 404, () -> configuration(function, version));
            assertFalse(versions(function).contains(version));
        }
    }
}

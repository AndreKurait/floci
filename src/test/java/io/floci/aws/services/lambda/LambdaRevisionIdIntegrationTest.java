package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaFunctionFixtures;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.GetAliasResponse;
import software.amazon.awssdk.services.lambda.model.PreconditionFailedException;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A write that names a {@code RevisionId} changes nothing once another one is the latest, as AWS's own checks record
 * it (aws/aws-emulator-evaluation-suite, {@code wire/lambda/lam-err-revision-id-permissions.json},
 * {@code wire/lambda/lam-err-revision-id-function-mutations.json},
 * {@code behavioral/lambda/check_alias_revisionid_precondition.py}).
 */
@QuarkusTest
class LambdaRevisionIdIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String STALE = "The Revision Id provided does not match the latest Revision Id. Call the %s "
            + "API to retrieve the latest Revision Id";

    @TestHTTPResource("/")
    URI endpoint;

    private LambdaClient lambda;
    private String function;

    @BeforeEach
    void createFunction() {
        lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        function = "revision-" + UUID.randomUUID().toString().substring(0, 8);
        LambdaFunctionFixtures.createNodeJsFunction(lambda, function, "arn:aws:iam::" + ACCOUNT + ":role/lambda-role");
    }

    @AfterEach
    void deleteFunction() {
        lambda.deleteFunction(r -> r.functionName(function));
        lambda.close();
    }

    @Test
    void aPermissionIsAddedAndRemovedOnlyForThePoliciesLatestRevision() {
        refused("GetPolicy", () -> allow("first", null, UUID.randomUUID().toString()));
        allow("first", null, null);
        String first = policyRevision(null);

        refused("GetPolicy", () -> allow("second", null, UUID.randomUUID().toString()));
        assertEquals(first, policyRevision(null));
        assertFalse(policy().contains("second"));
        allow("second", null, first);
        String second = policyRevision(null);
        assertNotEquals(first, second);

        refused("GetPolicy", () -> lambda.removePermission(r -> r.functionName(function).statementId("first")
                .revisionId(first)));
        assertTrue(policy().contains("first"));
        assertEquals(second, policyRevision(null));

        // The function and the policy of another qualifier change without moving this policy's revision.
        lambda.updateFunctionConfiguration(r -> r.functionName(function).timeout(7));
        lambda.publishVersion(r -> r.functionName(function));
        allow("first", "1", null);
        assertNotEquals(second, policyRevision("1"));
        lambda.removePermission(r -> r.functionName(function).statementId("first").revisionId(second));
        assertFalse(policy().contains("first"));
        assertNotEquals(second, policyRevision(null));
    }

    @Test
    void anAliasIsUpdatedOnlyForItsLatestRevision() {
        lambda.publishVersion(r -> r.functionName(function));
        String first = lambda.createAlias(r -> r.functionName(function).name("live").functionVersion("1")
                .description("one")).revisionId();
        String second = lambda.updateAlias(r -> r.functionName(function).name("live").description("two")
                .revisionId(first)).revisionId();
        assertNotEquals(first, second);

        refused("GetFunction/GetAlias", () -> lambda.updateAlias(r -> r.functionName(function).name("live")
                .description("three").revisionId(first)));

        GetAliasResponse alias = lambda.getAlias(r -> r.functionName(function).name("live"));
        assertEquals("two", alias.description());
        assertEquals(second, alias.revisionId());
    }

    @Test
    void aVersionIsPublishedOnlyForTheFunctionsLatestRevision() {
        String first = lambda.getFunctionConfiguration(r -> r.functionName(function)).revisionId();
        String second = lambda.updateFunctionConfiguration(r -> r.functionName(function).timeout(7)).revisionId();

        refused("GetFunction/GetAlias", () -> lambda.publishVersion(r -> r.functionName(function).revisionId(first)));

        assertEquals(1, lambda.listVersionsByFunction(r -> r.functionName(function)).versions().size());
        assertEquals("1", lambda.publishVersion(r -> r.functionName(function).revisionId(second)).version());
    }

    @Test
    void aPublishedVersionGivesTheFunctionANewRevisionButNoChangeToPublish() {
        String written = lambda.getFunctionConfiguration(r -> r.functionName(function)).revisionId();
        assertEquals("1", lambda.publishVersion(r -> r.functionName(function).revisionId(written)).version());
        String published = lambda.getFunctionConfiguration(r -> r.functionName(function)).revisionId();
        assertNotEquals(written, published);

        refused("GetFunction/GetAlias", () -> lambda.publishVersion(r -> r.functionName(function).revisionId(written)));
        refused("GetFunction/GetAlias", () -> lambda.updateFunctionConfiguration(r -> r.functionName(function)
                .timeout(7).revisionId(written)));

        // Nothing has changed since version 1, so there is no other one and the revision stays.
        assertEquals("1", lambda.publishVersion(r -> r.functionName(function).revisionId(published)).version());
        assertEquals(published, lambda.getFunctionConfiguration(r -> r.functionName(function)).revisionId());

        lambda.updateFunctionConfiguration(r -> r.functionName(function).timeout(7).revisionId(published));
        assertEquals("2", lambda.publishVersion(r -> r.functionName(function)).version());
    }

    private void allow(String statement, String qualifier, String revision) {
        lambda.addPermission(r -> r.functionName(function).qualifier(qualifier).statementId(statement)
                .action("lambda:InvokeFunction").principal("s3.amazonaws.com").sourceAccount(ACCOUNT)
                .revisionId(revision));
    }

    private String policyRevision(String qualifier) {
        return lambda.getPolicy(r -> r.functionName(function).qualifier(qualifier)).revisionId();
    }

    private String policy() {
        return lambda.getPolicy(r -> r.functionName(function)).policy();
    }

    private static void refused(String reader, Runnable call) {
        PreconditionFailedException refusal = assertThrows(PreconditionFailedException.class, call::run);
        assertEquals(412, refusal.statusCode());
        assertEquals(STALE.formatted(reader), refusal.awsErrorDetails().errorMessage());
    }
}

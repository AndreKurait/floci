package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A custom resource sends its function or topic a request only where the stack's role, or the caller of the operation,
 * may invoke that function or publish to that topic itself, for another account's with the policy of the function or
 * the topic. Nothing is sent otherwise.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationCustomResourceAccessIntegrationTest extends AnotherAccountsFunctionFixture {

    private enum Provider {
        FUNCTION("lambda:InvokeFunction"), TOPIC("sns:Publish");

        private final String action;

        Provider(String action) {
            this.action = action;
        }
    }

    private static final String STACKS = allow("cloudformation:*", "iam:PassRole");
    private static final String REQUESTS = allow("lambda:InvokeFunction", "sns:Publish");

    @InjectSpy
    LambdaService functions;

    @InjectSpy
    SnsService topics;

    private SnsClient theirTopics;
    private SnsClient ownTopics;
    private String token;
    private CustomResourceProbe probe;

    @BeforeEach
    void bothAccountsHaveATopicOfThatName() {
        theirTopics = topicOf(owner);
        ownTopics = topicOf(account);
        share(Provider.TOPIC, false);
    }

    @AfterEach
    void closeTopicClients() {
        theirTopics.close();
        ownTopics.close();
    }

    @ParameterizedTest
    @EnumSource
    void nothingIsSentForACallerWithStackRightsAlone(Provider provider) {
        serve(provider, account);

        assertCreateRefused(caller(STACKS), template("1"), provider.action, "on resource: " + token);

        assertRequests();
    }

    @ParameterizedTest
    @EnumSource
    void aCallerWithTheRightCreatesUpdatesAndDeletes(Provider provider) {
        serve(provider, account);
        Map<String, String> caller = caller(STACKS, REQUESTS);

        deploy("CreateStack", caller, template("1"), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, template("2"), "UPDATE_COMPLETE");
        deleteStack(caller);

        assertRequests("Create:1", "Update:2", "Delete:2");
    }

    @ParameterizedTest
    @EnumSource
    void aRefusedUpdateIsRolledBackWithNothingSent(Provider provider) {
        serve(provider, account);
        deploy("CreateStack", caller(STACKS, REQUESTS), template("1"), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS), template("2"), "UPDATE_ROLLBACK_COMPLETE");

        assertRefused(provider, "UPDATE_FAILED");
        assertRequests("Create:1");
        deploy("UpdateStack", caller(STACKS, REQUESTS), template("3"), "UPDATE_COMPLETE");
        assertRequests("Create:1", "Update:3");
        assertEquals("1", probe.events().getLast().path("OldResourceProperties").path("Revision").asString());
    }

    @ParameterizedTest
    @EnumSource
    void aRefusedDeleteLeavesTheResourceDeleteFailed(Provider provider) {
        serve(provider, account);
        deploy("CreateStack", caller(STACKS, REQUESTS), template("1"), "CREATE_COMPLETE");

        cfn("DeleteStack", caller(STACKS)).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));

        assertRefused(provider, "DELETE_FAILED");
        assertRequests("Create:1");
        deleteStack(caller(STACKS, REQUESTS));
        assertRequests("Create:1", "Delete:1");
    }

    @ParameterizedTest
    @EnumSource
    void anotherAccountsProviderHasToAllowTheCallerToo(Provider provider) {
        serve(provider, owner);

        assertCreateRefused(caller(STACKS, REQUESTS), template("1"), provider.action, "on resource: " + token);
        assertRequests();
    }

    @ParameterizedTest
    @EnumSource
    void whatAnotherAccountAllowsIsNotEnoughForACallerWithoutTheRight(Provider provider) {
        serve(provider, owner);
        share(provider, true);

        assertCreateRefused(caller(STACKS), template("1"), provider.action, "on resource: " + token);
        assertRequests();
    }

    @ParameterizedTest
    @EnumSource
    void anotherAccountsProviderServesACallerBothAllow(Provider provider) {
        serve(provider, owner);
        share(provider, true);
        Map<String, String> caller = caller(STACKS, REQUESTS);

        deploy("CreateStack", caller, template("1"), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, template("2"), "UPDATE_COMPLETE");
        deleteStack(caller);

        assertRequests("Create:1", "Update:2", "Delete:2");
    }

    /** The undo stays owed: ContinueUpdateRollback sends it once it may be. */
    @ParameterizedTest
    @EnumSource
    void aRefusedUndoOfAnUpdateFailsTheRollback(Provider provider) {
        serve(provider, owner);
        share(provider, true);
        Map<String, String> caller = caller(STACKS, REQUESTS);
        deploy("CreateStack", caller, template("1"), "CREATE_COMPLETE");
        stopSharingAfter("Update:2", provider);

        deploy("UpdateStack", caller, failing(template("2")), "UPDATE_ROLLBACK_FAILED");
        assertRefused(provider, "UPDATE_FAILED");
        assertRequests("Create:1", "Update:2");

        share(provider, true);
        cfn("ContinueUpdateRollback", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertRequests("Create:1", "Update:2", "Update:1");
    }

    /** CloudFormation removes what an update made or replaced once the stack is rolled back or updated. */
    @ParameterizedTest
    @EnumSource
    void aRefusedDeleteOfAReplacedIdIsReportedAndFailsNoUpdateOrRollback(Provider provider) {
        serve(provider, owner);
        share(provider, true);
        probe.physicalId(event -> "probe-" + revision(event));
        Map<String, String> caller = caller(STACKS, REQUESTS);
        deploy("CreateStack", caller, template("1"), "CREATE_COMPLETE");
        stopSharingAfter("Update:2", provider);
        deploy("UpdateStack", caller, template("2"), "UPDATE_COMPLETE");
        assertEquals(List.of("probe-1"), refusedIds(provider));

        share(provider, true);
        stopSharingAfter("Update:3", provider);
        deploy("UpdateStack", caller, failing(template("3")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("probe-3", "probe-1"), refusedIds(provider));
        assertRequests("Create:1", "Update:2", "Update:3");
    }

    @ParameterizedTest
    @EnumSource
    void aRefusedDeleteOfAResourceAFailedUpdateAddedFailsNoRollback(Provider provider) {
        serve(provider, owner);
        share(provider, true);
        Map<String, String> caller = caller(STACKS, REQUESTS, allow("ssm:*"));
        String without = "{\"Resources\":{\"Kept\":{\"Type\":\"AWS::SSM::Parameter\",\"Properties\":"
                + "{\"Type\":\"String\",\"Value\":\"kept\"}}}}";
        deploy("CreateStack", caller, without, "CREATE_COMPLETE");
        stopSharingAfter("Create:1", provider);

        deploy("UpdateStack", caller, failing(withSource(template("1"), "kept").replace("\"Source\"", "\"Kept\"")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertRefused(provider, "DELETE_FAILED");
        assertRequests("Create:1");

        share(provider, true);
        deleteStack(caller);
        assertRequests("Create:1", "Delete:1");
    }

    @ParameterizedTest
    @EnumSource
    void theServiceRoleDecidesForAStackThatHasOne(Provider provider) {
        serve(provider, account);

        createAs(caller(STACKS, REQUESTS), template("1"), serviceRole("without", allow("ssm:*")));

        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertRefused(provider, "CREATE_FAILED");
        assertThat(failure(), containsString("assumed-role/without-" + suffix));
        assertRequests();
    }

    /** The role {@code cdk bootstrap} makes, with the policy it gives that role unless told otherwise. */
    @ParameterizedTest
    @EnumSource
    void theExecutionRoleOfTheCdkBootstrapDeploysACustomResource(Provider provider) {
        serve(provider, account);
        String role = serviceRole("cdk-hnb659fds-cfn-exec-role", "");
        iam("AttachRolePolicy", "RoleName", role.substring(role.lastIndexOf('/') + 1),
                "PolicyArn", "arn:aws:iam::aws:policy/AdministratorAccess").statusCode(200);
        Map<String, String> caller = caller(STACKS);

        createAs(caller, template("1"), role);
        assertEquals("CREATE_COMPLETE", terminal());
        deploy("UpdateStack", caller, template("2"), "UPDATE_COMPLETE");
        deleteStack(caller);

        assertRequests("Create:1", "Update:2", "Delete:2");
    }

    /** As a direct Publish to it needs. */
    @Test
    void anEncryptedTopicNeedsItsKeyToo() {
        serve(Provider.TOPIC, account);
        String key = EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/probe-" + suffix);
        ownTopics.setTopicAttributes(request -> request.topicArn(token).attributeName("KmsMasterKeyId")
                .attributeValue(key));

        createAs(caller(STACKS, REQUESTS), template("1"), null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(failure(), containsString("is not authorized to perform: kms:GenerateDataKey"));
        assertRequests();

        Map<String, String> caller = caller(STACKS, REQUESTS, allow("kms:GenerateDataKey*", "kms:Decrypt"));
        deleteStack(caller);
        deploy("CreateStack", caller, template("1"), "CREATE_COMPLETE");
        assertRequests("Create:1");
    }

    private SnsClient topicOf(String holder) {
        SnsClient client = AwsTestClients.create(SnsClient.builder(), holder, Region.US_EAST_1, baseUri);
        client.createTopic(request -> request.name(name));
        cleanup.register(() -> {
            try (SnsClient deleting = AwsTestClients.create(SnsClient.builder(), holder, Region.US_EAST_1, baseUri)) {
                deleting.deleteTopic(request -> request.topicArn(topicArn(holder)));
            }
        });
        return client;
    }

    private String topicArn(String holder) {
        return "arn:aws:sns:us-east-1:" + holder + ":" + name;
    }

    /** Has the function or topic of {@code holder} answer the stack's requests. */
    private void serve(Provider provider, String holder) {
        if (provider == Provider.FUNCTION) {
            token = function.replace(owner, holder);
            probe = CustomResourceProbe.stub(functions, token, "probe");
        } else {
            token = topicArn(holder);
            probe = CustomResourceProbe.stubTopic(topics, token, "probe");
        }
    }

    /** Lets the stack's account send the other account's function or topic requests, or no more. */
    private void share(Provider provider, boolean shared) {
        if (provider == Provider.TOPIC) {
            String principal = shared ? account : owner;
            theirTopics.setTopicAttributes(request -> request.topicArn(topicArn(owner)).attributeName("Policy")
                    .attributeValue(policyOf("{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + principal
                            + ":root\"},\"Action\":\"sns:Publish\",\"Resource\":\"" + topicArn(owner) + "\"}")));
        } else if (shared) {
            grant(null, provider.action);
        } else {
            revoke(null, provider.action);
        }
    }

    private void stopSharingAfter(String sent, Provider provider) {
        probe.data(event -> {
            if (sent.equals(request(event))) {
                share(provider, false);
            }
            return Map.of();
        });
    }

    private String template(String revision) {
        return "{\"Resources\":{\"Probe\":{\"Type\":\"Custom::Probe\",\"Properties\":{\"ServiceToken\":\"" + token
                + "\",\"Revision\":\"" + revision + "\"}}}}";
    }

    /** {@code template} with a resource that fails once the custom resource is done. */
    private static String failing(String template) {
        return template.substring(0, template.length() - 2) + ",\"Bad\":{\"Type\":\"AWS::S3::Bucket\","
                + "\"DependsOn\":\"Probe\",\"Properties\":{\"BucketName\":\"bad/name\"}}}}";
    }

    private void assertRequests(String... sent) {
        assertEquals(List.of(sent), probe.events().stream()
                .map(CloudFormationCustomResourceAccessIntegrationTest::request).toList());
    }

    private static String request(JsonNode event) {
        return event.path("RequestType").asString() + ":" + revision(event);
    }

    private static String revision(JsonNode event) {
        return event.path("ResourceProperties").path("Revision").asString();
    }

    private void assertRefused(Provider provider, String status) {
        List<Map<String, String>> refused = refusals(status);
        assertEquals(1, refused.size(), refused.toString());
        assertThat(refused.getFirst().get("ResourceStatusReason"),
                containsString(CfnStackWaits.refusalOf(provider.action) + " on resource: " + token));
    }

    /** The physical ids whose Delete was refused, the last first. */
    private List<String> refusedIds(Provider provider) {
        return refusals("DELETE_FAILED").stream()
                .filter(event -> event.get("ResourceStatusReason")
                        .contains(CfnStackWaits.refusalOf(provider.action)))
                .map(event -> event.get("PhysicalResourceId")).toList();
    }

    private List<Map<String, String>> refusals(String status) {
        return XmlParser.extractGroups(stackEvents(), "member").stream()
                .filter(event -> "Probe".equals(event.get("LogicalResourceId"))
                        && status.equals(event.get("ResourceStatus"))).toList();
    }
}

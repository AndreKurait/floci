package io.floci.aws.services.lakeformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.lakeformation.model.LFTagPair;
import io.floci.aws.services.lakeformation.model.Resource;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.OnFailure;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** With IAM enforcement on, a stack passes roles and puts LF-Tags on resources only where its caller may. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class LakeFormationCloudFormationIamIntegrationTest {

    private static final String ADD_TAGS = "lakeformation:AddLFTagsToResource";
    private static final String REMOVE_TAGS = "lakeformation:RemoveLFTagsFromResource";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/lake";

    @Inject
    LakeFormationService lakeFormation;
    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void theRoleOfALocationNeedsPassRole() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String anything = statement("Allow", "*", "*");
            allow(iam, user, anything + "," + statement("Deny", "iam:PassRole", ROLE));
            String stack = uniqueName("lake-");
            CfnStackWaits.createStack(caller, stack, location(stack, ROLE), "ROLLBACK_COMPLETE");
            assertReason(stack, "iam:PassRole");
            CfnStackWaits.deleteStack(caller, stack);

            CfnStackWaits.createStack(caller, stack, location(stack, ROLE + "-first"), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, location(stack, ROLE), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(stack, "iam:PassRole");

            // The role may be passed, but to no other service.
            allow(iam, user, anything + """
                    , {"Effect": "Deny", "Action": "iam:PassRole", "Resource": "*", "Condition": {
                      "StringNotEquals": {"iam:PassedToService": "lakeformation.amazonaws.com"}}}""");
            CfnStackWaits.updateStack(caller, stack, location(stack, ROLE), "UPDATE_COMPLETE");
            CfnStackWaits.deleteStack(caller, stack);
        }
    }

    @Test
    void theTagsOfAResourceNeedTheRightToAddAndToRemoveThem() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String anything = statement("Allow", "*", "*");
            String noAdd = anything + "," + statement("Deny", ADD_TAGS, "*");
            String noRemove = anything + "," + statement("Deny", REMOVE_TAGS, "*");
            String stack = uniqueName("lake-");
            allow(iam, user, noAdd);
            CfnStackWaits.createStack(caller, stack, association(stack, "team"), "ROLLBACK_COMPLETE");
            assertReason(stack, ADD_TAGS);
            assertEquals(List.of(), tagKeys(stack));
            CfnStackWaits.deleteStack(owner, stack);

            allow(iam, user, noRemove);
            CfnStackWaits.createStack(caller, stack, association(stack, "team"), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, association(stack, "stage"), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(stack, REMOVE_TAGS);
            assertEquals(List.of("team"), tagKeys(stack));
            caller.deleteStack(request -> request.stackName(stack));
            CfnStackWaits.awaitStatus(owner, stack, "DELETE_FAILED");
            assertEquals(List.of("team"), tagKeys(stack));

            allow(iam, user, anything);
            CfnStackWaits.deleteStack(caller, stack);
            assertEquals(List.of(), tagKeys(stack));
        }
    }

    @Test
    void aRollbackTakesTagsOffAndPutsThemOnOnlyForWhoMay() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String anything = statement("Allow", "*", "*");
            String noRemove = anything + "," + statement("Deny", REMOVE_TAGS, "*");
            String stack = uniqueName("lake-");
            String one = association(stack, "team");
            String two = association(stack, "team", "stage");
            CfnStackWaits.createStack(owner, stack, one, "CREATE_COMPLETE");

            allow(iam, user, noRemove);
            CfnStackWaits.updateStack(caller, stack, failing(two), "UPDATE_ROLLBACK_FAILED");
            assertEquals(Set.of("team", "stage"), Set.copyOf(tagKeys(stack)));
            assertThat(owner.describeStackEvents(request -> request.stackName(stack)).toString(),
                    containsString("is not authorized to perform: " + REMOVE_TAGS));
            allow(iam, user, anything);
            caller.continueUpdateRollback(request -> request.stackName(stack));
            CfnStackWaits.awaitStatus(owner, stack, "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of("team"), tagKeys(stack));

            // Nothing is taken off where the update only took tags off.
            CfnStackWaits.updateStack(owner, stack, two, "UPDATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, failing(one), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(Set.of("team", "stage"), Set.copyOf(tagKeys(stack)));
            CfnStackWaits.deleteStack(owner, stack);
        }
    }

    @Test
    void theRollbackOfACreatePutsATagBackOnlyForWhoMay() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String anything = statement("Allow", "*", "*");
            String stack = uniqueName("lake-");
            String before = uniqueName("before-");
            CfnStackWaits.createStack(owner, before, association(stack, "team").replace("\"v\"", "\"before\""),
                    "CREATE_COMPLETE");
            allow(iam, user, anything);
            rollBackCreate(owner, caller, stack, "DELETE_COMPLETE");
            assertEquals(List.of("before"), tags(stack).getFirst().getTagValues());

            allow(iam, user, anything + "," + statement("Deny", ADD_TAGS, "*"));
            rollBackCreate(owner, caller, stack, "DELETE_FAILED");
            assertThat(owner.describeStackEvents(request -> request.stackName(stack)).toString(),
                    containsString("is not authorized to perform: " + ADD_TAGS));
            assertEquals(List.of("v"), tags(stack).getFirst().getTagValues());
            CfnStackWaits.deleteStack(owner, stack);
            CfnStackWaits.deleteStack(owner, before);
        }
    }

    /** The caller rolls the failed create of the owner's stack back, which deletes it: it was never stable. */
    private static void rollBackCreate(CloudFormationClient owner, CloudFormationClient caller, String stack,
                                       String status) {
        String id = owner.createStack(request -> request.stackName(stack).onFailure(OnFailure.DO_NOTHING)
                .templateBody(failing(association(stack, "team")))).stackId();
        CfnStackWaits.awaitStatus(owner, id, "CREATE_FAILED");
        caller.rollbackStack(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(owner, id, status);
    }

    private static String failing(String association) {
        return association.replace("}}}}", "}}" + CfnStackWaits.failingResourceAfter("Tagged") + "}}");
    }

    private static String association(String database, String... keys) {
        String tags = Arrays.stream(keys).map("""
                {"CatalogId": "%s", "TagKey": "%%s", "TagValues": ["v"]}""".formatted(ACCOUNT)::formatted)
                .collect(Collectors.joining(", "));
        return """
                {"Resources": {"Tagged": {"Type": "AWS::LakeFormation::TagAssociation", "Properties": {
                  "Resource": {"Database": {"CatalogId": "%s", "Name": "%s"}}, "LFTags": [%s]}}}}"""
                .formatted(ACCOUNT, database, tags);
    }

    private List<String> tagKeys(String database) {
        return tags(database).stream().map(LFTagPair::getTagKey).toList();
    }

    private List<LFTagPair> tags(String database) {
        Resource resource = mapper.convertValue(
                Map.of("Database", Map.of("CatalogId", ACCOUNT, "Name", database)), Resource.class);
        return RequestScopes.callAs(ACCOUNT, "us-east-1",
                () -> lakeFormation.resourceLFTags("us-east-1", null, resource));
    }

    private static String location(String bucket, String role) {
        return """
                {"Resources": {"Location": {"Type": "AWS::LakeFormation::Resource", "Properties": {
                  "ResourceArn": "arn:aws:s3:::%s", "UseServiceLinkedRole": false, "RoleArn": "%s"}}}}"""
                .formatted(bucket, role);
    }

    private static void allow(String iam, String user, String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks", policyOf(statements));
    }

    private static void assertReason(String stack, String action) {
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, "cloudformation")),
                containsString(action));
    }
}

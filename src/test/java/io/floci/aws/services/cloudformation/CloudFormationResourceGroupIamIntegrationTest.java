package io.floci.aws.services.cloudformation;

import io.floci.aws.services.resourcegroups.ResourceGroupsService;
import io.floci.aws.services.resourcegroups.model.ResourceGroup;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a stack makes or changes of a resource group needs the right to the very request that does it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationResourceGroupIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String TYPE = "AWS::ResourceGroups::Group";
    private static final String SERVICE = "resource-groups:";
    private static final String QUERY = ", \"ResourceQuery\": {\"Query\": {\"ResourceTypeFilters\": [\"%s\"]}}";
    private static final String TAG = ", \"Tags\": [{\"Key\": \"%s\", \"Value\": \"1\"}]";

    @Inject
    ResourceGroupsService groups;

    @Test
    void everyChangeOfAGroupNeedsItsOwnRight() {
        String create = SERVICE + "CreateGroup";
        String tagged = group("one", QUERY.formatted("AWS::SQS::Queue") + TAG.formatted("one"));
        assertCreateRefused(caller(STACKS_ONLY, allow(SERVICE + "Tag")), tagged, create, "*");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(create)), tagged, SERVICE + "Tag", "*");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(create, SERVICE + "Tag")), tagged, "CREATE_COMPLETE");

        String other = group("two", QUERY.formatted("AWS::SNS::Topic") + TAG.formatted("two"));
        // Who may give the group tags may take one away, so the right to untag is none that can be missing.
        List<String> rights = List.of("UpdateGroup", "UpdateGroupQuery", "Tag");
        for (String missing : rights) {
            assertUpdateRefused(caller(STACKS_ONLY, allow(Stream.concat(rights.stream(), Stream.of("Untag"))
                    .filter(right -> !right.equals(missing)).map(SERVICE::concat).toArray(String[]::new))), other,
                    SERVICE + missing);
        }
        deploy("UpdateStack", caller(STACKS_ONLY, allow(SERVICE + "UpdateGroup", SERVICE + "UpdateGroupQuery",
                SERVICE + "Tag", SERVICE + "Untag")), other, "UPDATE_COMPLETE");
        cfn("DeleteStack", caller(STACKS_ONLY, allow(create))).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        deleteStack(caller(STACKS_ONLY, allow(SERVICE + "DeleteGroup")));
    }

    @Test
    void theMembersOfAPoolNeedTheRightToGroupThem() {
        String member = ", \"Resources\": [\"arn:aws:ec2:us-east-1:" + account
                + ":capacity-reservation/cr-00000000000000001\"]";
        String pool = """
                , "Configuration": [{"Type": "AWS::EC2::CapacityReservationPool"},
                  {"Type": "AWS::ResourceGroups::Generic", "Parameters": [{"Name": "allowed-resource-types",
                    "Values": ["AWS::EC2::CapacityReservation"]}]}]""";
        Map<String, String> creates = caller(STACKS_ONLY, allow(SERVICE + "CreateGroup"));
        assertCreateRefused(creates, group("one", pool + member), SERVICE + "GroupResources", ":group/");
        deleteStack(root);
        deploy("CreateStack", creates, group("one", pool), "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow(SERVICE + "UngroupResources")), group("one", pool + member),
                SERVICE + "GroupResources");
        deleteStack(root);
    }

    @Test
    void aRollbackGroupsAndUngroupsOnlyByWhoMay() {
        String pool = """
                , "Configuration": [{"Type": "AWS::EC2::CapacityReservationPool"},
                  {"Type": "AWS::ResourceGroups::Generic", "Parameters": [{"Name": "allowed-resource-types",
                    "Values": ["AWS::EC2::CapacityReservation"]}]}], "Resources": [%s]""";
        String empty = pool.formatted("");
        String full = pool.formatted("\"" + reservation() + "\"");
        String give = SERVICE + "GroupResources";
        String take = SERVICE + "UngroupResources";
        String describe = SERVICE + "UpdateGroup";
        deploy("CreateStack", root, group("one", empty), "CREATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow(give, describe)), group("two", full), take);
        continueRollback(caller(STACKS_ONLY, allow(take)), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + describe + " "));
        assertEquals(1, now().members().size());
        continueRollback(caller(STACKS_ONLY, allow(take, describe)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(0, now().members().size());
        assertEquals("one", now().description());

        deploy("UpdateStack", root, group("one", full), "UPDATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow(take)), group("one", empty), give);
        assertEquals(0, now().members().size());
        continueRollback(caller(STACKS_ONLY, allow(give)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(1, now().members().size());
    }

    private String reservation() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1)) {
            return ec2.createCapacityReservation(request -> request.instanceType("t3.micro").instanceCount(1)
                    .availabilityZone("us-east-1a").instancePlatform("Linux/UNIX")).capacityReservation()
                    .capacityReservationArn();
        }
    }

    private ResourceGroup now() {
        return groups.find("us-east-1", account, "g-" + suffix).orElseThrow();
    }

    private String group(String description, String more) {
        return resource(TYPE, "\"Name\": \"g-" + suffix + "\", \"Description\": \"" + description + "\"" + more);
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }
}

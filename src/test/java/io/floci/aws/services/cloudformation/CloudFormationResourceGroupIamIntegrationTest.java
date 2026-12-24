package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** What a stack makes or changes of a resource group needs the right to the very request that does it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationResourceGroupIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String TYPE = "AWS::ResourceGroups::Group";
    private static final String SERVICE = "resource-groups:";
    private static final String QUERY = ", \"ResourceQuery\": {\"Query\": {\"ResourceTypeFilters\": [\"%s\"]}}";
    private static final String TAG = ", \"Tags\": [{\"Key\": \"%s\", \"Value\": \"1\"}]";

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

    private String group(String description, String more) {
        return resource(TYPE, "\"Name\": \"g-" + suffix + "\", \"Description\": \"" + description + "\"" + more);
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }
}

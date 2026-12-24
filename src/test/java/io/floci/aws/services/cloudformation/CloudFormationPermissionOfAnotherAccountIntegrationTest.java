package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An {@code AWS::Lambda::Permission} whose {@code FunctionName} gives another account's function: that function's own
 * policy decides beside the caller's what the stack does to its policy when it adds the statement, takes it off a
 * function the template no longer names, deletes it and undoes a failed update, and the function of its name in the
 * stack's account never takes the statement. A function of the stack's own account is asked for the same actions: a
 * caller with the right to run the stack alone may not open it to anyone.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationPermissionOfAnotherAccountIntegrationTest extends AnotherAccountsFunctionFixture {

    private static final String ADD = "lambda:AddPermission";
    private static final String REMOVE = "lambda:RemovePermission";

    /** The statement id of the permission is its logical id, which the template helper names {@code Resource}. */
    private static final String STATEMENT = "Resource";

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:lambda:us-east-1:%s:function:%s", "%s:function:%s"})
    void withoutAGrantNeitherFunctionTakesTheStatement(String reference) {
        assertCreateRefused(caller(EVERYTHING), template(reference.formatted(owner, name), "s3.amazonaws.com"), ADD,
                function);

        assertEquals(List.of(), statements(theirs));
        assertEquals(List.of(), statements(own));
    }

    @Test
    void aGrantedStackActsOnThatFunctionAlone() {
        Map<String, String> caller = caller(EVERYTHING);
        grant(null, ADD, REMOVE);

        deploy("CreateStack", caller, template(function, "s3.amazonaws.com"), "CREATE_COMPLETE");
        assertEquals(List.of("AddPermission", "RemovePermission", STATEMENT), statements(theirs));
        assertEquals(List.of(), statements(own));
        deploy("UpdateStack", caller, template(function, "events.amazonaws.com"), "UPDATE_COMPLETE");
        assertThat(principal(theirs), containsString("events.amazonaws.com"));
        assertEquals(List.of(), statements(own));
        String failing = template(function, "s3.amazonaws.com")
                .replaceFirst("}}$", CfnStackWaits.failingResourceAfter(STATEMENT) + "}}");
        deploy("UpdateStack", caller, failing, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(principal(theirs), containsString("events.amazonaws.com"));
        deleteStack(caller);
        assertEquals(List.of("AddPermission", "RemovePermission"), statements(theirs));
        assertEquals(List.of(), statements(own));
    }

    /** The name stays the same, the function does not: the stack's own function keeps what it has. */
    @Test
    void aStatementMovedToTheOtherAccountsFunctionIsRefusedWithoutAGrantAndStaysWhereItWas() {
        Map<String, String> caller = caller(EVERYTHING);
        deploy("CreateStack", caller, template(name, "s3.amazonaws.com"), "CREATE_COMPLETE");
        assertEquals(List.of(STATEMENT), statements(own));

        deploy("UpdateStack", caller, template(function, "s3.amazonaws.com"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failure(), containsString("is not authorized to perform: " + ADD));
        assertEquals(List.of(STATEMENT), statements(own));
        assertEquals(List.of(), statements(theirs));
    }

    @Test
    void aStatementMovedToTheOtherAccountsFunctionWithAGrantLeavesTheOwnFunction() {
        Map<String, String> caller = caller(EVERYTHING);
        deploy("CreateStack", caller, template(name, "s3.amazonaws.com"), "CREATE_COMPLETE");
        grant(null, ADD);

        deploy("UpdateStack", caller, template(function, "s3.amazonaws.com"), "UPDATE_COMPLETE");

        assertEquals(List.of("AddPermission", STATEMENT), statements(theirs));
        assertEquals(List.of(), statements(own));
    }

    @Test
    void aStatementMovedAwayFromTheOtherAccountsFunctionNeedsTheRightToRemoveIt() {
        Map<String, String> caller = caller(EVERYTHING);
        grant(null, ADD, REMOVE);
        deploy("CreateStack", caller, template(function, "s3.amazonaws.com"), "CREATE_COMPLETE");
        revoke(null, REMOVE);

        deploy("UpdateStack", caller, template(name, "s3.amazonaws.com"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failure(), containsString("is not authorized to perform: " + REMOVE));
        assertEquals(List.of("AddPermission", STATEMENT), statements(theirs));
        assertEquals(List.of(), statements(own));
        grant(null, REMOVE);
        deleteStack(caller);
        assertEquals(List.of("AddPermission", "RemovePermission"), statements(theirs));
    }

    @Test
    void aDeleteIsRefusedWithoutTheRightToRemoveTheStatement() {
        Map<String, String> caller = caller(EVERYTHING);
        grant(null, ADD, REMOVE);
        deploy("CreateStack", caller, template(function, "s3.amazonaws.com"), "CREATE_COMPLETE");
        revoke(null, REMOVE);

        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));

        assertThat(stackEvents(), containsString("is not authorized to perform: " + REMOVE));
        assertThat(stackEvents(), containsString(function));
        assertEquals(List.of("AddPermission", STATEMENT), statements(theirs));
        grant(null, REMOVE);
        deleteStack(caller);
        assertEquals(List.of("AddPermission", "RemovePermission"), statements(theirs));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void withoutTheRightToAddAStatementTheStacksOwnFunctionTakesNone(boolean byArn) {
        String reference = byArn ? "arn:aws:lambda:us-east-1:" + account + ":function:" + name : name;

        assertCreateRefused(caller(STACKS_ONLY), template(reference, "s3.amazonaws.com"), ADD, name);

        assertEquals(List.of(), statements(own));
        assertEquals(List.of(), statements(theirs));
    }

    @Test
    void aStatementOnTheStacksOwnFunctionNeedsTheRightToRemoveItToBeReplacedOrDeleted() {
        Map<String, String> adder = caller(STACKS_ONLY, allow(ADD));
        deploy("CreateStack", adder, template(name, "s3.amazonaws.com"), "CREATE_COMPLETE");
        assertEquals(List.of(STATEMENT), statements(own));

        deploy("UpdateStack", adder, template(name, "events.amazonaws.com"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failure(), containsString("is not authorized to perform: " + REMOVE));
        assertThat(principal(own), containsString("s3.amazonaws.com"));
        cfn("DeleteStack", adder).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: " + REMOVE));
        assertEquals(List.of(STATEMENT), statements(own));
        deleteStack(caller(EVERYTHING));
        assertEquals(List.of(), statements(own));
    }

    /** The ids of the statements on the function of the account, or none when it has no policy. */
    private List<String> statements(LambdaClient lambda) {
        List<String> ids = new ArrayList<>();
        for (JsonNode statement : policy(lambda).path("Statement")) {
            ids.add(statement.path("Sid").asString());
        }
        return ids;
    }

    private String principal(LambdaClient lambda) {
        for (JsonNode statement : policy(lambda).path("Statement")) {
            if (STATEMENT.equals(statement.path("Sid").asString())) {
                return statement.path("Principal").toString();
            }
        }
        return "";
    }

    private JsonNode policy(LambdaClient lambda) {
        try {
            return JacksonConfig.jsonMapper().readTree(lambda.getPolicy(request -> request.functionName(name))
                    .policy());
        } catch (ResourceNotFoundException none) {
            return JacksonConfig.jsonMapper().createObjectNode();
        }
    }

    private static String template(String function, String principal) {
        return resource("AWS::Lambda::Permission", "\"FunctionName\":\"" + function
                + "\",\"Action\":\"lambda:InvokeFunction\",\"Principal\":\"" + principal
                + "\",\"SourceArn\":\"arn:aws:s3:::some-bucket\"");
    }
}

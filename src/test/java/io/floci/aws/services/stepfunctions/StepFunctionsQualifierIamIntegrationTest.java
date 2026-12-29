package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.sfn.SfnClient;

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class StepFunctionsQualifierIamIntegrationTest {

    private static final List<String> ACTIONS = List.of("states:DescribeStateMachine", "states:StartExecution");
    private static final String DEFINITION = """
            {"StartAt":"Done","States":{"Done":{"Type":"Succeed"}}}""";

    @RegisterExtension
    final TestAccount account = new TestAccount();

    @Test
    void qualifierGrantAdmitsOnlySelectedVersion() {
        Fixture fixture = fixture();
        SfnClient actor = user(qualified("Allow", fixture.machine(), "1"));
        allowed(actor, fixture.first());
        denied(actor, fixture.second());
        denied(actor, fixture.alias());
        denied(actor, fixture.machine());
    }

    @Test
    void qualifierDenyBlocksOnlySelectedVersion() {
        Fixture fixture = fixture();
        SfnClient actor = user(statement("Allow", ACTIONS, fixture.machine()),
                qualified("Deny", fixture.machine(), "1"));
        allowed(actor, fixture.second());
        denied(actor, fixture.first());
        allowed(actor, fixture.alias());
        allowed(actor, fixture.machine());
    }

    @Test
    void aliasQualifierIsTheRequestedAliasRatherThanItsSelectedVersion() {
        Fixture fixture = fixture();
        SfnClient actor = user(qualified("Allow", fixture.machine(), "PROD"));
        allowed(actor, fixture.alias());
        denied(actor, fixture.first());
        denied(actor, fixture.machine());
    }

    @Test
    void aVersionArnInResourceDoesNotReplaceTheBaseArnAndQualifier() {
        Fixture fixture = fixture();
        SfnClient actor = user(statement("Allow", ACTIONS, fixture.first()));
        denied(actor, fixture.first());
        denied(actor, fixture.machine());
    }

    private static String qualified(String effect, String machine, String qualifier) {
        return """
                {"Effect":"%s","Action":["states:DescribeStateMachine","states:StartExecution"],"Resource":"%s",
                  "Condition":{"ForAnyValue:StringEquals":{"states:StateMachineQualifier":["%s"]}}}"""
                .formatted(effect, machine, qualifier);
    }

    private static void allowed(SfnClient actor, String machine) {
        assertDoesNotThrow(() -> actor.describeStateMachine(request -> request.stateMachineArn(machine)));
        assertDoesNotThrow(() -> actor.startExecution(request -> request.stateMachineArn(machine)));
    }

    private static void denied(SfnClient actor, String machine) {
        assertAwsError("AccessDeniedException", 400,
                () -> actor.describeStateMachine(request -> request.stateMachineArn(machine)));
        assertAwsError("AccessDeniedException", 400,
                () -> actor.startExecution(request -> request.stateMachineArn(machine)));
    }

    /** A client of a user with the statements alone. */
    private SfnClient user(String... statements) {
        return account.userClient(SfnClient.builder(), policyOf(String.join(",", statements)));
    }

    private Fixture fixture() {
        String role = account.role(IamTestPolicies.trustService("states.amazonaws.com"),
                IamTestPolicies.EMPTY_POLICY_DOCUMENT).arn();
        SfnClient admin = account.client(SfnClient.builder());
        String machine = admin.createStateMachine(request -> request.name("qualifier").roleArn(role)
                .definition(DEFINITION).publish(true)).stateMachineArn();
        String first = machine + ":1";
        String second = admin.updateStateMachine(request -> request.stateMachineArn(machine)
                .definition(DEFINITION.replace("\"StartAt\"", "\"Comment\":\"second\",\"StartAt\""))
                .publish(true)).stateMachineVersionArn();
        assertEquals(machine + ":2", second);
        String alias = admin.createStateMachineAlias(request -> request.name("PROD")
                .routingConfiguration(route -> route.stateMachineVersionArn(first).weight(100)))
                .stateMachineAliasArn();
        return new Fixture(machine, first, second, alias);
    }

    private record Fixture(String machine, String first, String second, String alias) {
    }
}

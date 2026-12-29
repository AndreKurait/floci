package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.PreparedStatementSummary;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A request about a prepared statement is one on its workgroup, with that workgroup's own tags. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AthenaPreparedStatementIamIntegrationTest {

    @RegisterExtension
    final TestAccount account = new TestAccount();

    /** In an order in which each can run after those before it. */
    enum Action {
        GetPreparedStatement, BatchGetPreparedStatement, UpdatePreparedStatement, ListPreparedStatements,
        CreatePreparedStatement, DeletePreparedStatement;

        String json() {
            return "\"athena:" + this + "\"";
        }

        void call(AthenaClient client, String group) {
            switch (this) {
                case CreatePreparedStatement -> create(client, group, "newone");
                case GetPreparedStatement ->
                        client.getPreparedStatement(r -> r.workGroup(group).statementName("saved"));
                case UpdatePreparedStatement -> client.updatePreparedStatement(
                        r -> r.workGroup(group).statementName("saved").queryStatement("updated"));
                case DeletePreparedStatement ->
                        client.deletePreparedStatement(r -> r.workGroup(group).statementName("saved"));
                case BatchGetPreparedStatement ->
                        client.batchGetPreparedStatement(r -> r.workGroup(group).preparedStatementNames("saved"));
                case ListPreparedStatements -> client.listPreparedStatements(r -> r.workGroup(group));
            }
        }
    }

    @ParameterizedTest
    @EnumSource
    void anActionIsAllowedOnItsWorkGroupAlone(Action action) {
        String group = group();
        String other = group();
        AthenaClient caller = caller(IamTestPolicies.allow(action.json(), arn(group)));
        action.call(caller, group);
        assertDenied(() -> action.call(caller, other));
        for (Action different : Action.values()) {
            if (different != action) {
                assertDenied(() -> different.call(caller, group));
            }
        }
    }

    @ParameterizedTest
    @EnumSource
    void aDenyOfTheWorkGroupWins(Action action) {
        String group = group();
        AthenaClient caller = caller(IamTestPolicies.both(IamTestPolicies.allow("\"athena:*\"", "*"),
                IamTestPolicies.deny(IamTestPolicies.allow(action.json(), arn(group)))));
        assertDenied(() -> action.call(caller, group));
        assertEquals("original", saved(group));
    }

    @ParameterizedTest
    @ValueSource(strings = {"team-a", "", " "})
    void anActionReadsTheTagsTheWorkGroupHasNow(String value) {
        AthenaClient admin = account.client(AthenaClient.builder());
        String group = group();
        String other = group();
        tag(group, "Owner", value);
        tag(other, "Owner", "wrong");
        AthenaClient caller = caller(IamTestPolicies.both(
                IamTestPolicies.allowIf(IamTestPolicies.equal("aws:ResourceTag/Owner", value),
                        Arrays.stream(Action.values()).map(Action::json).toList().toString()),
                IamTestPolicies.deny(IamTestPolicies.allowIf(
                        IamTestPolicies.equal("aws:ResourceTag/Blocked", "yes"),
                        Action.UpdatePreparedStatement.json()))));
        for (Action action : Action.values()) {
            action.call(caller, group);
            assertDenied(() -> action.call(caller, other));
        }
        create(admin, group, "saved");
        tag(group, "Blocked", "yes");
        assertDenied(() -> Action.UpdatePreparedStatement.call(caller, group));
        Action.GetPreparedStatement.call(caller, group);
        admin.untagResource(r -> r.resourceARN(arn(group)).tagKeys("Owner"));
        for (Action action : Action.values()) {
            assertDenied(() -> action.call(caller, group));
        }
    }

    @Test
    void anArnOfAnotherAccountRegionOrPartitionAllowsNothing() {
        String group = group();
        for (String resource : List.of(arn(group).replace(account.id(), "222222222222"),
                arn(group).replace("us-east-1", "us-west-2"), arn(group).replace("arn:aws:", "arn:aws-cn:"))) {
            AthenaClient caller = caller(IamTestPolicies.allow(Action.GetPreparedStatement.json(), resource));
            assertDenied(() -> Action.GetPreparedStatement.call(caller, group));
        }
    }

    /** "Run a PREPARE query" and the like need the action on prepared statements beside StartQueryExecution. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            PREPARE newone FROM SELECT 1 | CreatePreparedStatement | UpdatePreparedStatement
            PREPARE saved FROM SELECT 2  | UpdatePreparedStatement | CreatePreparedStatement
            EXECUTE saved                | GetPreparedStatement    | BatchGetPreparedStatement
            DEALLOCATE PREPARE saved     | DeletePreparedStatement | UpdatePreparedStatement""")
    void sqlNeedsTheActionOfWhatItDoesWithThePreparedStatement(String sql, Action needed, Action other) {
        AthenaClient admin = account.client(AthenaClient.builder());
        String group = group("SELECT 1");
        tag(group, "Owner", "team-a");
        String start = IamTestPolicies.allow("\"athena:StartQueryExecution\"", arn(group));
        AthenaClient without = caller(IamTestPolicies.both(start, IamTestPolicies.allow(other.json(), arn(group))));
        AthenaClient denied = caller(IamTestPolicies.both(IamTestPolicies.allow("\"athena:*\"", "*"),
                IamTestPolicies.deny(IamTestPolicies.allowIf(
                        IamTestPolicies.equal("aws:ResourceTag/Owner", "team-a"), needed.json()))));
        assertDenied(() -> without.startQueryExecution(r -> r.workGroup(group).queryString(sql)));
        assertDenied(() -> denied.startQueryExecution(r -> r.workGroup(group).queryString(sql)));
        assertTrue(admin.listQueryExecutions(r -> r.workGroup(group)).queryExecutionIds().isEmpty());
        assertEquals(List.of("saved"), admin.listPreparedStatements(r -> r.workGroup(group)).preparedStatements()
                .stream().map(PreparedStatementSummary::statementName).toList());
        assertEquals("SELECT 1", saved(group));

        caller(IamTestPolicies.both(start, IamTestPolicies.allow(needed.json(), arn(group))))
                .startQueryExecution(r -> r.workGroup(group).queryString(sql));
    }

    private String group() {
        return group("original");
    }

    /** A new workgroup with the prepared statement saved. */
    private String group(String statement) {
        AthenaClient admin = account.client(AthenaClient.builder());
        String name = "group-" + UUID.randomUUID();
        admin.createWorkGroup(r -> r.name(name));
        admin.createPreparedStatement(r -> r.workGroup(name).statementName("saved").queryStatement(statement));
        return name;
    }

    private String saved(String group) {
        return account.client(AthenaClient.builder())
                .getPreparedStatement(r -> r.workGroup(group).statementName("saved")).preparedStatement()
                .queryStatement();
    }

    private void tag(String group, String key, String value) {
        account.client(AthenaClient.builder())
                .tagResource(r -> r.resourceARN(arn(group)).tags(t -> t.key(key).value(value)));
    }

    private AthenaClient caller(String policy) {
        return account.userClient(AthenaClient.builder(), policy);
    }

    private String arn(String group) {
        return "arn:aws:athena:us-east-1:" + account.id() + ":workgroup/" + group;
    }

    private static void create(AthenaClient client, String group, String name) {
        client.createPreparedStatement(r -> r.workGroup(group).statementName(name).queryStatement("original"));
    }

    private static void assertDenied(Executable call) {
        AwsSdkErrors.assertAwsError("AccessDeniedException", 400, call);
    }
}

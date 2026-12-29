package io.floci.aws.services.iam;

import io.floci.aws.testing.IamSimulationRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.UniqueNames;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.testing.IamSimulationRequests.answer;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What the policy simulators answer an input they can't use, and how they read a resource policy, as AWS's evaluation
 * suite records it.
 */
@QuarkusTest
class IamSimulatorInputIntegrationTest {

    private static final String ACCOUNT = "616161616161";
    private static final String OBJECT = "arn:aws:s3:::floci-simulator-input/key";
    /** The entries the model takes in a {@code PolicyExclusionList}. */
    private static final int MAX_EXCLUSIONS = 256;
    private static final String CODE = "ErrorResponse.Error.Code";
    private static final String MESSAGE = "ErrorResponse.Error.Message";
    private static final String CUSTOM =
            "SimulateCustomPolicyResponse.SimulateCustomPolicyResult.EvaluationResults.member";
    private static final String PRINCIPAL =
            "SimulatePrincipalPolicyResponse.SimulatePrincipalPolicyResult.EvaluationResults.member";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @ValueSource(strings = {"user", "group", "role"})
    void aPolicySourceThatIsNotThereIsNotRetrieved(String type) {
        String arn = "arn:aws:iam::" + ACCOUNT + ":" + type + "/absent-" + UniqueNames.Hex8.suffix();

        for (RequestSpecification request : forSource(arn)) {
            refused(request, 404, "NoSuchEntity", "Unable to retrieve specified IAM entity.");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:iam::616161616161:instance-profile/web", "arn:aws:iam::aws:policy/ReadOnlyAccess",
            "arn:aws:s3:::floci-simulator-input", "a-user-name-of-27-characters"})
    void aPolicySourceThatNamesNoIdentityIsAnInvalidArn(String source) {
        for (RequestSpecification request : forSource(source)) {
            refused(request, 400, "InvalidInput", "Invalid ARN provided in the request: " + source);
        }
    }

    @Test
    void aPolicySourceWithANameLongerThanAnyIsAnInvalidArn() {
        String source = "arn:aws:iam::" + ACCOUNT + ":user/" + "q".repeat(129);

        for (RequestSpecification request : forSource(source)) {
            refused(request, 400, "InvalidInput", "Invalid ARN provided in the request: " + source);
        }
    }

    @Test
    void aGroupSimulatesWithItsOwnPolicies() {
        String group = "simulated-" + UniqueNames.Hex8.suffix();
        run(iam("CreateGroup").formParam("GroupName", group));
        cleanup.register(() -> run(iam("DeleteGroup").formParam("GroupName", group)));
        run(iam("PutGroupPolicy").formParam("GroupName", group).formParam("PolicyName", "reads")
                .formParam("PolicyDocument", allow("s3:GetObject")));
        cleanup.register(() -> run(iam("DeleteGroupPolicy").formParam("GroupName", group)
                .formParam("PolicyName", "reads")));

        XmlPath answer = answer(simulatePrincipal("arn:aws:iam::" + ACCOUNT + ":group/" + group));

        assertEquals("allowed", answer.getString(PRINCIPAL + ".EvalDecision"));
        String statement = PRINCIPAL + ".MatchedStatements.member";
        assertEquals("group_" + group + "_reads", answer.getString(statement + ".SourcePolicyId"));
        assertEquals("IAM Policy", answer.getString(statement + ".SourcePolicyType"));
    }

    @Test
    void aResourcePolicyIsReadAndNeedsAResource() {
        String user = "arn:aws:iam::" + ACCOUNT + ":user/" + createUser();

        refused(simulatePrincipal(user).formParam("ResourceArns.member.1", OBJECT)
                .formParam("ResourcePolicy", "{not json"), 400, "InvalidInput", "Invalid Resource Policy.");
        refused(simulatePrincipal(user).formParam("ResourcePolicy", grant(user)), 400, "InvalidInput",
                "Invalid Entity Arn: * does not clearly define entity type and name.");
        assertEquals("allowed", answer(simulatePrincipal(user).formParam("ResourceArns.member.1", OBJECT)
                .formParam("ResourcePolicy", grant(user))).getString(PRINCIPAL + ".EvalDecision"));
    }

    /** The caller a custom simulation names is who its resource policy is evaluated for; a role's is not supported. */
    @Test
    void aCustomSimulationEvaluatesAResourcePolicyForTheUserItNames() {
        String user = "arn:aws:iam::" + ACCOUNT + ":user/reader";
        String role = "arn:aws:iam::" + ACCOUNT + ":role/reader";

        XmlPath granted = answer(simulateObject(user).formParam("ResourcePolicy", grant(user)));
        assertEquals("allowed", granted.getString(CUSTOM + ".EvalDecision"));
        assertEquals("ResourcePolicy", granted.getString(CUSTOM + ".MatchedStatements.member.SourcePolicyId"));
        assertEquals("Resource Policy", granted.getString(CUSTOM + ".MatchedStatements.member.SourcePolicyType"));

        assertEquals("implicitDeny", decision(simulateObject(user)));
        assertEquals("implicitDeny", decision(simulateObject(user).formParam("ResourcePolicy", grant(user + "s"))));
        assertEquals("implicitDeny", decision(simulateObject(role).formParam("ResourcePolicy", grant(role))));
        refused(simulateObject(user).formParam("ResourcePolicy", "{not json"), 400, "InvalidInput",
                "Invalid Resource Policy.");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            aws:CurrentTime | date    | 2024-06-01T00:00:00Z | notadate  | DateTime format
            s3:max-keys     | numeric | 5                    | abc       | numeric format
            aws:SourceIp    | ip      | 10.1.2.3             | 999.1.1.1 | IP address
            aws:x           | binary  | QUJD                 | ***       | base-64 encoded binary format
            """)
    void aContextValueIsHeldToTheTypeItsEntryDeclares(String key, String type, String value, String wrong,
                                                      String expected) {
        assertEquals("allowed", decision(simulateWithContext(key, value).formParam(
                "ContextEntries.member.1.ContextKeyType", type)));

        refused(simulateWithContext(key, wrong).formParam("ContextEntries.member.1.ContextKeyType", type), 400,
                "InvalidInput", "Invalid context value for key " + key + ": expected " + expected + ".");
        // Without a type, and as a list's, the value is one no condition of its kind matches.
        assertEquals("allowed", decision(simulateWithContext(key, wrong)));
        assertEquals("allowed", decision(simulateWithContext(key, wrong).formParam(
                "ContextEntries.member.1.ContextKeyType", type + "List")));
    }

    @Test
    void anActionAndAResourceAreHeldToTheirForm() {
        String user = "arn:aws:iam::" + ACCOUNT + ":user/" + createUser();

        refused(iam("SimulatePrincipalPolicy").formParam("PolicySourceArn", user), 400, "ValidationError",
                "1 validation error detected: Value null at 'actionNames' failed to satisfy constraint:"
                        + " Member must not be null");
        for (RequestSpecification request : List.of(
                iam("SimulatePrincipalPolicy").formParam("PolicySourceArn", user),
                iam("SimulateCustomPolicy").formParam("PolicyInputList.member.1", allow("*")))) {
            refused(request.formParam("ActionNames.member.1", "ecs.RunTask"), 400, "InvalidInput",
                    "The action is invalid since it is missing names");
        }
        refused(simulatePrincipal(user).formParam("ResourceArns.member.1", "data-agreements/dua-analytics-001"), 400,
                "InvalidInput", "ResourceNames are not in a valid ARN format: data-agreements/dua-analytics-001.");
        assertEquals("allowed", answer(iam("SimulateCustomPolicy").formParam("PolicyInputList.member.1", allow("*"))
                .formParam("ActionNames.member.1", "s3:*").formParam("ResourceArns.member.1", "*"))
                .getString(CUSTOM + ".EvalDecision"));
    }

    @Test
    void aContextEntrysTypeIsOneAwsLists() {
        refused(simulateWithContext("ecs:cluster", "c").formParam("ContextEntries.member.1.ContextKeyType", "String"),
                400, "ValidationError", "1 validation error detected: Value 'String' at"
                        + " 'contextEntries.1.member.contextKeyType' failed to satisfy constraint: Member must satisfy"
                        + " enum value set: [binary, ipList, booleanList, ip, boolean, numericList, dateList, numeric,"
                        + " date, stringList, string, binaryList]");
    }

    @Test
    void aResourcePolicyOverItsLimitIsNotQuoted() {
        refused(simulateObject("arn:aws:iam::" + ACCOUNT + ":user/reader")
                        .formParam("ResourcePolicy", "a".repeat(131_073)), 400, "ValidationError",
                "1 validation error detected: Value at 'resourcePolicy' failed to satisfy constraint: Member must have"
                        + " length less than or equal to 131072");
    }

    /** A quoted list writes each entry with the members the request gives it alone. */
    @Test
    void aListOfExclusionsOverItsLimitIsQuotedWithTheMembersEachEntryHas() {
        String user = "arn:aws:iam::" + ACCOUNT + ":user/absent";
        String policy = "arn:aws:iam::" + ACCOUNT + ":policy/excluded";
        RequestSpecification request = simulatePrincipal(user)
                .formParam("PolicyExclusionList.member.1.InlinePolicyIdentifier.PolicyName", "own")
                .formParam("PolicyExclusionList.member.1.InlinePolicyIdentifier.AttachmentType", "user")
                .formParam("PolicyExclusionList.member.1.InlinePolicyIdentifier.AttachmentName", "absent");
        for (int i = 2; i <= MAX_EXCLUSIONS + 1; i++) {
            request.formParam("PolicyExclusionList.member." + i + ".PolicyArn", policy + i);
        }
        String policies = IntStream.rangeClosed(2, MAX_EXCLUSIONS + 1)
                .mapToObj(i -> ", PolicyIdentifier(policyArn=" + policy + i + ")").collect(Collectors.joining());

        refused(request, 400, "ValidationError", "1 validation error detected: Value '[PolicyIdentifier("
                + "inlinePolicyIdentifier=InlinePolicyIdentifierType(policyName=own, attachmentType=user,"
                + " attachmentName=absent))" + policies + "]' at 'policyExclusionList' failed to satisfy constraint:"
                + " Member must have length less than or equal to " + MAX_EXCLUSIONS);
    }

    private static List<RequestSpecification> forSource(String arn) {
        return List.of(simulatePrincipal(arn),
                iam("GetContextKeysForPrincipalPolicy").formParam("PolicySourceArn", arn));
    }

    private static RequestSpecification simulatePrincipal(String arn) {
        return iam("SimulatePrincipalPolicy").formParam("PolicySourceArn", arn)
                .formParam("ActionNames.member.1", "s3:GetObject");
    }

    private static RequestSpecification simulateObject(String callerArn) {
        return iam("SimulateCustomPolicy").formParam("PolicyInputList.member.1", allow("s3:ListAllMyBuckets"))
                .formParam("ActionNames.member.1", "s3:GetObject")
                .formParam("ResourceArns.member.1", OBJECT)
                .formParam("CallerArn", callerArn);
    }

    private static RequestSpecification simulateWithContext(String key, String value) {
        return iam("SimulateCustomPolicy").formParam("PolicyInputList.member.1", allow("s3:GetObject"))
                .formParam("ActionNames.member.1", "s3:GetObject")
                .formParam("ContextEntries.member.1.ContextKeyName", key)
                .formParam("ContextEntries.member.1.ContextKeyValues.member.1", value);
    }

    private static String decision(RequestSpecification simulation) {
        return answer(simulation).getString(CUSTOM + ".EvalDecision");
    }

    private static void refused(RequestSpecification request, int status, String code, String message) {
        request.when().post("/").then().statusCode(status).body(CODE, equalTo(code)).body(MESSAGE, equalTo(message));
    }

    private static void run(RequestSpecification request) {
        request.when().post("/").then().statusCode(200);
    }

    private static RequestSpecification iam(String action) {
        return IamSimulationRequests.iam(ACCOUNT, action);
    }

    private String createUser() {
        String userName = "simulated-" + UniqueNames.Hex8.suffix();
        run(iam("CreateUser").formParam("UserName", userName));
        cleanup.register(() -> run(iam("DeleteUser").formParam("UserName", userName)));
        return userName;
    }

    private static String allow(String action) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                + "\",\"Resource\":\"*\"}]}";
    }

    private static String grant(String principalArn) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + principalArn + "\"},\"Action\":\"s3:GetObject\",\"Resource\":\"" + OBJECT + "\"}]}";
    }
}

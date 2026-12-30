package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsCrossAccountService;
import io.floci.aws.services.cloudwatch.logs.model.AccountPolicy;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::Logs::AccountPolicy} against a real in-memory CloudWatch Logs service. */
class LogsAccountPolicyCfnProvisionerTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::Logs::AccountPolicy";
    private static final String INDEX = "FIELD_INDEX_POLICY";

    private final CloudWatchLogsCrossAccountService policies = new CloudWatchLogsCrossAccountService(
            new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT), JacksonConfig.jsonMapper());
    private final LogsAccountPolicyCfnProvisioner provisioner = new LogsAccountPolicyCfnProvisioner(policies);

    /** An index policy on the field {@code field}. */
    private static ObjectNode index(String name, String field) {
        return ((ObjectNode) ProvisionContexts.json("{}")).put("PolicyName", name).put("PolicyType", INDEX)
                .put("PolicyDocument", "{\"Fields\":[\"" + field + "\"]}");
    }

    private StackResource create(JsonNode props) {
        return ProvisionContexts.provisionCreate(provisioner, TYPE, props.toString());
    }

    private StackResource update(StackResource previous, JsonNode before, JsonNode after) {
        return ProvisionContexts.updated(provisioner, previous, before, after);
    }

    /** Every policy as {@code type|name|document|criteria}. */
    private List<String> held() {
        return Stream.of(INDEX, "DATA_PROTECTION_POLICY", "TRANSFORMER_POLICY")
                .flatMap(type -> policies.describeAccountPolicies(type, null, REGION).stream())
                .map(LogsAccountPolicyCfnProvisionerTest::text).toList();
    }

    private static String text(AccountPolicy policy) {
        return String.join("|", policy.getPolicyType(), policy.getPolicyName(), policy.getPolicyDocument(),
                String.valueOf(policy.getSelectionCriteria()));
    }

    @Test
    void theRefIsTheSchemasIdentifierAndTheAccountTheAttribute() {
        StackResource created = create(index("fields", "RequestId"));

        assertEquals(ACCOUNT + "|" + INDEX + "|fields", created.getPhysicalId());
        assertEquals(Map.of("AccountId", ACCOUNT), created.getAttributes());
        assertEquals(List.of(INDEX + "|fields|{\"Fields\":[\"RequestId\"]}|null"), held());
        provisioner.delete(created, REGION);
        assertEquals(List.of(), held());
        provisioner.delete(created, REGION);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PolicyName", "PolicyType", "PolicyDocument"})
    void aRequiredPropertyIsRefusedByName(String required) {
        ObjectNode props = index("fields", "RequestId");
        props.remove(required);

        AwsRefusals.assertRefused("InvalidRequest", "Model validation failed (#: required key [" + required
                + "] not found)", () -> create(props));
        assertEquals(List.of(), held());
    }

    @Test
    void aTemplateThatSetsTheReadOnlyAccountMakesNoPolicy() {
        AwsRefusals.assertRefused("InvalidRequest",
                "AccountId is a ReadOnly property which cannot be specified in the template",
                () -> create(index("fields", "RequestId").put("AccountId", ACCOUNT)));
        assertEquals(List.of(), held());
    }

    @Test
    void aCreateRefusesTheNameOfAPolicyThatIsThere() {
        create(index("fields", "RequestId"));

        AwsRefusals.assertRefused("AlreadyExists", "Resource of type '" + TYPE + "' with identifier '" + ACCOUNT + "|"
                + INDEX + "|fields' already exists.", () -> create(index("fields", "SessionId")));
        assertEquals(List.of(INDEX + "|fields|{\"Fields\":[\"RequestId\"]}|null"), held());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aChangeInPlaceIsPutBackByARollback(boolean committed) {
        ObjectNode before = index("fields", "RequestId").put("SelectionCriteria", "LogGroupNamePrefix = \"/aws/\"");
        StackResource created = create(before);

        StackResource updated = update(created, before, index("fields", "SessionId"));

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        assertEquals(List.of(INDEX + "|fields|{\"Fields\":[\"SessionId\"]}|null"), held());
        ProvisionContexts.settle(provisioner, updated, committed);
        assertEquals(List.of(INDEX + (committed ? "|fields|{\"Fields\":[\"SessionId\"]}|null"
                : "|fields|{\"Fields\":[\"RequestId\"]}|LogGroupNamePrefix = \"/aws/\"")), held());
    }

    /** The account has room for one data protection policy, so the new one fits only once the old one is gone. */
    @ParameterizedTest
    @CsvSource({"audit, true", "audit, false", "masks, true", "masks, false"})
    void anotherNameOrTypeReplacesThePolicyAndARollbackPutsTheOldOneBack(String name, boolean committed) {
        ObjectNode before = protection("masks");
        StackResource created = create(before);
        ObjectNode after = "masks".equals(name) ? index("masks", "RequestId") : protection(name);

        StackResource updated = update(created, before, after);

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        String type = after.path("PolicyType").stringValue();
        String made = type + "|" + name + "|" + after.path("PolicyDocument").stringValue() + "|null";
        assertEquals(ACCOUNT + "|" + type + "|" + name, updated.getPhysicalId());
        assertEquals(List.of(made), held());
        ProvisionContexts.settle(provisioner, updated, committed);
        assertEquals(List.of(committed ? made : "DATA_PROTECTION_POLICY|masks|"
                + before.path("PolicyDocument").stringValue() + "|null"), held());
        assertEquals(committed ? ACCOUNT + "|" + type + "|" + name : created.getPhysicalId(), updated.getPhysicalId());
        provisioner.delete(updated, REGION);
        assertEquals(List.of(), held());
    }

    @Test
    void aReplacementThatIsRefusedLeavesTheOldPolicy() {
        ObjectNode before = index("fields", "RequestId");
        StackResource created = create(before);

        StackResource failed = update(created, before, index("other", "RequestId").put("Scope", "SOME"));

        assertEquals("scope must be ALL.", failed.getStatusReason());
        assertEquals(List.of(INDEX + "|fields|{\"Fields\":[\"RequestId\"]}|null"), held());
    }

    @Test
    void aReplacementUnderATakenNameLeavesBothPolicies() {
        ObjectNode before = index("fields", "RequestId").put("SelectionCriteria", "LogGroupNamePrefix = \"/ecs/\"");
        StackResource created = create(before);
        create(index("taken", "SessionId").put("SelectionCriteria", "LogGroupNamePrefix = \"/aws/\""));
        List<String> both = held();

        StackResource failed = update(created, before, index("taken", "RequestId"));

        assertEquals("Resource of type '" + TYPE + "' with identifier '" + ACCOUNT + "|" + INDEX
                + "|taken' already exists.", failed.getStatusReason());
        assertEquals(both, held());
    }

    @Test
    void anUpdateInPlaceOfAPolicyThatIsGoneFailsAndMakesNone() {
        ObjectNode before = index("fields", "RequestId");
        StackResource created = create(before);
        policies.deleteAccountPolicy("fields", INDEX, false, REGION);

        StackResource failed = update(created, before, index("fields", "SessionId"));

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertEquals(List.of(), held());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStubOfAStackFromBeforeTheTypeGivesWayToThePolicy(boolean committed) {
        StackResource stub = ProvisionContexts.stub(TYPE, "Policy");
        ObjectNode props = index("fields", "RequestId");

        StackResource updated = update(stub, props, props);

        assertEquals(ACCOUNT + "|" + INDEX + "|fields", updated.getPhysicalId());
        ProvisionContexts.settle(provisioner, updated, committed);
        assertEquals(committed ? ACCOUNT + "|" + INDEX + "|fields" : stub.getPhysicalId(), updated.getPhysicalId());
        assertEquals(committed ? 1 : 0, held().size());
        provisioner.delete(updated, REGION);
        assertEquals(List.of(), held());
    }

    private static ObjectNode protection(String name) {
        String document = """
                {"Name":"p","Version":"2021-06-01","Statement":[{"Sid":"audit",\
                "DataIdentifier":["arn:aws:dataprotection::aws:data-identifier/EmailAddress"],\
                "Operation":{"Audit":{"FindingsDestination":{}}}},{"Sid":"redact",\
                "DataIdentifier":["arn:aws:dataprotection::aws:data-identifier/EmailAddress"],\
                "Operation":{"Deidentify":{"MaskConfig":{}}}}]}""";
        return ((ObjectNode) ProvisionContexts.json("{}")).put("PolicyName", name)
                .put("PolicyType", "DATA_PROTECTION_POLICY").put("PolicyDocument", document);
    }
}

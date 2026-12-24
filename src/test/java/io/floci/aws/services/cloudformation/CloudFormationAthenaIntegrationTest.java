package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.AthenaException;
import software.amazon.awssdk.services.athena.model.DataCatalog;
import software.amazon.awssdk.services.athena.model.NamedQuery;
import software.amazon.awssdk.services.athena.model.PreparedStatement;
import software.amazon.awssdk.services.athena.model.Tag;
import software.amazon.awssdk.services.athena.model.WorkGroup;
import software.amazon.awssdk.services.athena.model.WorkGroupConfiguration;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code AWS::Athena::*} types through the AWS SDK. */
@QuarkusTest
class CloudFormationAthenaIntegrationTest {

    private static final String LAMBDA = "arn:aws:lambda:us-east-1:000000000000:function:";
    private static final String KEPT = """
            {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""";
    private static final String CONFIGURED = """
            "Description": "old", "State": "DISABLED", "WorkGroupConfiguration": {
              "EnforceWorkGroupConfiguration": false, "RequesterPaysEnabled": true,
              "BytesScannedCutoffPerQuery": 10000000, "ResultConfiguration": {"OutputLocation": "s3://results/old/",
                "EncryptionConfiguration": {"EncryptionOption": "SSE_KMS", "KmsKey": "old-key"},
                "ExpectedBucketOwner": "111122223333",
                "AclConfiguration": {"S3AclOption": "BUCKET_OWNER_FULL_CONTROL"}},
              "EngineVersion": {"SelectedEngineVersion": "Athena engine version 3"}},""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-athena");

    @Test
    void resourcesAreMadeChangedAndRemovedWithTheStack() {
        Stack created = stack.create(template("old", CONFIGURED, ""));
        String query = output(created, "Query");
        assertEquals(stack.name(), output(created, "Group"));
        assertEquals("counts", output(created, "Statement"));
        assertEquals(stack.name(), output(created, "Catalog"));
        assertEquals(query, output(created, "QueryId"));
        assertEquals("Athena engine version 3", output(created, "Engine"));
        assertEquals(String.valueOf(group().creationTime().getEpochSecond()), output(created, "Created"));
        assertOld(query);
        athena().tagResource(request -> request.resourceARN(arn("workgroup"))
                .tags(Tag.builder().key("owner").value("ops").build()));

        stack.update(template("new", "", CfnStackWaits.failingResourceAfter("Statement")), "UPDATE_ROLLBACK_COMPLETE");
        assertOld(query);
        assertEquals(Map.of("stage", "old", "owner", "ops"), tags("workgroup"));

        stack.update(template("old", CONFIGURED.replace("old-key", "next-key"), ""), "UPDATE_COMPLETE");
        assertEquals("next-key", group().configuration().resultConfiguration().encryptionConfiguration().kmsKey());

        Stack updated = stack.update(template("new", "", ""), "UPDATE_COMPLETE");
        WorkGroup group = group();
        WorkGroupConfiguration configuration = group.configuration();
        assertEquals("ENABLED", group.stateAsString());
        assertEquals("", group.description());
        assertTrue(configuration.enforceWorkGroupConfiguration());
        assertFalse(configuration.requesterPaysEnabled());
        assertNull(configuration.bytesScannedCutoffPerQuery());
        assertNull(configuration.resultConfiguration());
        assertEquals("AUTO", configuration.engineVersion().selectedEngineVersion());
        assertEquals(Map.of("stage", "new", "owner", "ops"), tags("workgroup"));
        DataCatalog catalog = catalog();
        assertEquals("LAMBDA", catalog.typeAsString());
        assertNull(catalog.description());
        assertEquals(Map.of("function", LAMBDA + "new"), catalog.parameters());
        assertEquals("SELECT 'new'", statement().queryStatement());
        assertNotEquals(query, output(updated, "Query"));
        NamedQuery replaced = query(output(updated, "Query"));
        assertEquals("SELECT 'new'", replaced.queryString());
        assertThat(replaced.name(), startsWith(stack.name() + "-Query-"));
        assertThrows(AthenaException.class, () -> query(query));

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertThrows(AthenaException.class, this::group);
        assertThrows(AthenaException.class, this::catalog);
    }

    /** A workgroup with queries from elsewhere stays, unless the template says that they go with it. */
    @Test
    void aWorkGroupInUseStays() {
        stack.create(groupAlone(""));
        athena().createNamedQuery(request -> request.name("kept").database("events").queryString("SELECT 1")
                .workGroup(stack.name()));

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertEquals("ENABLED", group().stateAsString());
        athena().deleteWorkGroup(request -> request.workGroup(stack.name()).recursiveDeleteOption(true));
    }

    @Test
    void aWorkGroupIsEmptiedWhenTheTemplateAsks() {
        stack.create(groupAlone("\"RecursiveDeleteOption\": true,"));
        athena().createNamedQuery(request -> request.name("gone").database("events").queryString("SELECT 1")
                .workGroup(stack.name()));
        stack.update(KEPT, "UPDATE_COMPLETE");
        assertThrows(AthenaException.class, this::group);
    }

    @Test
    void aNameThatIsTakenFails() {
        stack.create(KEPT);
        athena().createWorkGroup(request -> request.name(stack.name()));
        try {
            stack.update(groupAlone(""), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("already exists"));
            assertEquals("ENABLED", group().stateAsString());
        } finally {
            athena().deleteWorkGroup(request -> request.workGroup(stack.name()));
        }
    }

    private void assertOld(String query) {
        WorkGroup group = group();
        WorkGroupConfiguration configuration = group.configuration();
        assertEquals("DISABLED", group.stateAsString());
        assertEquals("old", group.description());
        assertFalse(configuration.enforceWorkGroupConfiguration());
        assertTrue(configuration.requesterPaysEnabled());
        assertEquals(10_000_000L, configuration.bytesScannedCutoffPerQuery());
        assertEquals("s3://results/old/", configuration.resultConfiguration().outputLocation());
        assertEquals("old-key", configuration.resultConfiguration().encryptionConfiguration().kmsKey());
        assertEquals("111122223333", configuration.resultConfiguration().expectedBucketOwner());
        assertEquals("BUCKET_OWNER_FULL_CONTROL",
                configuration.resultConfiguration().aclConfiguration().s3AclOptionAsString());
        assertEquals("Athena engine version 3", configuration.engineVersion().selectedEngineVersion());
        DataCatalog catalog = catalog();
        assertEquals("HIVE", catalog.typeAsString());
        assertEquals("a metastore", catalog.description());
        assertEquals(Map.of("metadata-function", LAMBDA + "old"), catalog.parameters());
        assertEquals("old", tags("datacatalog").get("stage"));
        assertEquals("SELECT 'old'", statement().queryStatement());
        assertEquals("SELECT 'old'", query(query).queryString());
        assertEquals("events", query(query).database());
        assertEquals(stack.name(), query(query).workGroup());
    }

    private String template(String stage, String configuration, String more) {
        String catalog = "old".equals(stage)
                ? "\"Type\": \"HIVE\", \"Description\": \"a metastore\","
                        + " \"Parameters\": {\"metadata-function\": \"%s\"}"
                : "\"Type\": \"LAMBDA\", \"Parameters\": {\"function\": \"%s\"}";
        return """
                {"Resources": {
                  "Group": {"Type": "AWS::Athena::WorkGroup", "Properties": {"Name": "%1$s", %3$s
                    "Tags": [{"Key": "stage", "Value": "%2$s"}]}},
                  "Catalog": {"Type": "AWS::Athena::DataCatalog", "Properties": {"Name": "%1$s", %4$s,
                    "Tags": [{"Key": "stage", "Value": "%2$s"}]}},
                  "Query": {"Type": "AWS::Athena::NamedQuery", "Properties": {"Database": "events",
                    "WorkGroup": {"Ref": "Group"}, "QueryString": "SELECT '%2$s'"}},
                  "Statement": {"Type": "AWS::Athena::PreparedStatement", "Properties": {"StatementName": "counts",
                    "WorkGroup": {"Ref": "Group"}, "QueryStatement": "SELECT '%2$s'"}}%5$s},
                 "Outputs": {
                  "Group": {"Value": {"Ref": "Group"}}, "Catalog": {"Value": {"Ref": "Catalog"}},
                  "Query": {"Value": {"Ref": "Query"}}, "Statement": {"Value": {"Ref": "Statement"}},
                  "QueryId": {"Value": {"Fn::GetAtt": ["Query", "NamedQueryId"]}},
                  "Created": {"Value": {"Fn::GetAtt": ["Group", "CreationTime"]}},
                  "Engine": {"Value": {"Fn::GetAtt":
                    ["Group", "WorkGroupConfiguration.EngineVersion.EffectiveEngineVersion"]}}}}
                """.formatted(stack.name(), stage, configuration, catalog.formatted(LAMBDA + stage), more);
    }

    private String groupAlone(String properties) {
        return """
                {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"},
                  "Group": {"Type": "AWS::Athena::WorkGroup", "Properties": {%s "Name": "%s"}}}}
                """.formatted(properties, stack.name());
    }

    private WorkGroup group() {
        return athena().getWorkGroup(request -> request.workGroup(stack.name())).workGroup();
    }

    private DataCatalog catalog() {
        return athena().getDataCatalog(request -> request.name(stack.name())).dataCatalog();
    }

    private PreparedStatement statement() {
        return athena().getPreparedStatement(request -> request.workGroup(stack.name()).statementName("counts"))
                .preparedStatement();
    }

    private NamedQuery query(String id) {
        return athena().getNamedQuery(request -> request.namedQueryId(id)).namedQuery();
    }

    private String arn(String kind) {
        return "arn:aws:athena:us-east-1:000000000000:" + kind + "/" + stack.name();
    }

    private Map<String, String> tags(String kind) {
        return athena().listTagsForResource(request -> request.resourceARN(arn(kind))).tags().stream()
                .filter(tag -> !tag.key().startsWith("aws:")).collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private AthenaClient athena() {
        return stack.client(AthenaClient.builder());
    }
}

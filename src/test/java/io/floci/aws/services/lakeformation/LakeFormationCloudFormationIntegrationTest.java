package io.floci.aws.services.lakeformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lakeformation.model.AddLFTagsToResourceRequest;
import io.floci.aws.services.lakeformation.model.DataLakePrincipal;
import io.floci.aws.services.lakeformation.model.DataLakeSettings;
import io.floci.aws.services.lakeformation.model.DescribeResourceRequest;
import io.floci.aws.services.lakeformation.model.GetLFTagRequest;
import io.floci.aws.services.lakeformation.model.GrantPermissionsRequest;
import io.floci.aws.services.lakeformation.model.LFTagPair;
import io.floci.aws.services.lakeformation.model.ListPermissionsRequest;
import io.floci.aws.services.lakeformation.model.PrincipalResourcePermissions;
import io.floci.aws.services.lakeformation.model.RemoveLFTagsFromResourceRequest;
import io.floci.aws.services.lakeformation.model.Resource;
import io.floci.aws.services.lakeformation.model.ResourceInfo;
import io.floci.aws.services.lakeformation.model.RevokePermissionsRequest;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code AWS::LakeFormation} types, each test in a database of its own. */
@QuarkusTest
class LakeFormationCloudFormationIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/";

    @Inject
    LakeFormationService lakeFormation;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-lf");

    private Optional<DataLakeSettings> settingsBefore;

    @BeforeEach
    void clearSettings() {
        settingsBefore = lakeFormation.storedDataLakeSettings(REGION);
        lakeFormation.restoreDataLakeSettings(REGION, Optional.empty());
    }

    @AfterEach
    void restoreWhatOtherTestsRead() {
        granted("first").keySet().forEach(permission -> {
            RevokePermissionsRequest request = new RevokePermissionsRequest();
            request.setPrincipal(mapper.convertValue(principal("first"), DataLakePrincipal.class));
            request.setResource(database());
            request.setPermissions(List.of(permission));
            lakeFormation.revokePermissions(REGION, request);
        });
        lakeFormation.restoreDataLakeSettings(REGION, settingsBefore);
    }

    @Test
    void locationsTagsAndGrantsChangeInPlaceAndRollBack() {
        Stack created = stack.create(lake("one", ""));
        String name = stack.name();
        assertEquals("arn:aws:s3:::" + name, output(created, "LocationId"));
        assertEquals(name, output(created, "Tag"));
        String database = "{\"Catalog\":null,\"Database\":{\"CatalogId\":\"" + ACCOUNT + "\",\"Name\":\"" + name
                + "\"},\"Table\":null,\"TableWithColumns\":null";
        assertEquals(database + "}|[{\"CatalogId\":null,\"TagKey\":\"" + name + "\",\"TagValues\":null}]",
                output(created, "Tagged"));
        assertEquals(database + "}", output(created, "TaggedResource"));
        assertEquals("{\"DataLakePrincipalIdentifier\":\"" + ROLE + "reader\"}|" + database
                + ",\"DataLocation\":null,\"DataCellsFilter\":null,\"LFTag\":null,\"LFTagPolicy\":null}",
                output(created, "Reader"));
        assertEquals(output(created, "Writer"), output(created, "WriterId"));
        assertHas("one");

        stack.update(lake("two", CfnStackWaits.failingResourceAfter("Writer")), "UPDATE_ROLLBACK_COMPLETE");
        assertHas("one");

        Stack updated = stack.update(lake("two", ""), "UPDATE_COMPLETE");
        for (String output : List.of("LocationId", "Tag", "Tagged", "Reader", "Writer")) {
            assertEquals(output(created, output), output(updated, output));
        }
        assertHas("two");

        CfnStackWaits.deleteStack(name);
        assertThrows(AwsException.class, this::location);
        assertThrows(AwsException.class, this::tagValues);
        assertEquals(Map.of(), tags());
        assertEquals(Set.of(), granted("reader").keySet());
        assertEquals(Set.of(), granted("writer").keySet());
    }

    @Test
    void aGrantLeavesWhatOthersGrantedToAPermissionsResource() {
        String template = """
                {"Resources": {"Grant": {"Type": "AWS::LakeFormation::Permissions", "Properties": {
                  "DataLakePrincipal": {"DataLakePrincipalIdentifier": "%2$s%3$s"},
                  "Resource": {"DatabaseResource": {"CatalogId": "%4$s", "Name": "%1$s"}},
                  "Permissions": ["%5$s"]}}}}""";
        stack.create(template.formatted(stack.name(), ROLE, "first", ACCOUNT, "ALTER"));
        grant("first", "DROP");
        stack.update(template.formatted(stack.name(), ROLE, "first", ACCOUNT, "DESCRIBE"), "UPDATE_COMPLETE");
        assertEquals(Set.of("DESCRIBE", "DROP"), granted("first").keySet());

        stack.update(template.formatted(stack.name(), ROLE, "second", ACCOUNT, "ALTER"), "UPDATE_COMPLETE");
        assertEquals(Set.of("DROP"), granted("first").keySet());
        assertEquals(Set.of("ALTER"), granted("second").keySet());

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(Set.of("DROP"), granted("first").keySet());
        assertEquals(Set.of(), granted("second").keySet());
    }

    /** AWS's page: "revokes all permissions (even manually granted ones) that the principal has on the resource". */
    @Test
    void aPrincipalPermissionsIsAllOfThePrincipalsGrant() {
        String columns = """
                {"Resources": {"Grant": {"Type": "AWS::LakeFormation::PrincipalPermissions", "Properties": {
                  "Principal": {"DataLakePrincipalIdentifier": "%2$sreader"},
                  "Resource": {"TableWithColumns": {"CatalogId": "%3$s", "DatabaseName": "%1$s", "Name": "t",
                    "ColumnNames": ["a|b", "c"]}},
                  "Permissions": ["SELECT"], "PermissionsWithGrantOption": []}}}}"""
                .formatted(stack.name(), ROLE, ACCOUNT);
        stack.create(columns);

        String other = stack.name() + "-second";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), other, columns, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(other), containsString("already exists"));
        CfnStackWaits.deleteStack(other);

        assertEquals(1, grantsInDatabase());
        CfnStackWaits.deleteStack(stack.name());
        assertEquals(0, grantsInDatabase());
    }

    @Test
    void anAssociationKeepsTheTagsItSharesWithTheOneItReplaces() {
        String template = """
                {"Resources": {"Tagged": {"Type": "AWS::LakeFormation::TagAssociation", "Properties": {
                  "Resource": {"Database": {"CatalogId": "%2$s", "Name": "%1$s"}}, "LFTags": [
                    {"CatalogId": "%2$s", "TagKey": "kept", "TagValues": ["v"]},
                    {"CatalogId": "%2$s", "TagKey": "%3$s", "TagValues": ["v"]}]}}%4$s}}""";
        stack.create(template.formatted(stack.name(), ACCOUNT, "dropped", ""));

        stack.update(template.formatted(stack.name(), ACCOUNT, "added", CfnStackWaits.failingResourceAfter("Tagged")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("kept", List.of("v"), "dropped", List.of("v")), tags());

        stack.update(template.formatted(stack.name(), ACCOUNT, "added", ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("kept", List.of("v"), "added", List.of("v")), tags());
    }

    @Test
    void aTagUnderAnotherLogicalIdStays() {
        stack.create(associations("", "Former: kept=v dropped=v"));

        stack.update(associations(CfnStackWaits.failingResourceAfter("Renamed"), "Renamed: kept=w added=w"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("kept", List.of("v"), "dropped", List.of("v")), tags());

        stack.update(associations("", "Renamed: kept=v"), "UPDATE_COMPLETE");
        assertEquals(Map.of("kept", List.of("v")), tags());

        // Taken off outside the stack: the rollback of the next one leaves nothing of what it put there.
        removeTags("kept", "v");
        stack.update(associations(CfnStackWaits.failingResourceAfter("Again"), "Again: kept=w"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of(), tags());

        stack.update(associations("", "Again: kept=v"), "UPDATE_COMPLETE");
        assertEquals(Map.of("kept", List.of("v")), tags());
        stack.update(associations(""), "UPDATE_COMPLETE");
        assertEquals(Map.of(), tags());
    }

    @Test
    void aTagMovesToAnotherAssociationAndBack() {
        addTags("outside", "o");
        stack.create(associations("", "One: kept=v moved=v"));
        Map<String, List<String>> before =
                Map.of("kept", List.of("v"), "moved", List.of("v"), "outside", List.of("o"));
        assertEquals(before, tags());

        String one = "One: kept=v";
        String two = "Two: moved=w outside=w";
        stack.update(associations(CfnStackWaits.failingResourceAfter("Two"), one, two), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, tags(), "One leaves it before Two takes it");
        stack.update(associations(CfnStackWaits.failingResourceAfter("One"), two, one), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, tags(), "Two takes it before One leaves it");

        stack.update(associations("", two, one), "UPDATE_COMPLETE");
        assertEquals(Map.of("kept", List.of("v"), "moved", List.of("w"), "outside", List.of("w")), tags());
        stack.update(associations("", one), "UPDATE_COMPLETE");
        assertEquals(Map.of("kept", List.of("v")), tags());
    }

    @Test
    void aCreateThatFailsPutsBackTheTagItWroteOver() {
        addTags("taken", "o");
        addTags("other", "o");
        String failing = stack.name() + "-failing";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), failing,
                associations(CfnStackWaits.failingResourceAfter("One"), "One: taken=w added=w"), "ROLLBACK_COMPLETE");
        assertEquals(Map.of("taken", List.of("o"), "other", List.of("o")), tags());
        CfnStackWaits.deleteStack(failing);
        assertEquals(Map.of("taken", List.of("o"), "other", List.of("o")), tags());
    }

    @Test
    void settingsGrowByWhatTheStackAddsAndLoseItAgain() {
        lakeFormation.restoreDataLakeSettings(REGION, Optional.of(mapper.convertValue(Map.of(
                "DataLakeAdmins", List.of(principal("outside")), "TrustedResourceOwners", List.of("111122223333")),
                DataLakeSettings.class)));
        Stack created = stack.create(settings("APPEND", true, "", "outside", "first"));
        assertEquals(ACCOUNT + "|" + output(created, "Unique"), output(created, "Settings"));
        assertEquals(List.of(ROLE + "outside", ROLE + "first"), admins());
        assertEquals(List.of("111122223333"), stored().getTrustedResourceOwners());
        assertTrue(stored().getAllowExternalDataFiltering());

        stack.update(settings("APPEND", false, CfnStackWaits.failingResourceAfter("Lake"), "second"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(ROLE + "outside", ROLE + "first"), admins());

        assertTrue(stored().getAllowExternalDataFiltering());

        stack.update(settings("APPEND", true, "", "second"), "UPDATE_COMPLETE");
        assertEquals(List.of(ROLE + "outside", ROLE + "second"), admins());

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(List.of(ROLE + "outside"), admins());
        assertNull(stored().getAllowExternalDataFiltering());
    }

    @Test
    void settingsUnderAnotherLogicalIdKeepWhatTheyAdded() {
        lakeFormation.restoreDataLakeSettings(REGION, Optional.of(mapper.convertValue(Map.of(
                "DataLakeAdmins", List.of(principal("outside"))), DataLakeSettings.class)));
        stack.create(settings("APPEND", true, "", "first", "second"));

        String failing = CfnStackWaits.failingResourceAfter("Lake");
        String renamed = settings("APPEND", false, failing, "first", "third").replace("\"Lake\"", "\"Renamed\"");
        stack.update(renamed, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(ROLE + "outside", ROLE + "first", ROLE + "second"), admins());
        assertTrue(stored().getAllowExternalDataFiltering());

        stack.update(settings("APPEND", true, "", "first", "third").replace("\"Lake\"", "\"Renamed\""),
                "UPDATE_COMPLETE");
        assertEquals(List.of(ROLE + "outside", ROLE + "first", ROLE + "third"), admins());
        assertTrue(stored().getAllowExternalDataFiltering());

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(List.of(ROLE + "outside"), admins());
        assertNull(stored().getAllowExternalDataFiltering());
    }

    @Test
    void anAdministratorMovesToOtherSettingsAndBack() {
        String more = """
                , "More": {"Type": "AWS::LakeFormation::DataLakeSettings", "DependsOn": "Lake", "Properties": {
                  "Admins": [{"DataLakePrincipalIdentifier": "%smoved"}]}}""".formatted(ROLE);
        stack.create(settings("APPEND", false, "", "kept", "moved"));

        stack.update(settings("APPEND", false, more + CfnStackWaits.failingResourceAfter("More"), "kept"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of(ROLE + "kept", ROLE + "moved"), Set.copyOf(admins()));

        stack.update(settings("APPEND", false, more, "kept"), "UPDATE_COMPLETE");
        assertEquals(Set.of(ROLE + "kept", ROLE + "moved"), Set.copyOf(admins()));

        stack.update(settings("APPEND", false, "", "kept"), "UPDATE_COMPLETE");
        assertEquals(List.of(ROLE + "kept"), admins());
    }

    @Test
    void replacingSettingsComeBackWhenTheStackFails() {
        DataLakeSettings before = mapper.convertValue(Map.of("DataLakeAdmins", List.of(principal("outside"))),
                DataLakeSettings.class);
        lakeFormation.restoreDataLakeSettings(REGION, Optional.of(before));
        String failing = stack.name() + "-failing";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), failing,
                settings("REPLACE", false, CfnStackWaits.failingResourceAfter("Lake"), "first"), "ROLLBACK_COMPLETE");
        assertEquals(List.of(ROLE + "outside"), admins());
        CfnStackWaits.deleteStack(failing);

        stack.create(settings("REPLACE", false, "", "first"));
        assertEquals(List.of(ROLE + "first"), admins());
    }

    private void assertHas(String step) {
        boolean first = "one".equals(step);
        ResourceInfo location = location();
        assertEquals(ROLE + step, location.getRoleArn());
        assertEquals(!first, location.getHybridAccessEnabled());
        assertEquals(Set.of("kept", step), Set.copyOf(tagValues()));
        assertEquals(Map.of(stack.name(), List.of(step)), tags());
        assertEquals(first ? Map.of("ALTER", true, "DESCRIBE", true) : Map.of("DESCRIBE", false, "DROP", false),
                granted("reader"));
        assertEquals(first ? Map.of("ALTER", true, "DESCRIBE", true) : Map.of("DESCRIBE", false, "DROP", false),
                granted("writer"));
    }

    private ResourceInfo location() {
        DescribeResourceRequest request = new DescribeResourceRequest();
        request.setResourceArn("arn:aws:s3:::" + stack.name());
        return lakeFormation.describeResource(REGION, request).getResourceInfo();
    }

    private List<String> tagValues() {
        GetLFTagRequest request = new GetLFTagRequest();
        request.setTagKey(stack.name());
        return lakeFormation.getLFTag(REGION, request).getTagValues();
    }

    private Map<String, List<String>> tags() {
        Map<String, List<String>> tags = new TreeMap<>();
        for (LFTagPair tag : lakeFormation.resourceLFTags(REGION, null, database())) {
            tags.put(tag.getTagKey(), tag.getTagValues());
        }
        return tags;
    }

    private void addTags(String key, String value) {
        AddLFTagsToResourceRequest request = new AddLFTagsToResourceRequest();
        request.setResource(database());
        request.setLfTags(List.of(tag(key, value)));
        lakeFormation.addLFTagsToResource(REGION, request);
    }

    private void removeTags(String key, String value) {
        RemoveLFTagsFromResourceRequest request = new RemoveLFTagsFromResourceRequest();
        request.setResource(database());
        request.setLfTags(List.of(tag(key, value)));
        lakeFormation.removeLFTagsFromResource(REGION, request);
    }

    private LFTagPair tag(String key, String value) {
        return mapper.convertValue(Map.of("CatalogId", ACCOUNT, "TagKey", key, "TagValues", List.of(value)),
                LFTagPair.class);
    }

    /** A template with {@code associations}, such as {@code Tagged: key=value}, each made after the one before. */
    private String associations(String more, String... associations) {
        StringBuilder resources = new StringBuilder("""
                "Kept": {"Type": "AWS::CloudFormation::WaitConditionHandle"}""");
        String previous = "Kept";
        for (String association : associations) {
            String[] parts = association.split(": ");
            resources.append("""
                    , "%s": {"Type": "AWS::LakeFormation::TagAssociation", "DependsOn": "%s", "Properties": {
                      "Resource": {"Database": {"CatalogId": "%s", "Name": "%s"}}, "LFTags": %s}}"""
                    .formatted(parts[0], previous, ACCOUNT, stack.name(), mapper.writeValueAsString(
                            Stream.of(parts[1].split(" ")).map(tag -> tag.split("="))
                                    .map(tag -> tag(tag[0], tag[1])).toList())));
            previous = parts[0];
        }
        return "{\"Resources\": {" + resources + more + "}}";
    }

    private Resource database() {
        return mapper.convertValue(Map.of("Database", Map.of("CatalogId", ACCOUNT, "Name", stack.name())),
                Resource.class);
    }

    private static Map<String, String> principal(String role) {
        return Map.of("DataLakePrincipalIdentifier", ROLE + role);
    }

    /** What the role may do with the test's database, and whether it may grant it to others. */
    private Map<String, Boolean> granted(String role) {
        ListPermissionsRequest request = new ListPermissionsRequest();
        request.setPrincipal(mapper.convertValue(principal(role), DataLakePrincipal.class));
        request.setResource(database());
        Map<String, Boolean> granted = new TreeMap<>();
        for (PrincipalResourcePermissions held :
                lakeFormation.listPermissions(REGION, request).getPrincipalResourcePermissions()) {
            List<String> grantable = held.getPermissionsWithGrantOption();
            held.getPermissions().forEach(permission ->
                    granted.put(permission, grantable != null && grantable.contains(permission)));
        }
        return granted;
    }

    private long grantsInDatabase() {
        return lakeFormation.listPermissions(REGION, new ListPermissionsRequest()).getPrincipalResourcePermissions()
                .stream().filter(held -> held.getResource().getTableWithColumns() != null
                        && stack.name().equals(held.getResource().getTableWithColumns().getDatabaseName())).count();
    }

    private void grant(String role, String permission) {
        GrantPermissionsRequest request = new GrantPermissionsRequest();
        request.setPrincipal(mapper.convertValue(principal(role), DataLakePrincipal.class));
        request.setResource(database());
        request.setPermissions(List.of(permission));
        lakeFormation.grantPermissions(REGION, request);
    }

    private DataLakeSettings stored() {
        return lakeFormation.storedDataLakeSettings(REGION).orElseThrow();
    }

    private List<String> admins() {
        return stored().getDataLakeAdmins().stream().map(DataLakePrincipal::getDataLakePrincipalIdentifier).toList();
    }

    private static String settings(String mutation, boolean filtering, String more, String... admins) {
        String principals = Stream.of(admins).map(admin ->
                "{\"DataLakePrincipalIdentifier\": \"" + ROLE + admin + "\"}").collect(Collectors.joining(", "));
        return """
                {"Resources": {"Lake": {"Type": "AWS::LakeFormation::DataLakeSettings", "Properties": {
                  "Admins": [%s], "AllowExternalDataFiltering": %s, "MutationType": "%s"}}%s},
                 "Outputs": {"Settings": {"Value": {"Ref": "Lake"}},
                  "Unique": {"Value": {"Fn::GetAtt": ["Lake", "UniqueId"]}}}}"""
                .formatted(principals, filtering, mutation, more);
    }

    private String lake(String step, String more) {
        boolean first = "one".equals(step);
        return """
                {"Resources": {
                  "Location": {"Type": "AWS::LakeFormation::Resource", "Properties": {
                    "ResourceArn": "arn:aws:s3:::%1$s", "UseServiceLinkedRole": false, "RoleArn": "%3$s%2$s",
                    "HybridAccessEnabled": %5$s}},
                  "Tag": {"Type": "AWS::LakeFormation::Tag", "Properties": {"TagKey": "%1$s",
                    "TagValues": ["kept", "%2$s"]}},
                  "Tagged": {"Type": "AWS::LakeFormation::TagAssociation", "Properties": {
                    "Resource": {"Database": {"CatalogId": "%4$s", "Name": "%1$s"}},
                    "LFTags": [{"CatalogId": "%4$s", "TagKey": {"Ref": "Tag"}, "TagValues": ["%2$s"]}]}},
                  "Reader": {"Type": "AWS::LakeFormation::PrincipalPermissions", "Properties": {
                    "Principal": {"DataLakePrincipalIdentifier": "%3$sreader"},
                    "Resource": {"Database": {"CatalogId": "%4$s", "Name": "%1$s"}},
                    "Permissions": %6$s, "PermissionsWithGrantOption": %7$s}},
                  "Writer": {"Type": "AWS::LakeFormation::Permissions", "Properties": {
                    "DataLakePrincipal": {"DataLakePrincipalIdentifier": "%3$swriter"},
                    "Resource": {"DatabaseResource": {"CatalogId": "%4$s", "Name": "%1$s"}},
                    "Permissions": %6$s, "PermissionsWithGrantOption": %7$s},
                    "DependsOn": ["Location", "Tagged", "Reader"]}%8$s},
                 "Outputs": {
                  "LocationId": {"Value": {"Fn::GetAtt": ["Location", "Id"]}}, "Tag": {"Value": {"Ref": "Tag"}},
                  "Tagged": {"Value": {"Ref": "Tagged"}},
                  "TaggedResource": {"Value": {"Fn::GetAtt": ["Tagged", "ResourceIdentifier"]}},
                  "Reader": {"Value": {"Ref": "Reader"}}, "Writer": {"Value": {"Ref": "Writer"}},
                  "WriterId": {"Value": {"Fn::GetAtt": ["Writer", "Id"]}}}}"""
                .formatted(stack.name(), step, ROLE, ACCOUNT, !first,
                        first ? "[\"ALTER\", \"DESCRIBE\"]" : "[\"DESCRIBE\", \"DROP\"]",
                        first ? "[\"ALTER\", \"DESCRIBE\"]" : "[]", more);
    }
}

package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.Option;
import software.amazon.awssdk.services.rds.model.OptionGroup;
import software.amazon.awssdk.services.rds.model.OptionGroupNotFoundException;
import software.amazon.awssdk.services.rds.model.OptionSetting;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code AWS::RDS::OptionGroup}: its options and tags follow the template, and a failed update puts them back. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsOptionGroupIntegrationTest {

    private static final String MEMCACHED = """
            {"OptionName": "MEMCACHED", "Port": "%s", "VpcSecurityGroupMemberships": ["sg-1"],
             "OptionSettings": [{"Name": "CHUNK_SIZE", "Value": "%s"}]}""";
    private static final String AUDIT = "{\"OptionName\": \"MARIADB_AUDIT_PLUGIN\"}";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-options");

    @Test
    void theOptionsAndTagsFollowTheTemplateAndAnotherEngineVersionReplacesTheGroup() {
        Stack created = stack.create(template("8.0", MEMCACHED.formatted("11211", "32"), "dev", ""));
        String name = output(created, "Name");
        assertEquals(Map.of("MEMCACHED", "11211 {CHUNK_SIZE=32}"), options(name));
        assertEquals(Map.of("env", "dev"), tags(name));

        rds().modifyOptionGroup(request -> request.optionGroupName(name)
                .optionsToInclude(option -> option.optionName("ADDED_OUTSIDE")));
        Stack changed = stack.update(template("8.0", MEMCACHED.formatted("11212", "64") + "," + AUDIT, "prod", ""),
                "UPDATE_COMPLETE");
        assertEquals(name, output(changed, "Name"));
        assertEquals(Map.of("MEMCACHED", "11212 {CHUNK_SIZE=64}", "MARIADB_AUDIT_PLUGIN", "null {}",
                "ADDED_OUTSIDE", "null {}"), options(name));
        assertEquals(Map.of("env", "prod"), tags(name));

        stack.update(template("8.0", AUDIT, null, ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("MARIADB_AUDIT_PLUGIN", "null {}", "ADDED_OUTSIDE", "null {}"), options(name));
        assertEquals(Map.of(), tags(name));

        String replacement = output(stack.update(template("8.4", AUDIT, null, ""), "UPDATE_COMPLETE"), "Name");
        assertEquals("8.4", group(replacement).majorEngineVersion());
        assertThrows(OptionGroupNotFoundException.class, () -> group(name));
    }

    @Test
    void aFailedUpdatePutsTheOptionsAndTagsBackAndRemovesAReplacement() {
        String name = output(stack.create(template("8.0", MEMCACHED.formatted("11211", "32"), "dev", "")), "Name");
        OptionGroup before = group(name);
        String failing = CfnStackWaits.failingResourceAfter("Options");

        stack.update(template("8.0", AUDIT, "prod", failing), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, group(name));
        assertEquals(Map.of("env", "dev"), tags(name));

        stack.update(template("8.4", AUDIT, "prod", failing), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, group(name));
        assertEquals(List.of(name), rds().describeOptionGroups(request -> request.engineName("mysql"))
                .optionGroupsList().stream().map(OptionGroup::optionGroupName)
                .filter(group -> group.startsWith(stack.name())).toList());
    }

    private static String template(String version, String options, String env, String more) {
        return """
                {"Resources": {"Options": {"Type": "AWS::RDS::OptionGroup", "Properties": {"EngineName": "mysql",
                  "MajorEngineVersion": "%s", "OptionGroupDescription": "options", "OptionConfigurations": [%s]%s}}%s},
                 "Outputs": {"Name": {"Value": {"Ref": "Options"}}}}"""
                .formatted(version, options, env == null ? "" : """
                        , "Tags": [{"Key": "env", "Value": "%s"}]""".formatted(env), more);
    }

    private OptionGroup group(String name) {
        return rds().describeOptionGroups(request -> request.optionGroupName(name)).optionGroupsList().getFirst();
    }

    private Map<String, String> options(String name) {
        return group(name).options().stream().collect(Collectors.toMap(Option::optionName,
                option -> option.port() + " " + option.optionSettings().stream()
                        .collect(Collectors.toMap(OptionSetting::name, OptionSetting::value))));
    }

    private Map<String, String> tags(String name) {
        return rds().listTagsForResource(request -> request.resourceName(group(name).optionGroupArn())).tagList()
                .stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}

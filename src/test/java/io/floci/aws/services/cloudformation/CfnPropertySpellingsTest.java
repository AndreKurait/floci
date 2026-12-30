package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestShapeModel;
import io.floci.aws.core.common.RequestShapeModel.Shape;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Which names of a template's properties are another spelling of one the handler's requests are decided by. */
class CfnPropertySpellingsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final RequestShapeModel SCHEMAS =
            RequestShapeModel.load("aws/cfn-property-types.json", "CloudFormation property types");

    /** Every type of the table, so that one whose provisioner reads either case is held whichever it is. */
    static Set<String> types() throws IOException {
        try (InputStream in = CfnPropertySpellingsTest.class.getResourceAsStream("/aws/cfn-handler-requests.json")) {
            return new TreeSet<>(MAPPER.readTree(in).path("types").propertyNames());
        }
    }

    @ParameterizedTest
    @MethodSource("types")
    void everyPropertyIsTakenUnderItsOwnNameAlone(String type) {
        Set<String> properties = CfnHandlerRequests.properties(type);
        assertTrue(properties.size() > 0, type);
        for (String property : properties) {
            String[] steps = property.split("/");
            assertDoesNotThrow(() -> check(type, template(steps, steps.length, false, "")), property);
            for (int at = 0; at < steps.length && !steps[at].contains("-"); at++) {
                String name = CfnPropertyValues.property(steps[at]);
                for (String other : otherSpellings(name)) {
                    assertRefused(type, template(steps, at, false, other), other);
                    assertRefused(type, template(steps, at, true, other), other);
                }
            }
        }
    }

    private static Set<String> otherSpellings(String name) {
        Set<String> others = new TreeSet<>(List.of(name.substring(0, 1).toLowerCase(Locale.ROOT) + name.substring(1),
                name.toLowerCase(Locale.ROOT), name.toUpperCase(Locale.ROOT)));
        others.remove(name);
        return others;
    }

    /**
     * A template that gives the property {@code steps} lead to, with the one at {@code at} under the name
     * {@code other}, {@code beside} its own or alone.
     */
    private static JsonNode template(String[] steps, int at, boolean beside, String other) {
        JsonNode value = MAPPER.getNodeFactory().stringNode("value");
        for (int i = steps.length - 1; i >= 0; i--) {
            String name = CfnPropertyValues.property(steps[i]);
            ObjectNode structure = MAPPER.createObjectNode();
            if (i != at || beside) {
                structure.set(name, value);
            }
            if (i == at) {
                structure.set(other, value.deepCopy());
            }
            String list = i == 0 ? "" : steps[i - 1].substring(CfnPropertyValues.property(steps[i - 1]).length());
            value = list.isEmpty() ? structure : list.equals("{}") ? MAPPER.createObjectNode().set("key", structure)
                    : MAPPER.createArrayNode().add(structure);
        }
        return value;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', textBlock = """
            AWS::CodeBuild::Project | {"Name": "a", "Tags": [{"Key": "stage", "Value": "dev", "value": "prod"}]} | value
            AWS::CodeBuild::Project | {"Name": "a", "Tags": [{"key": "stage", "value": "prod"}]} | key
            AWS::CodeBuild::Project | {"Name": "a", "tags": [{"key": "stage", "value": "prod"}]} | tags
            AWS::CodeBuild::Project | {"Name": "a", "Description": "one", "description": "two"} | description
            AWS::EC2::Volume | {"Tags": [{"Key": "stage", "Value": "dev"}, {"Key": "team", "VALUE": "red"}]} | VALUE
            AWS::EC2::LaunchTemplate | {"TagSpecifications": [{"ResourceType": "launch-template", \
              "Tags": [{"Key": "stage", "Value": "dev", "value": "prod"}]}]} | value
            AWS::FIS::ExperimentTemplate | {"Actions": {"a": {"ActionId": "a"}, "b": {"actionId": "b"}}} | actionId
            AWS::OpenSearchService::Domain | {"LogPublishingOptions": {"AUDIT_LOGS": \
              {"CloudWatchLogsLogGroupArn": "a", "cloudWatchLogsLogGroupArn": "b"}}} | cloudWatchLogsLogGroupArn
            """)
    void aMemberIsRefusedInAListAndInAMap(String type, String properties, String name) {
        assertRefused(type, MAPPER.readTree(properties), name);
    }

    /** Names the template chooses, those of a document among them, and properties that nothing is decided by. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', textBlock = """
            AWS::SSM::Parameter | {"Name": "a", "Tags": {"Key": "a", "key": "b", "name": "c", "NAME": "d"}}
            AWS::CodeBuild::Project | {"Tags": [{"Key": "Key", "Value": "a"}, {"Key": "key", "Value": "b"}]}
            AWS::Batch::JobDefinition | {"ContainerProperties": {"LogConfiguration": {"LogDriver": "awslogs", \
              "Options": {"awslogs-group": "a", "Awslogs-Group": "b", "name": "c", "Name": "d"}}}}
            AWS::FIS::ExperimentTemplate | {"Actions": {"stop": {"ActionId": "a"}, "Stop": {"ActionId": "b"}}}
            AWS::Batch::JobDefinition | {"Parameters": {"name": "a", "Name": "b", "jobDefinitionName": "c"}}
            AWS::Lambda::Function | {"FunctionName": "a", "Environment": {"Variables": {"Path": "a", "PATH": "b"}}}
            AWS::ElastiCache::ParameterGroup | {"Properties": {"properties": "a", "Properties": "b"}}
            AWS::CloudWatch::Dashboard | {"DashboardName": "a", "DashboardBody": {"dashboardName": "b", "Name": "c"}}
            AWS::KMS::Key | {"KeyPolicy": {"Version": "2012-10-17", "Id": "a", "id": "b", "Statement": []}}
            AWS::CodeBuild::Project | {"Name": "a", "Unheard": "b"}
            Custom::Thing | {"Name": "a", "name": "b"}
            """)
    void aKeyOfTheTemplatesOwnIsFree(String type, String properties) {
        assertDoesNotThrow(() -> check(type, MAPPER.readTree(properties)));
    }

    /** What an intrinsic function gives a property is looked at as a value written there is. */
    @Test
    void aStructureIsLookedAtAsItResolves() {
        JsonNode reference = MAPPER.readTree("{\"Source\": {\"Ref\": \"Source\"}}");
        UnaryOperator<JsonNode> resolve = value -> MAPPER.readTree("{\"Location\": \"a\", \"location\": \"b\"}");
        AwsException refused = assertThrows(AwsException.class, () ->
                CfnPropertySpellings.requireDeclared("AWS::CodeBuild::Project", reference, resolve));
        assertEquals("The type has no property location, so what it gives the resource is not known.",
                refused.getMessage());
    }

    /** Each property has the spelling of the type's schema, so what a template may give is never refused. */
    @Test
    void theNamesAreThoseOfTheSchemas() throws IOException {
        Map<String, Set<String>> schemas = new HashMap<>();
        try (InputStream in = CfnPropertySpellingsTest.class
                .getResourceAsStream("/cloudformation/schema-surface.tsv")) {
            new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().map(line -> line.split("[\t,]"))
                    .forEach(row -> schemas.put(row[0], new HashSet<>(Arrays.asList(row).subList(1, row.length))));
        }
        for (String type : types()) {
            for (String property : CfnHandlerRequests.properties(type)) {
                String name = CfnPropertyValues.property(property);
                // An attribute of a structure, as ProductionEnvironment.EnvironmentName, is none a template gives.
                assertTrue(name.contains(".") || schemas.get(type).contains(name), type + " " + name);
            }
        }
    }

    /**
     * Each name on the way to a part of a property is one of the structure the type's schema has there, so that no key
     * of a map is taken for one. The options of a log driver, a map, are told by their hyphens.
     */
    @ParameterizedTest
    @MethodSource("types")
    void theWayToAPartOfAPropertyLeadsThroughStructures(String type) {
        String properties = SCHEMAS.operations().get(type);
        assumeTrue(properties != null, "its schema is not here");
        for (String property : CfnHandlerRequests.properties(type)) {
            String[] steps = property.split("/");
            String shape = properties;
            for (int at = 0; at < steps.length - 1; at++) {
                String name = CfnPropertyValues.property(steps[at]);
                shape = SCHEMAS.shapes().get(shape).members().get(name);
                assertNotNull(shape, property);
                Shape held = SCHEMAS.shapes().get(shape);
                while ("list".equals(held.type()) || "map".equals(held.type()) && steps[at].endsWith("{}")) {
                    shape = held.element();
                    held = SCHEMAS.shapes().get(shape);
                }
                boolean ownKeys = steps[at + 1].contains("-");
                assertEquals(ownKeys ? "map" : "structure", held.type(), property);
                assertTrue(ownKeys || held.members().containsKey(CfnPropertyValues.property(steps[at + 1])), property);
            }
        }
    }

    private static void check(String type, JsonNode properties) {
        CfnPropertySpellings.requireDeclared(type, properties, UnaryOperator.identity());
    }

    private static void assertRefused(String type, JsonNode properties, String name) {
        AwsException refused = assertThrows(AwsException.class, () -> check(type, properties),
                () -> type + " " + properties);
        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(name), refused.getMessage());
    }
}

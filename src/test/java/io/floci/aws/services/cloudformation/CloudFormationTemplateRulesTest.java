package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The templates are short forms of those AWS's evaluation suite was recorded with, and the refusals are AWS's.
 *
 * @see <a href="https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire/cloudformation">The recordings</a>
 */
class CloudFormationTemplateRulesTest {

    private static final String REGION = "us-east-1";
    private static final String STACK = "shaped";
    private static final String FORMAT_ERROR = "Template format error: ";
    private static final String TEMPLATE_ERROR = "Template error: ";
    private static final String RESOURCE = "Resources: {First: {Type: AWS::Test::Resource}}\n";

    private final S3Service templates = mock(S3Service.class);
    private final CloudFormationService service = CloudFormationServiceFixture.create(templates,
            mock(StackNotifications.class), new TestResources());

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Resources: {} | At least one Resources member must be defined.",
        "Resources: {First: text} | [/Resources/First] resource definition is malformed",
        "Resources: {First: {Properties: {}}} "
                + "| [/Resources/First] Every Resources object must contain a Type member.",
        "Resources: {Bad-Id: {Type: AWS::Test::Resource}} | Resource name Bad-Id is non alphanumeric.",
        "Resources: {First: {Type: AWS::Test::Resource, DeletionPolicy: Keep}} "
                + "| Unrecognized DeletionPolicy Keep for resource First",
        "Resources: {First: {Type: AWS::Test::Resource, DependsOn: {Ref: Second}}} "
                + "| DependsOn must be a string or list of strings.",
        "Resources: {First: {Type: AWS::Test::Resource, Condition: Missing}} | Condition Missing is not defined.",
        "Resources: {First: {Type: AWS::Test::Resource, Condition: {'Fn::Equals': [a, a]}}} "
                + "| Every Condition member must be a string.",
    })
    void aResourceOfAnotherShapeIsRefused(String template, String message) throws Exception {
        assertRefused(FORMAT_ERROR + message, template);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "AWSTemplateFormatVersion: 2010-09-10 | 2010-09-10 is not a supported value forAWSTemplateFormatVersion.",
        "Parameters: {Bad-Name: {Type: String, Default: x}} | Parameter name Bad-Name is non alphanumeric.",
        "Parameters: {P: {Type: string, Default: x}} | Unrecognized parameter type: string",
        "Parameters: {P: {Type: String, Default: x, AllowedValues: 'x,y'}} "
                + "| Every AllowedValues member must be a list.",
        "Parameters: {P: {Type: String, Default: {'Fn::ImportValue': x}}} | Every Default member must be a string.",
        "Mappings: {Region-Map: {a: {b: c}}} | Mappings name 'Region-Map' is non alphanumeric.",
        "Mappings: {M: {alpha: text}} | Every Mappings member alpha must be a map",
        "Mappings: {M: {a: {b: {Ref: 'AWS::Region'}}}} | Every Mappings attribute must be a String or a List.",
        "Conditions: {C: {Condition: Missing}} "
                + "| Unresolved condition dependencies [Missing] in the Conditions block of the template",
        "Conditions: {C: {'Fn::Equals': [{Ref: First}, x]}} | Unresolved dependencies [First]. "
                + "Cannot reference resources in the Conditions block of the template",
        "Outputs: {Bad-Name: {Value: x}} | Outputs name 'Bad-Name' is non alphanumeric.",
        "Outputs: {O: {Description: x}} | Every Outputs member must contain a Value object",
        "Outputs: {O: {Value: {'Fn::GetAZs': ''}}} "
                + "| The Value field of every Outputs member must evaluate to a String.",
        "Outputs: {O: {Value: x, Export: {}}} "
                + "| Output O is malformed. The Name field of every Export member is required.",
        "Outputs: {O: {Value: x, Export: {Name: {'Fn::GetAtt': [First, Arn]}}}} | Output O is malformed.  The Name "
                + "field of Export must not depend on any resources, imported values, or Fn::GetAZs.",
        "Outputs: {O: {Value: x, Export: {Name: {'Fn::Sub': 'x-${First}'}}}} | Output O is malformed.  The Name "
                + "field of Export must not depend on any resources, imported values, or Fn::GetAZs.",
        "Outputs: {O: {Value: x, Condition: Missing}} | Condition Missing is not defined.",
    })
    void aSectionOfAnotherShapeIsRefused(String section, String message) throws Exception {
        assertRefused(FORMAT_ERROR + message, RESOURCE + section);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{'Fn::Join': ['-']} | every Fn::Join object requires two parameters, (1) a string delimiter and (2) a list "
                + "of strings to be joined or a function that returns a list of strings (such as Fn::GetAZs) to be "
                + "joined.",
        "{'Fn::Split': ['-']} | every Fn::Split object requires two parameters, (1) a string delimiter and (2) a "
                + "string to be split or a function that returns a string to be split.",
        "{'Fn::Select': [0]} | Fn::Select requires a list argument with two elements: an integer index and a list",
        "{'Fn::Select': [0, {'Fn::Cidr': [192.0.2.0/24, 4]}]} | every Fn::Cidr object requires two parameters, (1) a "
                + "string of CIDR Block, (2) a number of Count of subnets and (3 Optional) a number of Size of subnet",
        "{'Fn::Base64': [x]} | every Fn::Base64 object must have a String-typed value.",
        "{'Fn::Select': [0, {'Fn::GetAZs': ['']}]} | every Fn::GetAZs object must have a String-typed value.",
        "{'Fn::FindInMap': [M, a]} | every Fn::FindInMap object requires three parameters, the map name, map key and "
                + "the attribute for return value",
        "{'Fn::FindInMap': [M, a, b, c]} | every Fn::FindInMap object requires three parameters, the map name, map key "
                + "and the attribute for return value",
        "{'Fn::If': [C, a]} | Fn::If requires a list argument with three elements",
        "{'Fn::ImportValue': {'Fn::GetAtt': [First, Arn]}} | the attribute in Fn::ImportValue must not depend on any "
                + "resources, imported values, or Fn::GetAZs",
        "{'Fn::Sub': 'x-${a/b}'} | variable names in Fn::Sub syntax must contain only alphanumeric characters, "
                + "underscores, periods, and colons",
    })
    void aFunctionWithOtherArgumentsIsRefused(String value, String message) throws Exception {
        assertRefused(TEMPLATE_ERROR + message, RESOURCE + "Outputs: {O: {Value: " + value + "}}");
        assertRefused(TEMPLATE_ERROR + message,
                "Resources: {First: {Type: AWS::Test::Resource, Properties: {Tags: [{Value: " + value + "}]}}}");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{'Fn::Or': [{'Fn::Equals': [a, b]}]} "
                + "| every Fn::Or object requires a list of at least 2 and at most 10 boolean parameters.",
        "{'Fn::And': [{'Fn::Equals': [a, b]}]} "
                + "| every Fn::And object requires a list of at least 2 and at most 10 boolean parameters.",
        "{'Fn::Not': [{'Fn::Equals': [a, b]}, {'Fn::Equals': [a, b]}]} "
                + "| Fn::Not requires a list argument with one element",
        "{'Fn::Equals': [a, b, c]} | every Fn::Equals object requires a list of 2 string parameters.",
    })
    void aConditionWithOtherArgumentsIsRefused(String condition, String message) throws Exception {
        assertRefused(TEMPLATE_ERROR + message, RESOURCE + "Conditions: {C: " + condition + "}");
    }

    @Test
    void membersThatATemplateDoesNotHaveAreRefused() throws Exception {
        assertRefused("Invalid template property or properties [Foo, Bar]", RESOURCE + "Foo: {}\nBar: {}");
        assertRefused("Invalid template resource property 'Bar'",
                "Resources: {First: {Type: AWS::Test::Resource, Bar: baz}}");
    }

    @Test
    void moreMembersThanTheQuotasAreRefused() throws Exception {
        assertRefused(FORMAT_ERROR + "Number of resources, 501, is greater than maximum allowed, 500",
                "Resources: " + members(501, "{Type: AWS::Test::Resource}"));
        assertRefused(FORMAT_ERROR + "Parameter count 201 is greater than max allowed 200",
                RESOURCE + "Parameters: " + members(201, "{Type: String, Default: x}"));
        assertRefused(FORMAT_ERROR + "Mappings count 201 is greater than max allowed 200",
                RESOURCE + "Mappings: " + members(201, "{a: {b: c}}"));
        assertRefused(FORMAT_ERROR + "Mappings attribute count 201 is greater than max allowed 200",
                RESOURCE + "Mappings: {M: {a: " + members(201, "x") + "}}");
        assertRefused(FORMAT_ERROR + "Outputs count 201 is greater than max allowed 200",
                RESOURCE + "Outputs: " + members(201, "{Value: x}"));
        assertRefused(FORMAT_ERROR + "'Description' length is greater than 1024.",
                RESOURCE + "Description: " + "d".repeat(1025));
        String name = "N".repeat(256);
        assertRefused(FORMAT_ERROR + "Resource name '" + name + "' length is greater than 255.",
                "Resources: {" + name + ": {Type: AWS::Test::Resource}}");
        assertRefused(FORMAT_ERROR + "Parameter name '" + name + "' length is greater than 255.",
                RESOURCE + "Parameters: {" + name + ": {Type: String, Default: x}}");
    }

    private static String members(int count, String value) {
        return IntStream.range(0, count).mapToObj(i -> "M" + i + ": " + value)
                .collect(Collectors.joining(", ", "{", "}"));
    }

    /** ValidateTemplate takes these; the operations that create or update a stack don't. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Conditions: {C: {Condition: D}, D: {Condition: C}} "
                + "| Template format error: Found circular condition dependency between D and C",
        "Conditions: {C: true} | Template format error: Conditions can only be boolean operations on parameters and "
                + "other conditions",
        "Conditions: {D: {'Fn::Equals': [a, a]}, C: {'Fn::If': [D, {Condition: D}, {Condition: D}]}} "
                + "| Template error: Fn::If cannot be preprocessed",
        "Outputs: {O: {Value: {'Fn::If': [Missing, a, b]}}} "
                + "| Template error: unresolved condition dependency Missing in Fn::If",
        "Outputs: {O: {Value: x, Export: {Name: a/b}}} | Template format error: Output O is malformed. The Name field "
                + "of every Export member must be specified and consist only of alphanumeric characters, colons, or "
                + "hyphens.",
        "Outputs: {A: {Value: x, Export: {Name: n}}, B: {Value: x, Export: {Name: n}}} "
                + "| Template format error: The Outputs section contains duplicate Export names: [n]. Specify a unique "
                + "name for each export.",
    })
    void whatOnlyADeploymentRefusesIsAValidTemplate(String section, String message) throws Exception {
        String template = RESOURCE + section;

        assertEquals(200, call("ValidateTemplate", template).getStatus());
        for (String action : List.of("CreateStack", "CreateChangeSet")) {
            assertRefusedBy(action, message, template);
        }
    }

    @Test
    void aLongChainOfConditionsIsFollowedToItsEnd() {
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode();
        ObjectNode conditions = template.putObject("Conditions");
        for (int i = 0; i < 20_000; i++) {
            conditions.putObject("C" + i).put("Condition", "C" + (i + 1));
        }
        conditions.putObject("C20000").putArray("Fn::Equals").add("a").add("a");
        CloudFormationTemplateRules.requireDeployable(template);

        conditions.putObject("C20000").put("Condition", "C5");
        AwsException refusal = assertThrows(AwsException.class,
                () -> CloudFormationTemplateRules.requireDeployable(template));
        assertEquals("Template format error: Found circular condition dependency between C20000 and C5",
                refusal.getMessage());
    }

    @Test
    void anExportNameOfMoreThan256CharactersIsRefused() throws Exception {
        String template = RESOURCE + "Outputs: {O: {Value: x, Export: {Name: %s}}}";

        assertRefusedBy("CreateStack", FORMAT_ERROR + "Output O is malformed. The Name field of every Export member "
                + "must not be longer than 256 characters.", template.formatted("n".repeat(257)));
        assertEquals(200, call("CreateStack", template.formatted("n".repeat(256))).getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "AWSTemplateFormatVersion: 2010-09-09",
        "AWSTemplateFormatVersion: '2010-09-09'\nDescription: x\nMetadata: {Any-Name: {a: b}}\nRules: {}",
        "Parameters: {P: {Type: 'List<Number>', Default: '1,2'}, Q: {Type: Number, Default: 1}}",
        "Parameters: {P: {Type: 'AWS::EC2::KeyPair::KeyName', Default: x}}",
        "Mappings: {M: {us-east-1: {a: x, b: [x, y]}}}\nOutputs: {O: {Value: {'Fn::FindInMap': [M, us-east-1, a]}}}",
        "Mappings: {M: {a: {b: c}}}\nOutputs: {O: {Value: {'Fn::FindInMap': [M, x, b, {DefaultValue: d}]}}}",
        "Parameters: {P: {Type: String, Default: a}}\n"
                + "Conditions: {C: {'Fn::Equals': [{Ref: P}, a]}, D: {'Fn::Not': [{Condition: C}]}}\n"
                + "Outputs: {O: {Condition: C, Value: {'Fn::If': [D, a, {Ref: First}]}}}",
        "Conditions: {C: {'Fn::Equals': [{Ref: 'AWS::Region'}, a]}}",
        "Outputs: {O: {Value: {'Fn::Sub': 'x-${ First }-${!Literal/Text}-${AWS::Region}'}}}",
        "Outputs: {O: {Value: {'Fn::Sub': ['${Own}-${First}', {Own: x}]}, "
                + "Export: {Name: {'Fn::Sub': 'a:${AWS::Region}'}}}}",
        "Conditions: {C: {'Fn::Equals': [a, b]}, D: {'Fn::Equals': [a, a]}}\n"
                + "Outputs: {A: {Condition: C, Value: x, Export: {Name: n}}, "
                + "B: {Condition: D, Value: x, Export: {Name: n}}}",
        "Outputs: {O: {Value: {'Fn::Select': [0, {'Fn::Cidr': [192.0.2.0/24, 4, 6]}]}}}",
    })
    void aTemplateOfTheShapeIsTaken(String sections) {
        for (String action : List.of("ValidateTemplate", "GetTemplateSummary", "CreateStack")) {
            assertEquals(200, call(action, RESOURCE + sections).getStatus(), action);
        }
    }

    /** What a macro writes is not known before it ran. */
    @Test
    void aTemplateWithAMacroIsHeldToItsParametersAlone() throws Exception {
        String template = "Transform: AWS::Serverless-2016-10-31\nGlobals: {}\n"
                + "Resources: {First: {Type: AWS::Test::Resource, Connectors: {}}}\n";

        assertEquals(200, call("ValidateTemplate", template).getStatus());
        assertRefusedBy("ValidateTemplate", FORMAT_ERROR + "Unrecognized parameter type: string",
                template + "Parameters: {P: {Type: string}}");
    }

    /** A stack that was deployed with such a template before it was refused can still be read and updated. */
    @Test
    void aTemplateThatAStackHasIsNotRefused() throws Exception {
        String taken = "Parameters: {P: {Type: String}}\n"
                + "Resources: {First: {Type: AWS::Test::Resource, Properties: {Value: {Ref: P}}}}";
        String refusedToday = taken.replace("Properties:", "Bar: x, Properties:");
        assertEquals(200, call("CreateStack", taken, "a").getStatus());
        awaitStatus(STACK, "CREATE_COMPLETE");
        CloudFormationServiceFixture.stack(service, STACK).setTemplateBody(refusedToday);
        CloudFormationServiceFixture.stack(service, STACK).setOriginalTemplateBody(refusedToday);

        assertEquals(200, call("GetTemplateSummary", null).getStatus());
        assertEquals(200, call("UpdateStack", null, "b").getStatus());

        awaitStatus(STACK, "UPDATE_COMPLETE");
        assertRefusedBy("UpdateStack", "Invalid template resource property 'Bar'",
                refusedToday.replace("Bar: x", "Bar: y"), "c");
        assertEquals("b", CloudFormationServiceFixture.stack(service, STACK).parametersSnapshot().get("P"));
    }

    /** The template of a nested stack is checked when the stack is made and when the template is another one. */
    @Test
    void aNestedStackIsNotMadeOrUpdatedFromATemplateOfAnotherShape() throws Exception {
        AtomicReference<String> child = new AtomicReference<>(RESOURCE + "Foo: {}");
        when(templates.getObject("templates", "child.yaml")).thenAnswer(read -> new S3Object("templates",
                "child.yaml", child.get().getBytes(StandardCharsets.UTF_8), "application/yaml"));
        String parent = "Resources: {Child: {Type: AWS::CloudFormation::Stack, "
                + "Properties: {TemplateURL: 'http://localhost/templates/child.yaml'}}}\n";
        call("CreateStack", parent);
        awaitStatus(STACK, "ROLLBACK_COMPLETE");
        assertThrows(AwsException.class, () -> CloudFormationServiceFixture.stack(service, STACK + "-Child"));
        call("DeleteStack", null);
        child.set(RESOURCE);
        awaitGone();
        call("CreateStack", parent);
        awaitStatus(STACK, "CREATE_COMPLETE");

        child.set(RESOURCE + "Outputs: {O: {Value: {'Fn::If': [Missing, a, b]}}}");
        call("UpdateStack", parent + "Description: again");

        awaitStatus(STACK, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(RESOURCE, CloudFormationServiceFixture.stack(service, STACK + "-Child").getTemplateBody());
    }

    private void assertRefused(String message, String template) throws Exception {
        for (String action : List.of("ValidateTemplate", "GetTemplateSummary", "CreateStack", "CreateChangeSet")) {
            assertRefusedBy(action, message, template);
        }
        assertThrows(AwsException.class, () -> CloudFormationServiceFixture.stack(service, STACK));
    }

    private void assertRefusedBy(String action, String message, String template, String... value) throws Exception {
        AwsException refused = CloudFormationServiceFixture.refusal(service, action, request(action, template, value),
                REGION);
        assertEquals(message, refused.getMessage(), action);
        assertEquals("ValidationError", refused.getErrorCode());
    }

    private Response call(String action, String template, String... value) {
        return CloudFormationServiceFixture.query(service, action, request(action, template, value), REGION);
    }

    /** Asks for {@code template}, or without one for that of the stack, with the value of the parameter P. */
    private static Map<String, String> request(String action, String template, String... value) {
        Map<String, String> request = new HashMap<>();
        if (template == null || action.endsWith("Stack") || action.endsWith("ChangeSet")) {
            request.put("StackName", STACK);
        }
        if (template != null) {
            request.put("TemplateBody", template);
        } else if ("UpdateStack".equals(action)) {
            request.put("UsePreviousTemplate", "true");
        }
        if ("CreateChangeSet".equals(action)) {
            request.putAll(Map.of("ChangeSetName", "change", "ChangeSetType", "CREATE"));
        }
        if (value.length > 0) {
            request.putAll(Map.of("Parameters.member.1.ParameterKey", "P",
                    "Parameters.member.1.ParameterValue", value[0]));
        }
        return request;
    }

    private void awaitStatus(String stack, String status) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!status.equals(CloudFormationServiceFixture.stack(service, stack).getStatus())
                && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(status, CloudFormationServiceFixture.stack(service, stack).getStatus());
    }

    private void awaitGone() throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                CloudFormationServiceFixture.stack(service, STACK);
            } catch (AwsException e) {
                assertEquals("ValidationError", e.getErrorCode());
                return;
            }
            Thread.sleep(5);
        }
        assertNull(CloudFormationServiceFixture.stack(service, STACK), "the stack is still there");
    }

    private static final class TestResources implements CfnResourceProvisioner {

        @Override
        public Set<String> resourceTypes() {
            return Set.of("AWS::Test::Resource");
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            resource.setPhysicalId("made-" + resource.getLogicalId());
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }
}

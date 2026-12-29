package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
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
import org.w3c.dom.Element;
import org.xml.sax.InputSource;
import tools.jackson.databind.JsonNode;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The parameter values a stack operation refuses before it creates or changes anything. */
class ParameterConstraintsTest {

    private static final String REGION = "us-east-1";
    private static final String STACK = "constrained";

    private final CloudFormationService service = CloudFormationServiceFixture.create(new TestResources());

    /** The refusals up to the blank line are AWS's own, from its evaluation suite. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Type: Number, MinValue: 1, MaxValue: 30 | 0 | Parameter 'P' must be a number not less than 1",
        "Type: Number, MinValue: '1', MaxValue: '30' | 99 | Parameter 'P' must be a number not greater than 30",
        "Type: Number | not-a-number | Parameter 'P' must be a number.",
        "Type: String, AllowedPattern: '^[a-z]+$' | Beta | Parameter 'P' must match pattern ^[a-z]+$",
        "Type: String, AllowedValues: [gold, silver] | bronze | Parameter 'P' must be one of AllowedValues",
        "Type: Number, MaxValue: 8, ConstraintDescription: 2 to 8. | 9 "
                + "| Parameter P failed to satisfy constraint: 2 to 8.",
        "Type: String, MinLength: 3, ConstraintDescription: 3-20 chars | ab "
                + "| Parameter P failed to satisfy constraint: 3-20 chars",

        "Type: String, MinLength: 3 | ab | Parameter 'P' must contain at least 3 characters",
        "Type: String, MaxLength: 3 | abcd | Parameter 'P' must contain at most 3 characters",
        "Type: String, AllowedPattern: '[a-z]' | ab | Parameter 'P' must match pattern [a-z]",
        "Type: CommaDelimitedList, AllowedValues: [a, b] | 'a, c' | Parameter 'P' must be one of AllowedValues",
        "Type: CommaDelimitedList, AllowedPattern: '[a-z]' | 'a, B' | Parameter 'P' must match pattern [a-z]",
        "Type: List<Number> | '80, http' | Parameter 'P' must be a number.",
        "Type: String, AllowedValues: ['1.29', '1.30'] | '\"1.3\"' | Parameter 'P' must be one of AllowedValues",
        "Type: String, AllowedValues: [1.29, 1.30] | 1.31 | Parameter 'P' must be one of AllowedValues",
        "Type: 'AWS::SSM::Parameter::Value<String>', AllowedPattern: '/app/.*' | /db/host "
                + "| Parameter 'P' must match pattern /app/.*",
    })
    void aValueItsDeclarationDoesNotTakeIsRefused(String declaration, String value, String message) throws Exception {
        for (String action : List.of("CreateStack", "CreateChangeSet")) {
            assertRefused(message, action, template(declaration), "P", value);
            assertThrows(AwsException.class, () -> CloudFormationServiceFixture.stack(service, STACK));
        }
        String withDefault = template(declaration + ", Default: " + (value.contains(",") ? "'" + value + "'" : value));
        assertRefused(message, "ValidateTemplate", withDefault);
        assertRefused(message, "CreateStack", withDefault);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Type: Number, MinValue: 1, MaxValue: 30 | 1",
        "Type: Number, MinValue: 1, MaxValue: 30 | 30.0",
        "Type: Number, MinValue: 0.5 | 0.50",
        "Type: String, AllowedPattern: '^[a-z]+$', MinLength: 2, MaxLength: 4 | beta",
        "Type: String, AllowedValues: ['true', 'false'] | true",
        "Type: String, AllowedValues: [1, 2] | 2",
        "Type: String, AllowedValues: [1.29, 1.30] | 1.30",
        "Type: String, AllowedValues: [1.29, 1.30] | 1.3",
        "Type: String, AllowedValues: [yes, no] | yes",
        "Type: String, AllowedValues: [yes, no] | true",
        "Type: String, AllowedValues: [0123] | 0123",
        "Type: String, AllowedValues: [1, '0b_'] | 0b_",
        "Type: String, AllowedValues: [2026-12-29] | 2026-12-29",
        "Type: String | ''",
        "Type: CommaDelimitedList, AllowedValues: [a, b], AllowedPattern: '[a-z]' | 'b, a'",
        "Type: CommaDelimitedList, AllowedValues: [a, b] | ''",
        "Type: List<Number> | '80, 20.5'",
        "Type: 'AWS::SSM::Parameter::Name', AllowedValues: [/app/host] | /app/host",
    })
    void aValueItsDeclarationTakesIsKept(String declaration, String value) throws Exception {
        create(template(declaration), "P", value);

        assertEquals(value, CloudFormationServiceFixture.stack(service, STACK).parametersSnapshot().get("P"));
    }

    /** A value without quotes is a number or a boolean to YAML, and its text another one. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "[1.29, 1.30] | 1.30 | 1.3",
        "['1.29', '1.30'] | 1.30 | 1.3",
        "['1.29', '1.30'] | '\"1.30\"' | 1.30",
        "[1.29, 1.30] | '\"1.30\"' | 1.30",
        "['yes', 'no'] | yes | true",
        "[a, 5], AllowedPattern: '[a-z]', MinLength: 1 | 5 | 5",
        "['000000000000'], AllowedPattern: '[0-9]{12}', MinLength: 12 | 000000000000 | 0",
    })
    void aDefaultIsHeldAgainstTheAllowedValuesAsBothAreWritten(String allowed, String value, String kept)
            throws Exception {
        create(template("Type: String, AllowedValues: " + allowed + ", Default: " + value));

        assertEquals(kept, CloudFormationServiceFixture.stack(service, STACK).parametersSnapshot().get("P"));
    }

    @Test
    void valuesForParametersTheTemplateDoesNotDeclareAreRefused() throws Exception {
        assertRefused("Parameters: [Bogus, Other] do not exist in the template", "CreateStack",
                template("Type: String"), "P", "x", "Bogus", "x", "Other", "x");
        assertRefused("Parameters: [Bogus] do not exist in the template", "CreateStack", TestResources.TEMPLATE,
                "Bogus", "x");
        assertRefused("Parameters: [P] must have values", "CreateStack", template("Type: String"), "Bogus", "x");
    }

    /** The recorded limit; the value of a NoEcho parameter is not repeated. */
    @Test
    void aValueOfMoreThan4096CharactersIsRefused() throws Exception {
        String value = "x".repeat(4097);
        String refusal = "Template format error: Parameter 'P' default value '%s' length is greater than 4096.";

        assertRefused(refusal.formatted(value), "CreateStack", template("Type: String"), "P", value);
        assertRefused(refusal.formatted("****"), "CreateStack", template("Type: String, NoEcho: true"), "P", value);
        create(template("Type: String"), "P", value.substring(1));
    }

    @Test
    void anUpdateWithARefusedValueLeavesTheStack() throws Exception {
        String template = template("Type: String, AllowedValues: [beta, prod]");
        create(template, "P", "beta");

        assertRefused("Parameter 'P' must be one of AllowedValues", "UpdateStack", template, "P", "test");

        assertEquals("CREATE_COMPLETE", CloudFormationServiceFixture.stack(service, STACK).getStatus());
        assertEquals(Map.of("P", "beta"), CloudFormationServiceFixture.stack(service, STACK).parametersSnapshot());
    }

    /** Of the values a parent has without quotes only YAML's reading reaches the nested stack. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Type: String, AllowedValues: ['yes', 'no'] | yes | true",
        "Type: String, AllowedValues: ['1.29', '1.30'] | 1.30 | 1.3",
        "Type: String, AllowedValues: ['1.29', '1.30'] | {Ref: Version} | 1.3",
        "Type: String, AllowedPattern: '[0-9]{12}', MinLength: 12 | 000000000000 | 0",
        "Type: CommaDelimitedList, AllowedValues: ['yes', a], AllowedPattern: '[a-z]+' | [yes, a] | 'true,a'",
        "Type: String, AllowedValues: ['1.29', '1.30'] | '\"1.31\"' |",
        "Type: String, AllowedValues: ['yes', 'no'] | 1 |",
        "Type: String, AllowedPattern: '[0-9]{12}' | '\"000000000\"' |",
        "Type: String, MinLength: 3 | ab |",
    })
    void aValueOfTheParentIsHeldAgainstTheConstraintsAsItsTemplateHasIt(String declaration, String value, String kept)
            throws Exception {
        S3Service templates = mock(S3Service.class);
        when(templates.getObject("templates", "child.yaml")).thenReturn(new S3Object("templates", "child.yaml",
                template(declaration).getBytes(StandardCharsets.UTF_8), "application/yaml"));
        CloudFormationService service = CloudFormationServiceFixture.create(templates, mock(StackNotifications.class),
                new TestResources());

        call(service, "CreateStack", Map.of("TemplateBody", """
                Parameters: {Version: {Type: String, Default: 1.30}}
                Resources:
                  Child:
                    Type: AWS::CloudFormation::Stack
                    Properties: {TemplateURL: 'http://localhost/templates/child.yaml', Parameters: {P: %s}}
                """.formatted(value)));

        awaitStatus(service, STACK, kept == null ? "ROLLBACK_COMPLETE" : "CREATE_COMPLETE");
        if (kept != null) {
            assertEquals(kept,
                    CloudFormationServiceFixture.stack(service, STACK + "-Child").parametersSnapshot().get("P"));
        }
    }

    /** The values a nested stack goes back to are those it ran with, whatever its template asks of them by then. */
    @Test
    void aNestedStackIsRolledBackToAValueItsTemplateNoLongerTakes() throws Exception {
        S3Service templates = mock(S3Service.class);
        AtomicReference<String> child = new AtomicReference<>(template("Type: String"));
        when(templates.getObject("templates", "child.yaml")).thenAnswer(call -> new S3Object("templates", "child.yaml",
                child.get().getBytes(StandardCharsets.UTF_8), "application/yaml"));
        CloudFormationService service = CloudFormationServiceFixture.create(templates, mock(StackNotifications.class),
                new TestResources());
        String parent = """
                Resources:
                  Child:
                    Type: AWS::CloudFormation::Stack
                    Properties: {TemplateURL: 'http://localhost/templates/child.yaml', Parameters: {P: %s}}
                """;
        call(service, "CreateStack", Map.of("TemplateBody", parent.formatted("test")));
        awaitStatus(service, STACK, "CREATE_COMPLETE");
        call(service, "UpdateStack", Map.of("DisableRollback", "true", "TemplateBody", parent.formatted("beta") + """
                  Last: {Type: AWS::Test::Resource, DependsOn: Child, Properties: {Fails: true}}
                """));
        awaitStatus(service, STACK, "UPDATE_FAILED");
        child.set(template("Type: String, AllowedValues: [beta]"));

        call(service, "RollbackStack", Map.of());

        awaitStatus(service, STACK, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("test", CloudFormationServiceFixture.stack(service, STACK + "-Child").parametersSnapshot().get("P"));
    }

    private static void call(CloudFormationService service, String action, Map<String, String> members) {
        Map<String, String> request = new HashMap<>(members);
        request.put("StackName", STACK);
        assertEquals(200, CloudFormationServiceFixture.query(service, action, request, REGION).getStatus());
    }

    private static void awaitStatus(CloudFormationService service, String stack, String status) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!status.equals(CloudFormationServiceFixture.stack(service, stack).getStatus())
                && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(status, CloudFormationServiceFixture.stack(service, stack).getStatus());
    }

    /** A pattern that no value can be held against in time, or that is none, is not taken as met. */
    @ParameterizedTest
    @ValueSource(strings = {"(a+)+b", "["})
    void aPatternThatCannotBeDecidedIsNotMet(String pattern) {
        String template = template("Type: String, AllowedPattern: '" + pattern + "'");

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertRefused(
                "Parameter 'P' must match pattern " + pattern, "CreateStack", template, "P", "a".repeat(60)));
    }

    /** Java matches a group that repeats by recursion, which a long value takes further than a thread's stack goes. */
    @Test
    void aLongValueIsTakenByAPatternWithARepeatedGroup() throws Exception {
        create(template("Type: String, AllowedPattern: '(?:[a-z]|[0-9])+'"), "P", "a1".repeat(2048));
    }

    private static String template(String declaration) {
        return "Parameters: {P: {" + declaration + "}}\n" + TestResources.TEMPLATE;
    }

    private void create(String template, String... parameters) throws Exception {
        assertEquals(200, call("CreateStack", template, parameters).getStatus());
        awaitStatus(service, STACK, "CREATE_COMPLETE");
    }

    private void assertRefused(String message, String action, String template, String... parameters) throws Exception {
        String code;
        String told;
        try {
            Response answer = call(action, template, parameters);
            assertEquals(400, answer.getStatus(), answer.getEntity().toString());
            Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(new InputSource(new StringReader(answer.getEntity().toString()))).getDocumentElement();
            code = root.getElementsByTagName("Code").item(0).getTextContent();
            told = root.getElementsByTagName("Message").item(0).getTextContent();
        } catch (AwsException e) {
            code = e.getErrorCode();
            told = e.getMessage();
        }
        assertEquals(message, told);
        assertEquals("ValidationError", code);
    }

    private Response call(String action, String template, String... parameters) {
        Map<String, String> request = new HashMap<>(Map.of("StackName", STACK, "TemplateBody", template));
        if ("CreateChangeSet".equals(action)) {
            request.putAll(Map.of("ChangeSetName", "change", "ChangeSetType", "CREATE"));
        }
        for (int i = 0; i < parameters.length; i += 2) {
            String member = "Parameters.member." + (i / 2 + 1);
            request.put(member + ".ParameterKey", parameters[i]);
            request.put(member + ".ParameterValue", parameters[i + 1]);
        }
        return CloudFormationServiceFixture.query(service, action, request, REGION);
    }

    private static final class TestResources implements CfnResourceProvisioner {

        private static final String TEMPLATE = "Resources: {First: {Type: AWS::Test::Resource}}";

        @Override
        public Set<String> resourceTypes() {
            return Set.of("AWS::Test::Resource");
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            if (properties != null && properties.has("Fails")) {
                throw new AwsException("InvalidRequest", "refused", 400);
            }
            resource.setPhysicalId("made-" + resource.getLogicalId());
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }
}

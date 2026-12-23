package io.floci.aws.services.ssm;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/** A document's allowedValues, allowedPattern and lengths hold for every way of running it. */
@QuarkusTest
class SsmDocumentParameterRulesIntegrationTest {
    private static final String CONTENT = """
            {"schemaVersion": "2.2",
             "parameters": {
               "Operation": {"type": "String", "default": "status", "allowedValues": ["status", "restart"]},
               "Service": {"type": "String", "default": "web", "allowedPattern": "[a-z]+", "maxChars": 8},
               "Hosts": {"type": "StringList", "default": [], "allowedPattern": "^[a-z.]+$", "maxItems": 2}
             },
             "mainSteps": [{"action": "aws:runShellScript", "name": "run",
                            "inputs": {"runCommand": ["service {{ Service }} {{ Operation }}"]}}]}
            """;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String document = "rules-" + suffix;
    private final String instance = "i-0" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

    @BeforeAll
    static void contentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createDocumentAndNode() {
        call("CreateDocument", Map.of("Name", document, "DocumentType", "Command", "Content", CONTENT))
                .statusCode(200);
        call("UpdateInstanceInformation", Map.of("InstanceId", instance, "AgentName", "amazon-ssm-agent",
                "AgentVersion", "3.3.1.0", "PlatformType", "Linux")).statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Operation=stop", "Operation=status ", "Service=web2", "Service=web extra", "Service=web\nextra",
            "Service=toolongname", "Hosts=a.example,b example", "Hosts=a,b,c"})
    void refusesValuesTheDocumentDoesNotAllow(String assignment) {
        Map<String, List<String>> parameters = parameters(assignment);

        send(parameters).statusCode(400).body("__type", equalTo("InvalidParameters"));
        call("ListCommands", Map.of("InstanceId", instance)).statusCode(200).body("Commands", empty());

        call("CreateAssociation", Map.of("Name", document, "InstanceId", instance, "Parameters", parameters))
                .statusCode(400).body("__type", equalTo("InvalidParameters"));
        String association = createAssociation(parameters("Operation=status"));
        call("UpdateAssociation", Map.of("AssociationId", association, "Parameters", parameters))
                .statusCode(400).body("__type", equalTo("InvalidParameters"));
        call("DescribeAssociation", Map.of("AssociationId", association)).statusCode(200)
                .body("AssociationDescription.Parameters.Operation", equalTo(List.of("status")))
                .body("AssociationDescription.Parameters.size()", equalTo(1));
    }

    @Test
    void acceptsValuesTheDocumentAllows() {
        Map<String, List<String>> parameters = new HashMap<>(parameters("Operation=restart"));
        parameters.putAll(parameters("Service=web"));
        parameters.putAll(parameters("Hosts=a.example,b.example"));

        send(parameters).statusCode(200).body("Command.Parameters.Hosts", hasSize(2));
        String association = createAssociation(parameters);
        call("UpdateAssociation", Map.of("AssociationId", association, "Parameters", parameters("Service=mail")))
                .statusCode(200).body("AssociationDescription.Parameters.Service", equalTo(List.of("mail")));
    }

    @Test
    void anAssociationIsHeldToTheVersionItNames() {
        call("UpdateDocument", Map.of("Name", document, "DocumentVersion", "$LATEST",
                "Content", CONTENT.replace("\"restart\"]", "\"restart\", \"stop\"]"))).statusCode(200);
        Map<String, List<String>> stop = parameters("Operation=stop");

        call("CreateAssociation", Map.of("Name", document, "DocumentVersion", "1", "InstanceId", instance,
                "Parameters", stop)).statusCode(400).body("__type", equalTo("InvalidParameters"));
        String association = createAssociation(parameters("Operation=status"));
        call("UpdateAssociation", Map.of("AssociationId", association, "Parameters", stop))
                .statusCode(400).body("__type", equalTo("InvalidParameters"));
        call("UpdateAssociation", Map.of("AssociationId", association, "DocumentVersion", "2", "Parameters", stop))
                .statusCode(200);
        call("UpdateAssociation", Map.of("AssociationId", association, "Parameters", stop)).statusCode(200);
    }

    private String createAssociation(Map<String, List<String>> parameters) {
        return call("CreateAssociation", Map.of("Name", document, "InstanceId", instance, "Parameters", parameters))
                .statusCode(200).extract().path("AssociationDescription.AssociationId");
    }

    private ValidatableResponse send(Map<String, List<String>> parameters) {
        return call("SendCommand", Map.of("DocumentName", document, "InstanceIds", List.of(instance),
                "Parameters", parameters));
    }

    private static Map<String, List<String>> parameters(String assignment) {
        String[] parts = assignment.split("=", 2);
        return Map.of(parts[0], "Hosts".equals(parts[0]) ? List.of(parts[1].split(",")) : List.of(parts[1]));
    }

    private static ValidatableResponse call(String operation, Map<String, ?> body) {
        return given().contentType("application/x-amz-json-1.1").header("X-Amz-Target", "AmazonSSM." + operation)
                .body(body).when().post("/").then();
    }
}

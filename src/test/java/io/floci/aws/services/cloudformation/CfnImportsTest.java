package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CfnImportsTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private Set<String> imports(String template, Map<String, String> parameters, Map<String, Boolean> conditions) {
        CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine("000000000000", "us-east-1",
                "importer", "stack/id", parameters, Map.of(), Map.of(), conditions, Map.of(), mapper,
                (Function<String, String>) name -> null);
        return CfnImports.importedNames(mapper.readTree(template), engine, conditions);
    }

    @Test
    void namesImportedByResourcesAndOutputsAreListedOnceAndSorted() {
        assertEquals(Set.of("b-name", "a-name"), imports("""
                {"Resources":{
                  "First":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":{"Fn::ImportValue":"b-name"}}},
                  "Second":{"Type":"AWS::SQS::Queue","Properties":{"Tags":[
                    {"Key":"a","Value":{"Fn::Join":["-",[{"Fn::ImportValue":"a-name"},"x"]]}},
                    {"Key":"b","Value":{"Fn::ImportValue":"b-name"}}]}}},
                 "Outputs":{"Out":{"Value":{"Fn::ImportValue":"a-name"}}}}
                """, Map.of(), Map.of()));
    }

    @Test
    void theNameIsResolvedOverTheDeploymentsParameters() {
        assertEquals(Set.of("shared-prod"), imports("""
                {"Resources":{"Q":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":
                  {"Fn::ImportValue":{"Fn::Sub":"shared-${Env}"}}}}}}
                """, Map.of("Env", "prod"), Map.of()));
    }

    @Test
    void aResourceOrOutputWhoseConditionIsFalseImportsNothing() {
        String template = """
                {"Resources":{"Q":{"Type":"AWS::SQS::Queue","Condition":"Use","Properties":{"QueueName":
                  {"Fn::ImportValue":"held"}}}},
                 "Outputs":{"Out":{"Condition":"Use","Value":{"Fn::ImportValue":"held-output"}}}}
                """;
        assertEquals(Set.of(), imports(template, Map.of(), Map.of("Use", false)));
        assertEquals(Set.of("held", "held-output"), imports(template, Map.of(), Map.of("Use", true)));
    }

    @Test
    void onlyTheBranchAnIfChoosesIsImported() {
        String template = """
                {"Resources":{"Q":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":
                  {"Fn::If":["Use",{"Fn::ImportValue":"when-true"},{"Fn::ImportValue":"when-false"}]}}}}}
                """;
        assertEquals(Set.of("when-true"), imports(template, Map.of(), Map.of("Use", true)));
        assertEquals(Set.of("when-false"), imports(template, Map.of(), Map.of("Use", false)));
    }

    @Test
    void aNameTheDeploymentRefusesNamesNothingAndTheOthersAreStillListed() {
        assertEquals(Set.of("known"), imports("""
                {"Resources":{
                  "A":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":{"Fn::ImportValue":"known"}}},
                  "B":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":
                    {"Fn::ImportValue":{"Fn::GetAtt":"malformed"}}}}}}
                """, Map.of(), Map.of()));
    }

    @Test
    void aTemplateWithoutImportsListsNone() {
        assertEquals(Set.of(), imports("""
                {"Resources":{"Q":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"plain"}}}}
                """, Map.of(), Map.of()));
    }
}

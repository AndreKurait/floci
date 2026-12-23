package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SamApplicationTest {

    private static final String REPOSITORY = "'Location':{'ApplicationId':'arn:a','SemanticVersion':'1.0.0'}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void anApplicationAtAUrlIsANestedStackWithItsAttributes() throws Exception {
        String settings = "'Parameters':{'Name':{'Ref':'Name'}},'NotificationARNs':[{'Ref':'Topic'}],"
                + "'TimeoutInMinutes':5";
        assertEquals(json("{'Type':'AWS::CloudFormation::Stack','Properties':{'TemplateURL':'https://b/t.yaml',"
                        + "'Tags':[{'Key':'lambda:createdBy','Value':'SAM'},{'Key':'team','Value':'data'}]," + settings
                        + "},"
                        + "'DependsOn':'Topic','Condition':'Wanted'}"),
                expand("'Location':'https://b/t.yaml','Tags':{'team':'data'}," + settings));
    }

    @Test
    void anApplicationOfTheRepositoryStaysInTheTemplate() throws Exception {
        assertEquals("AWS::Serverless::Application", expand(REPOSITORY).path("Type").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            'Parameters':{} | missing the required [Location] property
            'Location':{'Fn::Sub':'https://${Bucket}/t.yaml'} | missing the required [ApplicationId] property
            'Location':{'ApplicationId':'arn:a'} | missing the required [SemanticVersion] property
            'Location':'https://b/t.yaml','Tags':{'lambda:createdBy':'me'} | is a reserved Tag key name
            """)
    void anApplicationWithoutItsTemplateIsRefused(String properties, String reason) {
        String message = assertThrows(AwsException.class, () -> expand(properties)).getMessage();
        assertTrue(message.contains(reason), message);
    }

    private JsonNode expand(String properties) throws Exception {
        return processor.expandSamTemplate(json("""
                {'Transform':'AWS::Serverless-2016-10-31','Conditions':{'Wanted':{'Fn::Equals':['a','a']}},
                 'Parameters':{'Name':{'Type':'String'}},
                 'Resources':{'Topic':{'Type':'AWS::SNS::Topic'},
                   'App':{'Type':'AWS::Serverless::Application','DependsOn':'Topic','Condition':'Wanted',
                     'Properties':{%s}}}}
                """.formatted(properties)), Map.of()).at("/Resources/App");
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text.replace('\'', '"'));
    }
}

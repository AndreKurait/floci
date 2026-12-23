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

class SamSimpleTableTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void theTableTakesItsPropertiesAndIsOnDemandOnlyWithoutThroughput() throws Exception {
        String settings = "'ProvisionedThroughput':{'ReadCapacityUnits':5,'WriteCapacityUnits':{'Ref':'Writes'}},"
                + "'SSESpecification':{'SSEEnabled':true},"
                + "'PointInTimeRecoverySpecification':{'PointInTimeRecoveryEnabled':true}";
        assertEquals(json("{'AttributeDefinitions':[{'AttributeName':{'Ref':'KeyName'},'AttributeType':'N'}],"
                        + "'KeySchema':[{'AttributeName':{'Ref':'KeyName'},'KeyType':'HASH'}],"
                        + "'Tags':[{'Key':'team','Value':'data'}]," + settings + "}"),
                expand("'PrimaryKey':{'Name':{'Ref':'KeyName'},'Type':{'Ref':'KeyType'}},'Tags':{'team':'data'},"
                        + settings));
        assertEquals(json("{'AttributeDefinitions':[{'AttributeName':'id','AttributeType':'S'}],"
                + "'KeySchema':[{'AttributeName':'id','KeyType':'HASH'}],'BillingMode':'PAY_PER_REQUEST'}"), expand(""));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {'Type':'String'} | Property 'PrimaryKey.Name' is required.
            {'Name':'id'} | Property 'PrimaryKey.Type' is required.
            {'Name':'id','Type':'S'} | Invalid 'Type' "S".
            """)
    void aKeyWithoutItsNameOrTypeIsRefused(String key, String reason) {
        String message = assertThrows(AwsException.class, () -> expand("'PrimaryKey':" + key)).getMessage();
        assertTrue(message.contains(reason), message);
    }

    private JsonNode expand(String properties) throws Exception {
        return processor.expandSamTemplate(json("""
                {'Transform':'AWS::Serverless-2016-10-31',
                 'Parameters':{'KeyName':{'Type':'String'},'KeyType':{'Type':'String','Default':'Number'},
                   'Writes':{'Type':'Number'}},
                 'Resources':{'Table':{'Type':'AWS::Serverless::SimpleTable','Properties':{%s}}}}
                """.formatted(properties)), Map.of()).at("/Resources/Table/Properties");
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text.replace('\'', '"'));
    }
}

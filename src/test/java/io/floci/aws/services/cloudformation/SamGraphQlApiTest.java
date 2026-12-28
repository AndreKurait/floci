package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What an {@code AWS::Serverless::GraphQLApi} expands into. */
class SamGraphQlApiTest {

    private static final String TRANSFORM = "'Transform':'AWS::Serverless-2016-10-31'";
    private static final String BASE = "'SchemaInline':'type Query { ping: String }','Auth':{'Type':'API_KEY'}";
    private static final String ID = "'ApiId':{'Fn::GetAtt':['Api','ApiId']}";
    private static final String RUNTIME = "'Runtime':{'Name':'APPSYNC_JS','Version':'1.0.0'}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void theApiLogsWithARoleOfItsOwnAndHasItsSchemaAndKeys() throws Exception {
        JsonNode resources = expand(BASE + ",'Tags':{'team':'data'},'XrayEnabled':true,"
                + "'ApiKeys':{'Key':{'Description':'d','ExpiresOn':1950000000}}");

        assertEquals(json("{'Name':'Api','XrayEnabled':true,'AuthenticationType':'API_KEY',"
                + "'Tags':[{'Key':'team','Value':'data'},{'Key':'graphqlapi:createdBy','Value':'SAM'}],"
                + "'LogConfig':{'FieldLogLevel':'ALL','CloudWatchLogsRoleArn':"
                + "{'Fn::GetAtt':['ApiCloudWatchRole','Arn']}}}"), resources.at("/Api/Properties"));
        assertEquals("AWS::AppSync::GraphQLApi", resources.at("/Api/Type").asString());
        assertEquals("appsync.amazonaws.com", resources.at(
                "/ApiCloudWatchRole/Properties/AssumeRolePolicyDocument/Statement/0/Principal/Service/0").asString());
        assertEquals("arn:${AWS::Partition}:iam::aws:policy/service-role/AWSAppSyncPushToCloudWatchLogs",
                resources.at("/ApiCloudWatchRole/Properties/ManagedPolicyArns/0/Fn::Sub").asString());
        assertEquals(json("{" + ID + ",'Definition':'type Query { ping: String }'}"),
                resources.at("/ApiSchema/Properties"));
        assertEquals(json("{" + ID + ",'Description':'d','Expires':1950000000}"),
                resources.at("/ApiKey/Properties"));
    }

    @Test
    void loggingCanBeTurnedOffOrGivenARole() throws Exception {
        assertFalse(expand(BASE + ",'Logging':false").at("/Api/Properties").has("LogConfig"));

        JsonNode resources = expand(BASE + ",'Logging':{'CloudWatchLogsRoleArn':'arn:r','ExcludeVerboseContent':true,"
                + "'FieldLogLevel':'ERROR'}");
        assertEquals(json("{'FieldLogLevel':'ERROR','CloudWatchLogsRoleArn':'arn:r','ExcludeVerboseContent':true}"),
                resources.at("/Api/Properties/LogConfig"));
        assertFalse(resources.has("ApiCloudWatchRole"));
    }

    @Test
    void everyLambdaAuthorizerMayBeInvokedByThisApiOnly() throws Exception {
        JsonNode resources = expand("'SchemaUri':'s3://b/schema.graphql','Auth':{'Type':'AWS_LAMBDA',"
                + "'LambdaAuthorizer':{'AuthorizerUri':'arn:one','AuthorizerResultTtlInSeconds':10},'Additional':["
                + "{'Type':'AWS_IAM'},{'Type':'AMAZON_COGNITO_USER_POOLS','UserPool':{'UserPoolId':'p',"
                + "'DefaultAction':'ALLOW'}},"
                + "{'Type':'AWS_LAMBDA','LambdaAuthorizer':{'AuthorizerUri':'arn:two'}}]}");

        JsonNode api = resources.at("/Api/Properties");
        assertEquals("AWS_LAMBDA", api.path("AuthenticationType").asString());
        assertEquals(json("{'AuthorizerUri':'arn:one','AuthorizerResultTtlInSeconds':10}"),
                api.path("LambdaAuthorizerConfig"));
        assertEquals(json("[{'AuthenticationType':'AWS_IAM'},"
                + "{'AuthenticationType':'AMAZON_COGNITO_USER_POOLS','UserPoolConfig':{'UserPoolId':'p'}},"
                + "{'AuthenticationType':'AWS_LAMBDA','LambdaAuthorizerConfig':{'AuthorizerUri':'arn:two'}}]"),
                api.path("AdditionalAuthenticationProviders"));
        assertEquals("s3://b/schema.graphql", resources.at("/ApiSchema/Properties/DefinitionS3Location").asString());
        for (Map.Entry<String, String> function : Map.of("1", "arn:one", "2", "arn:two").entrySet()) {
            JsonNode permission = resources.at("/ApiToLambdaAuthConnector" + function.getKey()
                    + "WriteLambdaPermission/Properties");
            assertEquals(function.getValue(), permission.path("FunctionName").asString());
            assertEquals("appsync.amazonaws.com", permission.path("Principal").asString());
            assertTrue(permission.path("SourceArn").toString().contains("[\"Api\",\"ApiId\"]"),
                    permission.toString());
        }
    }

    @Test
    void onlyTheFirstUserPoolKeepsItsDefaultAction() throws Exception {
        // Catches: a DENY given to the first user pool going missing, or an additional pool getting a default action.
        JsonNode api = expand("'SchemaInline':'s','Auth':{'Type':'AMAZON_COGNITO_USER_POOLS','UserPool':{"
                + "'UserPoolId':'p','DefaultAction':'DENY'},'Additional':[{'Type':'AMAZON_COGNITO_USER_POOLS',"
                + "'UserPool':{'UserPoolId':'q','DefaultAction':'ALLOW'}},{'Type':'AMAZON_COGNITO_USER_POOLS',"
                + "'UserPool':{'UserPoolId':'r'}}]}").at("/Api/Properties");

        assertEquals(json("{'UserPoolId':'p','DefaultAction':'DENY'}"), api.path("UserPoolConfig"));
        assertEquals(json("[{'AuthenticationType':'AMAZON_COGNITO_USER_POOLS','UserPoolConfig':{'UserPoolId':'q'}},"
                + "{'AuthenticationType':'AMAZON_COGNITO_USER_POOLS','UserPoolConfig':{'UserPoolId':'r'}}]"),
                api.path("AdditionalAuthenticationProviders"));
    }

    @Test
    void aDataSourceHasARoleForItsTableOrFunctionUnlessTheTemplateGivesOne() throws Exception {
        JsonNode resources = expand(BASE + ",'DataSources':{"
                + "'DynamoDb':{'Posts':{'TableName':{'Ref':'Table'},'Permissions':['Read'],'Versioned':true},"
                + "'Old':{'TableName':'old','Region':'eu-west-1','ServiceRoleArn':'arn:r'}},"
                + "'Lambda':{'Rank':{'FunctionArn':'arn:f','Name':'ranking'}}}");

        assertEquals(json("{" + ID + ",'Name':'Posts','Type':'AMAZON_DYNAMODB','ServiceRoleArn':"
                + "{'Fn::GetAtt':['ApiPostsDynamoDBDataSourceRole','Arn']},'DynamoDBConfig':{'AwsRegion':"
                + "{'Ref':'AWS::Region'},'TableName':{'Ref':'Table'},'Versioned':true}}"),
                resources.at("/ApiPostsDynamoDBDataSource/Properties"));
        JsonNode policy = resources.at("/ApiPostsDynamoDBDataSourceToTableConnectorPolicy/Properties");
        assertEquals(json("[{'Ref':'ApiPostsDynamoDBDataSourceRole'}]"), policy.path("Roles"));
        JsonNode statement = policy.at("/PolicyDocument/Statement");
        assertEquals(1, statement.size());
        assertTrue(statement.toString().contains("dynamodb:GetItem"), statement.toString());
        assertEquals(json("{'Fn::Sub':['arn:${AWS::Partition}:dynamodb:${__Region__}:${AWS::AccountId}:"
                + "table/${__TableName__}',{'__TableName__':{'Ref':'Table'},'__Region__':{'Ref':'AWS::Region'}}]}"),
                statement.at("/0/Resource/0"));

        assertEquals("arn:r", resources.at("/ApiOldDynamoDBDataSource/Properties/ServiceRoleArn").asString());
        assertFalse(resources.has("ApiOldDynamoDBDataSourceRole"));
        assertFalse(resources.has("ApiOldDynamoDBDataSourceToTableConnectorPolicy"));

        assertEquals(json("{" + ID + ",'Name':'ranking','Type':'AWS_LAMBDA','ServiceRoleArn':"
                + "{'Fn::GetAtt':['ApiRankLambdaDataSourceRole','Arn']},'LambdaConfig':{'LambdaFunctionArn':'arn:f'}}"),
                resources.at("/ApiRankLambdaDataSource/Properties"));
        assertEquals("arn:f", resources.at("/ApiRankLambdaDataSourceToLambdaConnectorPolicy/Properties"
                + "/PolicyDocument/Statement/0/Resource/0").asString());
    }

    @Test
    void aResolverRunsItsFunctionsOnTheirDataSources() throws Exception {
        JsonNode resources = expand(BASE + ",'DataSources':{'Lambda':{'Rank':{'FunctionArn':'arn:f'}}},'Functions':{"
                + "'prepare':{'DataSource':'NONE','InlineCode':'a'," + RUNTIME + "},"
                + "'rank':{'DataSource':'Rank','CodeUri':'s3://b/rank.js'," + RUNTIME + ",'MaxBatchSize':5},"
                + "'shared':{'Id':'fn1'}},'Resolvers':{'Query':{"
                + "'ping':{'Pipeline':['prepare','rank','shared']},"
                + "'list':{'FieldName':'all','InlineCode':'b'," + RUNTIME + ",'Pipeline':['rank'],"
                + "'Caching':{'Ttl':60}}}}");

        assertEquals(json("{" + ID + ",'Name':'ApiNoneDataSource','Type':'NONE'}"),
                resources.at("/ApiNoneDataSource/Properties"));
        assertEquals(json("{" + ID + ",'Name':'prepare','Code':'a','Runtime':{'Name':'APPSYNC_JS',"
                + "'RuntimeVersion':'1.0.0'},'DataSourceName':{'Fn::GetAtt':['ApiNoneDataSource','Name']}}"),
                resources.at("/Apiprepare/Properties"));
        assertEquals("s3://b/rank.js", resources.at("/Apirank/Properties/CodeS3Location").asString());
        assertEquals("ApiRankLambdaDataSource",
                resources.at("/Apirank/Properties/DataSourceName/Fn::GetAtt/0").asString());
        assertFalse(resources.has("Apishared"));

        JsonNode ping = resources.at("/ApiQueryping");
        assertEquals(json("['ApiSchema']"), ping.path("DependsOn"));
        assertEquals("ping", ping.at("/Properties/FieldName").asString());
        assertEquals("Query", ping.at("/Properties/TypeName").asString());
        assertEquals("PIPELINE", ping.at("/Properties/Kind").asString());
        assertTrue(ping.at("/Properties/Code").asString().contains("return ctx.prev.result;"));
        assertEquals("APPSYNC_JS", ping.at("/Properties/Runtime/Name").asString());
        assertEquals(json("[{'Fn::GetAtt':['Apiprepare','FunctionId']},{'Fn::GetAtt':['Apirank','FunctionId']},"
                + "'fn1']"), ping.at("/Properties/PipelineConfig/Functions"));

        JsonNode list = resources.at("/ApiQuerylist/Properties");
        assertEquals("all", list.path("FieldName").asString());
        assertEquals("b", list.path("Code").asString());
        assertEquals(json("{'Ttl':60}"), list.path("CachingConfig"));
    }

    @Test
    void theCacheAndDomainNameBecomeResources() throws Exception {
        JsonNode resources = expand(BASE + ",'Cache':{'ApiCachingBehavior':'FULL_REQUEST_CACHING','Ttl':60,"
                + "'Type':'SMALL'},'DomainName':{'CertificateArn':'arn:c','DomainName':'api.example.com'}");

        assertEquals("SMALL", resources.at("/ApiApiCache/Properties/Type").asString());
        assertEquals("api.example.com", resources.at("/ApiDomainName/Properties/DomainName").asString());
        assertEquals(json("{" + ID + ",'DomainName':{'Fn::GetAtt':['ApiDomainName','DomainName']}}"),
                resources.at("/ApiDomainNameApiAssociation/Properties"));
    }

    @Test
    void whatTheApiAddsHasItsCondition() throws Exception {
        JsonNode resources = processor.expandSamTemplate(json("{" + TRANSFORM + ","
                + "'Conditions':{'On':{'Fn::Equals':['a','a']}},"
                + "'Resources':{'Api':{'Type':'AWS::Serverless::GraphQLApi','Condition':'On','Properties':{" + BASE
                + ",'DataSources':{'Lambda':{'Rank':{'FunctionArn':'arn:f'}}}}}}}"), Map.of())
                .path("Resources");

        assertTrue(resources.size() > 4, resources.toString());
        resources.properties().forEach(resource ->
                assertEquals("On", resource.getValue().path("Condition").asString(), resource.getKey()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            'SchemaInline':'s' | is missing the required property 'Auth'
            'Auth':{'Type':'API_KEY'} | One of 'SchemaInline' or 'SchemaUri' must be set.
            'SchemaInline':'s','SchemaUri':'s3://b/k','Auth':{'Type':'API_KEY'} | cannot be defined at the same time
            'SchemaInline':'s','Auth':{'Type':'NONE'} | 'Auth.Type' must be
            'SchemaInline':'s','Auth':{'Type':'API_KEY','Additonal':[]} | 'Auth' has no property 'Additonal'
            'SchemaInline':'s','Auth':{'Type':'AWS_LAMBDA'} | 'LambdaAuthorizer' must be defined if type is 'AWS_LAMBDA'
            'SchemaInline':'s','Auth':{'Type':'AWS_LAMBDA','LambdaAuthorizer':{}} | required property 'AuthorizerUri'
            'SchemaInline':'s','Auth':{'Type':'API_KEY','UserPool':{'UserPoolId':'p'},'OpenIDConnect':{}} | than one
            'SchemaInline':'s','Auth':{'Type':'API_KEY','LambdaAuthorizer':{'AuthorizerUri':'a'}} | 'API_KEY' does not use
            'SchemaInline':'s','Auth':{'Type':'AWS_IAM','UserPool':{'UserPoolId':'p'}} | type 'AWS_IAM' does not use
            @,'Functions':{'f':{'InlineCode':'c','Runtime':{'Name':'n','Version':'v'}}} | 'DataSource' must be set.
            @,'Functions':{'f':{'DataSource':'NONE'}} | One of 'InlineCode' or 'CodeUri' must be set.
            @,'Functions':{'f':{'DataSource':'NONE','InlineCode':'c'}} | 'Runtime' must be defined
            @,'Functions':{'f':{'Id':'i','Name':'n'}} | 'Id' cannot be defined with other properties
            @,'Functions':{'f':{'DataSource':'X','InlineCode':'c','Runtime':{'Name':'n','Version':'v'}}} | Source 'X'
            @,'Resolvers':{'Query':{'a':{}}} | must have Pipeline defined
            @,'Resolvers':{'Query':{'a':{'Pipeline':['f']}}} | Function 'f' does not exist.
            """)
    void whatSamRefusesFailsTheTemplate(String properties, String reason) {
        AwsException refused = assertThrows(AwsException.class, () -> expand(properties.replace("@", BASE)));

        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DENY", "deny", "Allow"})
    void anAdditionalUserPoolWhoseDefaultActionIsNotAllowFailsTheTemplate(String action) {
        // Catches: SAM dropping a DENY so that the API lets in what the template meant to refuse, without a word.
        String pool = "{'Type':'AMAZON_COGNITO_USER_POOLS','UserPool':{'UserPoolId':'p','DefaultAction':'" + action
                + "'}}";

        AwsException refused = assertThrows(AwsException.class, () -> expand(
                "'SchemaInline':'s','Auth':{'Type':'API_KEY','Additional':[{'Type':'AWS_IAM'}," + pool + "]}"));

        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("'Auth.Additional.1.UserPool.DefaultAction' must be 'ALLOW'"),
                refused.getMessage());
    }

    private JsonNode expand(String properties) throws Exception {
        return processor.expandSamTemplate(json("{" + TRANSFORM + ",'Resources':{'Api':{"
                + "'Type':'AWS::Serverless::GraphQLApi','Properties':{" + properties + "}}}}"), Map.of())
                .path("Resources");
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text.replace('\'', '"'));
    }
}

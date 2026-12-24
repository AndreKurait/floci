package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.DynamoDbResourceType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * What an {@code AWS::Serverless::GraphQLApi} expands into. The rules are those of {@code SamGraphQLApi} in
 * <a href="https://github.com/aws/serverless-application-model/tree/develop/samtranslator">AWS SAM</a>.
 */
final class SamGraphQlApi {

    private static final String SERVICE = "appsync";
    private static final String DEFAULT_PIPELINE_CODE = """
            export function request(ctx) {
                return {};
            }

            export function response(ctx) {
                return ctx.prev.result;
            }
            """;
    /** The settings each type of authorization needs, by their name in SAM. The API adds {@code Config} to the name. */
    private static final Map<String, String> AUTHORIZERS = Map.of("AWS_LAMBDA", "LambdaAuthorizer",
            "OPENID_CONNECT", "OpenIDConnect", "AMAZON_COGNITO_USER_POOLS", "UserPool");

    private final ObjectMapper mapper;
    private final ObjectNode resources;
    private final SamConnectors connectors;
    private final UnaryOperator<JsonNode> parameters;
    private final String apiId;
    private final JsonNode source;
    private final JsonNode properties;
    private final String schemaId;
    private final Map<String, JsonNode> dataSourceNames = new HashMap<>();
    private final Map<String, JsonNode> functionIds = new HashMap<>();
    private boolean noneAdded;

    SamGraphQlApi(ObjectMapper mapper, ObjectNode resources, SamConnectors connectors,
                  UnaryOperator<JsonNode> parameters, String apiId, JsonNode source) {
        this.mapper = mapper;
        this.resources = resources;
        this.connectors = connectors;
        this.parameters = parameters;
        this.apiId = apiId;
        this.source = source;
        this.properties = checked("Properties", source.path("Properties"), List.of("Auth"), List.of("ApiKeys", "Cache",
                "DataSources", "DomainName", "Functions", "IntrospectionConfig", "Logging", "Name", "OwnerContact",
                "QueryDepthLimit", "ResolverCountLimit", "Resolvers", "SchemaInline", "SchemaUri", "Tags",
                "Visibility", "XrayEnabled"));
        this.schemaId = apiId + "Schema";
    }

    /** Replaces the API by what it expands into. */
    void expand() {
        ObjectNode definition = mapper.createObjectNode().put("Type", "AWS::AppSync::GraphQLApi");
        ObjectNode api = definition.putObject("Properties").put("Name", apiId);
        for (String property : List.of("Name", "Visibility", "OwnerContact", "XrayEnabled", "IntrospectionConfig",
                "QueryDepthLimit", "ResolverCountLimit")) {
            copy(properties, property, api, property);
        }
        List<JsonNode> authorizers = addAuth(api);
        ObjectNode tags = members("Tags", properties.path("Tags")).put("graphqlapi:createdBy", "SAM");
        api.set("Tags", SamTransformProcessor.tagList(mapper, tags));
        addLogging(api);
        resources.set(apiId, definition);

        for (int i = 0; i < authorizers.size(); i++) {
            ObjectNode from = mapper.createObjectNode().put("Type", "AWS::AppSync::GraphQLApi");
            from.set("Arn", reference(apiId));
            from.set("ResourceId", attribute(apiId, "ApiId"));
            connect(apiId + "ToLambdaAuthConnector" + (i + 1), from, "AWS::Lambda::Function", authorizers.get(i),
                    mapper.createArrayNode().add("Write"));
        }
        addSchema();
        members("ApiKeys", properties.path("ApiKeys")).properties()
                .forEach(key -> addApiKey(key.getKey(), key.getValue()));
        addCache();
        addDomainName();
        addDataSources();
        members("Functions", properties.path("Functions")).properties()
                .forEach(function -> addFunction(function.getKey(), function.getValue()));
        members("Resolvers", properties.path("Resolvers")).properties().forEach(type ->
                members("Resolvers." + type.getKey(), type.getValue()).properties().forEach(resolver ->
                        addResolver(type.getKey(), resolver.getKey(), resolver.getValue())));
    }

    /** Sets how requests are authorized and returns the ARNs of the functions that AppSync calls for it. */
    private List<JsonNode> addAuth(ObjectNode api) {
        JsonNode declared = parameters.apply(properties.path("Auth"));
        List<JsonNode> functions = new ArrayList<>();
        addAuthorizer("Auth", declared, List.of("Additional"), api, functions);
        JsonNode additional = declared.path("Additional");
        if (!SamTransformProcessor.isTruthy(additional)) {
            return functions;
        }
        if (!additional.isArray()) {
            throw invalid("Property 'Auth.Additional' should be a list.");
        }
        ArrayNode providers = api.putArray("AdditionalAuthenticationProviders");
        for (int i = 0; i < additional.size(); i++) {
            ObjectNode provider = providers.addObject();
            addAuthorizer("Auth.Additional." + i, additional.get(i), List.of(), provider, functions);
            // Only the first type of authorization has a default action. SAM drops it from the others, which
            // lets in a request that a DENY meant to refuse, so only the ALLOW that drop leaves is accepted.
            if (provider.path("UserPoolConfig") instanceof ObjectNode pool) {
                JsonNode action = pool.remove("DefaultAction");
                if (action != null && !action.isNull() && !"ALLOW".equals(JsonNodes.asText(action))) {
                    throw invalid("'Auth.Additional." + i + ".UserPool.DefaultAction' must be 'ALLOW' or left out: "
                            + "only the first type of authorization has a default action.");
                }
            }
        }
        return functions;
    }

    private void addAuthorizer(String path, JsonNode declared, List<String> others, ObjectNode target,
                               List<JsonNode> functions) {
        List<String> optional = new ArrayList<>(AUTHORIZERS.values());
        optional.addAll(others);
        ObjectNode auth = checked(path, declared, List.of("Type"), optional);
        auth.remove(others);
        if (auth.size() > 2) {
            throw invalid("'" + path + "' has more than one authentication configuration defined.");
        }
        String type = JsonNodes.asText(auth.path("Type"), "");
        target.put("AuthenticationType", type);
        String name = AUTHORIZERS.get(type);
        if (name == null) {
            if (!List.of("API_KEY", "AWS_IAM").contains(type)) {
                throw invalid("'" + path + ".Type' must be AMAZON_COGNITO_USER_POOLS, API_KEY, AWS_IAM, AWS_LAMBDA or "
                        + "OPENID_CONNECT.");
            }
            // SAM drops them without an error, and the API then lets in others than the authorizer in the template.
            if (auth.size() > 1) {
                throw invalid("'" + path + "' has settings that type '" + type + "' does not use.");
            }
            return;
        }
        if (!auth.has(name)) {
            throw invalid("'" + name + "' must be defined if type is '" + type + "'.");
        }
        String settingsPath = path + "." + name;
        ObjectNode settings = switch (name) {
            case "LambdaAuthorizer" -> checked(settingsPath, auth.path(name), List.of("AuthorizerUri"),
                    List.of("AuthorizerResultTtlInSeconds", "IdentityValidationExpression"));
            case "UserPool" -> checked(settingsPath, auth.path(name), List.of("UserPoolId"),
                    List.of("AppIdClientRegex", "AwsRegion", "DefaultAction"));
            default -> checked(settingsPath, auth.path(name), List.of(),
                    List.of("AuthTTL", "ClientId", "IatTTL", "Issuer"));
        };
        target.set(name + "Config", settings);
        if (settings.has("AuthorizerUri")) {
            functions.add(settings.get("AuthorizerUri"));
        }
    }

    private void addLogging(ObjectNode api) {
        JsonNode logging = parameters.apply(properties.path("Logging"));
        if (!logging.isContainer() && !JsonNodes.asBoolean(logging, true)) {
            return;
        }
        JsonNode declared = logging.isContainer() ? checked("Logging", logging, List.of(),
                List.of("CloudWatchLogsRoleArn", "ExcludeVerboseContent", "FieldLogLevel")) : mapper.createObjectNode();
        ObjectNode config = api.putObject("LogConfig").put("FieldLogLevel", "ALL");
        declared.properties().forEach(setting -> config.set(setting.getKey(), setting.getValue().deepCopy()));
        if (!config.has("CloudWatchLogsRoleArn")) {
            ObjectNode role = addRole(apiId + "CloudWatchRole");
            role.putArray("ManagedPolicyArns").addObject().put("Fn::Sub",
                    SamTransformProcessor.awsServiceRolePolicyArn("AWSAppSyncPushToCloudWatchLogs"));
            config.set("CloudWatchLogsRoleArn", attribute(apiId + "CloudWatchRole", "Arn"));
        }
    }

    private void addSchema() {
        boolean inline = SamTransformProcessor.isTruthy(properties.path("SchemaInline"));
        boolean located = SamTransformProcessor.isTruthy(properties.path("SchemaUri"));
        if (!inline && !located) {
            throw invalid("One of 'SchemaInline' or 'SchemaUri' must be set.");
        }
        if (inline && located) {
            throw invalid("Both 'SchemaInline' and 'SchemaUri' cannot be defined at the same time.");
        }
        ObjectNode schema = addOfApi(schemaId, "AWS::AppSync::GraphQLSchema");
        copy(properties, "SchemaInline", schema, "Definition");
        copy(properties, "SchemaUri", schema, "DefinitionS3Location");
    }

    private void addApiKey(String name, JsonNode declared) {
        JsonNode key = checked("ApiKeys." + name, declared, List.of(),
                List.of("ApiKeyId", "Description", "ExpiresOn"));
        ObjectNode added = addOfApi(apiId + name, "AWS::AppSync::ApiKey");
        copy(key, "ApiKeyId", added, "ApiKeyId");
        copy(key, "Description", added, "Description");
        copy(key, "ExpiresOn", added, "Expires");
    }

    private void addCache() {
        if (SamTransformProcessor.isTruthy(properties.path("Cache"))) {
            addOfApi(apiId + "ApiCache", "AWS::AppSync::ApiCache").setAll(checked("Cache", properties.path("Cache"),
                    List.of("ApiCachingBehavior", "Ttl", "Type"),
                    List.of("AtRestEncryptionEnabled", "TransitEncryptionEnabled")));
        }
    }

    private void addDomainName() {
        if (SamTransformProcessor.isTruthy(properties.path("DomainName"))) {
            String domainId = apiId + "DomainName";
            add(domainId, "AWS::AppSync::DomainName").setAll(checked("DomainName", properties.path("DomainName"),
                    List.of("CertificateArn", "DomainName"), List.of("Description")));
            addOfApi(apiId + "DomainNameApiAssociation", "AWS::AppSync::DomainNameApiAssociation")
                    .set("DomainName", attribute(domainId, "DomainName"));
        }
    }

    private void addDataSources() {
        ObjectNode declared = checked("DataSources", properties.path("DataSources"), List.of(),
                List.of("DynamoDb", "Lambda"));
        members("DataSources.DynamoDb", declared.path("DynamoDb")).properties()
                .forEach(table -> addTable(table.getKey(), table.getValue()));
        members("DataSources.Lambda", declared.path("Lambda")).properties()
                .forEach(function -> addLambda(function.getKey(), function.getValue()));
    }

    private void addTable(String name, JsonNode declared) {
        JsonNode table = checked("DataSources.DynamoDb." + name, declared, List.of("TableName"),
                List.of("DeltaSync", "Description", "Name", "Permissions", "Region", "ServiceRoleArn", "TableArn",
                        "UseCallerCredentials", "Versioned"));
        String dataSourceId = apiId + name + "DynamoDBDataSource";
        ObjectNode dataSource = addDataSource(dataSourceId, name, "AMAZON_DYNAMODB", table);
        ObjectNode config = dataSource.putObject("DynamoDBConfig");
        JsonNode region = table.has("Region") ? table.path("Region") : reference("AWS::Region");
        config.set("AwsRegion", region.deepCopy());
        copy(table, "TableName", config, "TableName");
        copy(table, "UseCallerCredentials", config, "UseCallerCredentials");
        copy(table, "Versioned", config, "Versioned");
        if (table.has("DeltaSync")) {
            config.set("DeltaSyncConfig", checked("DataSources.DynamoDb." + name + ".DeltaSync",
                    table.path("DeltaSync"), List.of("BaseTableTTL", "DeltaSyncTableName", "DeltaSyncTableTTL"),
                    List.of()));
        }
        if (table.has("ServiceRoleArn")) {
            return;
        }
        JsonNode arn = table.path("TableArn");
        if (!table.has("TableArn")) {
            ObjectNode composed = mapper.createObjectNode();
            ObjectNode variables = composed.putArray("Fn::Sub").add(new AwsArnUtils.Arn("${AWS::Partition}",
                    "dynamodb", "${__Region__}", "${AWS::AccountId}",
                    DynamoDbResourceType.TABLE.resource("${__TableName__}")).toString()).addObject();
            variables.set("__TableName__", table.path("TableName").deepCopy());
            variables.set("__Region__", region.deepCopy());
            arn = composed;
        }
        connectDataSource(dataSourceId, "ToTableConnector", "AWS::DynamoDB::Table", arn,
                SamTransformProcessor.isTruthy(table.path("Permissions")) ? table.path("Permissions")
                        : mapper.createArrayNode().add("Read").add("Write"));
    }

    private void addLambda(String name, JsonNode declared) {
        JsonNode function = checked("DataSources.Lambda." + name, declared, List.of("FunctionArn"),
                List.of("Description", "Name", "ServiceRoleArn"));
        String dataSourceId = apiId + name + "LambdaDataSource";
        ObjectNode dataSource = addDataSource(dataSourceId, name, "AWS_LAMBDA", function);
        copy(function, "FunctionArn", dataSource.putObject("LambdaConfig"), "LambdaFunctionArn");
        if (!function.has("ServiceRoleArn")) {
            connectDataSource(dataSourceId, "ToLambdaConnector", "AWS::Lambda::Function", function.path("FunctionArn"),
                    mapper.createArrayNode().add("Write"));
        }
    }

    /** Adds a data source, with a role of its own unless the template gives one. */
    private ObjectNode addDataSource(String dataSourceId, String name, String type, JsonNode declared) {
        ObjectNode dataSource = addOfApi(dataSourceId, "AWS::AppSync::DataSource").put("Name", name).put("Type", type);
        for (String property : List.of("Name", "Description", "ServiceRoleArn")) {
            copy(declared, property, dataSource, property);
        }
        if (!declared.has("ServiceRoleArn")) {
            addRole(dataSourceId + "Role");
            dataSource.set("ServiceRoleArn", attribute(dataSourceId + "Role", "Arn"));
        }
        dataSourceNames.put(name, attribute(dataSourceId, "Name"));
        return dataSource;
    }

    /** Lets the role of a data source use the table or function behind it. */
    private void connectDataSource(String dataSourceId, String suffix, String type, JsonNode arn,
                                   JsonNode permissions) {
        ObjectNode from = mapper.createObjectNode().put("Type", "AWS::AppSync::DataSource");
        from.set("Arn", attribute(dataSourceId, "DataSourceArn"));
        from.set("RoleName", reference(dataSourceId + "Role"));
        connect(dataSourceId + suffix, from, type, arn, permissions);
    }

    private void connect(String connectorId, ObjectNode from, String type, JsonNode arn, JsonNode permissions) {
        ObjectNode connector = mapper.createObjectNode();
        ObjectNode added = connector.putObject("Properties");
        added.set("Source", from);
        added.putObject("Destination").put("Type", type).set("Arn", arn.deepCopy());
        added.set("Permissions", permissions.deepCopy());
        SamTransformProcessor.passThrough(source, connector);
        connectors.add(connectorId, connector);
    }

    private void addFunction(String name, JsonNode declared) {
        JsonNode function = checked("Functions." + name, declared, List.of(), List.of("CodeUri", "DataSource",
                "Description", "Id", "InlineCode", "MaxBatchSize", "Name", "Runtime", "Sync"));
        if (function.has("Id")) {
            if (function.size() > 1) {
                throw invalid(name, "'Id' cannot be defined with other properties in Function.");
            }
            functionIds.put(name, function.get("Id"));
            return;
        }
        ObjectNode added = addOfApi(apiId + name, "AWS::AppSync::FunctionConfiguration").put("Name", name);
        if (!addCode(name, function, added)) {
            throw invalid(name, "One of 'InlineCode' or 'CodeUri' must be set.");
        }
        added.set("DataSourceName", dataSourceName(name, function.path("DataSource")));
        for (String property : List.of("Name", "Description", "MaxBatchSize")) {
            copy(function, property, added, property);
        }
        if (function.has("Sync")) {
            String path = "Functions." + name + ".Sync";
            ObjectNode sync = checked(path, function.path("Sync"), List.of("ConflictDetection"),
                    List.of("ConflictHandler", "LambdaConflictHandlerConfig"));
            if (sync.has("LambdaConflictHandlerConfig")) {
                checked(path + ".LambdaConflictHandlerConfig", sync.path("LambdaConflictHandlerConfig"),
                        List.of("LambdaConflictHandlerArn"), List.of());
            }
            added.set("SyncConfig", sync);
        }
        functionIds.put(name, attribute(apiId + name, "FunctionId"));
    }

    private void addResolver(String typeName, String name, JsonNode declared) {
        String path = "Resolvers." + typeName + "." + name;
        JsonNode resolver = checked(path, declared, List.of(), List.of("Caching", "CodeUri", "FieldName",
                "InlineCode", "MaxBatchSize", "Pipeline", "Runtime", "Sync"));
        String resolverId = apiId + typeName + name;
        ObjectNode added = addOfApi(resolverId, "AWS::AppSync::Resolver").put("TypeName", typeName)
                .put("FieldName", name).put("Kind", "PIPELINE");
        ((ObjectNode) resources.get(resolverId)).putArray("DependsOn").add(schemaId);
        if (!addCode(name, resolver, added)) {
            added.put("Code", DEFAULT_PIPELINE_CODE)
                    .putObject("Runtime").put("Name", "APPSYNC_JS").put("RuntimeVersion", "1.0.0");
        }
        copy(resolver, "FieldName", added, "FieldName");
        copy(resolver, "MaxBatchSize", added, "MaxBatchSize");
        if (resolver.has("Caching")) {
            added.set("CachingConfig", checked(path + ".Caching", resolver.path("Caching"), List.of("Ttl"),
                    List.of("CachingKeys")));
        }
        JsonNode pipeline = resolver.path("Pipeline");
        if (!pipeline.isArray() || pipeline.isEmpty()) {
            throw invalid(name, "Resolver '" + name + "' must have Pipeline defined. Unit resolvers are not supported."
                    + " If you need a Unit resolver you can use AppSync resource.");
        }
        ArrayNode functions = added.putObject("PipelineConfig").putArray("Functions");
        pipeline.forEach(entry -> {
            String function = JsonNodes.asText(entry, "");
            if (!functionIds.containsKey(function)) {
                throw invalid(name, "Function '" + function + "' does not exist.");
            }
            functions.add(functionIds.get(function).deepCopy());
        });
    }

    /** Copies the code of a function or resolver with its runtime. False where the template gives no code. */
    private boolean addCode(String name, JsonNode declared, ObjectNode target) {
        boolean inline = SamTransformProcessor.isTruthy(declared.path("InlineCode"));
        boolean located = SamTransformProcessor.isTruthy(declared.path("CodeUri"));
        if (inline && located) {
            throw invalid(name, "Both 'InlineCode' and 'CodeUri' cannot be defined at the same time.");
        }
        if (!inline && !located) {
            return false;
        }
        copy(declared, "InlineCode", target, "Code");
        copy(declared, "CodeUri", target, "CodeS3Location");
        if (!declared.has("Runtime")) {
            throw invalid(name, "'Runtime' must be defined as a property in " + name + ".");
        }
        JsonNode runtime = checked(name + ".Runtime", declared.path("Runtime"), List.of("Name", "Version"), List.of());
        ObjectNode added = target.putObject("Runtime");
        copy(runtime, "Name", added, "Name");
        copy(runtime, "Version", added, "RuntimeVersion");
        return true;
    }

    /** The name of a data source of this API, of its one data source of the type NONE, or one given by a reference. */
    private JsonNode dataSourceName(String functionName, JsonNode declared) {
        if (!SamTransformProcessor.isTruthy(declared)) {
            throw invalid(functionName, "'DataSource' must be set.");
        }
        if (!declared.isString()) {
            return declared.deepCopy();
        }
        String name = JsonNodes.asText(declared);
        if ("none".equalsIgnoreCase(name)) {
            String noneId = apiId + "NoneDataSource";
            if (!noneAdded) {
                addOfApi(noneId, "AWS::AppSync::DataSource").put("Name", noneId).put("Type", "NONE");
                noneAdded = true;
            }
            return attribute(noneId, "Name");
        }
        if (!dataSourceNames.containsKey(name)) {
            throw invalid(functionName, "Either define DataSource '" + name + "' in 'DataSources' or use intrinsic "
                    + "function like GetAtt, ImportValue, Sub or another one to reference a DataSource defined outside "
                    + "of this GraphQLApi resource.");
        }
        return dataSourceNames.get(name).deepCopy();
    }

    private ObjectNode addRole(String roleId) {
        ObjectNode role = add(roleId, "AWS::IAM::Role");
        role.set("AssumeRolePolicyDocument", new SamRolePolicies(mapper).trust(SERVICE));
        return role;
    }

    private ObjectNode addOfApi(String logicalId, String type) {
        ObjectNode added = add(logicalId, type);
        added.set("ApiId", attribute(apiId, "ApiId"));
        return added;
    }

    private ObjectNode add(String logicalId, String type) {
        SamTransformProcessor.requireUnused(resources, apiId, logicalId, type);
        ObjectNode resource = mapper.createObjectNode().put("Type", type);
        ObjectNode added = resource.putObject("Properties");
        SamTransformProcessor.passThrough(source, resource);
        resources.set(logicalId, resource);
        return added;
    }

    /** The members {@code declared} gives a value, refused where one is unknown or a required one is missing. */
    private ObjectNode checked(String path, JsonNode declared, List<String> required, List<String> optional) {
        ObjectNode present = members(path, declared);
        present.propertyNames().stream().filter(name -> !required.contains(name) && !optional.contains(name))
                .findFirst().ifPresent(name -> {
                    throw invalid("'" + path + "' has no property '" + name + "'.");
                });
        required.stream().filter(name -> !present.has(name)).findFirst().ifPresent(name -> {
            throw invalid("'" + path + "' is missing the required property '" + name + "'.");
        });
        return present;
    }

    /** A copy of the map {@code declared} without its members that have no value; empty where it is not given. */
    private ObjectNode members(String path, JsonNode declared) {
        ObjectNode present = mapper.createObjectNode();
        if (declared.isMissingNode() || declared.isNull()) {
            return present;
        }
        if (!declared.isObject()) {
            throw invalid("Property '" + path + "' should be a map.");
        }
        declared.properties().stream()
                .filter(member -> !member.getValue().isNull() && !SamTransformProcessor.isNoValue(member.getValue()))
                .forEach(member -> present.set(member.getKey(), member.getValue().deepCopy()));
        return present;
    }

    private static void copy(JsonNode from, String property, ObjectNode to, String target) {
        if (from.hasNonNull(property)) {
            to.set(target, from.get(property).deepCopy());
        }
    }

    private ObjectNode reference(String logicalId) {
        return mapper.createObjectNode().put("Ref", logicalId);
    }

    private ObjectNode attribute(String logicalId, String name) {
        ObjectNode attribute = mapper.createObjectNode();
        attribute.putArray("Fn::GetAtt").add(logicalId).add(name);
        return attribute;
    }

    private AwsException invalid(String reason) {
        return invalid(apiId, reason);
    }

    private static AwsException invalid(String id, String reason) {
        return SamTransformProcessor.invalidResource(id, reason);
    }
}

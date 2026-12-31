package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamAuthorizedActions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A JSON request is checked as the enforcement filter checks the same request made directly. */
class RequestChecksTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String APPLICATION = "arn:aws:emr-serverless:us-east-1:000000000000:/applications/a";

    private static List<RequestChecks.Check> checks(String operation, String body) throws Exception {
        return RequestChecks.of(operation, MAPPER.readTree(body), "aws", "us-east-1", "000000000000", null,
        new PassedRoleLookups(null, List.of()));
    }

    @Test
    void transactionWritesKeepEachItemsActionTableAndEnclosingOperation() throws Exception {
        Map<String, List<String>> enclosing = Map.of("dynamodb:EnclosingOperation", List.of("TransactWriteItems"),
                "dynamodb:ReturnValues", List.of("NONE"));
        JsonNode body = MAPPER.readTree("""
                {"TransactItems":[{"Put":{"TableName":"aaa"}},{"Delete":{"TableName":"bbb"}},
                 {"Update":{"TableName":"aaa"}},{"ConditionCheck":{"TableName":"ccc"}}]}""");
        JsonNode items = body.path("TransactItems");
        assertEquals(List.of(
                        new RequestChecks.Check("dynamodb:ConditionCheckItem", table("ccc"), enclosing,
                                items.at("/3/ConditionCheck")),
                        new RequestChecks.Check("dynamodb:PutItem", table("aaa"), enclosing, items.at("/0/Put")),
                        new RequestChecks.Check("dynamodb:DeleteItem", table("bbb"), enclosing, items.at("/1/Delete")),
                        new RequestChecks.Check("dynamodb:UpdateItem", table("aaa"), enclosing, items.at("/2/Update"))),
                RequestChecks.of("dynamodb:TransactWriteItems", body, "aws", "us-east-1", "000000000000", null,
                new PassedRoleLookups(null, List.of())));
    }

    @Test
    void transactionReadsNeedGetItemOnEachTable() throws Exception {
        Map<String, List<String>> enclosing = Map.of("dynamodb:EnclosingOperation", List.of("TransactGetItems"),
                "dynamodb:Select", List.of("ALL_ATTRIBUTES"), "dynamodb:ReturnConsumedCapacity", List.of("TOTAL"));
        JsonNode body = MAPPER.readTree("""
                {"ReturnConsumedCapacity":"TOTAL",
                 "TransactItems":[{"Get":{"TableName":"aaa"}},{"Get":{"TableName":"bbb"}}]}""");
        JsonNode items = body.path("TransactItems");
        assertEquals(List.of(new RequestChecks.Check("dynamodb:GetItem", table("aaa"), enclosing, items.at("/0/Get")),
                        new RequestChecks.Check("dynamodb:GetItem", table("bbb"), enclosing, items.at("/1/Get"))),
                RequestChecks.of("dynamodb:TransactGetItems", body, "aws", "us-east-1", "000000000000", null,
                new PassedRoleLookups(null, List.of())));
    }

    /** UpdateTable is called where the request is sent, and what a replica needs in the replica's Region. */
    @Test
    void aReplicasActionsAreCalledInItsRegion() throws Exception {
        List<RequestChecks.Check> found = checks("dynamodb:UpdateTable", """
                {"TableName":"aaa","ReplicaUpdates":[{"Create":{"RegionName":"eu-west-1"}},
                 {"Delete":{"RegionName":"us-west-2"}}]}""");
        Map<String, String> calledIn = new TreeMap<>();
        for (RequestChecks.Check check : found) {
            Map<String, List<String>> keys = IamConditionContextResolver.withGlobalContext(check.context(),
                    check.resource(), "us-east-1", "000000000000", "000000000000", check.action());
            assertEquals(List.of(), keys.keySet().stream().filter(key -> key.indexOf(':') < 0).toList());
            calledIn.put(check.action() + " " + check.resource(), keys.get("aws:RequestedRegion").getFirst());
        }
        assertEquals("us-east-1", calledIn.get("dynamodb:UpdateTable " + table("aaa")));
        assertEquals("eu-west-1", calledIn.get("dynamodb:CreateTableReplica "
                + table("aaa").replace("us-east-1", "eu-west-1")));
        assertEquals("us-west-2", calledIn.get("dynamodb:DeleteTableReplica "
                + table("aaa").replace("us-east-1", "us-west-2")));
    }

    /**
     * A request naming an inference profile is checked on the models it routes to as well, each with the profile's ARN
     * and called in its own Region, and on the default project as {@code bedrock:InvokeModel} where its route says so.
     */
    @Test
    void theModelsAnInferenceProfileRoutesToAreCheckedToo() throws Exception {
        String prefix = "arn:aws:bedrock:us-east-1:000000000000:";
        String profile = prefix + "inference-profile/us.amazon.nova-micro-v1:0";
        String east = "arn:aws:bedrock:us-east-1::foundation-model/amazon.nova-micro-v1:0";
        String west = "arn:aws:bedrock:us-west-2::foundation-model/amazon.nova-micro-v1:0";
        StoredResourceArns bedrock = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "bedrock";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public List<String> through(String member, String value, String region) {
                return List.of(value);
            }

            @Override
            public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
                return profile.equals(arn) ? Map.of("models.modelArn", List.of(east, west)) : Map.of();
            }
        };

        assertEquals(List.of("bedrock:InvokeModel " + profile + " us-east-1 null",
                        "bedrock:InvokeModel " + east + " us-east-1 [" + profile + "]",
                        "bedrock:InvokeModel " + west + " us-west-2 [" + profile + "]"),
                calledIn("bedrock:InvokeModel", profile, bedrock));
        assertEquals(List.of("bedrock:InvokeModel " + east + " us-east-1 null"),
                calledIn("bedrock:InvokeModel", east, bedrock));
        String needsProject = prefix + "inference-profile/us.openai.gpt-5.5";
        assertEquals(List.of("bedrock:InvokeModelWithResponseStream " + needsProject + " us-east-1 null",
                        "bedrock:InvokeModel " + prefix + "project/default us-east-1 null"),
                calledIn("bedrock:ConverseStream", needsProject, bedrock));
    }

    /** Each check of a request naming {@code modelId}: its action, its resource, the Region called, the profile. */
    private static List<String> calledIn(String operation, String modelId, StoredResourceArns bedrock) {
        return RequestChecks.of(operation, JsonNodeFactory.instance.objectNode().put("modelId", modelId), "aws",
                "us-east-1", "000000000000", bedrock, new PassedRoleLookups(null, List.of())).stream().map(check -> {
            Map<String, List<String>> keys = IamConditionContextResolver.withGlobalContext(check.context(),
                    check.resource(), "us-east-1", "000000000000", "000000000000", check.action());
            return check.action() + " " + check.resource() + " " + keys.get("aws:RequestedRegion").getFirst() + " "
                    + keys.get("bedrock:InferenceProfileArn");
        }).toList();
    }

    /** What a stored resource holds calls for an action as it does of the same request made directly. */
    @Test
    void whatAStoredResourceHoldsIsCheckedToo() throws Exception {
        String cluster = "arn:aws:rds:us-east-1:000000000000:cluster:c";
        StoredResourceArns clusters = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "rds";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
                return cluster.equals(arn) ? Map.of("DBClusterMembers.DBInstanceIdentifier", List.of("i1", "i2"))
                        : Map.of();
            }
        };
        assertEquals(List.of(cluster, "arn:aws:rds:us-east-1:000000000000:db:i1",
                        "arn:aws:rds:us-east-1:000000000000:db:i2"),
                clusterDelete("c", "true", clusters));
        assertEquals(List.of(cluster), clusterDelete("c", "false", clusters));
        assertEquals(List.of(cluster), clusterDelete("c", "true", null));
        assertEquals(List.of("arn:aws:rds:us-east-1:000000000000:cluster:other"),
                clusterDelete("other", "true", clusters));
    }

    @Test
    void aBlueGreenDeploymentIsCheckedOnTheInstanceItCopiesAndOnEveryOneItMayMake() throws Exception {
        String source = "arn:aws:rds:us-east-1:000000000000:db:orders";
        assertEquals(List.of("rds:AddTagsToResource arn:aws:rds:us-east-1:000000000000:db:*",
                        "rds:CreateDBInstanceReadReplica " + source,
                        "rds:CreateDBInstanceReadReplica arn:aws:rds:us-east-1:000000000000:db:*"),
                checks("rds:CreateBlueGreenDeployment", "{\"Source\":\"" + source + "\"}").stream()
                        .filter(check -> !"rds:CreateBlueGreenDeployment".equals(check.action()))
                        .map(check -> check.action() + " " + check.resource()).toList());
        // The deployment of a DB cluster needs what the Aurora guide lists, on every resource.
        assertEquals(List.of("rds:CreateDBCluster *", "rds:CreateDBClusterEndpoint *", "rds:CreateDBInstance *"),
                checks("rds:CreateBlueGreenDeployment",
                        "{\"Source\":\"" + source.replace(":db:", ":cluster:") + "\"}").stream()
                        .filter(check -> !"rds:CreateBlueGreenDeployment".equals(check.action()))
                        .map(check -> check.action() + " " + check.resource()).toList());
    }

    @Test
    void aSwitchoverIsCheckedOnTheInstancesOfItsDeploymentOrOnEveryResourceForAClusters() throws Exception {
        String prefix = "arn:aws:rds:us-east-1:000000000000:";
        assertEquals(List.of("rds:ModifyDBInstance " + prefix + "db:blue",
                        "rds:ModifyDBInstance " + prefix + "db:green", "rds:PromoteReadReplica " + prefix + "db:green"),
                heldChecks("rds:SwitchoverBlueGreenDeployment", "{\"BlueGreenDeploymentIdentifier\":\"bgd-1\"}",
                        Map.of("Source", List.of(prefix + "db:blue"), "Target", List.of(prefix + "db:green"))));
        assertEquals(List.of("rds:ModifyDBCluster *", "rds:PromoteReadReplicaDBCluster *"),
                heldChecks("rds:SwitchoverBlueGreenDeployment", "{\"BlueGreenDeploymentIdentifier\":\"bgd-1\"}",
                        Map.of("Source", List.of(prefix + "cluster:blue"))));
    }

    @Test
    void aClusterGroupsEngineVersionIsCheckedOnEachClusterOfTheGroup() throws Exception {
        String prefix = "arn:aws:rds:us-east-1:000000000000:cluster:";
        Map<String, List<String>> members = Map.of("DBClusterGroupMembers.DBClusterArn",
                List.of(prefix + "a", prefix + "b"));
        assertEquals(List.of("rds:ModifyDBCluster " + prefix + "a", "rds:ModifyDBCluster " + prefix + "b"),
                heldChecks("rds:ModifyDBClusterGroup",
                        "{\"DBClusterGroupIdentifier\":\"g\",\"EngineVersion\":\"17.5\"}", members));
        assertEquals(List.of(), heldChecks("rds:ModifyDBClusterGroup",
                "{\"DBClusterGroupIdentifier\":\"g\",\"DeletionProtection\":true}", members));
    }

    /** The checks beside the operation's own of a request for a resource whose record holds {@code recorded}. */
    private static List<String> heldChecks(String operation, String body, Map<String, List<String>> recorded)
            throws Exception {
        StoredResourceArns stored = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "rds";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
                return recorded;
            }
        };
        return RequestChecks.of(operation, MAPPER.readTree(body), "aws", "us-east-1", "000000000000", stored,
                        new PassedRoleLookups(null, List.of())).stream()
                .filter(check -> !operation.equals(check.action()))
                .map(check -> check.action() + " " + check.resource()).sorted().toList();
    }

    private static List<String> clusterDelete(String cluster, String instances, StoredResourceArns stored)
            throws Exception {
        return RequestChecks.of("rds:DeleteDBCluster", MAPPER.readTree("""
                        {"DBClusterIdentifier":"%s","DeleteDBInstances":%s}""".formatted(cluster, instances)), "aws",
                "us-east-1", "000000000000", stored, new PassedRoleLookups(null, List.of())).stream()
                .map(RequestChecks.Check::resource).toList();
    }

    @Test
    void repeatedTransactionItemsKeepTheirOwnReturnFailureConditions() throws Exception {
        List<RequestChecks.Check> found = checks("dynamodb:TransactWriteItems", """
                {"TransactItems":[
                  {"Delete":{"TableName":"aaa","ReturnValuesOnConditionCheckFailure":"ALL_OLD"}},
                  {"Delete":{"TableName":"aaa","ReturnValuesOnConditionCheckFailure":"NONE"}}]}""");
        assertEquals(List.of("dynamodb:DeleteItem", "dynamodb:DeleteItem"),
                found.stream().map(RequestChecks.Check::action).toList());
        assertEquals(List.of(List.of("ALL_OLD"), List.of("NONE")),
                found.stream().map(check -> check.context().get("dynamodb:ReturnValues")).toList());
    }

    @Test
    void reEncryptChecksSourceAndDestinationUnderTheirOwnActions() throws Exception {
        String source = "arn:aws:kms:us-east-1:000000000000:key/source";
        String destination = "arn:aws:kms:us-east-1:000000000000:key/destination";
        Map<String, List<String>> differentKeys = Map.of("kms:ReEncryptOnSameKey", List.of("false"));
        assertEquals(List.of(new RequestChecks.Check("kms:ReEncryptFrom", source, differentKeys),
                        new RequestChecks.Check("kms:ReEncryptTo", destination, differentKeys)),
                checks("kms:ReEncrypt", """
                        {"SourceKeyId":"%s","DestinationKeyId":"%s"}""".formatted(source, destination)));
    }

    @Test
    void aTransactionNamingNoTargetRetainsTheDirectFiltersFallback() throws Exception {
        assertEquals(List.of(new RequestChecks.Check("dynamodb:TransactWriteItems", "*", Map.of())),
                checks("dynamodb:TransactWriteItems", "{\"TransactItems\":[]}"));
    }

    private static String table(String name) {
        return "arn:aws:dynamodb:us-east-1:000000000000:table/" + name;
    }

    @Test
    void anOperationIsCheckedOnTheResourcesItsRequestNames() throws Exception {
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:StartApplication", APPLICATION, Map.of())),
                checks("emr-serverless:StartApplication", "{\"applicationId\":\"a\"}"));
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:CreateApplication", "*", Map.of())),
                checks("emr-serverless:CreateApplication", "{}"));
    }

    /** Two APIs have an operation of the name: it is checked as the action of the one its namespace is named for. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "apigateway:UpdateStage | {\"restApiId\":\"a1\",\"stageName\":\"live\"} | apigateway:PATCH"
                    + " | arn:aws:apigateway:us-east-1::/restapis/a1/stages/live",
            "apigateway:DeleteStage | {\"restApiId\":\"a1\",\"stageName\":\"live\"} | apigateway:DELETE"
                    + " | arn:aws:apigateway:us-east-1::/restapis/a1/stages/live",
            "s3:PutBucketReplication | {\"Bucket\":\"b\"} | s3:PutReplicationConfiguration | arn:aws:s3:::b",
            "s3:GetPublicAccessBlock | {\"Bucket\":\"b\"} | s3:GetBucketPublicAccessBlock | arn:aws:s3:::b"})
    void anOperationOfANameTwoApisHaveIsCheckedAsTheActionOfItsOwn(String operation, String body, String action,
                                                                   String resource) throws Exception {
        List<RequestChecks.Check> found = checks(operation, body);

        assertEquals(List.of(action), found.stream().map(RequestChecks.Check::action).toList());
        assertEquals(List.of(resource), found.stream().map(RequestChecks.Check::resource).toList());
        assertEquals(Optional.of(action), RequestChecks.requestKeysOf(operation, found.getFirst()));
    }

    /**
     * A Data API request also needs reading the secret it names, as the Aurora user guide says the Data API reads it as
     * its caller ("Data API transparently calls Secrets Manager, which allows (or denies) the user's request for the
     * secret"); a secret named by no ARN of a secret needs nothing more.
     */
    @Test
    void aDataApiRequestAlsoNeedsReadingTheSecretItNames() throws Exception {
        String cluster = "arn:aws:rds:us-east-1:000000000000:cluster:orders";
        String secret = "arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf";
        assertEquals(List.of(new RequestChecks.Check("rds-data:ExecuteStatement", cluster, Map.of()),
                        new RequestChecks.Check("secretsmanager:GetSecretValue", secret, Map.of())),
                checks("rds-data:ExecuteStatement",
                        "{\"resourceArn\":\"" + cluster + "\",\"secretArn\":\"" + secret + "\",\"sql\":\"select 1\"}"));
        assertEquals(List.of(new RequestChecks.Check("rds-data:BeginTransaction", cluster, Map.of())),
                checks("rds-data:BeginTransaction", "{\"resourceArn\":\"" + cluster + "\",\"secretArn\":\"db\"}"));
    }

    /** A request naming none of the resources its operation acts on is checked on {@code *}, as the filter does. */
    @Test
    void aRequestNamingNoneOfItsResourcesIsCheckedOnAnyResource() throws Exception {
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:StartApplication", "*", Map.of())),
                checks("emr-serverless:StartApplication", "{}"));
    }

    @Test
    void aJobRunsRoleAndTagsAreCheckedBesideItsAction() throws Exception {
        String role = "arn:aws:iam::000000000000:role/job";
        Map<String, List<String>> tagged = Map.of("aws:RequestTag/team", List.of("data"), "aws:TagKeys", List.of("team"));
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:StartJobRun", APPLICATION, tagged),
                        new RequestChecks.Check("iam:PassRole", role,
                                Map.of("iam:PassedToService", List.of("emr-serverless.amazonaws.com"))),
                        new RequestChecks.Check("emr-serverless:TagResource", APPLICATION, tagged)),
                checks("emr-serverless:StartJobRun",
                        "{\"applicationId\":\"a\",\"executionRoleArn\":\"" + role + "\",\"tags\":{\"team\":\"data\"}}"));
    }

    /**
     * A create whose tags need several tagging actions is checked for each with the tags, on the resource the page
     * granting them names, as the Aurora User Guide has for a data group: "To add tags when you create a data group,
     * grant rds:AddTagsToResource and rds:AddTagsToDataGroup on *". The create itself is checked on its cluster. The
     * Service Reference lists {@code rds:req-tag/<key>} on the create and on rds:AddTagsToResource alone.
     */
    @Test
    void aCreateWhoseTagsNeedSeveralTaggingActionsIsCheckedForEach() throws Exception {
        Map<String, List<String>> tagged = Map.of("aws:RequestTag/team", List.of("data"), "aws:TagKeys", List.of("team"));
        List<RequestChecks.Check> checks = checks("rds:CreateDataGroup", "{\"DBClusterIdentifier\":\"c\","
                + "\"DataGroupIdentifier\":\"g\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}");
        assertEquals(List.of("rds:CreateDataGroup", "rds:AddTagsToDataGroup", "rds:AddTagsToResource"),
                checks.stream().map(RequestChecks.Check::action).distinct().toList());
        Map<String, List<String>> keyed = Map.of("aws:RequestTag/team", List.of("data"),
                "rds:req-tag/team", List.of("data"), "aws:TagKeys", List.of("team"));
        assertEquals(List.of(keyed, tagged, keyed), checks.stream().map(RequestChecks.Check::context).toList());
        assertEquals(List.of("arn:aws:rds:us-east-1:000000000000:cluster:c"), checks.stream()
                .filter(check -> check.action().equals("rds:CreateDataGroup")).map(RequestChecks.Check::resource)
                .toList());
        assertEquals(List.of("*", "*"), checks.stream().filter(check -> !check.action().equals("rds:CreateDataGroup"))
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * An option group's role is read from a body as from a request of its own: the value of each option's
     * {@code IAM_ROLE_ARN} setting, and not that of a setting of another name beside it.
     */
    @Test
    void anOptionGroupPassesTheRoleItsIamRoleSettingHoldsFromABody() throws Exception {
        String role = "arn:aws:iam::000000000000:role/r";
        assertEquals(List.of(role), checks("rds:ModifyOptionGroup", "{\"OptionGroupName\":\"g\",\"OptionsToInclude\":[{"
                + "\"OptionName\":\"SQLSERVER_AUDIT\",\"OptionSettings\":[{\"Name\":\"S3_BUCKET_ARN\","
                + "\"Value\":\"arn:aws:iam::000000000000:role/bucket\"},{\"Name\":\"IAM_ROLE_ARN\",\"Value\":\"" + role
                + "\"}]}]}").stream().filter(check -> check.action().equals("iam:PassRole"))
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * A create whose tags need either of two tagging actions has each one's checks marked as one of those any one of
     * which will do: CreateLogGroup's API reference has "you must have either the logs:TagResource or
     * logs:TagLogGroup permission". Its own action is checked as always. One carrying no tags needs neither. Nothing
     * says here whether the group is there, so each is checked without its tags as the group's and with them.
     */
    @Test
    void aCreateWhoseTagsNeedEitherOfTwoTaggingActionsChecksEachAsAnyOne() throws Exception {
        Map<String, List<Boolean>> anyAction = new TreeMap<>();
        checks("logs:CreateLogGroup", "{\"logGroupName\":\"g\",\"tags\":{\"team\":\"data\"}}").forEach(check ->
                anyAction.computeIfAbsent(check.action(), action -> new ArrayList<>()).add(check.anyAction()));
        assertEquals(Map.of("logs:CreateLogGroup", List.of(false, false), "logs:TagLogGroup", List.of(true, true),
                "logs:TagResource", List.of(true, true)), anyAction);
        assertEquals(List.of("logs:CreateLogGroup"), checks("logs:CreateLogGroup", "{\"logGroupName\":\"g\"}").stream()
                .map(RequestChecks.Check::action).toList());
    }

    /**
     * A transaction is checked as each of its items' actions on that item's table, as the DynamoDB developer guide's
     * "Using IAM with DynamoDB transactions" has it: "Permissions for Put, Update, Delete, and Get actions are governed
     * by the permissions used for the underlying PutItem, UpdateItem, DeleteItem, and GetItem operations". Each check
     * carries its item, for the keys only DynamoDB's reader reads.
     */
    @Test
    void aTransactionIsCheckedAsEachOfItsItemsActions() throws Exception {
        JsonNode body = MAPPER.readTree("{\"TransactItems\":[{\"Put\":{\"TableName\":\"a\",\"Item\":{}}},"
                + "{\"Delete\":{\"TableName\":\"b\",\"Key\":{}}}]}");
        String tables = "arn:aws:dynamodb:us-east-1:000000000000:table/";
        // The keys an item gives without its table are on the check already.
        Map<String, List<String>> enclosing = Map.of("dynamodb:EnclosingOperation", List.of("TransactWriteItems"),
                "dynamodb:ReturnValues", List.of("NONE"));
        assertEquals(List.of(
                        new RequestChecks.Check("dynamodb:PutItem", tables + "a", enclosing,
                                body.at("/TransactItems/0/Put")),
                        new RequestChecks.Check("dynamodb:DeleteItem", tables + "b", enclosing,
                                body.at("/TransactItems/1/Delete"))),
                RequestChecks.of("dynamodb:TransactWriteItems", body, "aws", "us-east-1", "000000000000", null,
                new PassedRoleLookups(null, List.of())));
    }

    /**
     * A ReEncrypt is checked as {@code kms:ReEncryptFrom} on its source key and {@code kms:ReEncryptTo} on its
     * destination key, each with {@code kms:ReEncryptOnSameKey} saying whether the two are one key.
     */
    @Test
    void aReEncryptIsCheckedAsReEncryptFromAndReEncryptTo() throws Exception {
        String from = "arn:aws:kms:us-east-1:000000000000:key/1111";
        String to = "arn:aws:kms:us-east-1:000000000000:key/2222";
        Map<String, List<String>> differentKeys = Map.of("kms:ReEncryptOnSameKey", List.of("false"));
        assertEquals(List.of(new RequestChecks.Check("kms:ReEncryptFrom", from, differentKeys),
                        new RequestChecks.Check("kms:ReEncryptTo", to, differentKeys)),
                checks("kms:ReEncrypt", "{\"CiphertextBlob\":\"AAAA\",\"SourceKeyId\":\"" + from
                        + "\",\"DestinationKeyId\":\"" + to + "\"}"));
    }

    /** A ReEncrypt under the key its ciphertext was encrypted with says so on both of its parts. */
    @Test
    void aReEncryptUnderTheSameKeySaysSoOnBothParts() throws Exception {
        String key = "arn:aws:kms:us-east-1:000000000000:key/1111";
        Map<String, List<String>> sameKey = Map.of("kms:ReEncryptOnSameKey", List.of("true"));
        assertEquals(List.of(new RequestChecks.Check("kms:ReEncryptFrom", key, sameKey),
                        new RequestChecks.Check("kms:ReEncryptTo", key, sameKey)),
                checks("kms:ReEncrypt", "{\"CiphertextBlob\":\"AAAA\",\"SourceKeyId\":\"" + key
                        + "\",\"DestinationKeyId\":\"" + key + "\"}"));
    }

    /**
     * The request's tags go to the operation's own action, as a direct request's do, and not to another action a
     * part of it is checked as: a tagged CreateFunction with a layer is checked for
     * {@code lambda:GetLayerVersion} without them.
     */
    @Test
    void aPartCheckedAsAnotherActionDoesNotCarryTheRequestsTags() throws Exception {
        String layer = "arn:aws:lambda:us-east-1:000000000000:layer:l:1";
        List<RequestChecks.Check> found = checks("lambda:CreateFunction", "{\"FunctionName\":\"f\",\"Layers\":[\""
                + layer + "\"],\"Tags\":{\"team\":\"data\"}}");
        RequestChecks.Check own = found.stream()
                .filter(check -> check.action().equals("lambda:CreateFunction")).findFirst().orElseThrow();
        RequestChecks.Check layerVersion = found.stream()
                .filter(check -> check.action().equals("lambda:GetLayerVersion")).findFirst().orElseThrow();
        assertEquals(List.of("data"), own.context().get("aws:RequestTag/team"));
        assertEquals(List.of("team"), own.context().get("aws:TagKeys"));
        assertEquals(layer, layerVersion.resource());
        assertEquals(Map.of("lambda:Layer", List.of(layer)), layerVersion.context());
    }

    /**
     * An operation checked as its own action and another's on the same resources is checked as both, the other on what
     * the request names too: a Secrets Manager ValidateResourcePolicy needs {@code secretsmanager:PutResourcePolicy}.
     */
    @Test
    void anOperationCheckedAsItsOwnActionAndAnotherIsCheckedAsBoth() throws Exception {
        String secret = "arn:aws:secretsmanager:us-east-1:000000000000:secret:s-AbCdEf";
        // Each carries the key the request's own member gives it.
        Map<String, List<String>> named = Map.of("secretsmanager:SecretId", List.of(secret));
        assertEquals(List.of(new RequestChecks.Check("secretsmanager:ValidateResourcePolicy", secret, named),
                        new RequestChecks.Check("secretsmanager:PutResourcePolicy", secret, named)),
                checks("secretsmanager:ValidateResourcePolicy", "{\"SecretId\":\"" + secret
                        + "\",\"ResourcePolicy\":\"{}\"}"));
    }

    /**
     * A check of the request itself takes the keys its request carries of its own action, as the filter gives them,
     * each side of a ReEncrypt included; a part's, a passed role's and a tagging action's take none.
     */
    @Test
    void theKeysOfTheRequestGoToTheChecksOfTheRequestItself() throws Exception {
        for (RequestChecks.Check check : checks("kms:ReEncrypt", "{\"CiphertextBlob\":\"AAAA\","
                + "\"SourceKeyId\":\"arn:aws:kms:us-east-1:000000000000:key/1111\","
                + "\"DestinationKeyId\":\"arn:aws:kms:us-east-1:000000000000:key/2222\"}")) {
            assertEquals(Optional.of(check.action()), RequestChecks.requestKeysOf("kms:ReEncrypt", check));
        }
        JsonNode body = MAPPER.readTree("{\"TransactItems\":[{\"Put\":{\"TableName\":\"a\",\"Item\":{}}}]}");
        RequestChecks.Check item = RequestChecks.of("dynamodb:TransactWriteItems", body, "aws", "us-east-1",
                "000000000000", null, new PassedRoleLookups(null, List.of())).getFirst();
        assertEquals(Optional.empty(), RequestChecks.requestKeysOf("dynamodb:TransactWriteItems", item));
        assertEquals(Optional.empty(), RequestChecks.requestKeysOf("emr-serverless:StartJobRun",
                new RequestChecks.Check("iam:PassRole", "arn:aws:iam::000000000000:role/job", Map.of())));
        RequestChecks.Check tagging = checks("sns:CreateTopic",
                "{\"Name\":\"t\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}").stream()
                .filter(check -> "sns:TagResource".equals(check.action())).findFirst().orElseThrow();
        assertEquals(Optional.empty(), RequestChecks.requestKeysOf("sns:CreateTopic", tagging));
    }

    /**
     * An action the operation needs beside its own when its request names a member is checked where the request names
     * it, on what the operation is checked on: a CreateSecret naming {@code AddReplicaRegions} needs
     * {@code secretsmanager:ReplicateSecretToRegions}. One not naming it needs nothing more.
     */
    @Test
    void anActionAMemberCallsForIsCheckedWhereTheRequestNamesIt() throws Exception {
        List<RequestChecks.Check> replicated = checks("secretsmanager:CreateSecret",
                "{\"Name\":\"s\",\"AddReplicaRegions\":[{\"Region\":\"us-west-2\"}]}");
        List<String> created = replicated.stream().filter(check -> check.action().equals("secretsmanager:CreateSecret"))
                .map(RequestChecks.Check::resource).toList();
        assertEquals(created, replicated.stream()
                .filter(check -> check.action().equals("secretsmanager:ReplicateSecretToRegions"))
                .map(RequestChecks.Check::resource).toList());
        assertEquals(List.of("secretsmanager:CreateSecret"), checks("secretsmanager:CreateSecret", "{\"Name\":\"s\"}")
                .stream().map(RequestChecks.Check::action).distinct().toList());
    }

    /**
     * That action takes the keys the request gives the operation's own action, as the filter gives it them, with the
     * request's tags: a CreateSecret's {@code secretsmanager:Name} goes to
     * {@code secretsmanager:ReplicateSecretToRegions} too.
     */
    @Test
    void anActionAMemberCallsForTakesTheKeysOfTheOperationsOwnAction() throws Exception {
        List<RequestChecks.Check> checks = checks("secretsmanager:CreateSecret", "{\"Name\":\"s\","
                + "\"AddReplicaRegions\":[{\"Region\":\"us-west-2\"}],"
                + "\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}");
        RequestChecks.Check own = checks.stream()
                .filter(check -> check.action().equals("secretsmanager:CreateSecret")).findFirst().orElseThrow();
        RequestChecks.Check beside = checks.stream()
                .filter(check -> check.action().equals("secretsmanager:ReplicateSecretToRegions"))
                .findFirst().orElseThrow();
        assertEquals(List.of("s"), beside.context().get("secretsmanager:Name"));
        assertEquals(List.of("data"), beside.context().get("aws:RequestTag/team"));
        assertEquals(own.context(), beside.context());
    }

    /** A CreateTable given a resource policy is checked as PutResourcePolicy too, on the table it makes. */
    @Test
    void aCreateTableGivenAResourcePolicyIsCheckedAsPutResourcePolicyOnTheTable() throws Exception {
        List<RequestChecks.Check> checks = checks("dynamodb:CreateTable",
                "{\"TableName\":\"made\",\"ResourcePolicy\":\"{}\"}");
        assertEquals(List.of("dynamodb:CreateTable", "dynamodb:PutResourcePolicy"),
                checks.stream().map(RequestChecks.Check::action).toList());
        assertEquals(List.of(table("made"), table("made")),
                checks.stream().map(RequestChecks.Check::resource).toList());
        assertEquals(List.of("dynamodb:CreateTable"), checks("dynamodb:CreateTable", "{\"TableName\":\"made\"}")
                .stream().map(RequestChecks.Check::action).toList());
    }

    /** An Amplify StartJob retries the job it names, or starts a new one of the branch, whose ID the service makes. */
    @Test
    void aJobTheServiceMakesHasItsIdOpen() throws Exception {
        String jobs = "arn:aws:amplify:us-east-1:000000000000:apps/d1/branches/main/jobs/";
        assertEquals(List.of(jobs + "*"), checks("amplify:StartJob",
                "{\"appId\":\"d1\",\"branchName\":\"main\",\"jobType\":\"RELEASE\"}").stream()
                .map(RequestChecks.Check::resource).toList());
        assertEquals(List.of(jobs + "7"), checks("amplify:StartJob",
                "{\"appId\":\"d1\",\"branchName\":\"main\",\"jobType\":\"RETRY\",\"jobId\":\"7\"}").stream()
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * A web ACL is put on a resource with an action of the resource's own service, and on an Amplify app with the
     * permission policy of the web ACL too, as the guides of AWS WAF and Amplify say.
     */
    @Test
    void aWebAclNeedsTheActionsOfTheServiceItsResourceIsOf() throws Exception {
        String acl = "arn:aws:wafv2:us-east-1:000000000000:global/webacl/a/1";
        String app = "arn:aws:amplify:us-east-1:000000000000:apps/d1";
        assertEquals(Map.of("amplify:AssociateWebACL", app, "wafv2:GetPermissionPolicy", acl,
                "wafv2:PutPermissionPolicy", acl), companionsOfAWebAcl(acl, app));
        String gen3 = "arn:aws:amplifygen3:us-east-1:000000000000:app/shop";
        assertEquals(Map.of("amplifygen3:AssociateWebACL", gen3, "wafv2:GetPermissionPolicy", acl,
                "wafv2:PutPermissionPolicy", acl), companionsOfAWebAcl(acl, gen3));
        String pool = "arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_a";
        assertEquals(Map.of("cognito-idp:AssociateWebACL", pool), companionsOfAWebAcl(acl, pool));

        String balancer = "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/b/1";
        assertEquals(Map.of("elasticloadbalancing:CreateWebACLAssociation", balancer,
                "elasticloadbalancing:SetWebAcl", balancer), companionsOfAWebAcl(acl, balancer));
        assertTrue(webAclChecks(acl, balancer).stream().filter(check -> !check.action().startsWith("wafv2:"))
                .allMatch(RequestChecks.Check::anyAction));
        assertTrue(webAclChecks(acl, app).stream().noneMatch(RequestChecks.Check::anyAction));
    }

    private static Map<String, String> companionsOfAWebAcl(String acl, String resource) throws Exception {
        return webAclChecks(acl, resource).stream().filter(check -> !check.action().equals("wafv2:AssociateWebACL"))
                .collect(Collectors.toMap(RequestChecks.Check::action, RequestChecks.Check::resource));
    }

    private static List<RequestChecks.Check> webAclChecks(String acl, String resource) throws Exception {
        return checks("wafv2:AssociateWebACL",
                "{\"WebACLArn\":\"" + acl + "\",\"ResourceArn\":\"" + resource + "\"}");
    }

    /** One the table checks on what a member names is checked on the ARN the body gives there: a Rerank's model. */
    @Test
    void anActionCheckedOnWhatAMemberNamesIsCheckedOnTheArnTheBodyGives() throws Exception {
        String model = "arn:aws:bedrock:us-east-1::foundation-model/amazon.rerank-v1:0";
        List<RequestChecks.Check> checks = checks("bedrock:Rerank", "{\"rerankingConfiguration\":{"
                + "\"bedrockRerankingConfiguration\":{\"modelConfiguration\":{\"modelArn\":\"" + model + "\"}}},"
                + "\"queries\":[],\"sources\":[]}");
        assertEquals(List.of(model), checks.stream().filter(check -> check.action().equals("bedrock:InvokeModel"))
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * One the table checks on {@code *} is so checked, with the keys it gives it: a CodeArtifact GetAuthorizationToken
     * needs {@code sts:GetServiceBearerToken} with {@code sts:AWSServiceName}. A member a body cannot carry, the
     * {@code ?duration} query parameter, gives no key.
     */
    @Test
    void anActionCheckedOnAnyResourceIsCheckedWithTheKeysTheTableGivesIt() throws Exception {
        assertEquals(List.of(new RequestChecks.Check("sts:GetServiceBearerToken", "*",
                        Map.of("sts:AWSServiceName", List.of("codeartifact.amazonaws.com")))),
                checks("codeartifact:GetAuthorizationToken", "{\"domain\":\"d\"}").stream()
                        .filter(check -> check.action().equals("sts:GetServiceBearerToken")).toList());
    }

    /**
     * One the table gives for some of the resources an operation acts on is checked where it is checked on one of them:
     * a Data Exports CreateExport or UpdateExport of a Cost and Usage table needs {@code cur:PutReportDefinition}, one
     * of another table does not.
     */
    @ParameterizedTest
    @CsvSource({"CreateExport, COST_AND_USAGE_REPORT, true", "CreateExport, COST_AND_USAGE_DASHBOARD, true",
            "CreateExport, FOCUS_1_2_AWS, false", "UpdateExport, COST_AND_USAGE_REPORT, true",
            "UpdateExport, COST_AND_USAGE_DASHBOARD, true", "UpdateExport, FOCUS_1_2_AWS, false"})
    void anActionNeededForSomeResourcesIsCheckedWhereTheOperationActsOnOne(String operation, String table,
                                                                           boolean needed) {
        String query = "SELECT * FROM " + table;
        JsonNode body = MAPPER.createObjectNode().set("Export", MAPPER.createObjectNode().set("DataQuery",
                MAPPER.createObjectNode().put("QueryStatement", query)));
        StoredResourceArns tables = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "bcm-data-exports";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public List<String> through(String member, String value, String region) {
                return query.equals(value) ? List.of("arn:aws:bcm-data-exports:us-east-1:123456789012:table/" + table)
                        : List.of();
            }
        };
        assertEquals(needed ? List.of(new RequestChecks.Check("cur:PutReportDefinition", "*", Map.of())) : List.of(),
                RequestChecks.of("bcm-data-exports:" + operation, body, "aws", "us-east-1", "123456789012", tables,
                        new PassedRoleLookups(null, List.of())).stream()
                        .filter(check -> check.action().startsWith("cur:")).toList());
    }

    /**
     * A member a direct request sends in a header calls for its action only at one of the companion's values, as the
     * filter reads the header: a CreateBucket needs {@code s3:PutBucketAcl} for a public canned ACL and none for
     * {@code private}, and the Object Lock actions only for {@code ObjectLockEnabledForBucket} true.
     */
    @Test
    void aMemberADirectRequestSendsInAHeaderCallsForItsActionOnlyAtTheCompanionsValues() throws Exception {
        assertEquals(List.of("s3:CreateBucket"), actions(checks("s3:CreateBucket",
                "{\"Bucket\":\"b\",\"ACL\":\"private\",\"ObjectLockEnabledForBucket\":false}")));
        assertEquals(List.of("s3:CreateBucket", "s3:PutBucketAcl", "s3:PutBucketObjectLockConfiguration",
                "s3:PutBucketVersioning"), actions(checks("s3:CreateBucket",
                "{\"Bucket\":\"b\",\"ACL\":\"public-read\",\"ObjectLockEnabledForBucket\":true}")));
    }

    /** One whose companion names no values calls for its action at any value, as a direct request's header does. */
    @Test
    void aHeaderMemberWhoseCompanionNamesNoValuesCallsForItsActionAtAnyValue() throws Exception {
        assertEquals(List.of("s3:PutObject", "s3:PutObjectAcl"), actions(checks("s3:PutObject",
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"ACL\":\"public-read\"}")));
        assertEquals(List.of("s3:PutObject"), actions(checks("s3:PutObject", "{\"Bucket\":\"b\",\"Key\":\"k\"}")));
    }

    /**
     * An explicit {@code private} ACL beside no grant sets no ACL, as the filter reads a direct request's
     * {@code x-amz-acl: private} ({@code S3ObjectActions.isDefaultAcl}): it calls for no
     * {@code s3:PutObjectAcl}, and calls for it once a grant is given beside it.
     */
    @Test
    void anExplicitPrivateAclBesideNoGrantCallsForNoAclAction() throws Exception {
        assertEquals(List.of("s3:PutObject"), actions(checks("s3:PutObject",
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"ACL\":\"private\"}")));
        assertEquals(List.of("s3:PutObject", "s3:PutObjectAcl"), actions(checks("s3:PutObject",
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"ACL\":\"private\",\"GrantRead\":\"id=reader\"}")));
    }

    /** The ACL an object has whatever a request names calls for no {@code s3:PutObjectAcl}, unless beside a grant. */
    @Test
    void theAclAnObjectAlwaysHasCallsForNoAclAction() throws Exception {
        StoredResourceArns s3 = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "s3";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<String> fixedAcl(String arn) {
                return "arn:aws:s3:::b/k".equals(arn) ? Optional.of("bucket-owner-full-control") : Optional.empty();
            }
        };
        Map<String, List<String>> needed = Map.of(
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"ACL\":\"bucket-owner-full-control\"}", List.of("s3:PutObject"),
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"ACL\":\"public-read\"}",
                List.of("s3:PutObject", "s3:PutObjectAcl"),
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"ACL\":\"bucket-owner-full-control\",\"GrantRead\":\"id=reader\"}",
                List.of("s3:PutObject", "s3:PutObjectAcl"),
                "{\"Bucket\":\"b\",\"Key\":\"other\",\"ACL\":\"bucket-owner-full-control\"}",
                List.of("s3:PutObject", "s3:PutObjectAcl"));
        for (Map.Entry<String, List<String>> each : needed.entrySet()) {
            assertEquals(each.getValue(), actions(RequestChecks.of("s3:PutObject", MAPPER.readTree(each.getKey()),
                    "aws", "us-east-1", "000000000000", s3, new PassedRoleLookups(null, List.of()))), each.getKey());
        }
    }

    /**
     * A PutObject carrying {@code IfMatch} needs {@code s3:GetObject} on the object beside its own action, as the filter
     * asks it of the same request's {@code If-Match} header ({@code IamAuthorizedActions#headerPreconditionActions});
     * an {@code IfNoneMatch} needs nothing more. The read has no tags of its own and the request's keys: S3 authorizes it
     * without the object's tags.
     */
    @Test
    void aPreconditionMemberCallsForTheReadItsHeaderWould() throws Exception {
        List<RequestChecks.Check> checks = checks("s3:PutObject",
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"IfMatch\":\"\\\"abc\\\"\",\"Tagging\":\"team=data\"}");

        assertEquals(List.of("s3:PutObject", "s3:PutObjectTagging", "s3:GetObject"), actions(checks));
        RequestChecks.Check read = checks.stream().filter(check -> check.action().equals("s3:GetObject"))
                .findFirst().orElseThrow();
        assertEquals(new RequestChecks.Check("s3:GetObject", "arn:aws:s3:::b/k", Map.of()), read);
        assertEquals(Optional.of("s3:PutObject"), RequestChecks.requestKeysOf("s3:PutObject", read));
        assertEquals(List.of("s3:PutObject"), actions(checks("s3:PutObject",
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"IfNoneMatch\":\"*\"}")));
        assertEquals(List.of("s3:PutObject"), actions(checks("s3:PutObject", "{\"Bucket\":\"b\",\"Key\":\"k\"}")));
    }

    /**
     * A grant member sets the ACL a direct request's {@code x-amz-grant-*} header would, so it calls for the action of
     * the operation's canned ACL, as the filter's {@code S3ObjectActions.settingActionsNamingNoMember} does: with a
     * {@code private} canned ACL beside it, or alone.
     */
    @Test
    void aGrantMemberCallsForTheCannedAclsActionAsItsHeaderWould() throws Exception {
        assertEquals(List.of("s3:CreateBucket", "s3:PutBucketAcl"), actions(checks("s3:CreateBucket",
                "{\"Bucket\":\"b\",\"ACL\":\"private\",\"GrantFullControl\":\"id=owner\"}")));
        assertEquals(List.of("s3:CreateBucket", "s3:PutBucketAcl"), actions(checks("s3:CreateBucket",
                "{\"Bucket\":\"b\",\"GrantRead\":\"id=reader\"}")));
        assertEquals(List.of("s3:PutObject", "s3:PutObjectAcl"), actions(checks("s3:PutObject",
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"GrantWriteACP\":\"id=writer\"}")));
    }

    /**
     * An Object Lock member sets the retention or legal hold its direct request's header would, so a PutObject naming
     * one calls for {@code s3:PutObjectRetention} or {@code s3:PutObjectLegalHold}.
     */
    @Test
    void anObjectLockMemberCallsForItsActionAsItsHeaderWould() throws Exception {
        assertEquals(List.of("s3:PutObject", "s3:PutObjectRetention"), actions(checks("s3:PutObject",
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"ObjectLockMode\":\"GOVERNANCE\","
                        + "\"ObjectLockRetainUntilDate\":\"2030-01-01T00:00:00Z\"}")));
        assertEquals(List.of("s3:PutObject", "s3:PutObjectLegalHold"), actions(checks("s3:PutObject",
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"ObjectLockLegalHoldStatus\":\"ON\"}")));
        assertEquals(List.of("s3:PutObject"), actions(checks("s3:PutObject", "{\"Bucket\":\"b\",\"Key\":\"k\"}")));
    }

    /** An Object Lock event hold, which the generated table gives s3:PutObjectRetention, is read from its member too. */
    @Test
    void anObjectLockEventHoldMemberCallsForRetentionAsItsHeaderWould() throws Exception {
        assertEquals(List.of("s3:PutObject", "s3:PutObjectRetention"), actions(checks("s3:PutObject",
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"ObjectLockEventHold\":\"ON\","
                        + "\"ObjectLockEventHoldDurationDays\":30}")));
    }

    /**
     * An object's {@code Tagging} member is the tag set a direct request sends in {@code x-amz-tagging}: it needs
     * {@code s3:PutObjectTagging} on the object, and the tags are offered as {@code s3:RequestObjectTag} keys to that
     * check. A CopyObject's applies only under a {@code TaggingDirective} of {@code REPLACE}, as its header does.
     */
    @Test
    void anObjectsTaggingMemberIsTheTagSetItsHeaderWouldCarry() throws Exception {
        List<RequestChecks.Check> put = checks("s3:PutObject",
                "{\"Bucket\":\"b\",\"Key\":\"k\",\"Tagging\":\"team=data&env=dev\"}");

        assertEquals(List.of("s3:PutObject", "s3:PutObjectTagging"), actions(put));
        RequestChecks.Check tagging = put.stream().filter(check -> check.action().equals("s3:PutObjectTagging"))
                .findFirst().orElseThrow();
        assertEquals("arn:aws:s3:::b/k", tagging.resource());
        assertEquals(List.of("data"), tagging.context().get("s3:RequestObjectTag/team"));
        assertEquals(List.of("dev"), tagging.context().get("s3:RequestObjectTag/env"));
        assertEquals(List.of("s3:PutObject", "s3:PutObjectTagging"), actions(checks(
                "s3:CreateMultipartUpload", "{\"Bucket\":\"b\",\"Key\":\"k\",\"Tagging\":\"team=data\"}")));

        String copy = "{\"Bucket\":\"b\",\"Key\":\"k\",\"CopySource\":\"src/o\",\"Tagging\":\"team=data\"";
        assertEquals(List.of(), taggingChecks(checks("s3:CopyObject", copy + "}")));
        assertEquals(List.of(), taggingChecks(checks("s3:CopyObject", copy + ",\"TaggingDirective\":\"COPY\"}")));
        assertEquals(List.of("s3:PutObjectTagging"),
                taggingChecks(checks("s3:CopyObject", copy + ",\"TaggingDirective\":\"REPLACE\"}")));
    }

    private static List<String> taggingChecks(List<RequestChecks.Check> checks) {
        return actions(checks).stream().filter("s3:PutObjectTagging"::equals).toList();
    }

    private static List<String> actions(List<RequestChecks.Check> checks) {
        return checks.stream().map(RequestChecks.Check::action).distinct().toList();
    }

    /**
     * One the table checks in the Region a value names is checked on the operation's resource there, with the keys it
     * gives it: an SES CreateEmailIdentity replicating a parent identity's signing key from us-west-2 needs
     * {@code ses:ReplicateEmailIdentityDkimSigningKey} on the identity in us-west-2, with {@code ses:ReplicaRegion} the
     * Region the call is made in. One naming no Region needs nothing more.
     */
    @Test
    void anActionCheckedInTheRegionAValueNamesIsCheckedOnTheResourceThere() throws Exception {
        assertEquals(List.of(new RequestChecks.Check("ses:ReplicateEmailIdentityDkimSigningKey",
                        "arn:aws:ses:us-west-2:000000000000:identity/example.com",
                        Map.of("ses:ReplicaRegion", List.of("us-east-1")))),
                checks("ses:CreateEmailIdentity", "{\"EmailIdentity\":\"example.com\",\"DkimSigningAttributes\":"
                        + "{\"DomainSigningAttributesOrigin\":\"AWS_SES_US_WEST_2\"}}").stream()
                        .filter(check -> check.action().equals("ses:ReplicateEmailIdentityDkimSigningKey")).toList());
        assertEquals(List.of("ses:CreateEmailIdentity"), checks("ses:CreateEmailIdentity",
                "{\"EmailIdentity\":\"example.com\",\"DkimSigningAttributes\":{\"DomainSigningAttributesOrigin\":"
                        + "\"EXTERNAL\"}}").stream().map(RequestChecks.Check::action).distinct().toList());
    }

    /**
     * One a flag of the body calls for is checked where the body sets it, letter case aside as a handler reads it: a
     * FilterLogEvents setting {@code unmask} needs {@code logs:Unmask} on its log group. One leaving it unset or false
     * needs nothing more.
     */
    @Test
    void anActionAFlagCallsForIsCheckedWhereTheBodySetsIt() throws Exception {
        String group = "arn:aws:logs:us-east-1:000000000000:log-group:g";
        for (String unmask : List.of("true", "\"TRUE\"")) {
            assertEquals(List.of(new RequestChecks.Check("logs:Unmask", group, Map.of())),
                    checks("logs:FilterLogEvents", "{\"logGroupName\":\"g\",\"unmask\":" + unmask + "}").stream()
                            .filter(check -> check.action().equals("logs:Unmask")).toList(), unmask);
        }
        for (String body : List.of("{\"logGroupName\":\"g\",\"unmask\":false}", "{\"logGroupName\":\"g\"}")) {
            assertEquals(List.of("logs:FilterLogEvents"), checks("logs:FilterLogEvents", body).stream()
                    .map(RequestChecks.Check::action).distinct().toList(), body);
        }
    }

    /** A member only a label of a URI sets is none a body sets: a Converse's {@code /modelId} names no prompt here. */
    @Test
    void aMemberOnlyAUriSetsCallsForNothingInABody() throws Exception {
        assertEquals(List.of(), checks("bedrock:Converse", "{\"modelId\":\"arn:aws:bedrock:us-east-1:000000000000:"
                + "prompt/P1\",\"messages\":[]}").stream()
                .filter(check -> check.action().equals("bedrock:RenderPrompt")).toList());
    }

    /**
     * A Converse applying a guardrail needs {@code bedrock:ApplyGuardrail} on it, named by its ID or its ARN, as the
     * filter checks the same request; one applying none needs nothing of it.
     */
    @Test
    void aGuardrailAConverseAppliesIsCheckedForApplyingIt() throws Exception {
        String guardrail = "arn:aws:bedrock:us-east-1:000000000000:guardrail/gr1";
        for (String named : List.of("gr1", guardrail)) {
            assertEquals(List.of(guardrail), checks("bedrock:Converse", "{\"modelId\":\"m\",\"messages\":[],"
                    + "\"guardrailConfig\":{\"guardrailIdentifier\":\"" + named + "\",\"guardrailVersion\":\"1\"}}")
                    .stream().filter(check -> check.action().equals("bedrock:ApplyGuardrail"))
                    .map(RequestChecks.Check::resource).toList());
        }
        assertEquals(List.of(), checks("bedrock:Converse", "{\"modelId\":\"m\",\"messages\":[]}").stream()
                .filter(check -> check.action().equals("bedrock:ApplyGuardrail")).toList());
    }

    /**
     * A Glue request naming connections needs {@code glue:PassConnection} on each, whose name it gives rather than its
     * ARN; one naming none needs nothing of it.
     */
    @Test
    void theConnectionsAGlueRequestNamesAreCheckedForPassingThem() throws Exception {
        assertEquals(List.of("connection/store"), passed("glue:CreateDatabase",
                "{\"DatabaseInput\":{\"Name\":\"d\",\"FederatedDatabase\":{\"ConnectionName\":\"store\"}}}"));
        assertEquals(List.of("connection/aws:s3tables"), passed("glue:CreateCatalog", "{\"Name\":\"s3tablescatalog\","
                + "\"CatalogInput\":{\"FederatedCatalog\":{\"ConnectionName\":\"aws:s3tables\"}}}"));
        String table = "{\"DatabaseName\":\"d\",\"TableInput\":{\"Name\":\"t\",\"FederatedTable\":"
                + "{\"ConnectionName\":\"store\"},\"ViewDefinition\":{\"Representations\":["
                + "{\"ValidationConnection\":\"first\"},{\"Dialect\":\"SPARK\"},{\"ValidationConnection\":\"second\"}]}}}";
        for (String operation : List.of("glue:CreateTable", "glue:UpdateTable")) {
            assertEquals(List.of("connection/store", "connection/first", "connection/second"),
                    passed(operation, table), operation);
        }
        for (String operation : List.of("glue:CreateTableOptimizer", "glue:UpdateTableOptimizer")) {
            String optimizer = "{\"CatalogId\":\"000000000000\",\"DatabaseName\":\"d\",\"TableName\":\"t\","
                    + "\"Type\":\"compaction\",\"TableOptimizerConfiguration\":{\"enabled\":true%s}}";
            assertEquals(List.of("connection/vpc"), passed(operation, optimizer.formatted(
                    ",\"vpcConfiguration\":{\"glueConnectionName\":\"vpc\"}")), operation);
            assertEquals(List.of(), passed(operation, optimizer.formatted("")), operation);
        }
        assertEquals(List.of(), passed("glue:CreateDatabase", "{\"DatabaseInput\":{\"Name\":\"d\"}}"));
    }

    /** The resource part of each Glue connection the request is checked for passing. */
    private static List<String> passed(String operation, String body) throws Exception {
        String own = "arn:aws:glue:us-east-1:000000000000:";
        return checks(operation, body).stream().filter(check -> check.action().equals("glue:PassConnection"))
                .map(RequestChecks.Check::resource)
                .map(resource -> resource.startsWith(own) ? resource.substring(own.length()) : resource).toList();
    }

    /**
     * A Query request's form is read as the filter reads the same request made directly: a CreateTopic's numbered
     * tags need {@code sns:TagResource} with them as {@code aws:RequestTag}, and the role an entry of its
     * {@code Attributes} map names needs {@code iam:PassRole}. Nothing says here whether the topic is there, so its
     * tags are checked as not the topic's and as the topic's.
     */
    @Test
    void aQueryFormIsReadAsTheSameRequestMadeDirectly() {
        String role = "arn:aws:iam::000000000000:role/feedback";
        List<RequestChecks.Check> checks = RequestChecks.of("sns:CreateTopic", new SentRequest(null, Map.of(
                "Action", "CreateTopic", "Name", "t", "Tags.member.1.Key", "team", "Tags.member.1.Value", "data",
                "Attributes.entry.1.key", "HTTPSuccessFeedbackRoleArn", "Attributes.entry.1.value", role)),
                "aws", "us-east-1", "000000000000", null, new PassedRoleLookups(null, List.of()));

        List<Map<String, List<String>>> tagged = checks.stream()
                .filter(check -> check.action().equals("sns:TagResource")).map(RequestChecks.Check::context).toList();
        assertEquals(List.of(List.of("data"), List.of("data")),
                tagged.stream().map(context -> context.get("aws:RequestTag/team")).toList());
        assertEquals(List.of(List.of(), List.of("data")),
                tagged.stream().map(context -> context.getOrDefault("aws:ResourceTag/team", List.of())).toList());
        assertEquals(List.of(role), checks.stream().filter(check -> check.action().equals("iam:PassRole"))
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * A request a service sends is checked on what the service it is sent to acts on: a PutEvents on an event bus of
     * the other EventBridge generation is not checked on the classic default bus too.
     */
    @Test
    void aSentRequestIsCheckedAsTheServiceItIsSentToReadsIt() throws Exception {
        String bus = "arn:aws:events:us-east-1:000000000000:event-busv2/orders/a1b2c3d4e5f6g7h8i9j0k1l2m";
        SentRequest request = SentRequest.json(MAPPER.readTree(
                "{\"EventBusArn\":\"" + bus + "\",\"Entries\":[{\"Source\":\"my.app\"}]}"));

        assertEquals(Set.of(bus), putEventsResources(request.sentTo("eventsv2")));
        assertEquals(Set.of("arn:aws:events:us-east-1:000000000000:event-bus/default"),
                putEventsResources(request.sentTo("events")));
    }

    private static Set<String> putEventsResources(SentRequest request) {
        return RequestChecks.of("events:PutEvents", request, "aws", "us-east-1", "000000000000",
                        RequestResourcesTest.EVENTS, new PassedRoleLookups(null, List.of())).stream()
                .map(RequestChecks.Check::resource).collect(Collectors.toSet());
    }

    /**
     * What an object's creation sets is checked with the keys the request gives the creation's own action, as the
     * filter checks it: {@code s3:PutObjectRetention} and {@code s3:PutObjectLegalHold}, which the user guide marks
     * conditionally required for a PutObject, with the {@code s3:object-lock-mode} the PutObject carries. The tagging
     * action its tags need, conditionally required too, has the tags alone.
     */
    @Test
    void whatAnObjectsCreationSetsIsCheckedWithTheCreationsKeys() throws Exception {
        List<RequestChecks.Check> checks = checks("s3:PutObject", "{\"Bucket\":\"b\",\"Key\":\"k\","
                + "\"ObjectLockMode\":\"GOVERNANCE\",\"ObjectLockRetainUntilDate\":\"2030-01-01T00:00:00Z\","
                + "\"ObjectLockLegalHoldStatus\":\"ON\"}");
        Map<String, Optional<String>> keysOf = new TreeMap<>();
        checks.forEach(check -> keysOf.put(check.action(), RequestChecks.requestKeysOf("s3:PutObject", check)));

        assertEquals(Map.of("s3:PutObject", Optional.of("s3:PutObject"),
                "s3:PutObjectLegalHold", Optional.of("s3:PutObject"),
                "s3:PutObjectRetention", Optional.of("s3:PutObject")), keysOf);
        assertEquals(Optional.empty(), RequestChecks.requestKeysOf("s3:PutObject",
                new RequestChecks.Check("s3:PutObjectTagging", "arn:aws:s3:::b/k", Map.of())));
    }

    /**
     * A Resource Groups Tagging API write needs, beside its own action on {@code *}, the tagging permission of the
     * service owning each resource it names, as its handler checks it ("you must also have the tagging permission
     * defined by the service that created the resource"): any one of the type's candidates, each with the request-tag
     * keys it takes, and every action the type also needs.
     */
    @Test
    void aTaggingApiWriteIsCheckedOnEachResourceForItsOwningServicesTaggingAction() throws Exception {
        String queue = "arn:aws:sqs:us-east-1:000000000000:q1";
        String bucket = "arn:aws:s3:::b1";
        Map<String, List<String>> tagged = Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team"));
        assertEquals(List.of(new RequestChecks.Check("tag:TagResources", "*", Map.of()),
                        new RequestChecks.Check("sqs:TagQueue", queue, tagged, null, "tag " + queue, null),
                        new RequestChecks.Check("s3:PutBucketTagging", bucket, Map.of(), null, "tag " + bucket, null),
                        new RequestChecks.Check("s3:TagResource", bucket, tagged, null, "tag " + bucket, null),
                        new RequestChecks.Check("s3:GetBucketTagging", bucket, Map.of())),
                checks("tag:TagResources", "{\"ResourceARNList\":[\"" + queue + "\",\"" + bucket + "\"],"
                        + "\"Tags\":{\"team\":\"a\"}}"));
    }

    /** An untag gives the owning service's action the keys it removes as {@code aws:TagKeys}, and nothing else. */
    @Test
    void aTaggingApiUntagGivesTheOwningServicesActionTheKeysItRemoves() throws Exception {
        String queue = "arn:aws:sqs:us-east-1:000000000000:q1";
        assertEquals(List.of(new RequestChecks.Check("tag:UntagResources", "*", Map.of()),
                        new RequestChecks.Check("sqs:UntagQueue", queue, Map.of("aws:TagKeys", List.of("team")),
                                null, "untag " + queue, null)),
                checks("tag:UntagResources", "{\"ResourceARNList\":[\"" + queue + "\"],\"TagKeys\":[\"team\"]}"));
    }

    /**
     * An API Gateway resource is tagged by method on its tags resource and also needs {@code apigateway:PATCH} on the
     * resource itself, so the role path checks the PATCH where the resource's own tags decide it.
     */
    @Test
    void aTaggingApiWriteOnAnApiGatewayResourceAlsoChecksPatchOnTheResource() throws Exception {
        String api = "arn:aws:apigateway:us-east-1::/apis/d4e5f6";
        String tags = "arn:aws:apigateway:us-east-1::/tags/"
                + "arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Fapis%2Fd4e5f6";
        Map<String, List<String>> tagged = Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team"));
        assertEquals(List.of(new RequestChecks.Check("tag:TagResources", "*", Map.of()),
                        new RequestChecks.Check("apigateway:POST", tags, tagged, null, "tag " + api, null),
                        new RequestChecks.Check("apigateway:PATCH", api, tagged)),
                checks("tag:TagResources", "{\"ResourceARNList\":[\"" + api + "\"],\"Tags\":{\"team\":\"a\"}}"));
    }

    /**
     * A resource whose tagging permission the tables do not give, or that the tagging API does not tag, is a check
     * the tables cannot resolve, so the call is refused rather than allowed on the write's own action alone.
     */
    @Test
    void aTaggingApiWriteOnAResourceTheTablesCannotMapIsUnresolved() throws Exception {
        String unmapped = "arn:aws:nosuchservice:us-east-1:000000000000:thing/t1";
        String object = "arn:aws:s3:::b1/key.txt";
        List<String> reasons = checks("tag:TagResources", "{\"ResourceARNList\":[\"" + unmapped + "\",\"" + object
                + "\"],\"Tags\":{\"k\":\"v\"}}").stream().map(RequestChecks.Check::unresolved)
                .filter(reason -> reason != null).toList();
        assertEquals(List.of("the generated IAM tables give no tagging action for " + unmapped,
                "the Resource Groups Tagging API does not tag the resource type of " + object), reasons);
    }

    /**
     * What a tagging API page says a type also needs on one side is checked beside the type's own action there: the
     * read of a Glue connection to untag it, which no page says a tag needs; and the FailureInfo page's example of an
     * alarm is CloudWatch's own action, with the tags of the request.
     */
    @Test
    void aTaggingApiWriteIsCheckedForWhatAPageSaysTheTypeNeedsOnThatSide() throws Exception {
        String connection = "arn:aws:glue:us-east-1:000000000000:connection/c1";
        String alarm = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:a1";
        String arns = "\"ResourceARNList\":[\"" + connection + "\",\"" + alarm + "\"]";
        Map<String, List<String>> tagged = Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team"));
        Map<String, List<String>> untagged = Map.of("aws:TagKeys", List.of("team"));
        assertEquals(List.of(new RequestChecks.Check("tag:TagResources", "*", Map.of()),
                        new RequestChecks.Check("glue:TagResource", connection, tagged, null, "tag " + connection,
                                null),
                        new RequestChecks.Check("cloudwatch:TagResource", alarm, tagged, null, "tag " + alarm, null)),
                checks("tag:TagResources", "{" + arns + ",\"Tags\":{\"team\":\"a\"}}"));
        assertEquals(List.of(new RequestChecks.Check("tag:UntagResources", "*", Map.of()),
                        new RequestChecks.Check("glue:UntagResource", connection, untagged, null,
                                "untag " + connection, null),
                        new RequestChecks.Check("glue:GetConnection", connection, Map.of()),
                        new RequestChecks.Check("cloudwatch:UntagResource", alarm, untagged, null, "untag " + alarm,
                                null)),
                checks("tag:UntagResources", "{" + arns + ",\"TagKeys\":[\"team\"]}"));
    }

    /**
     * The role path reads a write's members as its handler does ({@link TaggingApiMembers}): a list given as an object,
     * or tags given as an array, is a member the handler answers as missing, so it names nothing to check either. Tags
     * given as an array give no key: each resource is still checked for its tagging action, with no
     * {@code aws:RequestTag} key and an empty {@code aws:TagKeys}.
     */
    @Test
    void aTaggingApiWritesMembersOfAnotherShapeNameNothingAsTheHandlerReadsThem() throws Exception {
        String queue = "arn:aws:sqs:us-east-1:000000000000:q1";
        Map<String, List<String>> none = Map.of("aws:TagKeys", List.of());
        assertEquals(List.of(new RequestChecks.Check("tag:TagResources", "*", Map.of())),
                checks("tag:TagResources", "{\"ResourceARNList\":{\"a\":\"" + queue + "\"},"
                        + "\"Tags\":{\"team\":\"a\"}}"));
        assertEquals(List.of(new RequestChecks.Check("tag:UntagResources", "*", Map.of()),
                        new RequestChecks.Check("sqs:UntagQueue", queue, none, null, "untag " + queue, null)),
                checks("tag:UntagResources", "{\"ResourceARNList\":[\"" + queue + "\"],"
                        + "\"TagKeys\":{\"k\":\"team\"}}"));
        assertEquals(List.of(new RequestChecks.Check("tag:TagResources", "*", Map.of()),
                        new RequestChecks.Check("sqs:TagQueue", queue, none, null, "tag " + queue, null)),
                checks("tag:TagResources", "{\"ResourceARNList\":[\"" + queue + "\"],\"Tags\":[\"team\"]}"));
        assertNull(TaggingApiMembers.tagsOrNull(MAPPER.readTree("[\"team\"]")));
        assertEquals(Map.of("team", "a"), TaggingApiMembers.tagsOrNull(MAPPER.readTree("{\"team\":\"a\"}")));
        assertNull(TaggingApiMembers.stringsOrNull(MAPPER.readTree("{\"k\":\"v\"}")));
    }

    /**
     * The tagging API writes the role path checks are exactly the operations whose generated per-entry rows name a
     * side of the tagging API action table, each read from the members its row names, taken here from the vendored file
     * itself. A regeneration that dropped TagResources' or UntagResources' row would leave its role-path calls with no
     * per-resource check, so the two are pinned as well.
     */
    @Test
    void theTaggingApiWritesAreTheGeneratedByResourceTypeRows() throws Exception {
        Map<String, List<IamAuthorizedActions.TaggingWrite>> generated = new TreeMap<>();
        try (InputStream in = RequestChecksTest.class.getClassLoader()
                .getResourceAsStream("aws/iam-authorized-actions.json")) {
            MAPPER.readTree(in).path("perEntry").properties().forEach(namespace -> namespace.getValue().properties()
                    .forEach(operation -> {
                        List<IamAuthorizedActions.TaggingWrite> writes = new ArrayList<>();
                        operation.getValue().forEach(row -> {
                            if (row.has("byResourceType")) {
                                writes.add(new IamAuthorizedActions.TaggingWrite(
                                        TaggingApiActions.Side.of(row.path("byResourceType").asString()),
                                        row.path("resources").asString(null), row.path("tags").asString(null),
                                        row.path("tagKeys").asString(null)));
                            }
                        });
                        if (!writes.isEmpty()) {
                            generated.put(namespace.getKey() + ":" + operation.getKey(), List.copyOf(writes));
                        }
                    }));
        }
        assertEquals(generated, new TreeMap<>(RequestChecks.TAGGING_API_WRITES));
        assertEquals(Set.of("tag:TagResources", "tag:UntagResources"), RequestChecks.TAGGING_API_WRITES.keySet());
    }

    /** An operation the request-resource table does not read needs nothing here. */
    @Test
    void anOperationTheTableDoesNotReadNeedsNothing() throws Exception {
        JsonNode body = MAPPER.readTree("{}");
        assertEquals(List.of(), RequestChecks.of("nothing:DoesIt", body, "aws", "us-east-1", "000000000000", null,
        new PassedRoleLookups(null, List.of())));
    }

    @Test
    void theRolesARequestPassesAreReadWithoutItsOwnAction() {
        String role = "arn:aws:iam::000000000000:role/app";
        ObjectNode body = JsonNodeFactory.instance.objectNode().put("FunctionName", "f").put("Role", role);

        assertEquals(List.of(new RequestChecks.Check("iam:PassRole", role,
                        Map.of("iam:PassedToService", List.of("lambda.amazonaws.com")))),
                RequestChecks.ofPassedRoles("lambda:CreateFunction", SentRequest.json(body), "aws", "us-east-1",
                        "000000000000", new PassedRoleLookups(null, List.of())));
    }

    // Catches: a service or a stack acting for its caller handing out a network connector unasked.
    @Test
    void theNetworkConnectorsARequestPassesAreCheckedWithItsRoles() throws Exception {
        String role = "arn:aws:iam::000000000000:role/build";
        String connector = "arn:aws:lambda:us-east-1:000000000000:network-connector:nc-0123456789abcdef0:1";
        String managed = "arn:aws:lambda:us-east-1:aws:network-connector:aws-network-connector:";
        RequestChecks.Check passedRole = new RequestChecks.Check("iam:PassRole", role,
                Map.of("iam:PassedToService", List.of("lambda.amazonaws.com")));

        assertEquals(List.of(passedRole, passesConnector(managed + "INTERNET_EGRESS")), passedBy(
                "lambda:CreateMicrovmImage", "{\"buildRoleArn\":\"" + role + "\",\"egressNetworkConnectors\":[]}"));
        assertEquals(List.of(passedRole, passesConnector(connector)), passedBy("lambda:CreateMicrovmImage",
                "{\"buildRoleArn\":\"" + role + "\",\"egressNetworkConnectors\":[\"" + connector + "\"]}"));
        assertEquals(List.of(passesConnector(connector), passesConnector(managed + "HTTP_INGRESS")),
                checks("lambda:RunMicrovm", "{\"imageIdentifier\":\"arn:aws:lambda:us-east-1:000000000000:"
                        + "microvm-image:web\",\"egressNetworkConnectors\":[\"" + connector + "\"]}").stream()
                        .filter(check -> check.action().equals("lambda:PassNetworkConnector")).toList());
    }

    private static RequestChecks.Check passesConnector(String arn) {
        return new RequestChecks.Check("lambda:PassNetworkConnector", arn, Map.of());
    }

    private static List<RequestChecks.Check> passedBy(String operation, String body) throws Exception {
        return RequestChecks.ofPassedRoles(operation, SentRequest.json(MAPPER.readTree(body)), "aws", "us-east-1",
                "000000000000", new PassedRoleLookups(null, List.of()));
    }

    /** An operation the table does not hold would read as passing no role. */
    @Test
    void theRolesOfAnUnknownOperationAreNotTakenForNone() {
        assertThrows(IllegalArgumentException.class, () -> RequestChecks.ofPassedRoles("lambda:MakeFunction",
                SentRequest.json(null), "aws", "us-east-1", "000000000000", new PassedRoleLookups(null, List.of())));
    }
}

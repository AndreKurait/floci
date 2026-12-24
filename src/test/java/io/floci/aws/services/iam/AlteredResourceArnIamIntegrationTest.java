package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.QueryRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A resource answers to its own ARN alone. One with a part left out or changed names no resource, for the service as
 * for IAM, so a caller denied an action on the resource's ARN does not reach it by such an ARN.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AlteredResourceArnIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** A call naming a resource by an ARN, sent for an access key. */
    private record Call(String operation, BiFunction<String, String, Response> sender) {}

    /** A JSON service: its credential scope, and what precedes an operation in {@code X-Amz-Target}. */
    private record JsonApi(int port, String service, String target) {

        /** A call whose body holds the ARN as {@code %s}. */
        Call call(String operation, String body) {
            return new Call(operation, (accessKeyId, arn) -> send(accessKeyId, operation, body.formatted(arn)));
        }

        Response send(String accessKeyId, String operation, String body) {
            return given().port(port).contentType("application/x-amz-json-1.1")
                    .header("X-Amz-Target", target + operation).header("Authorization", auth(accessKeyId, service))
                    .body(body).post("/");
        }

        Response asRoot(String operation, String body) {
            return send(ACCOUNT, operation, body);
        }

        String read(String operation, String body) {
            return asRoot(operation, body).then().statusCode(200).extract().asString();
        }

        String created(String operation, String body, String path) {
            return asRoot(operation, body).then().statusCode(200).extract().path(path);
        }
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aDmsResourceAnswersToItsOwnArnAlone() {
        JsonApi dms = new JsonApi(endpoint.getPort(), "dms", "AmazonDMSv20160101.");
        String source = dms.created("CreateEndpoint", """
                {"EndpointIdentifier":"altered-%s","EndpointType":"source","EngineName":"mysql","Username":"before",
                 "Tags":[{"Key":"team","Value":"blue"}]}""".formatted(suffix()), "Endpoint.EndpointArn");
        cleanup.register(() -> dms.asRoot("DeleteEndpoint", named("EndpointArn", source)));
        String instance = dms.created("CreateReplicationInstance", """
                {"ReplicationInstanceIdentifier":"altered-%s","ReplicationInstanceClass":"dms.t3.micro",
                 "Tags":[{"Key":"team","Value":"blue"}]}""".formatted(suffix()),
                "ReplicationInstance.ReplicationInstanceArn");
        cleanup.register(() -> dms.asRoot("DeleteReplicationInstance",
                named("ReplicationInstanceArn", instance)));
        List<Call> tagging = List.of(
                dms.call("ListTagsForResource", "{\"ResourceArn\":\"%s\"}"),
                dms.call("ListTagsForResource", "{\"ResourceArnList\":[\"%s\"]}"),
                dms.call("AddTagsToResource",
                        "{\"ResourceArn\":\"%s\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]}"),
                dms.call("RemoveTagsFromResource", "{\"ResourceArn\":\"%s\",\"TagKeys\":[\"team\"]}"));

        assertAnswersToItsArnAlone("dms", source, with(tagging,
                dms.call("ModifyEndpoint", "{\"EndpointArn\":\"%s\",\"Username\":\"after\"}"),
                dms.call("DeleteEndpoint", "{\"EndpointArn\":\"%s\"}")), () -> dms.read("DescribeEndpoints", "{}")
                + dms.read("ListTagsForResource", named("ResourceArn", source)));
        assertAnswersToItsArnAlone("dms", instance, with(tagging,
                dms.call("ModifyReplicationInstance",
                        "{\"ReplicationInstanceArn\":\"%s\",\"AllocatedStorage\":77,\"ApplyImmediately\":true}"),
                dms.call("DeleteReplicationInstance", "{\"ReplicationInstanceArn\":\"%s\"}")),
                () -> dms.read("DescribeReplicationInstances", "{}")
                        + dms.read("ListTagsForResource", named("ResourceArn", instance)));
    }

    @Test
    void aGlueResourceAnswersToItsOwnArnAlone() {
        JsonApi glue = new JsonApi(endpoint.getPort(), "glue", "AWSGlue.");
        String name = "altered-" + suffix();
        String tags = "\"Tags\":{\"team\":\"blue\"}";
        String registry = glue.created("CreateRegistry", """
                {"RegistryName":"%s",%s}""".formatted(name, tags), "RegistryArn");
        cleanup.register(() -> glue.asRoot("DeleteRegistry",
                "{\"RegistryId\":" + named("RegistryArn", registry) + "}"));
        String schema = glue.created("CreateSchema", """
                {"RegistryId":{"RegistryName":"%s"},"SchemaName":"%s","DataFormat":"AVRO","Compatibility":"NONE",
                 "SchemaDefinition":"{\\"type\\":\\"string\\"}",%s}""".formatted(name, name, tags), "SchemaArn");
        glue.asRoot("CreateDatabase", """
                {"DatabaseInput":{"Name":"%s"},%s}""".formatted(name, tags)).then().statusCode(200);
        cleanup.register(() -> glue.asRoot("DeleteDatabase", named("Name", name)));
        String database = "arn:aws:glue:" + REGION + ":" + ACCOUNT + ":database/" + name;
        List<Call> tagging = List.of(
                glue.call("GetTags", "{\"ResourceArn\":\"%s\"}"),
                glue.call("TagResource", "{\"ResourceArn\":\"%s\",\"TagsToAdd\":{\"team\":\"red\"}}"),
                glue.call("UntagResource", "{\"ResourceArn\":\"%s\",\"TagsToRemove\":[\"team\"]}"));

        assertAnswersToItsArnAlone("glue", database, tagging,
                () -> glue.read("GetTags", named("ResourceArn", database)));
        assertAnswersToItsArnAlone("glue", schema, with(tagging,
                glue.call("GetSchema", "{\"SchemaId\":{\"SchemaArn\":\"%s\"}}"),
                glue.call("ListSchemaVersions", "{\"SchemaId\":{\"SchemaArn\":\"%s\"}}"),
                glue.call("UpdateSchema", "{\"SchemaId\":{\"SchemaArn\":\"%s\"},\"Description\":\"after\"}"),
                glue.call("DeleteSchema", "{\"SchemaId\":{\"SchemaArn\":\"%s\"}}")),
                () -> glue.read("GetSchema", "{\"SchemaId\":" + named("SchemaArn", schema) + "}")
                        + glue.read("GetTags", named("ResourceArn", schema)));
        assertAnswersToItsArnAlone("glue", registry, with(tagging,
                glue.call("GetRegistry", "{\"RegistryId\":{\"RegistryArn\":\"%s\"}}"),
                glue.call("ListSchemas", "{\"RegistryId\":{\"RegistryArn\":\"%s\"}}"),
                glue.call("UpdateRegistry", "{\"RegistryId\":{\"RegistryArn\":\"%s\"},\"Description\":\"after\"}"),
                glue.call("DeleteRegistry", "{\"RegistryId\":{\"RegistryArn\":\"%s\"}}")),
                () -> glue.read("GetRegistry", "{\"RegistryId\":" + named("RegistryArn", registry) + "}")
                        + glue.read("GetTags", named("ResourceArn", registry)));
    }

    @Test
    void aKinesisStreamAnswersToItsOwnArnAlone() {
        JsonApi kinesis = new JsonApi(endpoint.getPort(), "kinesis", "Kinesis_20131202.");
        String name = "altered-" + suffix();
        kinesis.created("CreateStream", """
                {"StreamName":"%s","ShardCount":1,"Tags":{"team":"blue"}}""".formatted(name), "StreamName");
        cleanup.register(() -> kinesis.asRoot("DeleteStream", named("StreamName", name)));
        String stream = "arn:aws:kinesis:" + REGION + ":" + ACCOUNT + ":stream/" + name;
        List<Call> calls = List.of(
                kinesis.call("DescribeStream", "{\"StreamARN\":\"%s\"}"),
                kinesis.call("DescribeStreamSummary", "{\"StreamARN\":\"%s\"}"),
                kinesis.call("ListShards", "{\"StreamARN\":\"%s\"}"),
                kinesis.call("ListTagsForStream", "{\"StreamARN\":\"%s\"}"),
                kinesis.call("AddTagsToStream", "{\"StreamARN\":\"%s\",\"Tags\":{\"team\":\"red\"}}"),
                kinesis.call("RemoveTagsFromStream", "{\"StreamARN\":\"%s\",\"TagKeys\":[\"team\"]}"),
                kinesis.call("IncreaseStreamRetentionPeriod", "{\"StreamARN\":\"%s\",\"RetentionPeriodHours\":48}"),
                kinesis.call("DeleteStream", "{\"StreamARN\":\"%s\"}"));

        assertAnswersToItsArnAlone("kinesis", stream, calls, () -> kinesis.read("ListTagsForStream",
                named("StreamName", name)) + kinesis.asRoot("DescribeStreamSummary",
                named("StreamName", name)).then().statusCode(200).extract()
                .path("StreamDescriptionSummary.RetentionPeriodHours"));
    }

    @Test
    void aBatchJobDefinitionAnswersToItsOwnArnAlone() {
        int port = endpoint.getPort();
        String definition = batch(port, ACCOUNT).body("""
                {"jobDefinitionName":"altered-%s","type":"container","tags":{"team":"blue"},
                 "containerProperties":{"image":"busybox","vcpus":1,"memory":64}}""".formatted(suffix()))
                .post("/v1/registerjobdefinition").then().statusCode(200).extract().path("jobDefinitionArn");
        cleanup.register(() -> batch(port, ACCOUNT).body(named("jobDefinition", definition))
                .post("/v1/deregisterjobdefinition"));
        List<Call> calls = List.of(
                new Call("ListTagsForResource", (key, arn) -> batch(port, key).get("/v1/tags/{arn}", arn)),
                new Call("TagResource", (key, arn) -> batch(port, key).body("{\"tags\":{\"team\":\"red\"}}")
                        .post("/v1/tags/{arn}", arn)),
                new Call("UntagResource", (key, arn) -> batch(port, key).queryParam("tagKeys", "team")
                        .delete("/v1/tags/{arn}", arn)));

        String unrevised = definition.substring(0, definition.lastIndexOf(':'));
        assertAnswersToItsArnAlone("batch", definition, calls, () -> batch(port, ACCOUNT)
                .get("/v1/tags/{arn}", definition).then().statusCode(200).extract().asString(),
                unrevised, unrevised + ":01");
    }

    @Test
    void aRedshiftResourceAnswersToItsOwnArnAlone() {
        int port = endpoint.getPort();
        String name = "altered-" + suffix();
        redshift(port, ACCOUNT, "CreateClusterParameterGroup", "ParameterGroupName", name, "ParameterGroupFamily",
                "redshift-1.0", "Description", "tagged", "Tags.Tag.1.Key", "team", "Tags.Tag.1.Value", "blue")
                .then().statusCode(200);
        cleanup.register(() -> redshift(port, ACCOUNT, "DeleteClusterParameterGroup", "ParameterGroupName", name));
        String group = "arn:aws:redshift:" + REGION + ":" + ACCOUNT + ":parametergroup:" + name;
        List<Call> calls = List.of(
                new Call("DescribeTags", (key, arn) -> redshift(port, key, "DescribeTags", "ResourceName", arn)),
                new Call("CreateTags", (key, arn) -> redshift(port, key, "CreateTags", "ResourceName", arn,
                        "Tags.Tag.1.Key", "team", "Tags.Tag.1.Value", "red")),
                new Call("DeleteTags", (key, arn) -> redshift(port, key, "DeleteTags", "ResourceName", arn,
                        "TagKeys.TagKey.1", "team")));

        assertAnswersToItsArnAlone("redshift", group, calls, () -> redshift(port, ACCOUNT, "DescribeTags",
                "ResourceName", group).then().statusCode(200).extract().path("DescribeTagsResponse.DescribeTagsResult")
                .toString());
    }

    @Test
    void aDocumentDbClusterAnswersToItsOwnArnAlone() {
        int port = endpoint.getPort();
        String name = "altered-" + suffix();
        String cluster = docDb(port, ACCOUNT, "CreateDBCluster", "DBClusterIdentifier", name, "Engine", "docdb",
                "MasterUsername", "docdbadmin", "MasterUserPassword", "before-secret", "Tags.Tag.1.Key", "team",
                "Tags.Tag.1.Value", "blue").then().statusCode(200).extract()
                .path("CreateDBClusterResponse.CreateDBClusterResult.DBCluster.DBClusterArn");
        cleanup.register(() -> docDb(port, ACCOUNT, "DeleteDBCluster", "DBClusterIdentifier", name,
                "SkipFinalSnapshot", "true"));
        List<Call> calls = List.of(
                new Call("ListTagsForResource",
                        (key, arn) -> docDb(port, key, "ListTagsForResource", "ResourceName", arn)),
                new Call("AddTagsToResource", (key, arn) -> docDb(port, key, "AddTagsToResource", "ResourceName", arn,
                        "Tags.Tag.1.Key", "team", "Tags.Tag.1.Value", "red")),
                new Call("RemoveTagsFromResource", (key, arn) -> docDb(port, key, "RemoveTagsFromResource",
                        "ResourceName", arn, "TagKeys.member.1", "team")));

        assertAnswersToItsArnAlone("rds", cluster, calls, () -> docDb(port, ACCOUNT, "ListTagsForResource",
                "ResourceName", cluster).then().statusCode(200).extract()
                .path("ListTagsForResourceResponse.ListTagsForResourceResult").toString());
    }

    @Test
    void anElastiCacheResourceAnswersToItsOwnArnAlone() {
        int port = endpoint.getPort();
        String name = "altered-" + suffix();
        String user = elastiCache(port, ACCOUNT, "CreateUser", "UserId", name, "UserName", name, "Engine", "redis",
                "AccessString", "on ~* +@all", "AuthenticationMode.Type", "no-password-required", "Tags.Tag.1.Key",
                "team", "Tags.Tag.1.Value", "blue").then().statusCode(200).extract()
                .path("CreateUserResponse.CreateUserResult.ARN");
        cleanup.register(() -> elastiCache(port, ACCOUNT, "DeleteUser", "UserId", name));
        elastiCache(port, ACCOUNT, "CreateCacheParameterGroup", "CacheParameterGroupName", name,
                "CacheParameterGroupFamily", "redis7", "Description", "tagged", "Tags.Tag.1.Key", "team",
                "Tags.Tag.1.Value", "blue").then().statusCode(200);
        cleanup.register(() -> elastiCache(port, ACCOUNT, "DeleteCacheParameterGroup", "CacheParameterGroupName",
                name));
        String group = "arn:aws:elasticache:" + REGION + ":" + ACCOUNT + ":parametergroup:" + name;
        List<Call> calls = List.of(
                new Call("ListTagsForResource",
                        (key, arn) -> elastiCache(port, key, "ListTagsForResource", "ResourceName", arn)),
                new Call("AddTagsToResource", (key, arn) -> elastiCache(port, key, "AddTagsToResource",
                        "ResourceName", arn, "Tags.Tag.1.Key", "team", "Tags.Tag.1.Value", "red")),
                new Call("RemoveTagsFromResource", (key, arn) -> elastiCache(port, key, "RemoveTagsFromResource",
                        "ResourceName", arn, "TagKeys.member.1", "team")));

        for (String resource : List.of(user, group)) {
            assertAnswersToItsArnAlone("elasticache", resource, calls, () -> elastiCache(port, ACCOUNT,
                    "ListTagsForResource", "ResourceName", resource).then().statusCode(200).extract()
                    .path("ListTagsForResourceResponse.ListTagsForResourceResult").toString());
        }
    }

    private static Response elastiCache(int port, String accessKeyId, String action, String... parameters) {
        return QueryRequests.request(accessKeyId, "elasticache", action, parameters).port(port).post("/");
    }

    private static Response docDb(int port, String accessKeyId, String action, String... parameters) {
        return QueryRequests.request(accessKeyId, "docdb", action, parameters).port(port).post("/");
    }

    private static Response redshift(int port, String accessKeyId, String action, String... parameters) {
        return QueryRequests.request(accessKeyId, "redshift", action, parameters).port(port).post("/");
    }

    private static RequestSpecification batch(int port, String accessKeyId) {
        return given().port(port).contentType("application/json").header("Authorization", auth(accessKeyId, "batch"));
    }

    /**
     * Makes each call with each altered ARN and each of {@code more}, as a user allowed all but on {@code arn}: all fail
     * and change nothing.
     */
    private void assertAnswersToItsArnAlone(String service, String arn, List<Call> calls, Supplier<String> state,
                                            String... more) {
        String user = userDenied(service, arn);
        String before = state.get();
        List<String> forms = new ArrayList<>(altered(arn));
        forms.addAll(List.of(more));
        for (Call call : calls) {
            for (String altered : forms) {
                Response response = call.sender().apply(user, altered);
                assertEquals(4, response.statusCode() / 100,
                        call.operation() + " of " + altered + ": " + response.asString());
            }
        }
        assertEquals(before, state.get());
    }

    /**
     * The ARN itself; it without its account, its Region, both or its partition, with another partition, service or
     * scheme, or its resource or only the resource's name in capitals; the end of it alone; and it with something after
     * its name.
     */
    private static List<String> altered(String arn) {
        String[] parts = arn.split(":", 6);
        String resource = parts[5];
        String service = parts[2];
        return List.of(arn,
                String.join(":", "arn", "aws", service, REGION, "", resource),
                String.join(":", "arn", "aws", service, "", ACCOUNT, resource),
                String.join(":", "arn", "aws", service, "", "", resource),
                String.join(":", "arn", "", service, REGION, ACCOUNT, resource),
                String.join(":", "arn", "aws-cn", service, REGION, ACCOUNT, resource),
                String.join(":", "arn", "aws", "sqs", REGION, ACCOUNT, resource),
                String.join(":", "ARN", "aws", service, REGION, ACCOUNT, resource),
                String.join(":", "arn", "aws", service, REGION, ACCOUNT, resource.toUpperCase(Locale.ROOT)),
                String.join(":", "arn", "aws", service, REGION, ACCOUNT, nameInCapitals(resource)),
                String.join(":", service, REGION, ACCOUNT, resource), resource, arn + "/", arn + "/more");
    }

    private static String nameInCapitals(String resource) {
        int name = resource.split("[:/]", 2)[0].length();
        return resource.substring(0, name) + resource.substring(name).toUpperCase(Locale.ROOT);
    }

    private static String named(String member, String arn) {
        return "{\"" + member + "\":\"" + arn + "\"}";
    }

    private static List<Call> with(List<Call> calls, Call... more) {
        List<Call> all = new ArrayList<>(calls);
        all.addAll(List.of(more));
        return all;
    }

    private String userDenied(String service, String arn) {
        String name = "altered-" + suffix();
        String user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), name, "calls", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"%s:*","Resource":"*"},
                  {"Effect":"Deny","Action":"%s:*","Resource":"%s"}]}""".formatted(service, service, arn));
        return user;
    }
}

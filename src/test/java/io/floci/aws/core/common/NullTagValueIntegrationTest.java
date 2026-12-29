package io.floci.aws.core.common;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Base36Nanos.suffix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThan;

/**
 * A null in a map. A map's members are values, not members of a structure, which a server drops when they are null:
 * "When a dense map contains a null value, the response should be a 400 SerializationException" (Smithy's protocol
 * tests for REST-JSON, {@code RestJsonBodyMalformedMapNullValue}). So the null reaches the service, which refuses it in
 * its words; left out, it would make a resource without a tag that the request was checked with.
 *
 * <p>A tag in a list is a structure, so its null value is one left out: refused where the service requires it, and
 * otherwise a tag with an empty value, in the request and on the resource.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class NullTagValueIntegrationTest {

    private static final String ACCOUNT = "318273645512";
    private static final String STUDIO = "/app/dnulltags/environment/staging/";
    private static final String INSTANCES = "\"resourceType\":\"aws:ec2:instance\",\"selectionMode\":\"ALL\"";
    private static final String STOP = "\"actionId\":\"aws:ec2:stop-instances\",\"targets\":{\"Instances\":\"picked\"}";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /**
     * A create: %1$s is a name of the test's own, %2$s a role, %3$s a REST API, %4$s a deployment of it, TAGS the tags.
     * One without a path to its id is only refused here: a code generation job that starts would need a container.
     */
    enum Create {
        FIS_TEMPLATE("fis", "/experimentTemplates",
                template(INSTANCES + ",\"resourceTags\":{\"env\":\"test\"}", STOP), "tags", "experimentTemplate.id",
                "/experimentTemplates/%s", "fis:us-east-1:" + ACCOUNT + ":experiment-template/%s"),
        DLM_POLICY("dlm", "/policies", """
                {"ExecutionRoleArn":"%2$s","Description":"daily","State":"ENABLED","Tags":TAGS,
                 "PolicyDetails":{"PolicyType":"EBS_SNAPSHOT_MANAGEMENT","ResourceTypes":["VOLUME"],
                   "TargetTags":[{"Key":"backup","Value":"true"}],
                   "Schedules":[{"Name":"daily","CreateRule":{"Interval":24,"IntervalUnit":"HOURS"},
                     "RetainRule":{"Count":7}}]}}""", "Tags", "PolicyId", "/policies/%s",
                "dlm:us-east-1:" + ACCOUNT + ":policy/%s"),
        GUARDDUTY_DETECTOR("guardduty", "/detector", "{\"enable\":true,\"tags\":TAGS}", "tags", "detectorId",
                "/detector/%s", "guardduty:us-east-1:" + ACCOUNT + ":detector/%s"),
        RUM_MONITOR("rum", "/appmonitor", "{\"Name\":\"%1$s\",\"Domain\":\"example.com\",\"Tags\":TAGS}", "Tags", "",
                "/appmonitor/%s", "rum:us-east-1:" + ACCOUNT + ":appmonitor/%s"),
        SECURITY_HUB("securityhub", "/accounts", "{\"Tags\":TAGS}", "Tags", "", "/accounts",
                "securityhub:us-east-1:" + ACCOUNT + ":hub/default"),
        UI_COMPONENT("amplifyuibuilder", STUDIO + "components", """
                {"name":"%1$s","componentType":"Text","properties":{"label":{"value":"a"}},"variants":[],"overrides":{},
                 "bindingProperties":{},"tags":TAGS}""", "tags", "id", STUDIO + "components/%s", studio("components")),
        UI_FORM("amplifyuibuilder", STUDIO + "forms", """
                {"name":"Form%1$s","dataType":{"dataSourceType":"DataStore","dataTypeName":"Post"},
                 "formActionType":"create","fields":{},"style":{},"sectionalElements":{},
                 "schemaVersion":"1.0","tags":TAGS}""", "tags", "id",
                STUDIO + "forms/%s", studio("forms")),
        UI_THEME("amplifyuibuilder", STUDIO + "themes", "{\"name\":\"%1$s\",\"values\":[],\"tags\":TAGS}", "tags", "id",
                STUDIO + "themes/%s", studio("themes")),
        UI_CODEGEN_JOB("amplifyuibuilder", STUDIO + "codegen-jobs",
                "{\"renderConfig\":{\"react\":{\"script\":\"jsx\"}},\"tags\":TAGS}", "tags", null, null, null),
        REST_API("apigateway", "/restapis", "{\"name\":\"%1$s\",\"tags\":TAGS}", "tags", "id", "/restapis/%s",
                "apigateway:us-east-1::/restapis/%s"),
        REST_STAGE("apigateway", "/restapis/%3$s/stages",
                "{\"stageName\":\"%1$s\",\"deploymentId\":\"%4$s\",\"tags\":TAGS}", "tags", "", null,
                "apigateway:us-east-1::/restapis/%2$s/stages/%1$s"),
        VPC_LINK("apigateway", "/vpclinks", """
                {"name":"%1$s","tags":TAGS,
                 "targetArns":["arn:aws:elasticloadbalancing:us-east-1:ACCOUNT:loadbalancer/net/test/abc"]}""", "tags",
                "id", "/vpclinks/%s", "apigateway:us-east-1::/vpclinks/%s"),
        API_KEY("apigateway", "/apikeys", "{\"name\":\"%1$s\",\"tags\":TAGS}", "tags", "id", "/apikeys/%s",
                "apigateway:us-east-1::/apikeys/%s"),
        USAGE_PLAN("apigateway", "/usageplans", "{\"name\":\"%1$s\",\"tags\":TAGS}", "tags", "id", "/usageplans/%s",
                "apigateway:us-east-1::/usageplans/%s");

        private final String service;
        private final String path;
        private final String body;
        private final String tagsMember;
        private final String idPath;
        private final String deletePath;
        private final String resource;

        Create(String service, String path, String body, String tagsMember, String idPath, String deletePath,
               String resource) {
            this.service = service;
            this.path = path;
            this.body = body.replace("ACCOUNT", ACCOUNT);
            this.tagsMember = tagsMember;
            this.idPath = idPath;
            this.deletePath = deletePath;
            this.resource = resource;
        }

        private static String studio(String kind) {
            return "amplifyuibuilder:us-east-1:" + ACCOUNT + ":" + STUDIO.substring(1) + kind + "/%s";
        }
    }

    /**
     * The tags of a target pick its resources, so one with a null value must not be left out: the experiment would take
     * every resource the other tags pick.
     */
    @Test
    void aTemplateIsRefusedWithANullAmongItsTargetsTags() {
        String tags = INSTANCES + ",\"resourceTags\":{\"env\":\"test\",\"stage\":";

        String kept = refusedAsNewAndAsAChange(tags + "\"beta\"}", tags + "null}", STOP);
        json(auth(ACCOUNT, "fis")).get(kept).then().statusCode(200)
                .body("experimentTemplate.targets.picked.resourceTags",
                        allOf(aMapWithSize(2), hasEntry("env", "test"), hasEntry("stage", "beta")));
    }

    @Test
    void aTemplateIsRefusedWithANullAmongItsTargetsParameters() {
        String zone = "\"resourceType\":\"aws:ec2:ebs-volume\",\"selectionMode\":\"ALL\",\"resourceTags\":"
                + "{\"env\":\"test\"},\"parameters\":{\"availabilityZoneIdentifier\":";

        String kept = refusedAsNewAndAsAChange(zone + "\"us-east-1a\"}", zone + "null}",
                "\"actionId\":\"aws:ebs:pause-volume-io\",\"parameters\":{\"duration\":\"PT1M\"},"
                        + "\"targets\":{\"Volumes\":\"picked\"}");
        json(auth(ACCOUNT, "fis")).get(kept).then().statusCode(200)
                .body("experimentTemplate.targets.picked.parameters.availabilityZoneIdentifier", equalTo("us-east-1a"));
    }

    /** The path of a template with {@code target}, after one with {@code withNull}, and a change to it, are refused. */
    private String refusedAsNewAndAsAChange(String target, String withNull, String action) {
        String role = role("fis");
        String admin = auth(ACCOUNT, "fis");
        send(admin, "/experimentTemplates", template(withNull, action).replace("TAGS", "{}").formatted(suffix(), role))
                .statusCode(400).body("message", containsString("must be string-to-string entries"));

        String template = "/experimentTemplates/" + send(admin, "/experimentTemplates",
                template(target, action).replace("TAGS", "{}").formatted(suffix(), role))
                .statusCode(200).extract().<String>path("experimentTemplate.id");
        deleteLater(admin, template);
        json(admin).body("{\"targets\":{\"picked\":{" + withNull + "}}}").patch(template).then()
                .statusCode(400).body("message", containsString("must be string-to-string entries"));
        return template;
    }

    @ParameterizedTest
    @EnumSource
    void aTagWithANullValueIsRefusedWhereAPolicyAsksForTheTag(Create create) {
        String name = "nulltag" + suffix();
        String admin = auth(ACCOUNT, create.service);
        String caller = callerGivingTheTag(name, create.service);
        String api = create == Create.REST_STAGE ? restApi(admin) : "";
        String deployment = api.isEmpty() ? "" : send(admin, "/restapis/" + api + "/deployments", "{}")
                .statusCode(201).extract().path("id");
        String path = create.path.formatted(name, "", api);
        String role = create.body.contains("%2$s") ? role(create.service) : "";
        String body = create.body.formatted(name, role, api, deployment);

        send(caller, path, body.replace("TAGS", "{}")).statusCode(403);
        send(caller, path, body.replace("TAGS", "{\"team\":null}")).statusCode(400);
        send(admin, path, body.replace("TAGS", "{\"team\":\"blue\",\"stage\":null}")).statusCode(400);

        if (create.idPath == null) {
            json(admin).get(path).then().statusCode(200).body("entities", hasSize(0));
            return;
        }
        ValidatableResponse made = succeeded(send(caller, path, body.replace("TAGS", "{\"team\":\"blue\"}")));
        String id = create.idPath.isEmpty() ? name : made.extract().path(create.idPath);
        if (create.deletePath != null) {
            deleteLater(admin, create.deletePath.formatted(id));
        }
        String arn = "arn:aws:" + create.resource.formatted(id, api);
        String tags = "{\"" + create.tagsMember + "\":{\"team\":%s}}";
        // Security Hub's TagResource has no aws:RequestTag, so the policy of the caller lets no request of it pass.
        String tagger = create == Create.SECURITY_HUB ? admin : caller;
        tag(tagger, create, arn, tags.formatted("null")).statusCode(400);
        json(admin).pathParam("arn", arn).get("/tags/{arn}").then().statusCode(200)
                .body(create.tagsMember, allOf(aMapWithSize(1), hasEntry("team", "blue")));
        succeeded(tag(tagger, create, arn, tags.formatted("\"red\"")));
    }

    /** Glue speaks another protocol, and keeps the tag: a condition on it finds it, with an empty value. */
    @Test
    void aConditionOnAGlueResourcesTagFindsOneWithANullValue() {
        String name = "nulltag" + suffix();
        String admin = auth(ACCOUNT, "glue");
        String caller = caller(name, "glue", "{\"Effect\":\"Allow\",\"Action\":\"glue:GetTags\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"\"}}}");
        for (String tags : List.of("{\"team\":null}", "{\"stage\":null}")) {
            String workflow = name + (tags.contains("team") ? "" : "-other");
            glue(admin, "CreateWorkflow", "{\"Name\":\"" + workflow + "\",\"Tags\":" + tags + "}").statusCode(200);
            cleanup.register(() -> glue(admin, "DeleteWorkflow", "{\"Name\":\"" + workflow + "\"}"));
        }
        String arn = "{\"ResourceArn\":\"arn:aws:glue:us-east-1:" + ACCOUNT + ":workflow/" + name + "%s\"}";

        glue(caller, "GetTags", arn.formatted("")).statusCode(200);
        glue(caller, "GetTags", arn.formatted("-other")).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
    }

    /** ECS has its tags in a list: one whose value is null has an empty value, and one whose key is null is no tag. */
    @Test
    void anEcsTagWithANullValueIsKeptAndOneWithANullKeyRefused() {
        String name = "nulltag" + suffix();
        String admin = auth(ACCOUNT, "ecs");
        String caller = callerGivingTheTag(name, "ecs");
        String create = "{\"clusterName\":\"" + name + "\",\"tags\":[{\"key\":%s,\"value\":%s}]}";

        ecs(caller, "CreateCluster", create.formatted("null", "\"team\"")).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
        ecs(admin, "CreateCluster", create.formatted("null", "\"team\"")).statusCode(400)
                .body("__type", equalTo("InvalidParameterException"));
        String arn = ecs(caller, "CreateCluster", create.formatted("\"team\"", "null")).statusCode(200)
                .extract().path("cluster.clusterArn");
        cleanup.register(() -> ecs(admin, "DeleteCluster", "{\"cluster\":\"" + name + "\"}"));
        ecs(admin, "ListTagsForResource", "{\"resourceArn\":\"" + arn + "\"}").statusCode(200)
                .body("tags.key", equalTo(List.of("team"))).body("tags.value", equalTo(List.of("")));
    }

    /** EventBridge Scheduler requires a tag's value: CreateScheduleGroup refuses a tag without one. */
    @Test
    void aScheduleGroupsTagWithoutAValueIsRefused() {
        String name = "nulltag" + suffix();
        String path = "/schedule-groups/" + name;
        String caller = callerGivingTheTag(name, "scheduler");
        String body = "{\"Tags\":[{\"Key\":\"team\"%s}]}";
        for (String missing : List.of("", ",\"Value\":null")) {
            send(caller, path, body.formatted(missing)).statusCode(400)
                    .header("x-amzn-ErrorType", containsString("ValidationException"));
        }

        succeeded(send(caller, path, body.formatted(",\"Value\":\"blue\"")));
        deleteLater(auth(ACCOUNT, "scheduler"), path);
    }

    /** Reads a resource whose tag has no value, and one with another tag, under an Allow and a Deny on that tag. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "firehose | Firehose_20150804. | CreateDeliveryStream | {\"DeliveryStreamName\":\"%1$s\","
                + "\"Tags\":[{\"Key\":\"%2$s\"}]} | | DescribeDeliveryStream | {\"DeliveryStreamName\":\"%1$s\"}"
                + " | DeleteDeliveryStream | {\"DeliveryStreamName\":\"%1$s\"}",
        "athena | AmazonAthena. | CreateWorkGroup | {\"Name\":\"%1$s\",\"Tags\":[{\"Key\":\"%2$s\"}]}"
                + " | | GetWorkGroup | {\"WorkGroup\":\"%1$s\"} | DeleteWorkGroup | {\"WorkGroup\":\"%1$s\"}",
        "athena | AmazonAthena. | CreateWorkGroup | {\"Name\":\"%1$s\",\"Tags\":[{\"Key\":\"%2$s\"}]}"
                + " | | ListQueryExecutions | {\"WorkGroup\":\"%1$s\"} | DeleteWorkGroup | {\"WorkGroup\":\"%1$s\"}",
        "athena | AmazonAthena. | CreateWorkGroup | {\"Name\":\"%1$s\",\"Tags\":[{\"Key\":\"%2$s\"}]}"
                + " | | ListPreparedStatements | {\"WorkGroup\":\"%1$s\"} | DeleteWorkGroup | {\"WorkGroup\":\"%1$s\"}",
        "elasticmapreduce | ElasticMapReduce. | RunJobFlow | {\"Name\":\"%1$s\",\"ReleaseLabel\":\"emr-7.11.0\","
                + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true},\"Tags\":[{\"Key\":\"%2$s\"}]}"
                + " | JobFlowId | DescribeCluster | {\"ClusterId\":\"%1$s\"}"
                + " | TerminateJobFlows | {\"JobFlowIds\":[\"%1$s\"]}",
        "acm | CertificateManager. | RequestCertificate | {\"DomainName\":\"%1$s.example.com\","
                + "\"Tags\":[{\"Key\":\"%2$s\"}]} | CertificateArn"
                + " | DescribeCertificate | {\"CertificateArn\":\"%1$s\"}"
                + " | DeleteCertificate | {\"CertificateArn\":\"%1$s\"}",
    })
    void aConditionOnAResourcesTagFindsOneWithoutAValue(String service, String target, String create, String body,
                                                        String idPath, String read, String readBody, String delete,
                                                        String deleteBody) {
        String name = "nulltag" + suffix();
        String admin = auth(ACCOUNT, service);
        String every = "\"Action\":\"" + service + ":*\",\"Resource\":\"*\"";
        String onTheTag = every + ",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"\"}}}";
        String allowed = caller(name, service, "{\"Effect\":\"Allow\"," + onTheTag);
        String denied = caller(name + "-denied", service,
                "{\"Effect\":\"Allow\"," + every + "},{\"Effect\":\"Deny\"," + onTheTag);
        for (String tag : List.of("team", "stage")) {
            String resource = name + "-" + tag;
            ValidatableResponse made = rpc(admin, target + create, body.formatted(resource, tag)).statusCode(200);
            String id = idPath == null ? resource : made.extract().path(idPath);
            cleanup.register(() -> rpc(admin, target + delete, deleteBody.formatted(id)));

            boolean tagged = "team".equals(tag);
            rpc(tagged ? allowed : denied, target + read, readBody.formatted(id)).statusCode(200);
            rpc(tagged ? denied : allowed, target + read, readBody.formatted(id)).statusCode(400)
                    .body("__type", containsString("AccessDenied"));
        }
    }

    /** IoT requires a tag's key alone, so TagResource gives the resource the tag its request is checked with. */
    @Test
    void anIotTagWithoutAValueIsKeptWithAnEmptyOne() {
        String group = "/thing-groups/nulltag" + suffix();
        String admin = auth(ACCOUNT, "iot");
        String arn = send(admin, group, "{}").statusCode(200).extract().path("thingGroupArn");
        deleteLater(admin, group);

        send(admin, "/tags", "{\"resourceArn\":\"" + arn + "\",\"tags\":[{\"Key\":\"team\"},"
                + "{\"Key\":\"stage\",\"Value\":null}]}").statusCode(200);
        json(admin).queryParam("resourceArn", arn).get("/tags").then().statusCode(200)
                .body("tags.collectEntries { [it.Key, it.Value] }",
                        allOf(aMapWithSize(2), hasEntry("team", ""), hasEntry("stage", "")));
    }

    private static String template(String target, String action) {
        return "{\"clientToken\":\"%1$s\",\"description\":\"stop\",\"roleArn\":\"%2$s\",\"stopConditions\":"
                + "[{\"source\":\"none\"}],\"targets\":{\"picked\":{" + target + "}},\"actions\":{\"act\":{" + action
                + "}},\"tags\":TAGS}";
    }

    private static ValidatableResponse succeeded(ValidatableResponse response) {
        return response.statusCode(allOf(greaterThanOrEqualTo(200), lessThan(300)));
    }

    private ValidatableResponse tag(String authorization, Create create, String arn, String tags) {
        RequestSpecification request = json(authorization).pathParam("arn", arn).body(tags);
        return ("apigateway".equals(create.service) ? request.put("/tags/{arn}") : request.post("/tags/{arn}")).then();
    }

    private String restApi(String authorization) {
        String id = send(authorization, "/restapis", "{\"name\":\"nulltag\"}").statusCode(201).extract().path("id");
        deleteLater(authorization, "/restapis/" + id);
        return id;
    }

    private String role(String service) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", "nulltag-" + suffix(), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s.amazonaws.com"},
                 "Action":"sts:AssumeRole"}]}""".formatted(service), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:*","Resource":"*"}]}""");
    }

    /** A user who may do anything with a request that gives the tag {@code team}, and pass a role. */
    private String callerGivingTheTag(String name, String service) {
        return caller(name, service, """
                {"Effect":"Allow","Action":"*","Resource":"*","Condition":{"Null":{"aws:RequestTag/team":"false"}}},
                {"Effect":"Allow","Action":["iam:PassRole","iam:CreateServiceLinkedRole"],"Resource":"*"}""");
    }

    private String caller(String name, String service, String statements) {
        String iam = auth(ACCOUNT, "iam");
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name).accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "p",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        return auth(key, service);
    }

    private void deleteLater(String authorization, String path) {
        cleanup.register(() -> json(authorization).delete(path));
    }

    private ValidatableResponse send(String authorization, String path, String body) {
        return json(authorization).body(body).post(path).then();
    }

    private ValidatableResponse glue(String authorization, String operation, String body) {
        return rpc(authorization, "AWSGlue." + operation, body);
    }

    private ValidatableResponse ecs(String authorization, String operation, String body) {
        return rpc(authorization, "AmazonEC2ContainerServiceV20141113." + operation, body);
    }

    private ValidatableResponse rpc(String authorization, String target, String body) {
        return given().port(endpoint.getPort()).header("Authorization", authorization).header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then();
    }

    private RequestSpecification json(String authorization) {
        return given().port(endpoint.getPort()).header("Authorization", authorization).contentType("application/json");
    }
}

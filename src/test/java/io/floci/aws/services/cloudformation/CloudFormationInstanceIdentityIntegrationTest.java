package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.autoscaling.AutoScalingReconciler;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.InstanceIdentitySignature;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * What cfn-init, cfn-get-metadata and cfn-signal send without credentials, the signed identity of the instance they run
 * on: https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cfn-helper-scripts-reference.html.
 */
@QuarkusTest
class CloudFormationInstanceIdentityIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String REGION = "us-east-1";
    /** An instance with metadata; its first %s is what the metadata says, the second more of the resource. */
    private static final String BOX = """
            "Box": {"Type": "AWS::EC2::Instance", "Metadata": {"say": "%s"},
                    "Properties": {"ImageId": "ami-amazonlinux2023", "InstanceType": "t3.micro"}%s}
            """;
    private static final String TOPIC = "\"Topic\": {\"Type\": \"AWS::SNS::Topic\"}";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    InstanceIdentitySignature signatures;

    @Inject
    Ec2Service ec2;

    @Inject
    AutoScalingService autoScaling;

    @Inject
    AutoScalingReconciler reconciler;

    private final String name = "cfn-identity-" + Long.toString(System.nanoTime(), 36);

    @Test
    void anInstanceReadsItsMetadataAndSignalsWhileItIsStillBeingCreated() {
        String foreign = identity(ACCOUNT, launch());
        start(ACCOUNT, name, resources(BOX.formatted("ready",
                ", \"CreationPolicy\": {\"ResourceSignal\": {\"Timeout\": \"PT1M\"}}")));
        String own = identity(ACCOUNT, instanceOf(name));

        read(own, name, "Box").statusCode(200).contentType("application/json")
                .body("DescribeStackResourceResponse.DescribeStackResourceResult.StackResourceDetail.Metadata",
                        equalTo("{\"say\":\"ready\"}"));
        refused(signal(foreign, name, "FAILURE"));
        signal(own, name, "SUCCESS").statusCode(200)
                .body("SignalResourceResponse.ResponseMetadata.RequestId", notNullValue());

        CloudFormationClient client = client(ACCOUNT, CloudFormationClient.builder());
        CfnStackWaits.awaitStatus(client, name, "CREATE_COMPLETE");
        assertEquals(1, client.describeStackEvents(request -> request.stackName(name)).stackEvents().stream()
                .map(StackEvent::resourceStatusReason)
                .filter(reason -> reason != null && reason.contains("resource signal")).count());
    }

    /** As in AWS's AutoScalingMultiAZWithNotifications sample, whose instances have no profile. */
    @Test
    void anInstanceOfTheStacksAutoScalingGroupMayTooUntilItLeavesTheGroup() {
        create(ACCOUNT, name, resources("""
                "Template": {"Type": "AWS::EC2::LaunchTemplate", "Metadata": {"say": "fleet"},
                  "Properties": {"LaunchTemplateData": {"ImageId": "ami-amazonlinux2023", "InstanceType": "t3.micro"}}},
                "Fleet": {"Type": "AWS::AutoScaling::AutoScalingGroup", "Properties": {
                  "AutoScalingGroupName": "%s", "MinSize": "0", "MaxSize": "1", "DesiredCapacity": "1",
                  "AvailabilityZones": ["us-east-1a"], "LaunchTemplate": {"LaunchTemplateId": {"Ref": "Template"},
                    "Version": {"Fn::GetAtt": ["Template", "LatestVersionNumber"]}}}}
                """.formatted(name)));
        RequestScopes.runAs(ACCOUNT, REGION, () -> reconciler.reconcile(
                autoScaling.describeAutoScalingGroups(REGION, List.of(name)).getFirst()));
        String instanceId = instanceOf(name);
        String member = identity(ACCOUNT, instanceId);

        read(member, name, "Template").statusCode(200)
                .body("DescribeStackResourceResponse.DescribeStackResourceResult.StackResourceDetail.Metadata",
                        equalTo("{\"say\":\"fleet\"}"));

        client(ACCOUNT, AutoScalingClient.builder()).detachInstances(request -> request.autoScalingGroupName(name)
                .instanceIds(instanceId).shouldDecrementDesiredCapacity(true));
        terminateAfterwards(ACCOUNT, instanceId);
        await().untilAsserted(() -> refused(read(member, name, "Template")));
    }

    @Test
    void anIdentityThatTheMetadataServiceDidNotSignIsRefused() {
        create(ACCOUNT, name, resources(BOX.formatted("ready", "")));
        String document = document(ACCOUNT, instanceOf(name));
        String signature = signatures.of(document);
        String other = document(ACCOUNT, launch());
        String encoded = encoded(document);

        for (String identity : List.of(
                // A document that was changed, though to one that is signed for another instance.
                encoded(other) + ":" + signature, encoded(document + " ") + ":" + signature,
                encoded(other.replace(field(other, "instanceId"), field(document, "instanceId"))) + ":"
                        + signatures.of(other),
                // Signed with another key.
                encoded + ":" + new InstanceIdentitySignature().of(document),
                // No signature, or none that can be read.
                encoded, encoded + ":", encoded + ":AAAA", encoded + ":not base64", ":" + signature, ":",
                "not base64:" + signature, encoded + ":" + signature + ":" + signature)) {
            for (String action : List.of("DescribeStackResource", "SignalResource", "DescribeStacks")) {
                request("CFN_V1 " + identity, action, name, "Box").get("/").then().statusCode(400)
                        .contentType("application/json").body("Error.Code", equalTo("IncompleteSignature"));
            }
        }
        read("CFN_V1 " + encoded + ":" + signature, name, "Box").statusCode(200);
    }

    @Test
    void anInstanceMayNameNoStackButItsOwn() {
        String stackId = create(ACCOUNT, name, resources(BOX.formatted("mine", "")));
        String otherId = create(ACCOUNT, name + "-other", resources(BOX.formatted("other", "")));
        String own = identity(ACCOUNT, instanceOf(name));

        read(own, stackId, "Box").statusCode(200);
        String answer = refused(read(own, name + "-other", "Box"));
        for (String stack : List.of(otherId, name + "-none", stackId + "0", "")) {
            assertEquals(answer, refused(read(own, stack, "Box")), stack);
        }
        refused(signal(own, otherId, "SUCCESS"));
        refused(given().header("Authorization", own).queryParam("Action", "DescribeStackResource")
                .queryParam("ContentType", "JSON").queryParam("LogicalResourceId", "Box").get("/").then());
        refused(read(identity(ACCOUNT, launch()), name, "Box"));
    }

    @Test
    void anInstanceMayNameNoStackOfAnotherAccountOrRegion() {
        String stackId = create(ACCOUNT, name, resources(BOX.formatted("mine", "")));
        String foreignId = create(OTHER_ACCOUNT, name, resources(BOX.formatted("theirs", "")));
        String own = identity(ACCOUNT, instanceOf(name));
        String foreign = identity(OTHER_ACCOUNT, client(OTHER_ACCOUNT, CloudFormationClient.builder())
                .describeStackResource(request -> request.stackName(name).logicalResourceId("Box"))
                .stackResourceDetail().physicalResourceId());

        refused(read(own, foreignId, "Box"));
        refused(read(foreign, stackId, "Box"));
        // The name is each account's own.
        for (Map.Entry<String, String> caller : Map.of(own, "mine", foreign, "theirs").entrySet()) {
            read(caller.getKey(), name, "Box").statusCode(200)
                    .body("DescribeStackResourceResponse.DescribeStackResourceResult.StackResourceDetail.Metadata",
                            equalTo("{\"say\":\"" + caller.getValue() + "\"}"));
        }
        refused(request(own, "DescribeStackResource", name, "Box")
                .header("Host", "cloudformation.us-west-2.amazonaws.com").get("/").then());
        request(own, "DescribeStackResource", name, "Box")
                .header("Host", "cloudformation.us-east-1.amazonaws.com").get("/").then().statusCode(200);
    }

    @Test
    void aStackAndTheOneNestedInItAreTwo() {
        S3Client s3 = client(ACCOUNT, S3Client.builder());
        s3.createBucket(request -> request.bucket(name));
        s3.putObject(request -> request.bucket(name).key("child.json"),
                RequestBody.fromString(resources(BOX.formatted("child", ""))));
        cleanup.register(() -> {
            s3.deleteObject(request -> request.bucket(name).key("child.json"));
            s3.deleteBucket(request -> request.bucket(name));
        });
        create(ACCOUNT, name, resources("""
                "Child": {"Type": "AWS::CloudFormation::Stack", "Properties": {"TemplateURL": "http://localhost/%s/child.json"}},
                """.formatted(name) + BOX.formatted("parent", "")));
        String child = client(ACCOUNT, CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(name).logicalResourceId("Child")).stackResourceDetail().physicalResourceId();
        String inParent = identity(ACCOUNT, instanceOf(name));
        String inChild = identity(ACCOUNT, instanceOf(child.split("/")[1]));

        read(inChild, child, "Box").statusCode(200);
        refused(read(inChild, name, "Box"));
        read(inParent, name, "Box").statusCode(200);
        refused(read(inParent, child, "Box"));
    }

    @Test
    void anInstanceThatDoesNotRunIsRefused() {
        create(ACCOUNT, name, resources(BOX.formatted("ready", "")));
        String instanceId = instanceOf(name);
        String own = identity(ACCOUNT, instanceId);
        Ec2Client client = client(ACCOUNT, Ec2Client.builder());
        read(own, name, "Box").statusCode(200);

        client.stopInstances(request -> request.instanceIds(instanceId));
        refused(read(own, name, "Box"));
        client.waiter().waitUntilInstanceStopped(request -> request.instanceIds(instanceId));
        refused(read(own, name, "Box"));

        client.terminateInstances(request -> request.instanceIds(instanceId));
        refused(read(own, name, "Box"));
        refused(signal(own, name, "SUCCESS"));
    }

    /** It keeps the tags CloudFormation gave it, and is no resource of the stack any more. */
    @Test
    void anInstanceThatLeftTheStackIsRefused() {
        String kept = resources(BOX.formatted("ready", ", \"DeletionPolicy\": \"Retain\""));
        String stackId = create(ACCOUNT, name, kept);
        String instanceId = instanceOf(name);
        String own = identity(ACCOUNT, instanceId);
        terminateAfterwards(ACCOUNT, instanceId);
        read(own, stackId, "Box").statusCode(200);

        CloudFormationClient client = client(ACCOUNT, CloudFormationClient.builder());
        CfnStackWaits.updateStack(client, name, resources(TOPIC), "UPDATE_COMPLETE");
        assertEquals(stackId, ec2.findInstanceForAccount(ACCOUNT, REGION, instanceId).orElseThrow().getTags().stream()
                .filter(tag -> "aws:cloudformation:stack-id".equals(tag.getKey())).findFirst().orElseThrow()
                .getValue());
        refused(read(own, stackId, "Topic"));

        String second = name + "-second";
        String secondId = create(ACCOUNT, second, kept);
        String left = instanceOf(second);
        terminateAfterwards(ACCOUNT, left);
        CfnStackWaits.deleteStack(client, second);
        refused(read(identity(ACCOUNT, left), secondId, "Box"));
    }

    @Test
    void anInstanceMayAskNothingElse() {
        create(ACCOUNT, name, resources(BOX.formatted("ready", "")));
        String own = identity(ACCOUNT, instanceOf(name));

        for (String action : List.of("DescribeStacks", "DescribeStackResources", "ListStackResources", "GetTemplate",
                "DescribeStackEvents", "DeleteStack", "UpdateStack", "RegisterListener", "GetListenerCredentials",
                "ElectCommandLeader", "describestackresource", "")) {
            refused(request(own, action, name, "Box").get("/").then());
        }
        given().header("Authorization", own).queryParam("Action", "ListStacks").get("/").then().statusCode(403)
                .contentType("text/xml").body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
        // The tools ask by GET. By POST it is refused, and not served as a request that names no caller.
        for (String action : List.of("DescribeStackResource", "SignalResource", "DeleteStack")) {
            given().header("Authorization", own).contentType("application/x-www-form-urlencoded")
                    .formParams(members(action, name, "Box")).post("/").then().statusCode(400)
                    .body("ErrorResponse.Error.Code", equalTo("IncompleteSignature"));
        }
        for (String action : List.of("DescribeStacks", "ListUsers")) {
            given().header("Authorization", own).contentType("application/x-www-form-urlencoded; charset=utf-8")
                    .formParam("Action", action).post("/").then().statusCode(400)
                    .body("ErrorResponse.Error.Code", equalTo("IncompleteSignature"));
        }
        assertFalse(client(ACCOUNT, CloudFormationClient.builder()).describeStacks(request -> request.stackName(name))
                .stacks().getFirst().stackStatusAsString().contains("DELETE"));
    }

    /** Where IAM is not enforced, a request that names no caller is served. None that carries an identity is one. */
    @Test
    void anotherSpellingOfTheHeaderOrTheRequestIsNotServedEither() throws Exception {
        create(ACCOUNT, name, resources(BOX.formatted("ready", "")));
        String own = identity(ACCOUNT, instanceOf(name));
        String credential = own.substring("CFN_V1 ".length());

        for (String spelling : List.of("cfn_v1 " + credential, "Cfn_V1 " + credential, "CFN_V1  " + credential,
                "CFN_V1\t" + credential, "CFN_V1:" + credential, "CFN_V1" + credential, "CFN_V1", "cfn_v1")) {
            for (String action : List.of("DescribeStackResource", "SignalResource", "DescribeStacks")) {
                request(spelling, action, name, "Box").get("/").then().statusCode(400)
                        .body("Error.Code", equalTo("IncompleteSignature"));
                given().header("Authorization", spelling).contentType("application/x-www-form-urlencoded")
                        .formParams(members(action, name, "Box")).post("/").then().statusCode(400)
                        .body("ErrorResponse.Error.Code", equalTo("IncompleteSignature"));
            }
        }

        String action = "Action=ListUsers&Version=2010-05-08";
        HttpClient http = HttpClient.newHttpClient();
        for (String path : List.of("/", "//", "/;a=b", "/?" + action)) {
            for (String type : List.of("application/x-www-form-urlencoded", "APPLICATION/X-WWW-FORM-URLENCODED",
                    "application/*", "*/*", "")) {
                HttpRequest.Builder post = HttpRequest.newBuilder(URI.create(
                                RestAssured.baseURI + ":" + RestAssured.port + path))
                        .header("Authorization", own).POST(HttpRequest.BodyPublishers.ofString(action));
                if (!type.isEmpty()) {
                    post.header("Content-Type", type);
                }
                HttpResponse<String> answer = http.send(post.build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(4, answer.statusCode() / 100, path + " as " + type + ": " + answer.body());
            }
        }
    }

    @Test
    void theAnswerIsXmlForARequestThatAsksForNoJson() {
        create(ACCOUNT, name, resources(BOX.formatted("ready", "")));
        String own = identity(ACCOUNT, instanceOf(name));

        Map<String, String> members = new HashMap<>(members("DescribeStackResource", name, "Box"));
        members.remove("ContentType");
        given().header("Authorization", own).queryParams(members).get("/").then().statusCode(200)
                .body("DescribeStackResourceResponse.DescribeStackResourceResult.StackResourceDetail.Metadata",
                        equalTo("{\"say\":\"ready\"}"));
        // The route the request is moved to checks it for itself.
        given().queryParams(members).get("/_cloudformation-instance").then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("IncompleteSignature"));
        given().header("Authorization", own).queryParams(members(
                "DescribeStackResource", name, "Missing")).get("/").then().statusCode(400)
                .body("Error.Code", equalTo("ValidationError"))
                .body("Error.Message", equalTo("Resource Missing does not exist for stack " + name));
    }

    private static String resources(String resources) {
        return "{\"Resources\": {" + resources + "}}";
    }

    private static Map<String, String> members(String action, String stack, String resource) {
        return Map.of("Action", action, "Version", "2010-05-15", "ContentType", "JSON", "StackName", stack,
                "LogicalResourceId", resource, "UniqueId", "one", "Status", "SUCCESS");
    }

    private static RequestSpecification request(String identity, String action, String stack, String resource) {
        return given().accept("application/json").header("Authorization", identity)
                .queryParams(members(action, stack, resource));
    }

    private static ValidatableResponse read(String identity, String stack, String resource) {
        return request(identity, "DescribeStackResource", stack, resource).get("/").then();
    }

    private static ValidatableResponse signal(String identity, String stack, String status) {
        Map<String, String> members = new HashMap<>(members("SignalResource", stack, "Box"));
        members.put("Status", status);
        return given().accept("application/json").header("Authorization", identity).queryParams(members).get("/")
                .then();
    }

    /** That the request is refused, and the message it is refused with. */
    private static String refused(ValidatableResponse answer) {
        return answer.statusCode(403).contentType("application/json").body("Error.Code", equalTo("AccessDenied"))
                .extract().path("Error.Message");
    }

    /** The header cfn-init and its siblings make of what the instance's metadata service gives. */
    private String identity(String account, String instanceId) {
        String document = document(account, instanceId);
        return "CFN_V1 " + encoded(document) + ":" + signatures.of(document);
    }

    private String document(String account, String instanceId) {
        return Ec2MetadataServer.instanceIdentityDocument(
                ec2.findInstanceForAccount(account, REGION, instanceId).orElseThrow(), account, "us-east-1a");
    }

    private static String encoded(String document) {
        return Base64.getEncoder().encodeToString(document.getBytes(StandardCharsets.UTF_8));
    }

    private static String field(String document, String name) {
        return document.split("\"" + name + "\" : \"")[1].split("\"")[0];
    }

    /** The one instance of a stack, or of its group, once EC2 knows it. */
    private String instanceOf(String stack) {
        Ec2Client client = client(ACCOUNT, Ec2Client.builder());
        return await().until(() -> client.describeInstances(request -> request.filters(
                        Filter.builder().name("tag:aws:cloudformation:stack-name").values(stack).build(),
                        Filter.builder().name("instance-state-name").values("pending", "running").build()))
                .reservations().stream().flatMap(reservation -> reservation.instances().stream())
                .map(Instance::instanceId).toList(), instances -> instances.size() == 1).getFirst();
    }

    /** An instance of no stack. */
    private String launch() {
        String id = client(ACCOUNT, Ec2Client.builder()).runInstances(request -> request
                .imageId("ami-amazonlinux2023").instanceType("t3.micro").minCount(1).maxCount(1))
                .instances().getFirst().instanceId();
        terminateAfterwards(ACCOUNT, id);
        return id;
    }

    private void terminateAfterwards(String account, String instanceId) {
        Ec2Client client = client(account, Ec2Client.builder());
        cleanup.register(() -> client.terminateInstances(request -> request.instanceIds(instanceId)));
    }

    /** Creates the stack and returns its ID. */
    private String create(String account, String stack, String template) {
        start(account, stack, template);
        return CfnStackWaits.awaitStatus(client(account, CloudFormationClient.builder()), stack, "CREATE_COMPLETE")
                .stackId();
    }

    private void start(String account, String stack, String template) {
        CloudFormationClient client = client(account, CloudFormationClient.builder());
        String stackId = client.createStack(request -> request.stackName(stack).templateBody(template)).stackId();
        cleanup.register(() -> CfnStackWaits.deleteStack(client, stackId));
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(
            String account, B builder) {
        C client = AwsTestClients.create(builder, account, Region.US_EAST_1);
        cleanup.register(client::close);
        return client;
    }
}

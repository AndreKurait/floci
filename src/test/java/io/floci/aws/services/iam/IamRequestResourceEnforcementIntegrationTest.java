package io.floci.aws.services.iam;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JacksonExceptions;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.organizations.ManagedPolicyArns;
import io.floci.aws.services.redshift.TempCredential;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CloudTrailRequests;
import io.floci.aws.testing.CostAndUsageReportFixtures;
import io.floci.aws.testing.DataExportFixtures;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RedshiftServerlessRuntimeMocks;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.Route53ResolverRequests;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.path.json.config.JsonPathConfig;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.ApplicationAutoScalingException;
import software.amazon.awssdk.services.applicationautoscaling.model.PutScheduledActionRequest;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTargetAction;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.DeleteRegistryPolicyRequest;
import software.amazon.awssdk.services.ecr.model.RepositoryNotFoundException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.written;
import static io.floci.aws.testing.UniqueNames.Base36Nanos.suffix;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

/**
 * A request of a service whose ARNs the vendored table of request resources gives is checked on the resource it
 * names, the ARN its handler mints, so a grant scoped to the resource allows it, and the same grant refuses a
 * request naming another; a deny scoped to the resource holds. Without the table these were checked on {@code *}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamRequestResourceEnforcementIntegrationTest {

    private static final String ADMIN = "test";
    /**
     * The management account of the organization a test of Organizations makes, the account it invites, and an
     * account that is no party to the invitation.
     */
    private static final String ORGANIZATION_OWNER = "868686868686";
    private static final String INVITEE = "868686868699";
    private static final String BYSTANDER = "868686868697";
    /** The visibility a web ACL a test of WAF v2 makes is created and updated with: no samples, no metrics. */
    private static final String WAF_VISIBILITY = "\"VisibilityConfig\":{\"SampledRequestsEnabled\":false,"
            + "\"CloudWatchMetricsEnabled\":false,\"MetricName\":\"res\"}";
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String REPORT_BUCKET = "res-report-bucket";
    private static final String ELB = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT + ":";
    private static final String EVENTS = "arn:aws:events:" + REGION + ":" + ACCOUNT + ":";
    private static final String TARGETS = "arn:aws:application-autoscaling:" + REGION + ":" + ACCOUNT + ":scalable-target/";
    private static final String REDSHIFT = "arn:aws:redshift:" + REGION + ":" + ACCOUNT + ":";
    /** The X-Amz-Target prefix of ECS operations. */
    private static final String ECS_API = "AmazonEC2ContainerServiceV20141113.";
    /** The X-Amz-Target prefix of Network Firewall operations. */
    private static final String NFW_API = "NetworkFirewall_20201112.";
    private static final String WORKGROUPS = "arn:aws:redshift-serverless:" + REGION + ":" + ACCOUNT + ":workgroup/";
    /** The AWS Load Balancer Controller's create, tag-on-create and listener statements (its policy v2.14.0). */
    private static final String CONTROLLER_CREATE = "{\"Effect\":\"Allow\",\"Action\":[\"elasticloadbalancing:CreateLoadBalancer\","
            + "\"elasticloadbalancing:CreateTargetGroup\"],\"Resource\":\"*\","
            + "\"Condition\":{\"Null\":{\"aws:RequestTag/elbv2.k8s.aws/cluster\":\"false\"}}}";
    private static final String CONTROLLER_LISTENERS = "{\"Effect\":\"Allow\",\"Action\":[\"elasticloadbalancing:CreateListener\","
            + "\"elasticloadbalancing:DeleteListener\",\"elasticloadbalancing:CreateRule\",\"elasticloadbalancing:DeleteRule\"],"
            + "\"Resource\":\"*\"}";
    private static final String CONTROLLER_TAG_LISTENERS = "{\"Effect\":\"Allow\",\"Action\":[\"elasticloadbalancing:AddTags\","
            + "\"elasticloadbalancing:RemoveTags\"],\"Resource\":[\"arn:aws:elasticloadbalancing:*:*:listener/net/*/*/*\","
            + "\"arn:aws:elasticloadbalancing:*:*:listener/app/*/*/*\",\"arn:aws:elasticloadbalancing:*:*:listener-rule/net/*/*/*\","
            + "\"arn:aws:elasticloadbalancing:*:*:listener-rule/app/*/*/*\"]}";
    private static final String CONTROLLER_TAG_ON_CREATE = "{\"Effect\":\"Allow\",\"Action\":[\"elasticloadbalancing:AddTags\"],"
            + "\"Resource\":[\"arn:aws:elasticloadbalancing:*:*:targetgroup/*/*\",\"arn:aws:elasticloadbalancing:*:*:loadbalancer/net/*/*\","
            + "\"arn:aws:elasticloadbalancing:*:*:loadbalancer/app/*/*\"],\"Condition\":{\"StringEquals\":"
            + "{\"elasticloadbalancing:CreateAction\":[\"CreateTargetGroup\",\"CreateLoadBalancer\"]},"
            + "\"Null\":{\"aws:RequestTag/elbv2.k8s.aws/cluster\":\"false\"}}}";
    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();
    private static final String PASS = "{\\\"StartAt\\\":\\\"P\\\",\\\"States\\\":{\\\"P\\\":{\\\"Type\\\":\\\"Pass\\\",\\\"End\\\":true}}}";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** A serverless workgroup's PostgreSQL container is not needed to check a request on it, so none starts. */
    @InjectMock
    RedshiftServerlessRuntime runtime;

    /** ECR's backing registry is not needed to check a request on a repository's metadata, so none starts. */
    @InjectMock
    EcrRegistryManager ecrRegistry;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aTargetGroupIsCheckedOnItsArnAndANewOneOnItsName() {
        String name = "res-tg-" + suffix();
        String arn = admin("elasticloadbalancing").formParam("Action", "CreateTargetGroup").formParam("Version", "2015-12-01")
                .formParam("Name", name).formParam("Protocol", "HTTP").formParam("Port", "80")
                .formParam("TargetType", "ip").formParam("VpcId", "vpc-0a1b2c3d4e5f60718").post("/").then()
                .statusCode(200).extract()
                .path("CreateTargetGroupResponse.CreateTargetGroupResult.TargetGroups.member.TargetGroupArn");
        cleanup.register(() -> admin("elasticloadbalancing").formParam("Action", "DeleteTargetGroup")
                .formParam("Version", "2015-12-01").formParam("TargetGroupArn", arn).post("/"));
        assertEquals(arn.substring(0, arn.lastIndexOf('/')), "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT
                + ":targetgroup/" + name);

        User user = user("res-tg");
        user.policy(allowOn("elasticloadbalancing:ModifyTargetGroupAttributes", arn));
        modifyAttributes(user, arn).statusCode(200);
        refused(modifyAttributes(user, arn + "0"), "elasticloadbalancing:ModifyTargetGroupAttributes");

        // A new target group's id is the service's to mint, so a grant on its name covers it.
        String created = "res-new-" + suffix();
        user.policy(allowOn("elasticloadbalancing:CreateTargetGroup", "arn:aws:elasticloadbalancing:" + REGION + ":"
                + ACCOUNT + ":targetgroup/" + created + "/*"));
        refused(createTargetGroup(user, created + "-other"), "elasticloadbalancing:CreateTargetGroup");
        String createdArn = createTargetGroup(user, created).statusCode(200).extract()
                .path("CreateTargetGroupResponse.CreateTargetGroupResult.TargetGroups.member.TargetGroupArn");
        cleanup.register(() -> admin("elasticloadbalancing").formParam("Action", "DeleteTargetGroup")
                .formParam("Version", "2015-12-01").formParam("TargetGroupArn", createdArn).post("/"));
    }

    /**
     * An {@code elasticloadbalancing:ResourceTag} or {@code aws:ResourceTag} condition reads the tags Elastic Load
     * Balancing holds on the target group or the Classic Load Balancer a request names, as a tag call or the create
     * leaves them, so an allow on one team's tag lets the caller change that team's resources and not another's.
     */
    @Test
    void anElbResourceTagConditionReadsTheTagsOfTheTargetGroupAndTheClassicLoadBalancer() {
        String tagged = elbTargetGroup();
        String other = elbTargetGroup();
        admin("elasticloadbalancing").formParam("Action", "AddTags").formParam("Version", "2015-12-01")
                .formParam("ResourceArns.member.1", tagged).formParam("Tags.member.1.Key", "team")
                .formParam("Tags.member.1.Value", "data").post("/").then().statusCode(200);
        String taggedLoadBalancer = classicLoadBalancer("data");
        String otherLoadBalancer = classicLoadBalancer("web");

        User user = user("res-elb-team");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticloadbalancing:ModifyTargetGroupAttributes\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"elasticloadbalancing:ResourceTag/team\":"
                + "\"data\"}}},{\"Effect\":\"Allow\",\"Action\":\"elasticloadbalancing:ConfigureHealthCheck\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        modifyAttributes(user, tagged).statusCode(200);
        refused(modifyAttributes(user, other), "elasticloadbalancing:ModifyTargetGroupAttributes");
        configureHealthCheck(user, taggedLoadBalancer).statusCode(200);
        refused(configureHealthCheck(user, otherLoadBalancer), "elasticloadbalancing:ConfigureHealthCheck");
    }

    /**
     * A Query request's API is the {@code Version} its handler dispatches it by, its form's on a POST: one naming the
     * v2 version only in its URL runs as the classic API, so it is checked on the classic load balancer its
     * {@code LoadBalancerName} names, and a grant on a v2 load balancer's ARN does not delete that one.
     */
    @Test
    void aQueryRequestsApiIsTheVersionItsFormNames() {
        String name = classicLoadBalancer("data");
        String v2 = ELB + "loadbalancer/app/res-v2/0123456789abcdef";
        User user = user("res-elb-version");
        user.policy(allowOn("elasticloadbalancing:DeleteLoadBalancer", v2));
        refused(user.query("elasticloadbalancing", "DeleteLoadBalancer").queryParam("Version", "2015-12-01")
                .formParam("LoadBalancerName", name).formParam("LoadBalancerArn", v2).post("/").then(),
                "elasticloadbalancing:DeleteLoadBalancer");
        admin("elasticloadbalancing").formParam("Action", "DescribeLoadBalancers").formParam("Version", "2012-06-01")
                .formParam("LoadBalancerNames.member.1", name).post("/").then().statusCode(200)
                .body(containsString(name));
    }

    /** An IP target group an administrator creates, deleted after the test; its ARN. */
    private String elbTargetGroup() {
        String arn = admin("elasticloadbalancing").formParam("Action", "CreateTargetGroup")
                .formParam("Version", "2015-12-01").formParam("Name", "res-tg-team-" + suffix())
                .formParam("Protocol", "HTTP").formParam("Port", "80")
                .formParam("TargetType", "ip").formParam("VpcId", "vpc-0a1b2c3d4e5f60718").post("/").then()
                .statusCode(200).extract()
                .path("CreateTargetGroupResponse.CreateTargetGroupResult.TargetGroups.member.TargetGroupArn");
        cleanup.register(() -> admin("elasticloadbalancing").formParam("Action", "DeleteTargetGroup")
                .formParam("Version", "2015-12-01").formParam("TargetGroupArn", arn).post("/").then().statusCode(200));
        return arn;
    }

    /** A Classic Load Balancer an administrator creates, tagged with {@code team}, deleted after the test; its name. */
    private String classicLoadBalancer(String team) {
        String name = "res-clb-" + suffix();
        admin("elasticloadbalancing").formParam("Action", "CreateLoadBalancer").formParam("Version", "2012-06-01")
                .formParam("LoadBalancerName", name).formParam("Listeners.member.1.Protocol", "TCP")
                .formParam("Listeners.member.1.LoadBalancerPort", "443")
                .formParam("Listeners.member.1.InstancePort", "443").formParam("Tags.member.1.Key", "team").formParam("Tags.member.1.Value", team).post("/").then()
                .statusCode(200);
        cleanup.register(() -> admin("elasticloadbalancing").formParam("Action", "DeleteLoadBalancer")
                .formParam("Version", "2012-06-01").formParam("LoadBalancerName", name).post("/").then()
                .statusCode(200));
        return name;
    }

    private static ValidatableResponse configureHealthCheck(User user, String loadBalancerName) {
        return user.query("elasticloadbalancing", "ConfigureHealthCheck").formParam("Version", "2012-06-01")
                .formParam("LoadBalancerName", loadBalancerName).formParam("HealthCheck.Target", "TCP:443")
                .formParam("HealthCheck.Interval", "10").formParam("HealthCheck.Timeout", "3")
                .formParam("HealthCheck.HealthyThreshold", "2").formParam("HealthCheck.UnhealthyThreshold", "2")
                .post("/").then();
    }

    /**
     * The AWS Load Balancer Controller's policy creates on {@code *} with its cluster tag, and tags at creation only
     * a target group or an application or network load balancer, as {@code elasticloadbalancing:CreateAction}
     * says; these statements are the published policy's.
     */
    @Test
    void theLoadBalancerControllersPolicyCreatesTaggedTargetGroupsAndLoadBalancers() {
        User user = user("res-alb-controller");
        user.policy(CONTROLLER_CREATE + "," + CONTROLLER_TAG_ON_CREATE);
        String group = "res-ctl-" + suffix();
        String arn = tagged(user.query("elasticloadbalancing", "CreateTargetGroup").formParam("Version", "2015-12-01")
                .formParam("Name", group).formParam("Protocol", "HTTP").formParam("Port", "80")
                .formParam("TargetType", "ip").formParam("VpcId", "vpc-0a1b2c3d4e5f60718")).post("/").then()
                .statusCode(200).extract()
                .path("CreateTargetGroupResponse.CreateTargetGroupResult.TargetGroups.member.TargetGroupArn");
        cleanup.register(() -> admin("elasticloadbalancing").formParam("Action", "DeleteTargetGroup")
                .formParam("Version", "2015-12-01").formParam("TargetGroupArn", arn).post("/"));
        refused(createTargetGroup(user, group + "-untagged"), "elasticloadbalancing:CreateTargetGroup");

        // Authorized, a load balancer with no subnets is refused by Elastic Load Balancing, not by IAM.
        tagged(user.query("elasticloadbalancing", "CreateLoadBalancer").formParam("Version", "2015-12-01")
                .formParam("Name", "res-ctl-alb")).post("/").then().statusCode(400).body(containsString("ValidationError"));
        tagged(user.query("elasticloadbalancing", "CreateLoadBalancer").formParam("Version", "2015-12-01")
                .formParam("Name", "res-ctl-nlb").formParam("Type", "network")).post("/").then().statusCode(400)
                .body(containsString("ValidationError"));
        refused(user.query("elasticloadbalancing", "CreateLoadBalancer").formParam("Version", "2015-12-01")
                .formParam("Name", "res-ctl-untagged").post("/").then(), "elasticloadbalancing:CreateLoadBalancer");
    }

    /**
     * A listener's and a rule's tags go to the new listener and rule, so the controller's grant of {@code AddTags} on
     * listeners and rules covers a tagged {@code CreateListener} and {@code CreateRule}, which act on a load balancer
     * and a listener.
     */
    @Test
    void theLoadBalancerControllersPolicyCreatesTaggedListenersAndRules() {
        User user = user("res-alb-listener");
        user.policy(CONTROLLER_LISTENERS);
        refused(createListener(user), "elasticloadbalancing:AddTags");
        refused(createRule(user), "elasticloadbalancing:AddTags");

        // Authorized, a listener of no load balancer and a rule of no listener are refused by Elastic Load Balancing.
        user.policy(CONTROLLER_LISTENERS + "," + CONTROLLER_TAG_LISTENERS);
        createListener(user).statusCode(400).body(containsString("LoadBalancerNotFound"));
        createRule(user).statusCode(400).body(containsString("ListenerNotFound"));
    }

    /**
     * A request configuring a load balancer to use Amazon Cognito also needs {@code cognito-idp:DescribeUserPoolClient}
     * on each user pool its actions name, as the Application Load Balancers guide says; one naming none does not.
     */
    @ParameterizedTest
    @CsvSource({
            "CreateListener, LoadBalancerArn, loadbalancer/app/res-none/0123456789abcdef, DefaultActions, LoadBalancer",
            "ModifyListener, ListenerArn, listener/app/res-none/0123456789abcdef/0123456789abcdef, DefaultActions, Listener",
            "CreateRule, ListenerArn, listener/app/res-none/0123456789abcdef/0123456789abcdef, Actions, Listener",
            "ModifyRule, RuleArn, listener-rule/app/res-none/0123456789abcdef/0123456789abcdef/0123456789abcdef, Actions, "
                    + "Rule"})
    void aSignInWithAUserPoolNeedsTheCallersReadOfItsClient(String operation, String member, String resource,
                                                            String actions, String missing) {
        String describe = "cognito-idp:DescribeUserPoolClient";
        String pools = "arn:aws:cognito-idp:" + REGION + ":" + ACCOUNT + ":userpool/" + REGION + "_";
        String writes = allowOn("elasticloadbalancing:" + operation, "*");
        User user = user("res-sign-in");
        user.policy(writes);
        refused(signInWith(user, operation, member, ELB + resource, actions, List.of(pools + "one")), describe);
        // Authorized, a request on what does not exist is refused by Elastic Load Balancing.
        signInWith(user, operation, member, ELB + resource, actions, List.of())
                .statusCode(400).body(containsString(missing + "NotFound"));

        user.policy(writes + "," + allowOn(describe, pools + "one"));
        signInWith(user, operation, member, ELB + resource, actions, List.of(pools + "one"))
                .statusCode(400).body(containsString(missing + "NotFound"));
        refused(signInWith(user, operation, member, ELB + resource, actions, List.of(pools + "one", pools + "two")),
                describe);
    }

    /** A request whose actions sign users in with each of the user pools, and then answer themselves. */
    private static ValidatableResponse signInWith(User user, String operation, String member, String resource,
                                                  String actions, List<String> pools) {
        RequestSpecification request = user.query("elasticloadbalancing", operation).formParam("Version", "2015-12-01")
                .formParam(member, resource).formParam("Protocol", "HTTP").formParam("Port", "80")
                .formParam("Priority", "1").formParam("Conditions.member.1.Field", "path-pattern")
                .formParam("Conditions.member.1.Values.member.1", "/x");
        int number = 1;
        for (String pool : pools) {
            String action = actions + ".member." + number++ + ".";
            request.formParam(action + "Type", "authenticate-cognito")
                    .formParam(action + "AuthenticateCognitoConfig.UserPoolArn", pool)
                    .formParam(action + "AuthenticateCognitoConfig.UserPoolClientId", "client")
                    .formParam(action + "AuthenticateCognitoConfig.UserPoolDomain", "domain");
        }
        return request.formParam(actions + ".member." + number + ".Type", "fixed-response")
                .formParam(actions + ".member." + number + ".FixedResponseConfig.StatusCode", "200").post("/").then();
    }

    /**
     * A v2 {@code CreateLoadBalancer} of a {@code Type} outside the enum names no v2 load balancer for IAM to check,
     * and a v2 request is never read for the classic API's {@code LoadBalancerName}, which only a classic request has
     * (the table's rows name the API they are read for), so a grant on a classic load balancer's name does not create
     * a v2 one under another: the request is checked on {@code *} and refused.
     */
    @Test
    void aLoadBalancerOfATypeOutsideTheEnumIsNotCreatedUnderAnotherName() {
        String name = "res-protected-" + suffix();
        User user = user("res-lb-type");
        user.policy(allowOn("elasticloadbalancing:CreateLoadBalancer", ELB + "loadbalancer/res-allowed"));
        user.query("elasticloadbalancing", "CreateLoadBalancer").formParam("Version", "2015-12-01")
                .formParam("Name", name).formParam("Type", "other").formParam("LoadBalancerName", "res-allowed")
                .formParam("Subnets.member.1", "subnet-a").formParam("Subnets.member.2", "subnet-b").post("/").then()
                .statusCode(403).body(containsString("elasticloadbalancing:CreateLoadBalancer"));
        admin("elasticloadbalancing").formParam("Action", "DescribeLoadBalancers").formParam("Version", "2015-12-01")
                .post("/").then().statusCode(200).body(not(containsString(name)));
    }

    @Test
    void aStateMachineIsCheckedOnItsArnAndADenyOnItHolds() {
        String name = "res-sm-" + suffix();
        String arn = createStateMachine(name);
        assertEquals("arn:aws:states:" + REGION + ":" + ACCOUNT + ":stateMachine:" + name, arn);

        User user = user("res-sm");
        user.policy(allowOn("states:DescribeStateMachine", arn));
        describeStateMachine(user, arn).statusCode(200);
        refusedJson(describeStateMachine(user, arn + "-other"), "states:DescribeStateMachine");

        user.policy(allowOn("states:DescribeStateMachine", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"states:*\","
                + "\"Resource\":\"" + arn + "\"}");
        refusedJson(describeStateMachine(user, arn), "states:DescribeStateMachine");
    }

    /**
     * Over the Smithy RPC v2 route a request is checked for the operation its path dispatches, not one an
     * {@code X-Amz-Target} it carries names: a grant on one state machine allows describing it there, and a
     * request whose header names a create of that machine does not describe another.
     */
    @Test
    void aStateMachineIsCheckedForTheOperationTheRpcV2RouteDispatches() throws IOException {
        String allowedName = "res-rpc-" + suffix();
        String allowed = createStateMachine(allowedName);
        String other = createStateMachine("res-rpc-other-" + suffix());
        User user = user("res-rpc");
        user.policy(allowOn("states:DescribeStateMachine", allowed));
        user.cbor("states").body(CBOR_MAPPER.writeValueAsBytes(Map.of("stateMachineArn", allowed)))
                .post("/service/SFN/operation/DescribeStateMachine").then().statusCode(200);

        byte[] body = CBOR_MAPPER.writeValueAsBytes(Map.of("name", allowedName, "stateMachineArn", other));
        JsonNode error = CBOR_MAPPER.readTree(user.cbor("states")
                .header("X-Amz-Target", "AWSStepFunctions.CreateStateMachine").body(body)
                .post("/service/SFN/operation/DescribeStateMachine").then().statusCode(403).extract().asByteArray());
        assertEquals("AccessDeniedException", error.path("__type").asString());
        assertTrue(error.path("message").asString().contains("states:DescribeStateMachine"), error.toString());
    }

    /** The Local test-case suffix selects execution behavior; authorization still checks the underlying state machine. */
    @Test
    void aStateMachinesTestCaseIsCheckedOnTheMachineItRuns() {
        String arn = createStateMachine("res-tc-" + suffix());
        User user = user("res-tc");
        user.policy(allowOn("states:StartExecution", arn));
        startExecution(user, arn + "#").statusCode(200);

        user.policy(allowOn("states:StartExecution", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"states:StartExecution\","
                + "\"Resource\":\"" + arn + "\"}");
        refusedJson(startExecution(user, arn + "#"), "states:StartExecution");
    }

    /**
     * Step Functions checks a version or an alias on its state machine's ARN, so a grant on the state machine
     * allows describing its alias and starting it through either, and a deny on it holds for both.
     */
    @Test
    void aVersionOrAnAliasIsCheckedOnItsStateMachine() {
        String arn = createStateMachine("res-alias-" + suffix());
        String version = publishVersion(arn);
        String alias = createAlias(ADMIN, version).statusCode(200)
                .extract().path("stateMachineAliasArn");
        assertEquals(arn + ":PROD", alias);

        User user = user("res-alias");
        user.policy(allowOn("states:DescribeStateMachineAlias", arn) + "," + allowOn("states:StartExecution", arn));
        user.json("states", "AWSStepFunctions.DescribeStateMachineAlias", "1.0")
                .body("{\"stateMachineAliasArn\":\"" + alias + "\"}").post("/").then().statusCode(200);
        startExecution(user, alias).statusCode(200);
        startExecution(user, version).statusCode(200);

        user.policy(allowOn("states:StartExecution", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"states:StartExecution\","
                + "\"Resource\":\"" + arn + "\"}");
        refusedJson(startExecution(user, alias), "states:StartExecution");
        refusedJson(startExecution(user, version), "states:StartExecution");
    }

    /**
     * An alias is created on the state machine its routing configuration's versions are of, so a grant on that
     * machine allows it and one on another does not.
     */
    @Test
    void anAliasIsCreatedOnTheStateMachineItsVersionsAreOf() {
        String arn = createStateMachine("res-new-alias-" + suffix());
        String version = publishVersion(arn);
        User user = user("res-new-alias");
        user.policy(allowOn("states:CreateStateMachineAlias", arn + "-other"));
        refusedJson(createAlias(user.accessKeyId(), version), "states:CreateStateMachineAlias");
        user.policy(allowOn("states:CreateStateMachineAlias", arn));
        createAlias(user.accessKeyId(), version).statusCode(200);
    }

    /**
     * Publishing a version through CreateStateMachine's or UpdateStateMachine's {@code publish} also needs
     * {@code states:PublishStateMachineVersion}, as the developer guide says; a request not publishing, or setting it
     * to false, does not.
     */
    @Test
    void publishingThroughACreateOrAnUpdateNeedsPublishStateMachineVersion() {
        String name = "res-publish-" + suffix();
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", name + "-role",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"lambda:*\","
                        + "\"Resource\":\"*\"}]}");
        User user = user("res-publish");
        String allowed = allowOn("states:CreateStateMachine", "*") + "," + allowOn("states:UpdateStateMachine", "*")
                + "," + allowOn("iam:PassRole", role);
        user.policy(allowed);
        refusedJson(writeStateMachine(user, "CreateStateMachine",
                "\"name\":\"" + name + "\",\"roleArn\":\"" + role + "\"", true), "states:PublishStateMachineVersion");
        String arn = writeStateMachine(user, "CreateStateMachine",
                "\"name\":\"" + name + "\",\"roleArn\":\"" + role + "\"", false).statusCode(200)
                .extract().path("stateMachineArn");
        cleanup.register(() -> admin("states").header("X-Amz-Target", "AWSStepFunctions.DeleteStateMachine")
                .contentType("application/x-amz-json-1.0").body("{\"stateMachineArn\":\"" + arn + "\"}").post("/"));
        refusedJson(writeStateMachine(user, "UpdateStateMachine", "\"stateMachineArn\":\"" + arn + "\"", true),
                "states:PublishStateMachineVersion");
        writeStateMachine(user, "UpdateStateMachine", "\"stateMachineArn\":\"" + arn + "\"", false).statusCode(200);

        user.policy(allowed + "," + allowOn("states:PublishStateMachineVersion", arn));
        writeStateMachine(user, "UpdateStateMachine", "\"stateMachineArn\":\"" + arn + "\"", true).statusCode(200)
                .body("stateMachineVersionArn", startsWith(arn + ":"));
    }

    /**
     * {@code states:StateMachineQualifier} holds the version number or alias name a state machine's ARN ends in, as
     * the developer guide's example denies DescribeStateMachine with an alias {@code PROD} or the version {@code 1}
     * and not with the state machine's own ARN; and, writing an alias, its name and every version it routes to, so a
     * grant listing the name alone does not allow it.
     */
    @Test
    void aQualifierConditionHoldsTheVersionOrAliasARequestNames() {
        String arn = createStateMachine("res-qualifier-" + suffix());
        String version = publishVersion(arn);
        String number = version.substring(version.lastIndexOf(':') + 1);
        User user = user("res-qualifier");
        user.policy(allowOn("states:DescribeStateMachine", arn) + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"states:DescribeStateMachine\",\"Resource\":\"" + arn + "\",\"Condition\":{"
                + "\"ForAnyValue:StringEquals\":{\"states:StateMachineQualifier\":[\"PROD\",\"" + number + "\"]}}}");
        refusedJson(describeStateMachine(user, version), "states:DescribeStateMachine");
        describeStateMachine(user, arn).statusCode(200);

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"states:CreateStateMachineAlias\",\"Resource\":\"" + arn
                + "\",\"Condition\":{\"ForAllValues:StringEquals\":{\"states:StateMachineQualifier\":[\"PROD\"]}}}");
        refusedJson(createAlias(user.accessKeyId(), version), "states:CreateStateMachineAlias");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"states:CreateStateMachineAlias\",\"Resource\":\"" + arn
                + "\",\"Condition\":{\"ForAllValues:StringEquals\":{\"states:StateMachineQualifier\":[\"PROD\",\""
                + number + "\"]}}}");
        String alias = createAlias(user.accessKeyId(), version).statusCode(200).extract().path("stateMachineAliasArn");

        user.policy(allowOn("states:DescribeStateMachine", arn) + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"states:DescribeStateMachine\",\"Resource\":\"" + arn + "\",\"Condition\":{"
                + "\"ForAnyValue:StringEquals\":{\"states:StateMachineQualifier\":[\"PROD\"]}}}");
        refusedJson(describeStateMachine(user, alias), "states:DescribeStateMachine");
        describeStateMachine(user, version).statusCode(200);
    }

    /** {@code SetRulePriorities} is checked on the rules its priorities name. */
    @Test
    void rulePrioritiesAreCheckedOnTheRulesTheyName() {
        String rule = ELB + "listener-rule/app/res-none/0123456789abcdef/0123456789abcdef/0123456789abcdef";
        User user = user("res-priorities");
        user.policy(allowOn("elasticloadbalancing:SetRulePriorities", rule));
        setRulePriority(user, rule).statusCode(400).body(containsString("RuleNotFound"));
        refused(setRulePriority(user, rule.replace("0123456789abcdef/0123456789abcdef/0123456789abcdef",
                "0123456789abcdef/0123456789abcdef/fedcba9876543210")), "elasticloadbalancing:SetRulePriorities");
    }

    /**
     * An EventBridge rule is checked on the rule its request names, on the event bus it names by name or ARN, or on
     * the default one when it names none, whose rules have no bus in their ARN, as EventBridge mints them.
     */
    @Test
    void aRuleIsCheckedOnTheEventBusItsRequestNames() {
        String bus = "res-bus-" + suffix();
        String name = "res-rule-" + suffix();
        admin("events").header("X-Amz-Target", "AWSEvents.CreateEventBus").contentType("application/x-amz-json-1.1")
                .body("{\"Name\":\"" + bus + "\"}").post("/").then().statusCode(200);
        cleanup.register(() -> admin("events").header("X-Amz-Target", "AWSEvents.DeleteEventBus")
                .contentType("application/x-amz-json-1.1").body("{\"Name\":\"" + bus + "\"}").post("/"));
        String custom = putRule(name, ",\"EventBusName\":\"" + bus + "\"");
        String onDefault = putRule(name, "");
        assertEquals(EVENTS + "rule/" + bus + "/" + name, custom);
        assertEquals(EVENTS + "rule/" + name, onDefault);

        User user = user("res-rule");
        user.policy(allowOn("events:DescribeRule", custom));
        describeRule(user, name, ",\"EventBusName\":\"" + bus + "\"").statusCode(200);
        describeRule(user, name, ",\"EventBusName\":\"" + EVENTS + "event-bus/" + bus + "\"").statusCode(200);
        refusedJson(describeRule(user, name, ""), "events:DescribeRule");

        user.policy(allowOn("events:DescribeRule", onDefault));
        describeRule(user, name, "").statusCode(200);
        describeRule(user, name, ",\"EventBusName\":\"default\"").statusCode(200);
        refusedJson(describeRule(user, name, ",\"EventBusName\":\"" + bus + "\""), "events:DescribeRule");
    }

    /**
     * A bus ARN leaving its account and Region empty names the caller's bus, and a null bus the default one, as the
     * handler reads them, so a deny on the caller's rules holds.
     */
    @Test
    void aDenyHoldsOnTheRuleOfTheBusTheHandlerActsOn() {
        String bus = "res-bus-" + suffix();
        String name = "res-rule-" + suffix();
        admin("events").header("X-Amz-Target", "AWSEvents.CreateEventBus").contentType("application/x-amz-json-1.1")
                .body("{\"Name\":\"" + bus + "\"}").post("/").then().statusCode(200);
        cleanup.register(() -> admin("events").header("X-Amz-Target", "AWSEvents.DeleteEventBus")
                .contentType("application/x-amz-json-1.1").body("{\"Name\":\"" + bus + "\"}").post("/"));
        String custom = putRule(name, ",\"EventBusName\":\"" + bus + "\"");
        String onDefault = putRule(name, "");
        String noAccount = ",\"EventBusName\":\"arn:aws:events:::event-bus/" + bus + "\"";

        User user = user("res-rule-deny");
        user.policy(allowOn("events:DescribeRule", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"events:DescribeRule\","
                + "\"Resource\":[\"" + custom + "\",\"" + onDefault + "\"]}");
        refusedJson(describeRule(user, name, noAccount), "events:DescribeRule");
        refusedJson(describeRule(user, name, ",\"EventBusName\":null"), "events:DescribeRule");
        describeRule(user, name + "-other", noAccount).statusCode(400).body(containsString("ValidationException"));
        describeRule(user, name + "-other", ",\"EventBusName\":null").statusCode(400)
                .body(containsString("ResourceNotFoundException"));
    }

    /**
     * A connection or an API destination named by its name is checked on the ARN EventBridge stored it under, which
     * follows the name with the id it minted, so a grant on that ARN or on {@code <name>/*} allows it, one on the
     * name alone does not, and a deny on that ARN holds.
     */
    @Test
    void aConnectionNamedByItsNameIsCheckedOnTheArnItWasMintedUnder() {
        String name = "res-conn-" + suffix();
        String connection = admin("events").header("X-Amz-Target", "AWSEvents.CreateConnection")
                .contentType("application/x-amz-json-1.1").body("{\"Name\":\"" + name + "\",\"AuthorizationType\":\"API_KEY\","
                        + "\"AuthParameters\":{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"k\",\"ApiKeyValue\":\"v\"}}}")
                .post("/").then().statusCode(200).extract().path("ConnectionArn");
        cleanup.register(() -> admin("events").header("X-Amz-Target", "AWSEvents.DeleteConnection")
                .contentType("application/x-amz-json-1.1").body("{\"Name\":\"" + name + "\"}").post("/"));
        String destination = admin("events").header("X-Amz-Target", "AWSEvents.CreateApiDestination")
                .contentType("application/x-amz-json-1.1").body("{\"Name\":\"" + name + "\",\"ConnectionArn\":\""
                        + connection + "\",\"InvocationEndpoint\":\"https://example.com/hook\",\"HttpMethod\":\"POST\"}")
                .post("/").then().statusCode(200).extract().path("ApiDestinationArn");
        cleanup.register(() -> admin("events").header("X-Amz-Target", "AWSEvents.DeleteApiDestination")
                .contentType("application/x-amz-json-1.1").body("{\"Name\":\"" + name + "\"}").post("/"));
        assertTrue(connection.startsWith(EVENTS + "connection/" + name + "/"), connection);
        assertTrue(destination.startsWith(EVENTS + "api-destination/" + name + "/"), destination);

        User user = user("res-conn");
        user.policy(allowOn("events:DescribeConnection", connection));
        describeByName(user, "DescribeConnection", name).statusCode(200);
        user.policy(allowOn("events:DescribeConnection", EVENTS + "connection/" + name + "/*"));
        describeByName(user, "DescribeConnection", name).statusCode(200);
        user.policy(allowOn("events:DescribeConnection", EVENTS + "connection/" + name));
        refusedJson(describeByName(user, "DescribeConnection", name), "events:DescribeConnection");
        user.policy(allowOn("events:DescribeConnection", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"events:DescribeConnection\",\"Resource\":\"" + connection + "\"}");
        refusedJson(describeByName(user, "DescribeConnection", name), "events:DescribeConnection");
        user.policy(allowOn("events:DescribeApiDestination", destination));
        describeByName(user, "DescribeApiDestination", name).statusCode(200);
        refusedJson(describeByName(user, "DescribeApiDestination", name + "-other"), "events:DescribeApiDestination");
    }

    /** A request naming no event bus describes the default one, so it is checked on that bus. */
    @Test
    void anEventBusRequestNamingNoneIsCheckedOnTheDefaultOne() {
        User user = user("res-default-bus");
        user.policy(allowOn("events:DescribeEventBus", EVENTS + "event-bus/default"));
        user.json("events", "AWSEvents.DescribeEventBus", "1.1").body("{}").post("/").then().statusCode(200);
        refusedJson(user.json("events", "AWSEvents.DescribeEventBus", "1.1").body("{\"Name\":\"res-other\"}").post("/")
                .then(), "events:DescribeEventBus");
    }

    /**
     * Publishing is authorized on the bus of every entry, the one it names by name or ARN or the default one when
     * it names none, so a grant on one bus refuses a batch with an entry for another, and a deny on one bus holds
     * however many entries go elsewhere.
     */
    @Test
    void eachEventIsCheckedOnTheBusItsEntryNames() {
        String bus = "res-bus-" + suffix();
        admin("events").header("X-Amz-Target", "AWSEvents.CreateEventBus").contentType("application/x-amz-json-1.1")
                .body("{\"Name\":\"" + bus + "\"}").post("/").then().statusCode(200);
        cleanup.register(() -> admin("events").header("X-Amz-Target", "AWSEvents.DeleteEventBus")
                .contentType("application/x-amz-json-1.1").body("{\"Name\":\"" + bus + "\"}").post("/"));
        String byName = ",\"EventBusName\":\"" + bus + "\"";
        String byArn = ",\"EventBusName\":\"" + EVENTS + "event-bus/" + bus + "\"";

        User user = user("res-put-events");
        user.policy(allowOn("events:PutEvents", EVENTS + "event-bus/" + bus));
        putEvents(user, byName, byArn).statusCode(200).body("FailedEntryCount", equalTo(0));
        refusedJson(putEvents(user, byName, ""), "events:PutEvents");
        refusedJson(putEvents(user, ""), "events:PutEvents");
        user.policy(allowOn("events:PutEvents", EVENTS + "event-bus/" + bus) + ","
                + allowOn("events:PutEvents", EVENTS + "event-bus/default"));
        putEvents(user, byName, "").statusCode(200).body("FailedEntryCount", equalTo(0));

        user.policy(allowOn("events:PutEvents", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"events:PutEvents\","
                + "\"Resource\":\"" + EVENTS + "event-bus/" + bus + "\"}");
        refusedJson(putEvents(user, "", "", byArn), "events:PutEvents");
        putEvents(user, "", ",\"EventBusName\":null").statusCode(200).body("FailedEntryCount", equalTo(0));
    }

    /**
     * EventBridge V2 is authorized as the same {@code events} actions, on the bus or subscriber its request's ARN
     * names: a grant on one V2 bus publishes to it and to no other, the default bus never standing in for it, a deny
     * on it holds, a subscriber is checked on its own ARN rather than {@code *}, and a new bus on its name.
     */
    @Test
    void anEventBridgeV2RequestIsCheckedOnTheBusOrSubscriberItsArnNames() throws IOException {
        String bus = createEventBusV2("res-v2-" + suffix());
        String other = createEventBusV2("res-v2-other-" + suffix());
        User user = user("res-v2");

        user.policy(allowOn("events:PutEvents", bus));
        eventsV2(user, "PutEvents", putEventsV2(bus)).statusCode(200).body(not(containsString("ErrorCode")));
        refusedEventsV2(eventsV2(user, "PutEvents", putEventsV2(other)));
        user.policy(allowOn("events:PutEvents", EVENTS + "event-bus/default"));
        refusedEventsV2(eventsV2(user, "PutEvents", putEventsV2(bus)));
        user.policy(allowOn("events:PutEvents", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"events:PutEvents\","
                + "\"Resource\":\"" + bus + "\"}");
        refusedEventsV2(eventsV2(user, "PutEvents", putEventsV2(bus)));
        eventsV2(user, "PutEvents", putEventsV2(other)).statusCode(200);

        user.policy(allowOn("events:PutRawEvents", bus));
        eventsV2(user, "PutRawEvents", putRawEventsV2(bus)).statusCode(200).body(not(containsString("ErrorCode")));
        refusedEventsV2(eventsV2(user, "PutRawEvents", putRawEventsV2(other)));
        refusedEventsV2(eventsV2(user, "PutEvents", putEventsV2(bus)));
        user.policy(allowOn("events:PutEvents", bus));
        refusedEventsV2(eventsV2(user, "PutRawEvents", putRawEventsV2(bus)));

        String subscriber = EVENTS + "subscriber/res-v2-sub/" + suffix();
        user.policy(allowOn("events:DescribeSubscriber", subscriber));
        eventsV2(user, "DescribeSubscriber", Map.of("SubscriberArn", subscriber)).statusCode(404)
                .body(containsString("ResourceNotFoundException"));
        refusedEventsV2(eventsV2(user, "DescribeSubscriber", Map.of("SubscriberArn", subscriber + "0")));

        String created = "res-v2-new-" + suffix();
        user.policy(allowOn("events:CreateEventBus", EVENTS + "event-busv2/" + created + "/*"));
        refusedEventsV2(eventsV2(user, "CreateEventBus", Map.of("Name", created + "-other", "ClientToken", suffix())));
        String createdArn = CBOR_MAPPER.readTree(eventsV2(user, "CreateEventBus",
                Map.of("Name", created, "ClientToken", suffix())).statusCode(200).extract().asByteArray())
                .path("EventBusArn").asString();
        cleanup.register(() -> deleteEventBusV2(createdArn));
        assertTrue(createdArn.startsWith(EVENTS + "event-busv2/" + created + "/"), createdArn);

        // A subscriber's tags are checked on the subscriber it makes, not on the bus it names.
        String tagged = "res-v2-tagged-" + suffix();
        String role = "arn:aws:iam::" + ACCOUNT + ":role/res-v2-delivery";
        user.policy(allowOn("iam:PassRole", role) + "," + allowOn("events:CreateSubscriber", bus) + ","
                + allowOn("events:CreateSubscriber", EVENTS + "subscriber/" + tagged + "/*") + ","
                + allowOn("events:TagResource", EVENTS + "subscriber/*"));
        Map<String, Object> subscriberRequest = Map.of("Name", tagged, "EventBusArn", bus,
                "InvokeConfiguration", Map.of("TargetArn", "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":res-v2-queue",
                        "RoleArn", role),
                "Tags", Map.of("team", "orders"));
        String subscriberArn = CBOR_MAPPER.readTree(eventsV2(user, "CreateSubscriber", subscriberRequest)
                .statusCode(200).extract().asByteArray()).path("SubscriberArn").asString();
        cleanup.register(() -> deleteSubscriberV2(subscriberArn));
        user.policy(allowOn("iam:PassRole", role) + "," + allowOn("events:CreateSubscriber", bus) + ","
                + allowOn("events:CreateSubscriber", EVENTS + "subscriber/*") + ","
                + allowOn("events:TagResource", bus));
        refusedEventsV2(eventsV2(user, "CreateSubscriber", Map.of("Name", tagged + "-other", "EventBusArn", bus,
                "InvokeConfiguration", subscriberRequest.get("InvokeConfiguration"), "Tags", Map.of("team", "orders"))));

        // An EventBridge request adding the ARN of a V2 bus the caller may delete is still checked on its own bus.
        String locked = "res-v1-locked-" + suffix();
        admin("events").header("X-Amz-Target", "AWSEvents.CreateEventBus").contentType("application/x-amz-json-1.1")
                .body("{\"Name\":\"" + locked + "\"}").post("/").then().statusCode(200);
        cleanup.register(() -> admin("events").header("X-Amz-Target", "AWSEvents.DeleteEventBus")
                .contentType("application/x-amz-json-1.1").body("{\"Name\":\"" + locked + "\"}").post("/"));
        user.policy(allowOn("events:DeleteEventBus", bus) + "," + allowOn("events:DescribeEventBus", bus));
        for (String operation : List.of("DeleteEventBus", "DescribeEventBus")) {
            refusedJson(user.json("events", "AWSEvents." + operation, "1.1")
                    .body("{\"Name\":\"" + locked + "\",\"EventBusArn\":\"" + bus + "\"}").post("/").then(),
                    "events:" + operation);
        }
        admin("events").header("X-Amz-Target", "AWSEvents.DescribeEventBus").contentType("application/x-amz-json-1.1")
                .body("{\"Name\":\"" + locked + "\"}").post("/").then().statusCode(200);
    }

    @Test
    void aUserPoolIsCheckedOnTheArnItsIdNames() {
        String id = userPool(null);
        String arn = admin("cognito-idp").header("X-Amz-Target", "AWSCognitoIdentityProviderService.DescribeUserPool")
                .contentType("application/x-amz-json-1.1").body("{\"UserPoolId\":\"" + id + "\"}")
                .post("/").then().statusCode(200).extract().path("UserPool.Arn");
        assertEquals("arn:aws:cognito-idp:" + REGION + ":" + ACCOUNT + ":userpool/" + id, arn);

        User user = user("res-pool");
        user.policy(allowOn("cognito-idp:DescribeUserPool", arn));
        describeUserPool(user, id).statusCode(200);
        refusedJson(describeUserPool(user, id + "x"), "cognito-idp:DescribeUserPool");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Cognito holds on the user pool a request names by its id, as
     * a tag call leaves them, so an allow on one team's tag lets the caller describe that team's pool and not
     * another's.
     */
    @Test
    void aCognitoResourceTagConditionReadsTheTagsOfTheUserPool() {
        String tagged = userPool("{\"team\":\"web\"}");
        String other = userPool("{\"team\":\"web\"}");
        adminJson("cognito-idp", "AWSCognitoIdentityProviderService.TagResource").body("{\"ResourceArn\":\""
                + "arn:aws:cognito-idp:" + REGION + ":" + ACCOUNT + ":userpool/" + tagged
                + "\",\"Tags\":{\"team\":\"data\"}}").post("/").then().statusCode(200);

        User user = user("res-pool-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"cognito-idp:DescribeUserPool\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        describeUserPool(user, tagged).statusCode(200);
        refusedJson(describeUserPool(user, other), "cognito-idp:DescribeUserPool");
    }

    /** The id of a user pool an administrator creates, with the {@code tags} object if any, deleted afterwards. */
    private String userPool(String tags) {
        String id = adminJson("cognito-idp", "AWSCognitoIdentityProviderService.CreateUserPool")
                .body("{\"PoolName\":\"res-pool-" + suffix() + "\"" + (tags == null ? "" : ",\"UserPoolTags\":" + tags)
                        + "}").post("/").then().statusCode(200).extract().path("UserPool.Id");
        cleanup.register(() -> adminJson("cognito-idp", "AWSCognitoIdentityProviderService.DeleteUserPool")
                .body("{\"UserPoolId\":\"" + id + "\"}").post("/"));
        return id;
    }

    /**
     * A key is named by its id or by an alias, and an alias names the key it points at, so a request naming a key by
     * an alias is checked on the key the alias names, as the handler resolves it: a grant on that key allows it, a
     * grant on the alias alone does not, and a deny on the key holds.
     */
    @Test
    void aKeyNamedByAnAliasIsCheckedOnTheKeyTheAliasNames() {
        String key = createPaymentKey();
        String alias = "alias/res-card-" + suffix();
        createPaymentAlias(alias, key).statusCode(200);

        User user = user("res-key");
        user.policy(allowOn("payment-cryptography:GetKey", key));
        getPaymentKey(user, alias).statusCode(200);
        getPaymentKey(user, key).statusCode(200);
        refusedJson(getPaymentKey(user, "alias/res-other-" + suffix()), "payment-cryptography:GetKey");

        user.policy(allowOn("payment-cryptography:GetKey", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"payment-cryptography:GetKey\",\"Resource\":\"" + key + "\"}");
        refusedJson(getPaymentKey(user, alias), "payment-cryptography:GetKey");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Payment Cryptography holds on the key a request names, so an
     * allow on one team's tag lets the caller read that team's key and not another's.
     */
    @Test
    void aPaymentCryptographyResourceTagConditionReadsTheTagsOfTheKey() {
        String tagged = taggedPaymentKey("data");
        String other = taggedPaymentKey("web");

        User user = user("res-key-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"payment-cryptography:GetKey\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        getPaymentKey(user, tagged).statusCode(200);
        refusedJson(getPaymentKey(user, other), "payment-cryptography:GetKey");
    }

    /** A Payment Cryptography key an administrator creates and tags with the team; its ARN. */
    private String taggedPaymentKey(String team) {
        String key = createPaymentKey();
        admin("payment-cryptography").header("X-Amz-Target", "PaymentCryptographyControlPlane.TagResource")
                .contentType("application/x-amz-json-1.0").body("{\"ResourceArn\":\"" + key
                        + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"" + team + "\"}]}")
                .post("/").then().statusCode(200);
        return key;
    }

    /**
     * A tagging request names its key by the ARN of one, as the reference takes it there, so a request naming it by
     * its id names no key for the check and is refused: a deny on the key is not skipped by naming it another way.
     */
    @Test
    void aTaggingRequestNamesItsKeyByItsArn() {
        String key = createPaymentKey();
        String id = key.substring(key.lastIndexOf('/') + 1);

        User user = user("res-key-tag");
        user.policy(allowOn("payment-cryptography:TagResource", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"payment-cryptography:TagResource\",\"Resource\":\"" + key + "\"}");
        // The key's own ARN is checked on the key, and the deny holds.
        refusedJson(tagPaymentKey(user, key), "payment-cryptography:TagResource");
        // Its id names no ARN for the check, so the request is refused rather than tagging the denied key.
        tagPaymentKey(user, id).statusCode(400).body(containsString("ValidationException"));
        admin("payment-cryptography").header("X-Amz-Target", "PaymentCryptographyControlPlane.ListTagsForResource")
                .contentType("application/x-amz-json-1.0").body("{\"ResourceArn\":\"" + key + "\"}")
                .post("/").then().statusCode(200).body("Tags", hasSize(0));
    }

    /** A repository is checked on the ARN its name gives, whether or not it exists. */
    @Test
    void aRepositoryIsCheckedOnTheArnItsNameGives() {
        String name = "res-repo-" + suffix();
        User user = user("res-repo");
        user.policy(allowOn("ecr:DescribeRepositories", "arn:aws:ecr:" + REGION + ":" + ACCOUNT + ":repository/" + name));
        describeRepositories(user, name).statusCode(400).body(containsString("RepositoryNotFoundException"));
        refusedJson(describeRepositories(user, name + "-other"), "ecr:DescribeRepositories");
    }

    /**
     * A list given as one name names no repository, as ECR's handler then lists every one, so a grant on that
     * repository alone does not allow it.
     */
    @Test
    void aRepositoryListGivenAsOneNameNamesNone() {
        String name = "res-repo-" + suffix();
        User user = user("res-repo-list");
        user.policy(allowOn("ecr:DescribeRepositories", "arn:aws:ecr:" + REGION + ":" + ACCOUNT + ":repository/" + name));
        refusedJson(describeRepositoriesWith(user, "{\"repositoryNames\":\"" + name + "\"}"), "ecr:DescribeRepositories");
    }

    /**
     * A repository is checked in the registry the request's {@code registryId} selects, the one ECR acts in. That
     * registry is another account's, so the policy its repository holds must allow the caller too, as it must on AWS.
     */
    @Test
    void aRepositoryIsCheckedInTheRegistryItsRequestNames() {
        String name = "res-repo-" + suffix();
        String other = "111122223333";
        String arn = "arn:aws:ecr:" + REGION + ":" + other + ":repository/" + name;
        String request = "{\"registryId\":\"" + other + "\",\"repositoryNames\":[\"" + name + "\"]}";
        User user = user("res-repo-registry");
        user.policy(allowOn("ecr:DescribeRepositories", arn));
        refusedJson(describeRepositoriesWith(user, request), "ecr:DescribeRepositories");
        when(ecrRegistry.internalRepoName(other, REGION, name)).thenReturn(other + "/" + REGION + "/" + name);
        when(ecrRegistry.getRepositoryUri(other, REGION, name)).thenReturn("registry.example.test/" + name);
        refusedJson(describeRepositories(user, name), "ecr:DescribeRepositories");
        String missing = "{\"registryId\":\"" + other + "\",\"repositoryNames\":[\"" + name + "-missing\"]}";
        user.policy(allowOn("ecr:DescribeRepositories", "arn:aws:ecr:" + REGION + ":" + other + ":repository/*"));
        // A repository the registry does not hold has no policy either, so the owner's side allows nothing.
        refusedJson(describeRepositoriesWith(user, missing).body(containsString("because no resource-based policy "
                + "allows")), "ecr:DescribeRepositories");

        try (EcrClient owner = ecrAccount(other)) {
            String createdArn = owner.createRepository(r -> r.repositoryName(name)).repository().repositoryArn();
            try {
                assertEquals(arn, createdArn);
                refusedJson(describeRepositoriesWith(user, request), "ecr:DescribeRepositories");
                // A repository grant to a third account does not authorize this caller.
                allowDescribeRepositories(other, name, "444455556666");
                refusedJson(describeRepositoriesWith(user, request), "ecr:DescribeRepositories");
                String policy = """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                          "Principal":{"AWS":"arn:aws:iam::%s:user/%s"},
                          "Action":"ecr:DescribeRepositories"}]}
                        """.formatted(ACCOUNT, user.name());
                owner.setRepositoryPolicy(r -> r.repositoryName(name).policyText(policy));
                describeRepositoriesWith(user, request).statusCode(200)
                        .body("repositories[0].registryId", equalTo(other))
                        .body("repositories[0].repositoryArn", equalTo(arn));
                refusedJson(describeRepositories(user, name), "ecr:DescribeRepositories");

                user.policy(allowOn("ecr:DescribeRepositories",
                        "arn:aws:ecr:" + REGION + ":" + ACCOUNT + ":repository/" + name));
                refusedJson(describeRepositoriesWith(user, request), "ecr:DescribeRepositories");
                user.policy(allowOn("ecr:DescribeRepositories", arn));
                owner.deleteRepositoryPolicy(r -> r.repositoryName(name));
                refusedJson(describeRepositoriesWith(user, request), "ecr:DescribeRepositories");
            } finally {
                owner.deleteRepository(r -> r.repositoryName(name).force(true));
            }
            assertThrows(RepositoryNotFoundException.class,
                    () -> owner.describeRepositories(r -> r.repositoryNames(name)));
        }
        // Listing a foreign registry needs its owner's policy as well as the caller's permission.
        user.policy(allowOn("ecr:DescribeRepositories", "*"));
        refusedJson(describeRepositoriesWith(user, "{\"registryId\":\"" + other + "\"}"),
                "ecr:DescribeRepositories");
    }

    @Test
    void aForeignRegistryListNeedsItsOwnersGrantAndTheCallersGrant() {
        String other = String.format(Locale.ROOT, "%012d",
                100_000_000_000L + Math.floorMod(System.nanoTime(), 900_000_000_000L));
        String name = "res-registry-list-" + suffix();
        User user = user("res-registry-list");
        user.policy(allowOn("ecr:DescribeRepositories", "*"));
        when(ecrRegistry.internalRepoName(other, REGION, name)).thenReturn(other + "/" + REGION + "/" + name);
        when(ecrRegistry.getRepositoryUri(other, REGION, name)).thenReturn("registry.example.test/" + name);
        String request = "{\"registryId\":\"" + other + "\"}";
        String numericRequest = "{\"registryId\":" + other + "}";
        try (EcrClient owner = ecrAccount(other)) {
            assertTrue(owner.describeRepositories().repositories().isEmpty());
            owner.createRepository(r -> r.repositoryName(name));
            try {
                describeRepositoriesWith(user, " ").statusCode(200)
                        .body("repositories.findAll { it.registryId != '" + ACCOUNT + "' }", hasSize(0));
                describeRepositoriesWith(user, "{\"registryId\":\"*\"}").statusCode(400)
                        .body("__type", containsString("InvalidParameterException"));
                refusedJson(describeRepositoriesWith(user, request), "ecr:DescribeRepositories");
                refusedJson(describeRepositoriesWith(user, numericRequest), "ecr:DescribeRepositories");
                String statement = """
                        {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:user/%s"},
                         "Action":"ecr:DescribeRepositories","Resource":"*"}
                        """.formatted(ACCOUNT, user.name());
                String grant = "{\"Version\":\"2012-10-17\",\"Statement\":[" + statement + "]}";
                owner.putRegistryPolicy(r -> r.policyText(grant));
                try {
                    describeRepositoriesWith(user, request).statusCode(200)
                            .body("repositories", hasSize(1))
                            .body("repositories[0].repositoryName", equalTo(name))
                            .body("repositories[0].registryId", equalTo(other));
                    // A registry ID is a string: a number needs the same grants, and is refused with them.
                    describeRepositoriesWith(user, numericRequest).statusCode(400)
                            .body("__type", containsString("InvalidParameterException"));
                    // The list is of the named registry's repositories, so the caller's own are not what it needs.
                    user.policy(allowOn("ecr:DescribeRepositories",
                            "arn:aws:ecr:" + REGION + ":" + other + ":repository/*"));
                    describeRepositoriesWith(user, request).statusCode(200).body("repositories", hasSize(1));
                    describeRepositoriesWith(user, numericRequest).statusCode(400);
                    user.policy(allowOn("ecr:DescribeRepositories",
                            "arn:aws:ecr:" + REGION + ":" + ACCOUNT + ":repository/*"));
                    refusedJson(describeRepositoriesWith(user, request), "ecr:DescribeRepositories");
                    refusedJson(describeRepositoriesWith(user, numericRequest), "ecr:DescribeRepositories");
                    user.policy(allowOn("ecr:ListTagsForResource", "*"));
                    refusedJson(describeRepositoriesWith(user, request), "ecr:DescribeRepositories");
                    refusedJson(describeRepositoriesWith(user, numericRequest), "ecr:DescribeRepositories");
                    user.policy(allowOn("ecr:DescribeRepositories", "*"));
                    String deny = "{\"Version\":\"2012-10-17\",\"Statement\":[" + statement + ","
                            + statement.replace("\"Allow\"", "\"Deny\"") + "]}";
                    owner.putRegistryPolicy(r -> r.policyText(deny));
                    refusedJson(describeRepositoriesWith(user, request), "ecr:DescribeRepositories");
                    refusedJson(describeRepositoriesWith(user, numericRequest), "ecr:DescribeRepositories");
                } finally {
                    owner.deleteRegistryPolicy(DeleteRegistryPolicyRequest.builder().build());
                }
                refusedJson(describeRepositoriesWith(user, request), "ecr:DescribeRepositories");
                refusedJson(describeRepositoriesWith(user, numericRequest), "ecr:DescribeRepositories");
            } finally {
                owner.deleteRepository(r -> r.repositoryName(name).force(true));
            }
        }
    }

    private static EcrClient ecrAccount(String account) {
        return EcrClient.builder().endpointOverride(baseUri).region(Region.of(REGION))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test")))
                .build();
    }

    /**
     * The tag handlers act only on the repository whose stored ARN is the one given. An ARN with an extra segment is
     * not one IAM reads as a repository, so it is checked on "*" alone, and it must not reach the repository of the
     * account it names; a well-formed ARN of that repository still needs its policy to allow the caller.
     */
    @Test
    void aTagCallReachesOnlyTheRepositoryItsArnIs() {
        String name = "res-repo-tags-" + suffix();
        String other = "111122223333";
        String arn = "arn:aws:ecr:" + REGION + ":" + other + ":repository/" + name;
        String malformed = "arn:aws:ecr:" + REGION + ":" + other + ":x:repository/" + name;
        ownerJson(other, "ecr", "AmazonEC2ContainerRegistry_V20150921.CreateRepository")
                .body("{\"repositoryName\":\"" + name + "\",\"tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}")
                .post("/").then().statusCode(200);
        cleanup.register(() -> ownerJson(other, "ecr", "AmazonEC2ContainerRegistry_V20150921.DeleteRepository")
                .body("{\"repositoryName\":\"" + name + "\",\"force\":true}").post("/"));
        User user = user("res-repo-tags");
        user.policy(allowOn("ecr:TagResource", "*") + "," + allowOn("ecr:UntagResource", "*") + ","
                + allowOn("ecr:ListTagsForResource", "*"));

        send(user, "ecr", "AmazonEC2ContainerRegistry_V20150921.TagResource", "1.1", "{\"resourceArn\":\""
                + malformed + "\",\"tags\":[{\"Key\":\"team\",\"Value\":\"web\"}]}")
                .statusCode(400).body(containsString("RepositoryNotFoundException"));
        send(user, "ecr", "AmazonEC2ContainerRegistry_V20150921.UntagResource", "1.1", "{\"resourceArn\":\""
                + malformed + "\",\"tagKeys\":[\"team\"]}")
                .statusCode(400).body(containsString("RepositoryNotFoundException"));
        send(user, "ecr", "AmazonEC2ContainerRegistry_V20150921.ListTagsForResource", "1.1",
                "{\"resourceArn\":\"" + malformed + "\"}")
                .statusCode(400).body(containsString("RepositoryNotFoundException"));
        refusedJson(send(user, "ecr", "AmazonEC2ContainerRegistry_V20150921.TagResource", "1.1",
                "{\"resourceArn\":\"" + arn + "\",\"tags\":[{\"Key\":\"team\",\"Value\":\"web\"}]}"),
                "ecr:TagResource");
        refusedJson(send(user, "ecr", "AmazonEC2ContainerRegistry_V20150921.ListTagsForResource", "1.1",
                "{\"resourceArn\":\"" + arn + "\"}"), "ecr:ListTagsForResource");

        ownerJson(other, "ecr", "AmazonEC2ContainerRegistry_V20150921.ListTagsForResource")
                .body("{\"resourceArn\":\"" + arn + "\"}").post("/").then().statusCode(200)
                .body("tags", hasSize(1)).body("tags[0].Value", equalTo("data"));

        String policy = ("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + ACCOUNT + "\"},\"Action\":\"ecr:ListTagsForResource\"}]}").replace("\"", "\\\"");
        ownerJson(other, "ecr", "AmazonEC2ContainerRegistry_V20150921.SetRepositoryPolicy")
                .body("{\"repositoryName\":\"" + name + "\",\"policyText\":\"" + policy + "\"}")
                .post("/").then().statusCode(200);
        send(user, "ecr", "AmazonEC2ContainerRegistry_V20150921.ListTagsForResource", "1.1",
                "{\"resourceArn\":\"" + arn + "\"}").statusCode(200).body("tags[0].Value", equalTo("data"));
    }

    /** Sets the policy of {@code account}'s repository {@code name} to allow {@code principal} to describe it. */
    private static void allowDescribeRepositories(String account, String name, String principal) {
        String policy = ("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + principal + "\"},\"Action\":\"ecr:DescribeRepositories\"}]}").replace("\"", "\\\"");
        ownerJson(account, "ecr", "AmazonEC2ContainerRegistry_V20150921.SetRepositoryPolicy")
                .body("{\"repositoryName\":\"" + name + "\",\"policyText\":\"" + policy + "\"}")
                .post("/").then().statusCode(200);
    }

    /** A {@code registryId} of JSON null is no registry, as ECR reads it, so a deny on the caller's repository holds. */
    @Test
    void aNullRegistryIsTheCallersOwn() {
        String name = "res-protected-" + suffix();
        User user = user("res-repo-null");
        user.policy(allowOn("ecr:DescribeRepositories", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"ecr:DescribeRepositories\","
                + "\"Resource\":\"arn:aws:ecr:" + REGION + ":" + ACCOUNT + ":repository/" + name + "\"}");
        refusedJson(describeRepositoriesWith(user, "{\"registryId\":null,\"repositoryNames\":[\"" + name + "\"]}"),
                "ecr:DescribeRepositories");
        describeRepositoriesWith(user, "{\"registryId\":null,\"repositoryNames\":[\"" + name + "-other\"]}")
                .statusCode(400).body(containsString("RepositoryNotFoundException"));
    }

    /**
     * ECR's tag handlers keep the ARN's account and use the request's Region, so a deny on that repository holds
     * for an ARN naming it in another Region.
     */
    @Test
    void aDenyHoldsOnTheRepositoryTheTagHandlersActOn() {
        String protectedArn = "arn:aws:ecr:" + REGION + ":111122223333:repository/res-protected-" + suffix();
        User user = user("res-repo-tag");
        user.policy(allowOn("ecr:TagResource", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"ecr:TagResource\","
                + "\"Resource\":\"" + protectedArn + "\"}");
        refusedJson(user.json("ecr", "AmazonEC2ContainerRegistry_V20150921.TagResource", "1.1")
                .body("{\"resourceArn\":\"" + protectedArn.replace(REGION, "eu-west-1")
                        + "\",\"tags\":[{\"Key\":\"a\",\"Value\":\"b\"}]}").post("/").then(), "ecr:TagResource");
    }

    /**
     * An {@code ecr:ResourceTag} or {@code aws:ResourceTag} condition reads the tags ECR holds on the repository a
     * request names, so an allow on one team's tag lets the caller read that team's repository and not another's.
     */
    @Test
    void anEcrResourceTagConditionReadsTheTagsOfTheRepository() {
        String tagged = ecrRepository("res-tag-repo-" + suffix(), "data");
        String other = ecrRepository("res-tag-repo-" + suffix(), "web");
        String arns = "arn:aws:ecr:" + REGION + ":" + ACCOUNT + ":repository/";

        User user = user("res-ecr-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ecr:DescribeRepositories\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"ecr:ResourceTag/team\":\"data\"}}},"
                + "{\"Effect\":\"Allow\",\"Action\":\"ecr:ListTagsForResource\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        describeRepositories(user, tagged).statusCode(200);
        refusedJson(describeRepositories(user, other), "ecr:DescribeRepositories");
        send(user, "ecr", "AmazonEC2ContainerRegistry_V20150921.ListTagsForResource", "1.1",
                "{\"resourceArn\":\"" + arns + tagged + "\"}").statusCode(200);
        refusedJson(send(user, "ecr", "AmazonEC2ContainerRegistry_V20150921.ListTagsForResource", "1.1",
                "{\"resourceArn\":\"" + arns + other + "\"}"), "ecr:ListTagsForResource");
    }

    /**
     * An {@code ecs:ResourceTag} or {@code aws:ResourceTag} condition reads the tags ECS holds on the cluster a request
     * names, by its name or by its ARN, as a tag call leaves them, so an allow on one team's tag lets the caller read
     * that team's cluster and not another's.
     */
    @Test
    void anEcsResourceTagConditionReadsTheTagsOfTheCluster() {
        String tagged = ecsCluster("res-tag-cluster-" + suffix(), "web");
        String other = ecsCluster("res-tag-cluster-" + suffix(), "web");
        String arns = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":cluster/";
        adminJson("ecs", ECS_API + "TagResource").body("{\"resourceArn\":\"" + arns + tagged
                + "\",\"tags\":[{\"key\":\"team\",\"value\":\"data\"}]}").post("/").then().statusCode(200);

        User user = user("res-ecs-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ecs:DescribeClusters\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"ecs:ResourceTag/team\":\"data\"}}},"
                + "{\"Effect\":\"Allow\",\"Action\":\"ecs:ListTagsForResource\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "ecs", ECS_API + "DescribeClusters", "1.1", "{\"clusters\":[\"" + tagged + "\"]}").statusCode(200);
        refusedJson(send(user, "ecs", ECS_API + "DescribeClusters", "1.1", "{\"clusters\":[\"" + other + "\"]}"),
                "ecs:DescribeClusters");
        send(user, "ecs", ECS_API + "ListTagsForResource", "1.1", "{\"resourceArn\":\"" + arns + tagged + "\"}")
                .statusCode(200);
        refusedJson(send(user, "ecs", ECS_API + "ListTagsForResource", "1.1", "{\"resourceArn\":\"" + arns + other
                + "\"}"), "ecs:ListTagsForResource");
    }

    /** An {@code aws:ResourceTag} condition reads the tags attached to the task set a delete names. */
    @Test
    void anEcsTaskSetResourceTagConditionReadsTheTagsOfTheTaskSet() {
        String cluster = "res-tag-task-set-" + suffix();
        String family = cluster + "-td";
        String service = cluster + "-svc";
        adminJson("ecs", ECS_API + "CreateCluster").body("{\"clusterName\":\"" + cluster + "\"}")
                .post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("ecs", ECS_API + "DeleteCluster")
                .body("{\"cluster\":\"" + cluster + "\"}").post("/"));

        String taskDefinitionArn = adminJson("ecs", ECS_API + "RegisterTaskDefinition")
                .body("{\"family\":\"" + family + "\",\"containerDefinitions\":[{\"name\":\"web\","
                        + "\"image\":\"nginx\",\"memory\":128}]}")
                .post("/").then().statusCode(200).extract().path("taskDefinition.taskDefinitionArn");
        cleanup.register(() -> adminJson("ecs", ECS_API + "DeregisterTaskDefinition")
                .body("{\"taskDefinition\":\"" + taskDefinitionArn + "\"}").post("/"));

        adminJson("ecs", ECS_API + "CreateService")
                .body("{\"cluster\":\"" + cluster + "\",\"serviceName\":\"" + service
                        + "\",\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,"
                        + "\"deploymentController\":{\"type\":\"EXTERNAL\"}}")
                .post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("ecs", ECS_API + "DeleteService")
                .body("{\"cluster\":\"" + cluster + "\",\"service\":\"" + service + "\",\"force\":true}")
                .post("/"));

        String tagged = adminJson("ecs", ECS_API + "CreateTaskSet")
                .body("{\"cluster\":\"" + cluster + "\",\"service\":\"" + service + "\","
                        + "\"taskDefinition\":\"" + family + "\",\"scale\":{\"value\":0,\"unit\":\"PERCENT\"},"
                        + "\"tags\":[{\"key\":\"team\",\"value\":\"data\"}]}")
                .post("/").then().statusCode(200).extract().path("taskSet.id");
        cleanup.register(() -> adminJson("ecs", ECS_API + "DeleteTaskSet")
                .body("{\"cluster\":\"" + cluster + "\",\"service\":\"" + service
                        + "\",\"taskSet\":\"" + tagged + "\",\"force\":true}").post("/"));
        String other = adminJson("ecs", ECS_API + "CreateTaskSet")
                .body("{\"cluster\":\"" + cluster + "\",\"service\":\"" + service + "\","
                        + "\"taskDefinition\":\"" + family + "\",\"scale\":{\"value\":0,\"unit\":\"PERCENT\"},"
                        + "\"tags\":[{\"key\":\"team\",\"value\":\"web\"}]}")
                .post("/").then().statusCode(200).extract().path("taskSet.id");
        cleanup.register(() -> adminJson("ecs", ECS_API + "DeleteTaskSet")
                .body("{\"cluster\":\"" + cluster + "\",\"service\":\"" + service
                        + "\",\"taskSet\":\"" + other + "\",\"force\":true}").post("/"));

        String taggedArn = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task-set/" + cluster + "/" + service
                + "/" + tagged;
        User deniedUser = user("res-ecs-task-set-full-arn-deny");
        deniedUser.policy("{\"Effect\":\"Allow\",\"Action\":\"ecs:DeleteTaskSet\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"ecs:DeleteTaskSet\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        refusedJson(send(deniedUser, "ecs", ECS_API + "DeleteTaskSet", "1.1", "{\"cluster\":\"" + cluster + "\","
                + "\"service\":\"" + service + "\",\"taskSet\":\"" + taggedArn + "\",\"force\":true}"),
                "ecs:DeleteTaskSet");

        User user = user("res-ecs-task-set-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ecs:DeleteTaskSet\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "ecs", ECS_API + "DeleteTaskSet", "1.1", "{\"cluster\":\"" + cluster + "\","
                + "\"service\":\"" + service + "\",\"taskSet\":\"" + tagged + "\",\"force\":true}")
                .statusCode(200);
        refusedJson(send(user, "ecs", ECS_API + "DeleteTaskSet", "1.1", "{\"cluster\":\"" + cluster + "\","
                + "\"service\":\"" + service + "\",\"taskSet\":\"" + other + "\",\"force\":true}"),
                "ecs:DeleteTaskSet");
        String otherArn = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task-set/" + cluster + "/" + service
                + "/" + other;
        send(deniedUser, "ecs", ECS_API + "DeleteTaskSet", "1.1", "{\"cluster\":\"" + cluster + "\","
                + "\"service\":\"" + service + "\",\"taskSet\":\"" + otherArn + "\",\"force\":true}")
                .statusCode(200);
    }

    /**
     * An {@code ssm:resourceTag} or {@code aws:ResourceTag} condition reads the tags SSM holds on the parameter or the
     * document a request names, so an allow on one team's tag lets the caller read that team's and not another's.
     */
    @Test
    void anSsmResourceTagConditionReadsTheTagsOfTheParameterAndTheDocument() {
        String tagged = ssmParameter("/res-tag/" + suffix(), "data");
        String other = ssmParameter("/res-tag/" + suffix(), "web");
        String taggedDocument = ssmDocument("res-tag-doc-" + suffix(), "data");
        String otherDocument = ssmDocument("res-tag-doc-" + suffix(), "web");

        User user = user("res-ssm-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ssm:GetParameter\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"ssm:resourceTag/team\":\"data\"}}},"
                + "{\"Effect\":\"Allow\",\"Action\":\"ssm:DescribeDocument\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "ssm", "AmazonSSM.GetParameter", "1.1", "{\"Name\":\"" + tagged + "\"}").statusCode(200);
        refusedJson(send(user, "ssm", "AmazonSSM.GetParameter", "1.1", "{\"Name\":\"" + other + "\"}"),
                "ssm:GetParameter");
        send(user, "ssm", "AmazonSSM.DescribeDocument", "1.1", "{\"Name\":\"" + taggedDocument + "\"}")
                .statusCode(200);
        refusedJson(send(user, "ssm", "AmazonSSM.DescribeDocument", "1.1", "{\"Name\":\"" + otherDocument + "\"}"),
                "ssm:DescribeDocument");
    }

    /** An SSM String parameter of the name, tagged with the team, deleted afterwards. */
    private String ssmParameter(String name, String team) {
        return created("ssm", "AmazonSSM.PutParameter", "{\"Name\":\"" + name + "\",\"Value\":\"v\",\"Type\":"
                + "\"String\",\"Tags\":" + teamTag(team) + "}", "AmazonSSM.DeleteParameter",
                "{\"Name\":\"" + name + "\"}", name);
    }

    /** An SSM Command document of the name, tagged with the team, deleted afterwards. */
    private String ssmDocument(String name, String team) {
        return created("ssm", "AmazonSSM.CreateDocument", "{\"Name\":\"" + name + "\",\"DocumentType\":\"Command\","
                + "\"Content\":\"{\\\"schemaVersion\\\":\\\"2.2\\\",\\\"mainSteps\\\":[]}\",\"Tags\":"
                + teamTag(team) + "}", "AmazonSSM.DeleteDocument", "{\"Name\":\"" + name + "\"}", name);
    }

    /** An ECR repository of the name, tagged with the team, deleted afterwards. */
    private String ecrRepository(String name, String team) {
        return created("ecr", "AmazonEC2ContainerRegistry_V20150921.CreateRepository", "{\"repositoryName\":\""
                + name + "\",\"tags\":" + teamTag(team) + "}", "AmazonEC2ContainerRegistry_V20150921.DeleteRepository",
                "{\"repositoryName\":\"" + name + "\",\"force\":true}", name);
    }

    /** An ECS cluster of the name, tagged with the team, deleted afterwards. */
    private String ecsCluster(String name, String team) {
        return created("ecs", ECS_API + "CreateCluster", "{\"clusterName\":\"" + name + "\",\"tags\":[{\"key\":"
                + "\"team\",\"value\":\"" + team + "\"}]}", ECS_API + "DeleteCluster", "{\"cluster\":\"" + name + "\"}",
                name);
    }

    /**
     * {@code name}, after an administrator creates the resource with the JSON 1.1 {@code create} call and registers
     * the {@code delete} call that removes it after the test.
     */
    private String created(String service, String create, String createBody, String delete, String deleteBody,
                           String name) {
        adminJson(service, create).body(createBody).post("/").then().statusCode(200);
        cleanup.register(() -> adminJson(service, delete).body(deleteBody).post("/"));
        return name;
    }

    /** A tag list holding the one tag {@code team=<team>}. */
    private static String teamTag(String team) {
        return "[{\"Key\":\"team\",\"Value\":\"" + team + "\"}]";
    }

    @Test
    void aDeliveryStreamIsCheckedOnTheArnItsNameGives() {
        String name = "res-stream-" + suffix();
        String arn = adminJson("firehose", "Firehose_20150804.CreateDeliveryStream")
                .body("{\"DeliveryStreamName\":\"" + name + "\"}").post("/").then().statusCode(200)
                .extract().path("DeliveryStreamARN");
        cleanup.register(() -> adminJson("firehose", "Firehose_20150804.DeleteDeliveryStream")
                .body("{\"DeliveryStreamName\":\"" + name + "\"}").post("/"));
        assertEquals("arn:aws:firehose:" + REGION + ":" + ACCOUNT + ":deliverystream/" + name, arn);

        User user = user("res-stream");
        user.policy(allowOn("firehose:DescribeDeliveryStream", arn));
        describeDeliveryStream(user, name).statusCode(200);
        refusedJson(describeDeliveryStream(user, name + "-other"), "firehose:DescribeDeliveryStream");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Firehose holds on the delivery stream a request names, as a
     * tag call leaves them, so an allow on one team's tag lets the caller describe that team's stream and not
     * another's.
     */
    @Test
    void aFirehoseResourceTagConditionReadsTheTagsOfTheDeliveryStream() {
        String tagged = deliveryStream("res-tag-stream-" + suffix(), "web");
        String other = deliveryStream("res-tag-stream-" + suffix(), "web");
        adminJson("firehose", "Firehose_20150804.TagDeliveryStream").body("{\"DeliveryStreamName\":\"" + tagged
                + "\",\"Tags\":" + teamTag("data") + "}").post("/").then().statusCode(200);

        User user = user("res-stream-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"firehose:DescribeDeliveryStream\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        describeDeliveryStream(user, tagged).statusCode(200);
        refusedJson(describeDeliveryStream(user, other), "firehose:DescribeDeliveryStream");
    }

    /** A Firehose delivery stream of the name, tagged with the team, deleted afterwards. */
    private String deliveryStream(String name, String team) {
        return created("firehose", "Firehose_20150804.CreateDeliveryStream", "{\"DeliveryStreamName\":\"" + name
                + "\",\"Tags\":" + teamTag(team) + "}", "Firehose_20150804.DeleteDeliveryStream",
                "{\"DeliveryStreamName\":\"" + name + "\"}", name);
    }

    /** An identity pool is checked on the ARN its id gives, the one Cognito tags it under. */
    @Test
    void anIdentityPoolIsCheckedOnTheArnItsIdGives() {
        String id = identityPool(null);
        String arn = identityPoolArn(id);
        tagIdentityPool(arn, "{\"a\":\"b\"}");

        User user = user("res-identity-pool");
        user.policy(allowOn("cognito-identity:DescribeIdentityPool", arn));
        describeIdentityPool(user, id).statusCode(200);
        refusedJson(describeIdentityPool(user, REGION + ":" + UUID.randomUUID()), "cognito-identity:DescribeIdentityPool");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Cognito holds on the identity pool a request names, as
     * TagResource leaves them, so an allow on one team's tag lets the caller describe that team's pool and not
     * another's.
     */
    @Test
    void aCognitoIdentityResourceTagConditionReadsTheTagsOfTheIdentityPool() {
        String tagged = identityPool("{\"team\":\"web\"}");
        String other = identityPool("{\"team\":\"web\"}");
        tagIdentityPool(identityPoolArn(tagged), "{\"team\":\"data\"}");

        User user = user("res-identity-pool-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"cognito-identity:DescribeIdentityPool\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        describeIdentityPool(user, tagged).statusCode(200);
        refusedJson(describeIdentityPool(user, other), "cognito-identity:DescribeIdentityPool");
    }

    /** The id of an identity pool an administrator creates, with the {@code tags} object if any, deleted afterwards. */
    private String identityPool(String tags) {
        String id = adminJson("cognito-identity", "AWSCognitoIdentityService.CreateIdentityPool")
                .body("{\"IdentityPoolName\":\"res pool " + suffix() + "\",\"AllowUnauthenticatedIdentities\":false"
                        + (tags == null ? "" : ",\"IdentityPoolTags\":" + tags) + "}")
                .post("/").then().statusCode(200).extract().path("IdentityPoolId");
        cleanup.register(() -> adminJson("cognito-identity", "AWSCognitoIdentityService.DeleteIdentityPool")
                .body("{\"IdentityPoolId\":\"" + id + "\"}").post("/"));
        return id;
    }

    private static String identityPoolArn(String id) {
        return "arn:aws:cognito-identity:" + REGION + ":" + ACCOUNT + ":identitypool/" + id;
    }

    private static void tagIdentityPool(String arn, String tags) {
        adminJson("cognito-identity", "AWSCognitoIdentityService.TagResource")
                .body("{\"ResourceArn\":\"" + arn + "\",\"Tags\":" + tags + "}").post("/").then().statusCode(200);
    }

    /**
     * An SQS request is checked on the queue its QueueUrl reaches, over the Query and the JSON protocol alike, so a
     * grant on one queue's ARN does not reach another; and an {@code aws:ResourceTag} condition reads the tags SQS
     * holds on that queue, as TagQueue leaves them.
     */
    @Test
    void anSqsRequestIsCheckedOnTheQueueItsUrlReachesWithItsTags() {
        String tagged = sqsQueue("res-queue-" + suffix());
        String other = sqsQueue("res-queue-" + suffix());
        admin("sqs").formParam("Action", "TagQueue").formParam("QueueUrl", tagged).formParam("Tag.1.Key", "team")
                .formParam("Tag.1.Value", "data").post("/").then().statusCode(200);
        String queues = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":";

        User user = user("res-queue");
        user.policy(allowOn("sqs:SendMessage", queues + tagged.substring(tagged.lastIndexOf('/') + 1)) + ","
                + "{\"Effect\":\"Allow\",\"Action\":\"sqs:GetQueueAttributes\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        user.query("sqs", "SendMessage").formParam("QueueUrl", tagged).formParam("MessageBody", "x").post("/").then()
                .statusCode(200);
        refused(user.query("sqs", "SendMessage").formParam("QueueUrl", other).formParam("MessageBody", "x")
                .post("/").then(), "sqs:SendMessage");
        refusedJson(user.json("sqs", "AmazonSQS.SendMessage", "1.0").body("{\"QueueUrl\":\"" + other
                + "\",\"MessageBody\":\"x\"}").post("/").then(), "sqs:SendMessage");
        user.json("sqs", "AmazonSQS.GetQueueAttributes", "1.0").body("{\"QueueUrl\":\"" + tagged + "\"}").post("/")
                .then().statusCode(200);
        refusedJson(user.json("sqs", "AmazonSQS.GetQueueAttributes", "1.0").body("{\"QueueUrl\":\"" + other + "\"}")
                .post("/").then(), "sqs:GetQueueAttributes");
        refused(user.query("sqs", "GetQueueAttributes").formParam("QueueUrl", other).post("/").then(),
                "sqs:GetQueueAttributes");
    }

    /** An SQS queue an administrator creates, deleted after the test; its URL. */
    private String sqsQueue(String name) {
        String url = admin("sqs").formParam("Action", "CreateQueue").formParam("QueueName", name).post("/").then()
                .statusCode(200).extract().path("CreateQueueResponse.CreateQueueResult.QueueUrl");
        cleanup.register(() -> admin("sqs").formParam("Action", "DeleteQueue").formParam("QueueUrl", url).post("/")
                .then().statusCode(200));
        return url;
    }

    /**
     * An SNS request is checked on the topic its TopicArn names, from the generated table, so a grant on one topic
     * does not reach another; and an {@code aws:ResourceTag} condition reads the tags SNS holds on that topic, as
     * TagResource leaves them.
     */
    @Test
    void anSnsRequestIsCheckedOnTheTopicItNamesWithItsTags() {
        String tagged = snsTopic("res-topic-" + suffix());
        String other = snsTopic("res-topic-" + suffix());
        admin("sns").formParam("Action", "TagResource").formParam("ResourceArn", tagged)
                .formParam("Tags.member.1.Key", "team").formParam("Tags.member.1.Value", "data").post("/").then()
                .statusCode(200);

        User user = user("res-topic");
        user.policy(allowOn("sns:Publish", tagged) + ",{\"Effect\":\"Allow\",\"Action\":\"sns:GetTopicAttributes\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        user.query("sns", "Publish").formParam("TopicArn", tagged).formParam("Message", "x").post("/").then()
                .statusCode(200);
        refused(user.query("sns", "Publish").formParam("TopicArn", other).formParam("Message", "x").post("/")
                .then(), "sns:Publish");
        user.query("sns", "GetTopicAttributes").formParam("TopicArn", tagged).post("/").then().statusCode(200);
        refused(user.query("sns", "GetTopicAttributes").formParam("TopicArn", other).post("/").then(),
                "sns:GetTopicAttributes");
    }

    /** An SNS topic an administrator creates, deleted after the test; its ARN. */
    private String snsTopic(String name) {
        String arn = admin("sns").formParam("Action", "CreateTopic").formParam("Name", name).post("/").then()
                .statusCode(200).extract().path("CreateTopicResponse.CreateTopicResult.TopicArn");
        cleanup.register(() -> admin("sns").formParam("Action", "DeleteTopic").formParam("TopicArn", arn).post("/")
                .then().statusCode(200));
        return arn;
    }

    /**
     * A Kinesis request is checked on the stream its StreamName or StreamARN names, from the generated table, so a
     * grant on one stream does not reach another; and an {@code aws:ResourceTag} condition reads the tags Kinesis
     * holds on that stream, as AddTagsToStream leaves them.
     */
    @Test
    void aKinesisRequestIsCheckedOnTheStreamItNamesWithItsTags() {
        String tagged = kinesisStream("res-stream-" + suffix());
        String other = kinesisStream("res-stream-" + suffix());
        adminJson("kinesis", "Kinesis_20131202.AddTagsToStream").body("{\"StreamName\":\"" + tagged
                + "\",\"Tags\":{\"team\":\"data\"}}").post("/").then().statusCode(200);
        String streams = "arn:aws:kinesis:" + REGION + ":" + ACCOUNT + ":stream/";

        User user = user("res-stream");
        user.policy(allowOn("kinesis:DescribeStreamSummary", streams + tagged) + ",{\"Effect\":\"Allow\","
                + "\"Action\":\"kinesis:ListShards\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":"
                + "{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "kinesis", "Kinesis_20131202.DescribeStreamSummary", "1.1", "{\"StreamName\":\"" + tagged + "\"}")
                .statusCode(200);
        refusedJson(send(user, "kinesis", "Kinesis_20131202.DescribeStreamSummary", "1.1",
                "{\"StreamARN\":\"" + streams + other + "\"}"), "kinesis:DescribeStreamSummary");
        send(user, "kinesis", "Kinesis_20131202.ListShards", "1.1", "{\"StreamName\":\"" + tagged + "\"}")
                .statusCode(200);
        refusedJson(send(user, "kinesis", "Kinesis_20131202.ListShards", "1.1", "{\"StreamName\":\"" + other + "\"}"),
                "kinesis:ListShards");
    }

    /** A Kinesis stream of one shard an administrator creates, deleted after the test; its name. */
    private String kinesisStream(String name) {
        adminJson("kinesis", "Kinesis_20131202.CreateStream").body("{\"StreamName\":\"" + name
                + "\",\"ShardCount\":1}").post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("kinesis", "Kinesis_20131202.DeleteStream").body("{\"StreamName\":\""
                + name + "\"}").post("/").then().statusCode(200));
        return name;
    }

    /**
     * Replacing or detaching an instance's IAM role names the role's association with the instance, not the instance,
     * and is checked on the instance that association links, as EC2 holds it: the EC2 User Guide's policy allowing
     * users "to attach, replace, and detach an IAM role to instances that have the tag department=test" grants them on
     * {@code instance/*} under that tag.
     */
    @Test
    void anInstanceProfileAssociationIsCheckedOnTheInstanceItLinks() {
        String profile = instanceProfile();
        String replacement = instanceProfile();
        String tested = associatedInstance(profile, "test");
        String other = associatedInstance(profile, "prod");
        User user = user("res-iip-association");
        user.policy("{\"Effect\":\"Allow\",\"Action\":[\"ec2:AssociateIamInstanceProfile\","
                + "\"ec2:ReplaceIamInstanceProfileAssociation\",\"ec2:DisassociateIamInstanceProfile\"],"
                + "\"Resource\":\"arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":instance/*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/department\":\"test\"}}}");

        refused(replaceProfile(user, other, replacement), "ec2:ReplaceIamInstanceProfileAssociation");
        String replaced = replaceProfile(user, tested, replacement).statusCode(200).extract()
                .path("ReplaceIamInstanceProfileAssociationResponse.iamInstanceProfileAssociation.associationId");
        refused(detachProfile(user, other), "ec2:DisassociateIamInstanceProfile");
        detachProfile(user, replaced).statusCode(200);
    }

    /**
     * ReplaceNetworkAclAssociation names the subnet it moves only by the association it replaces, and is checked on
     * that subnet as well as on the network ACL it moves the subnet to: the FIS User Guide's policy grants it on both
     * {@code subnet/*} and {@code network-acl/*}, and a grant on the network ACL alone, or on another subnet, refuses
     * it.
     */
    @Test
    void aNetworkAclAssociationIsCheckedOnTheSubnetItLinks() {
        String vpc = adminEc2("CreateVpc").formParam("CidrBlock", "10.231.0.0/16").post("/").then().statusCode(200)
                .extract().path("CreateVpcResponse.vpc.vpcId");
        cleanup.register(() -> adminEc2("DeleteVpc").formParam("VpcId", vpc).post("/").then().statusCode(200));
        String subnet = subnetOf(vpc, "10.231.1.0/24");
        String other = subnetOf(vpc, "10.231.2.0/24");
        String acl = adminEc2("CreateNetworkAcl").formParam("VpcId", vpc).post("/").then().statusCode(200).extract()
                .path("CreateNetworkAclResponse.networkAcl.networkAclId");
        cleanup.register(() -> adminEc2("DeleteNetworkAcl").formParam("NetworkAclId", acl).post("/").then()
                .statusCode(200));
        String defaultAcl = adminEc2("DescribeNetworkAcls").formParam("Filter.1.Name", "vpc-id")
                .formParam("Filter.1.Value.1", vpc).formParam("Filter.2.Name", "default")
                .formParam("Filter.2.Value.1", "true").post("/").then().statusCode(200).extract()
                .path("DescribeNetworkAclsResponse.networkAclSet.item.networkAclId");
        // The subnet goes back to the default network ACL before the one made here is deleted.
        cleanup.register(() -> {
            String moved = adminEc2("DescribeNetworkAcls").formParam("NetworkAclId.1", acl).post("/").then()
                    .statusCode(200).extract()
                    .path("DescribeNetworkAclsResponse.networkAclSet.item.associationSet.item.networkAclAssociationId");
            if (moved != null) {
                adminEc2("ReplaceNetworkAclAssociation").formParam("AssociationId", moved)
                        .formParam("NetworkAclId", defaultAcl).post("/").then().statusCode(200);
            }
        });
        String association = adminEc2("DescribeNetworkAcls").formParam("NetworkAclId.1", defaultAcl).post("/").then()
                .statusCode(200).extract().path("DescribeNetworkAclsResponse.networkAclSet.item.associationSet.item"
                        + ".find { it.subnetId == '" + subnet + "' }.networkAclAssociationId");
        String acls = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":network-acl/*";
        String subnets = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":subnet/";
        User user = user("res-nacl-association");

        user.policy(allowOn("ec2:ReplaceNetworkAclAssociation", acls));
        refused(replaceAcl(user, association, acl), "ec2:ReplaceNetworkAclAssociation");
        user.policy(allowOn("ec2:ReplaceNetworkAclAssociation", acls) + ","
                + allowOn("ec2:ReplaceNetworkAclAssociation", subnets + other));
        refused(replaceAcl(user, association, acl), "ec2:ReplaceNetworkAclAssociation");
        user.policy(allowOn("ec2:ReplaceNetworkAclAssociation", acls) + ","
                + allowOn("ec2:ReplaceNetworkAclAssociation", subnets + subnet));
        replaceAcl(user, association, acl).statusCode(200);
    }

    /**
     * DisassociateAddress names the association alone, and is checked on the Elastic IP address and the network
     * interface it links: a deny on either holds against a grant on {@code *}, and a grant on both is enough where one
     * on the address alone, or on another's, is not. An association that is not held links nothing, so it is checked
     * on {@code *}.
     */
    @Test
    void anAddressDisassociationIsCheckedOnTheAddressAndTheInterfaceItLinks() {
        String action = "ec2:DisassociateAddress";
        String subnet = subnetOf(vpcOf("10.232.0.0/16"), "10.232.1.0/24");
        String eni = networkInterface(subnet);
        String address = elasticIp();
        String association = associateAddress(address, eni);
        String otherEni = networkInterface(subnet);
        String otherAddress = elasticIp();
        String otherAssociation = associateAddress(otherAddress, otherEni);
        String addressArn = ec2Arn("elastic-ip/" + address);
        String eniArn = ec2Arn("network-interface/" + eni);
        User user = user("res-eip-association");

        for (String denied : List.of(addressArn, eniArn)) {
            user.policy(allowOn(action, "*") + "," + denyOn(action, denied));
            refused(disassociate(user, "DisassociateAddress", association), action);
        }
        for (List<String> granted : List.of(List.of(addressArn), List.of(eniArn),
                List.of(ec2Arn("elastic-ip/" + otherAddress), ec2Arn("network-interface/" + otherEni)))) {
            user.policy(allowOn(action, granted));
            refused(disassociate(user, "DisassociateAddress", association), action);
        }
        user.policy(allowOn(action, List.of(addressArn, eniArn)));
        refused(disassociate(user, "DisassociateAddress", otherAssociation), action);
        refused(disassociate(user, "DisassociateAddress", "eipassoc-0123456789abcdef0"), action);
        adminEc2("DescribeAddresses").formParam("AllocationId.1", address).post("/").then().statusCode(200)
                .body("DescribeAddressesResponse.addressesSet.item.associationId", equalTo(association));
        disassociate(user, "DisassociateAddress", association).statusCode(200);
        adminEc2("DescribeAddresses").formParam("AllocationId.1", address).post("/").then().statusCode(200)
                .body(not(containsString("<associationId>")));

        // A condition on tags reads those of each resource it is checked on.
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":[\"" + ec2Arn("elastic-ip/*")
                + "\",\"" + ec2Arn("network-interface/*")
                + "\"],\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        tag(otherAddress, "team", "data");
        refused(disassociate(user, "DisassociateAddress", otherAssociation), action);
        tag(otherEni, "team", "data");
        disassociate(user, "DisassociateAddress", otherAssociation).statusCode(200);
    }

    /**
     * DisassociateRouteTable names the association alone, and is checked on the route table and the subnet it links, as
     * {@link #anAddressDisassociationIsCheckedOnTheAddressAndTheInterfaceItLinks} says of an address.
     */
    @Test
    void aRouteTableDisassociationIsCheckedOnTheTableAndTheSubnetItLinks() {
        String action = "ec2:DisassociateRouteTable";
        String vpc = vpcOf("10.233.0.0/16");
        String subnet = subnetOf(vpc, "10.233.1.0/24");
        String table = routeTable(vpc);
        String association = associateRouteTable(table, subnet);
        String otherSubnet = subnetOf(vpc, "10.233.2.0/24");
        String otherTable = routeTable(vpc);
        String otherAssociation = associateRouteTable(otherTable, otherSubnet);
        String tableArn = ec2Arn("route-table/" + table);
        String subnetArn = ec2Arn("subnet/" + subnet);
        User user = user("res-rtb-association");

        for (String denied : List.of(tableArn, subnetArn)) {
            user.policy(allowOn(action, "*") + "," + denyOn(action, denied));
            refused(disassociate(user, "DisassociateRouteTable", association), action);
        }
        for (List<String> granted : List.of(List.of(tableArn), List.of(subnetArn),
                List.of(ec2Arn("route-table/" + otherTable), ec2Arn("subnet/" + otherSubnet)))) {
            user.policy(allowOn(action, granted));
            refused(disassociate(user, "DisassociateRouteTable", association), action);
        }
        user.policy(allowOn(action, List.of(tableArn, subnetArn)));
        refused(disassociate(user, "DisassociateRouteTable", otherAssociation), action);
        disassociate(user, "DisassociateRouteTable", association).statusCode(200);
        adminEc2("DescribeRouteTables").formParam("RouteTableId.1", table).post("/").then().statusCode(200)
                .body(not(containsString(association)));
        adminEc2("DescribeRouteTables").formParam("RouteTableId.1", otherTable).post("/").then().statusCode(200)
                .body(containsString(otherAssociation));
    }

    /**
     * DisassociateVpcCidrBlock names the association alone, of an IPv4 or of an IPv6 block, and is checked on the VPC
     * whose block it is, so a deny on that VPC holds and a grant on it is enough where one on another is not.
     */
    @ParameterizedTest
    @CsvSource({"CidrBlock, 10.235.0.0/16, cidrBlockAssociation",
            "AmazonProvidedIpv6CidrBlock, true, ipv6CidrBlockAssociation"})
    void aVpcCidrBlockDisassociationIsCheckedOnTheVpcItIsOf(String member, String value, String answered) {
        String action = "ec2:DisassociateVpcCidrBlock";
        String vpc = vpcOf("10.234.0.0/16");
        String other = vpcOf("10.236.0.0/16");
        String association = adminEc2("AssociateVpcCidrBlock").formParam("VpcId", vpc).formParam(member, value)
                .post("/").then().statusCode(200).extract()
                .path("AssociateVpcCidrBlockResponse." + answered + ".associationId");
        User user = user("res-vpc-cidr");

        user.policy(allowOn(action, "*") + "," + denyOn(action, ec2Arn("vpc/" + vpc)));
        refused(disassociate(user, "DisassociateVpcCidrBlock", association), action);
        user.policy(allowOn(action, ec2Arn("vpc/" + other)));
        refused(disassociate(user, "DisassociateVpcCidrBlock", association), action);
        user.policy(allowOn(action, ec2Arn("vpc/" + vpc)));
        disassociate(user, "DisassociateVpcCidrBlock", association).statusCode(200);
        adminEc2("DescribeVpcs").formParam("VpcId.1", vpc).post("/").then().statusCode(200)
                .body(not(containsString(association)));
    }

    /** DisassociateSubnetCidrBlock names the association alone, and is checked on the subnet whose block it is. */
    @Test
    void aSubnetCidrBlockDisassociationIsCheckedOnTheSubnetItIsOf() {
        String action = "ec2:DisassociateSubnetCidrBlock";
        String vpc = vpcOf("10.238.0.0/16");
        String subnet = subnetOf(vpc, "10.238.1.0/24");
        String other = subnetOf(vpc, "10.238.2.0/24");
        String block = adminEc2("AssociateVpcCidrBlock").formParam("VpcId", vpc)
                .formParam("AmazonProvidedIpv6CidrBlock", "true").post("/").then().statusCode(200).extract()
                .path("AssociateVpcCidrBlockResponse.ipv6CidrBlockAssociation.ipv6CidrBlock");
        String association = adminEc2("AssociateSubnetCidrBlock").formParam("SubnetId", subnet)
                .formParam("Ipv6CidrBlock", block.replace("/56", "/64")).post("/").then().statusCode(200).extract()
                .path("AssociateSubnetCidrBlockResponse.ipv6CidrBlockAssociation.associationId");
        User user = user("res-subnet-cidr");

        user.policy(allowOn(action, "*") + "," + denyOn(action, ec2Arn("subnet/" + subnet)));
        refused(disassociate(user, "DisassociateSubnetCidrBlock", association), action);
        user.policy(allowOn(action, ec2Arn("subnet/" + other)));
        refused(disassociate(user, "DisassociateSubnetCidrBlock", association), action);
        user.policy(allowOn(action, ec2Arn("subnet/" + subnet)));
        disassociate(user, "DisassociateSubnetCidrBlock", association).statusCode(200);
    }

    /**
     * The GatewayId of AssociateRouteTable is of either kind of gateway, and ReplaceRouteTableAssociation names what it
     * moves by the association alone, so each is checked on the gateway as well as on the table.
     */
    @Test
    void theRouteTableOfAGatewayIsCheckedOnTheGatewayToo() {
        String associate = "ec2:AssociateRouteTable";
        String replace = "ec2:ReplaceRouteTableAssociation";
        String vpc = vpcOf("10.239.0.0/16");
        String first = routeTableOf(vpc);
        String second = routeTableOf(vpc);
        String internet = adminEc2("CreateInternetGateway").post("/").then().statusCode(200).extract()
                .path("CreateInternetGatewayResponse.internetGateway.internetGatewayId");
        heldUntilTheEnd("InternetGateway", internet, vpc);
        String vpn = adminEc2("CreateVpnGateway").formParam("Type", "ipsec.1").post("/").then().statusCode(200)
                .extract().path("CreateVpnGatewayResponse.vpnGateway.vpnGatewayId");
        heldUntilTheEnd("VpnGateway", vpn, vpc);
        User user = user("res-gateway-table");
        String tables = ec2Arn("route-table/*");

        for (String gateway : List.of("internet-gateway/" + internet, "vpn-gateway/" + vpn)) {
            String id = gateway.substring(gateway.indexOf('/') + 1);
            user.policy(allowOn(associate, tables));
            refused(associateGateway(user, first, id), associate);
            user.policy(allowOn(associate, "*") + "," + denyOn(associate, ec2Arn(gateway)));
            refused(associateGateway(user, first, id), associate);
            user.policy(allowOn(associate, tables) + "," + allowOn(associate, ec2Arn(gateway)));
            String association = associateGateway(user, first, id).statusCode(200).extract()
                    .path("AssociateRouteTableResponse.associationId");

            user.policy(allowOn(replace, tables));
            refused(replaceTable(user, association, second), replace);
            user.policy(allowOn(replace, "*") + "," + denyOn(replace, ec2Arn(gateway)));
            refused(replaceTable(user, association, second), replace);
            user.policy(allowOn(replace, "*") + "," + denyOn(replace, ec2Arn("route-table/" + second)));
            refused(replaceTable(user, association, second), replace);
            user.policy(allowOn(replace, ec2Arn("route-table/" + second)) + "," + allowOn(replace, ec2Arn(gateway)));
            replaceTable(user, association, second).statusCode(200);
        }
    }

    /** Attaches the gateway, and at the end detaches and deletes it. */
    private void heldUntilTheEnd(String kind, String gateway, String vpc) {
        cleanup.register(() -> adminEc2("Delete" + kind).formParam(kind + "Id", gateway).post("/").then()
                .statusCode(200));
        toVpc("Attach" + kind, kind, gateway, vpc);
        cleanup.register(() -> toVpc("Detach" + kind, kind, gateway, vpc));
    }

    private void toVpc(String action, String kind, String gateway, String vpc) {
        adminEc2(action).formParam("VpcId", vpc).formParam(kind + "Id", gateway).post("/").then().statusCode(200);
    }

    private String routeTableOf(String vpc) {
        String table = adminEc2("CreateRouteTable").formParam("VpcId", vpc).post("/").then().statusCode(200).extract()
                .path("CreateRouteTableResponse.routeTable.routeTableId");
        cleanup.register(() -> adminEc2("DeleteRouteTable").formParam("RouteTableId", table).post("/").then()
                .statusCode(200));
        return table;
    }

    private static ValidatableResponse associateGateway(User user, String table, String gateway) {
        return user.query("ec2", "AssociateRouteTable").formParam("Version", "2016-11-15")
                .formParam("RouteTableId", table).formParam("GatewayId", gateway).post("/").then();
    }

    private static ValidatableResponse replaceTable(User user, String association, String table) {
        return user.query("ec2", "ReplaceRouteTableAssociation").formParam("Version", "2016-11-15")
                .formParam("AssociationId", association).formParam("RouteTableId", table).post("/").then();
    }

    /**
     * DeleteNetworkInterfacePermission names the permission alone, and is checked on the network interface it is on, so
     * a deny on that interface holds and a grant on it is enough where one on another is not.
     */
    @Test
    void anInterfacePermissionDeleteIsCheckedOnTheInterfaceItIsOn() {
        String action = "ec2:DeleteNetworkInterfacePermission";
        String subnet = subnetOf(vpcOf("10.237.0.0/16"), "10.237.1.0/24");
        String eni = networkInterface(subnet);
        String other = networkInterface(subnet);
        String permission = adminEc2("CreateNetworkInterfacePermission").formParam("NetworkInterfaceId", eni)
                .formParam("AwsAccountId", BYSTANDER).formParam("Permission", "INSTANCE-ATTACH").post("/").then()
                .statusCode(200).extract().path("CreateNetworkInterfacePermissionResponse.interfacePermission"
                        + ".networkInterfacePermissionId");
        User user = user("res-eni-permission");

        user.policy(allowOn(action, "*") + "," + denyOn(action, ec2Arn("network-interface/" + eni)));
        refused(deletePermission(user, permission), action);
        user.policy(allowOn(action, ec2Arn("network-interface/" + other)));
        refused(deletePermission(user, permission), action);
        user.policy(allowOn(action, ec2Arn("network-interface/" + eni)));
        refused(deletePermission(user, "eni-perm-0123456789abcdef0"), action);
        deletePermission(user, permission).statusCode(200);
        adminEc2("DescribeNetworkInterfacePermissions").post("/").then().statusCode(200)
                .body(not(containsString(permission)));
    }

    private static ValidatableResponse deletePermission(User user, String permission) {
        return user.query("ec2", "DeleteNetworkInterfacePermission").formParam("Version", "2016-11-15")
                .formParam("NetworkInterfacePermissionId", permission).post("/").then();
    }

    private static ValidatableResponse disassociate(User user, String operation, String association) {
        return user.query("ec2", operation).formParam("Version", "2016-11-15").formParam("AssociationId", association)
                .post("/").then();
    }

    /** The ARN of an EC2 {@code resource} ({@code vpc/vpc-1}) of the administrator's account. */
    private static String ec2Arn(String resource) {
        return "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":" + resource;
    }

    private static void tag(String id, String key, String value) {
        adminEc2("CreateTags").formParam("ResourceId.1", id).formParam("Tag.1.Key", key).formParam("Tag.1.Value", value)
                .post("/").then().statusCode(200);
    }

    /** A VPC of {@code cidr}, which an administrator creates, deleted after the test; its id. */
    private String vpcOf(String cidr) {
        String vpc = adminEc2("CreateVpc").formParam("CidrBlock", cidr).post("/").then().statusCode(200).extract()
                .path("CreateVpcResponse.vpc.vpcId");
        cleanup.register(() -> adminEc2("DeleteVpc").formParam("VpcId", vpc).post("/").then().statusCode(200));
        return vpc;
    }

    /** A network interface in {@code subnet}, which an administrator creates, deleted after the test; its id. */
    private String networkInterface(String subnet) {
        String eni = adminEc2("CreateNetworkInterface").formParam("SubnetId", subnet).post("/").then().statusCode(200)
                .extract().path("CreateNetworkInterfaceResponse.networkInterface.networkInterfaceId");
        cleanup.register(() -> adminEc2("DeleteNetworkInterface").formParam("NetworkInterfaceId", eni).post("/").then()
                .statusCode(200));
        return eni;
    }

    /** An Elastic IP address, which an administrator allocates, released after the test; its allocation's id. */
    private String elasticIp() {
        String address = adminEc2("AllocateAddress").formParam("Domain", "vpc").post("/").then().statusCode(200)
                .extract().path("AllocateAddressResponse.allocationId");
        cleanup.register(() -> adminEc2("ReleaseAddress").formParam("AllocationId", address).post("/").then()
                .statusCode(200));
        return address;
    }

    /** The association of {@code address} with {@code eni}, which an administrator makes, ended after the test. */
    private String associateAddress(String address, String eni) {
        String association = adminEc2("AssociateAddress").formParam("AllocationId", address)
                .formParam("NetworkInterfaceId", eni).post("/").then().statusCode(200).extract()
                .path("AssociateAddressResponse.associationId");
        cleanup.register(() -> adminEc2("DisassociateAddress").formParam("AssociationId", association).post("/").then()
                .statusCode(200));
        return association;
    }

    /** A route table of {@code vpc}, which an administrator creates, deleted after the test; its id. */
    private String routeTable(String vpc) {
        String table = adminEc2("CreateRouteTable").formParam("VpcId", vpc).post("/").then().statusCode(200).extract()
                .path("CreateRouteTableResponse.routeTable.routeTableId");
        cleanup.register(() -> adminEc2("DeleteRouteTable").formParam("RouteTableId", table).post("/").then()
                .statusCode(200));
        return table;
    }

    /** The association of {@code table} with {@code subnet}, which an administrator makes, ended after the test. */
    private String associateRouteTable(String table, String subnet) {
        String association = adminEc2("AssociateRouteTable").formParam("RouteTableId", table)
                .formParam("SubnetId", subnet).post("/").then().statusCode(200).extract()
                .path("AssociateRouteTableResponse.associationId");
        cleanup.register(() -> adminEc2("DisassociateRouteTable").formParam("AssociationId", association).post("/")
                .then().statusCode(200));
        return association;
    }

    /**
     * DeleteKeyPair names its key pair by its {@code KeyName}, which its ARN ends in, or by its {@code KeyPairId}, and
     * deletes the one the id names where it gives both. It is checked on that key pair either way, so a deny on its ARN
     * holds, a grant on it is enough, and a grant on another refuses it.
     */
    @Test
    void aKeyPairDeleteIsCheckedOnTheKeyPairItsNameOrItsIdNames() {
        String arns = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":key-pair/";
        String action = "ec2:DeleteKeyPair";
        String kept = "res-kept-" + suffix();
        String keptId = keyPair(kept, "ops");
        String named = "res-named-" + suffix();
        keyPair(named, "ops");
        String identified = "res-identified-" + suffix();
        String identifiedId = keyPair(identified, "ops");
        User user = user("res-key-pair");

        user.policy(allowOn(action, "*") + "," + denyOn(action, arns + kept));
        refused(deleteKeyPair(user, Map.of("KeyName", kept)), action);
        refused(deleteKeyPair(user, Map.of("KeyName", kept, "KeyPairId", "")), action);
        refused(deleteKeyPair(user, Map.of("KeyPairId", keptId)), action);
        refused(deleteKeyPair(user, Map.of("KeyName", named, "KeyPairId", keptId)), action);
        refused(user.query("ec2", "DeleteKeyPair").formParam("Version", "2014-09-01").formParam("KeyPairId", keptId)
                .post("/").then(), action);

        user.policy(allowOn(action, arns + named) + "," + allowOn(action, arns + identified));
        refused(deleteKeyPair(user, Map.of("KeyName", kept)), action);
        refused(deleteKeyPair(user, Map.of("KeyPairId", keptId)), action);
        refused(deleteKeyPair(user, Map.of("KeyName", named, "KeyPairId", keptId)), action);
        // An id naming no key pair leaves the ARN open, which no grant on one key pair covers.
        refused(deleteKeyPair(user, Map.of("KeyPairId", "key-0123456789abcdef0")), action);
        deleteKeyPair(user, Map.of("KeyName", named)).statusCode(200);
        deleteKeyPair(user, Map.of("KeyPairId", identifiedId)).statusCode(200)
                .body("DeleteKeyPairResponse.keyPairId", equalTo(identifiedId));

        adminEc2("DescribeKeyPairs").formParam("KeyPairId.1", keptId).post("/").then().statusCode(200)
                .body("DescribeKeyPairsResponse.keySet.item.keyName", equalTo(kept));
    }

    /**
     * A condition on a key pair's tags reads those of the key pair the request deletes, named by its name or by its id:
     * not those of the key pair whose id another took as its name.
     */
    @Test
    void aKeyPairDeleteReadsTheTagsOfTheKeyPairItDeletes() {
        String action = "ec2:DeleteKeyPair";
        String byName = "res-data-" + suffix();
        String taggedId = keyPair(byName, "data");
        String byId = keyPair("res-data-" + suffix(), "data");
        String other = "res-ops-" + suffix();
        String otherId = keyPair(other, "ops");
        keyPair(taggedId, "ops");
        User user = user("res-key-pair-tag");
        for (String key : List.of("aws:ResourceTag/team", "ec2:ResourceTag/team")) {
            user.policy("{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"arn:aws:ec2:" + REGION + ":"
                    + ACCOUNT + ":key-pair/*\",\"Condition\":{\"StringEquals\":{\"" + key + "\":\"data\"}}}");
            refused(deleteKeyPair(user, Map.of("KeyName", other)), action);
            refused(deleteKeyPair(user, Map.of("KeyPairId", otherId)), action);
        }
        refused(deleteKeyPair(user, Map.of("KeyPairId", "key-0123456789abcdef0")), action);
        refused(deleteKeyPair(user, Map.of("KeyName", taggedId)), action);
        deleteKeyPair(user, Map.of("KeyName", byName)).statusCode(200);
        deleteKeyPair(user, Map.of("KeyPairId", byId)).statusCode(200);
    }

    /**
     * A launch names its placement group by its {@code Placement.GroupName}, which the group's ARN ends in, or by its
     * {@code Placement.GroupId}, and is checked on that group either way, with the group's strategy and tags. So are
     * the tags CreateTags gives the group, which the request names by its id.
     */
    @Test
    void aLaunchIsCheckedOnThePlacementGroupItsNameOrItsIdNames() {
        String action = "ec2:RunInstances";
        String arns = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":placement-group/";
        String kept = "res-kept-" + suffix();
        String keptId = placementGroup(kept, "ops", "cluster");
        String open = "res-open-" + suffix();
        String openId = placementGroup(open, "data", "spread");
        User user = user("res-placement");

        user.policy(allowOn(action, "*") + "," + denyOn(action, arns + kept));
        refused(placedLaunch(user, Map.of("Placement.GroupName", kept)), action);
        refused(placedLaunch(user, Map.of("Placement.GroupId", keptId)), action);
        refused(placedLaunch(user, Map.of("Placement.GroupName", "", "Placement.GroupId", keptId)), action);
        placedLaunch(user, Map.of("Placement.GroupName", open)).statusCode(412);
        placedLaunch(user, Map.of("Placement.GroupId", openId)).statusCode(412);

        for (String condition : List.of("\"aws:ResourceTag/team\":\"ops\"", "\"ec2:ResourceTag/team\":\"ops\"",
                "\"ec2:PlacementGroupStrategy\":\"cluster\"")) {
            user.policy(allowOn(action, "*") + ",{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\""
                    + arns + "*\",\"Condition\":{\"StringEquals\":{" + condition + "}}}");
            refused(placedLaunch(user, Map.of("Placement.GroupName", kept)), action);
            refused(placedLaunch(user, Map.of("Placement.GroupId", keptId)), action);
            placedLaunch(user, Map.of("Placement.GroupId", openId)).statusCode(412);
        }

        user.policy(allowOn("ec2:CreateTags", arns + open));
        refused(tagResource(user, keptId), "ec2:CreateTags");
        tagResource(user, openId).statusCode(200);
    }

    /**
     * CreateNatGateway names the Elastic IPs beside its first in {@code SecondaryAllocationId} and, for a regional
     * gateway, in each {@code AvailabilityZoneAddress}: it is checked on each of them.
     */
    @Test
    void aNatGatewayIsCheckedOnEachElasticIpItNames() {
        String action = "ec2:CreateNatGateway";
        String vpc = vpcOf("10.241.0.0/16");
        String subnet = subnetOf(vpc, "10.241.1.0/24");
        String first = elasticIp();
        String second = elasticIp();
        String kept = elasticIp();
        User user = user("res-nat-addresses");
        user.policy(allowOn(action, "*") + ","
                + denyOn(action, "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":elastic-ip/" + kept));

        admitted(natGateway(user, subnet, first).formParam("SecondaryAllocationId.1", second));
        refused(natGateway(user, subnet, kept).post("/").then(), action);
        refused(natGateway(user, subnet, first).formParam("SecondaryAllocationId.1", kept).post("/").then(), action);
        refused(natGateway(user, subnet, first).formParam("SecondaryAllocationId.1", second)
                .formParam("SecondaryAllocationId.2", kept).post("/").then(), action);
        refused(user.query("ec2", action.substring(4)).formParam("Version", "2016-11-15").formParam("VpcId", vpc)
                .formParam("AvailabilityMode", "regional").formParam("DryRun", "true")
                .formParam("AvailabilityZoneAddress.1.AvailabilityZone", REGION + "a")
                .formParam("AvailabilityZoneAddress.1.AllocationId.1", first)
                .formParam("AvailabilityZoneAddress.2.AvailabilityZone", REGION + "b")
                .formParam("AvailabilityZoneAddress.2.AllocationId.1", second)
                .formParam("AvailabilityZoneAddress.2.AllocationId.2", kept).post("/").then(), action);
    }

    /** An endpoint is checked on a subnet that only its {@code SubnetConfiguration} names. */
    @Test
    void aVpcEndpointIsCheckedOnTheSubnetsOfItsSubnetConfigurations() {
        String vpc = vpcOf("10.242.0.0/16");
        String open = subnetOf(vpc, "10.242.1.0/24");
        String kept = subnetOf(vpc, "10.242.2.0/24");
        String keptArn = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":subnet/" + kept;
        User user = user("res-endpoint-subnets");
        user.policy(allowOn("ec2:*", "*") + "," + denyOn("ec2:CreateVpcEndpoint", keptArn) + ","
                + denyOn("ec2:ModifyVpcEndpoint", keptArn));

        admitted(vpcEndpoint(user, vpc).formParam("SubnetConfiguration.1.SubnetId", open));
        refused(vpcEndpoint(user, vpc).formParam("SubnetConfiguration.1.SubnetId", kept).post("/").then(),
                "ec2:CreateVpcEndpoint");
        refused(vpcEndpoint(user, vpc).formParam("SubnetId.1", open).formParam("SubnetConfiguration.1.SubnetId", open)
                .formParam("SubnetConfiguration.2.SubnetId", kept).post("/").then(), "ec2:CreateVpcEndpoint");

        String endpoint = adminEc2("CreateVpcEndpoint").formParam("VpcId", vpc)
                .formParam("ServiceName", "com.amazonaws." + REGION + ".sqs").formParam("VpcEndpointType", "Interface")
                .formParam("PrivateDnsEnabled", "false").formParam("SubnetId.1", open).post("/").then()
                .statusCode(200).extract().path("CreateVpcEndpointResponse.vpcEndpoint.vpcEndpointId");
        cleanup.register(() -> adminEc2("DeleteVpcEndpoints").formParam("VpcEndpointId.1", endpoint).post("/").then()
                .statusCode(200));
        refused(user.query("ec2", "ModifyVpcEndpoint").formParam("Version", "2016-11-15")
                .formParam("VpcEndpointId", endpoint).formParam("SubnetConfiguration.1.SubnetId", kept).post("/")
                .then(), "ec2:ModifyVpcEndpoint");
    }

    /** A dry run of a public NAT gateway in {@code subnet} on {@code allocation}. */
    private static RequestSpecification natGateway(User user, String subnet, String allocation) {
        return user.query("ec2", "CreateNatGateway").formParam("Version", "2016-11-15").formParam("SubnetId", subnet)
                .formParam("AllocationId", allocation).formParam("DryRun", "true");
    }

    /** A dry run of an interface endpoint for SQS in {@code vpc}, its subnets not given yet. */
    private static RequestSpecification vpcEndpoint(User user, String vpc) {
        return user.query("ec2", "CreateVpcEndpoint").formParam("Version", "2016-11-15").formParam("VpcId", vpc)
                .formParam("ServiceName", "com.amazonaws." + REGION + ".sqs").formParam("VpcEndpointType", "Interface")
                .formParam("PrivateDnsEnabled", "false").formParam("DryRun", "true");
    }

    /** A launch is checked on the group it takes from its launch template too, which also names it either way. */
    @Test
    void aLaunchIsCheckedOnThePlacementGroupOfItsTemplate() {
        String action = "ec2:RunInstances";
        String kept = "res-kept-" + suffix();
        String keptId = placementGroup(kept, "ops", "cluster");
        String open = "res-open-" + suffix();
        placementGroup(open, "data", "spread");
        User user = user("res-template-placement");
        user.policy(allowOn(action, "*") + ","
                + denyOn(action, "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":placement-group/" + kept));

        for (Map<String, String> named : List.of(Map.of("GroupName", kept), Map.of("GroupId", keptId))) {
            RequestSpecification create = adminEc2("CreateLaunchTemplate")
                    .formParam("LaunchTemplateName", "res-placement-" + suffix())
                    .formParam("LaunchTemplateData.ImageId", "ami-0abcdef1234567890")
                    .formParam("LaunchTemplateData.InstanceType", "c5.large");
            named.forEach((member, value) -> create.formParam("LaunchTemplateData.Placement." + member, value));
            String template = create.post("/").then().statusCode(200).extract()
                    .path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
            cleanup.register(() -> adminEc2("DeleteLaunchTemplate").formParam("LaunchTemplateId", template).post("/")
                    .then().statusCode(200));
            refused(templateLaunchDryRun(user, template).post("/").then(), action);
            templateLaunchDryRun(user, template).formParam("Placement.GroupName", open).post("/").then()
                    .statusCode(412);
        }
    }

    /** A change of an instance's placement is checked on the instance and on the host and the group it names. */
    @Test
    void aPlacementChangeIsCheckedOnTheInstanceTheHostAndTheGroup() {
        String action = "ec2:ModifyInstancePlacement";
        String arns = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":";
        String kept = "res-kept-" + suffix();
        String keptId = placementGroup(kept, "ops", "spread");
        String instance = adminEc2("RunInstances").formParam("ImageId", "ami-0abcdef1234567890")
                .formParam("InstanceType", "c5.large").formParam("MinCount", "1").formParam("MaxCount", "1").post("/")
                .then().statusCode(200).extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        cleanup.register(() -> adminEc2("TerminateInstances").formParam("InstanceId.1", instance).post("/").then()
                .statusCode(200));
        String host = adminEc2("AllocateHosts").formParam("InstanceType", "c5.large")
                .formParam("AvailabilityZone", REGION + "a").post("/").then().statusCode(200).extract()
                .path("AllocateHostsResponse.hostIdSet.item");
        cleanup.register(() -> adminEc2("ReleaseHosts").formParam("HostId.1", host).post("/").then().statusCode(200));
        User user = user("res-change-placement");

        user.policy(allowOn(action, "*") + "," + denyOn(action, arns + "placement-group/" + kept) + ","
                + denyOn(action, arns + "dedicated-host/" + host));
        refused(changePlacement(user, instance, Map.of("GroupName", kept)), action);
        refused(changePlacement(user, instance, Map.of("GroupId", keptId)), action);
        refused(changePlacement(user, instance, Map.of("HostId", host)), action);
        // Allowed, and refused by EC2 as the instance runs.
        changePlacement(user, instance, Map.of("GroupName", "")).statusCode(400)
                .body(containsString("InvalidInstanceState"));

        user.policy(allowOn(action, arns + "placement-group/*") + "," + allowOn(action, arns + "dedicated-host/*"));
        refused(changePlacement(user, instance, Map.of("GroupName", kept)), action);
        user.policy(allowOn(action, "*") + ",{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"ec2:Attribute/Tenancy\":\"dedicated\"}}}");
        refused(changePlacement(user, instance, Map.of("Tenancy", "dedicated")), action);
        changePlacement(user, instance, Map.of("Tenancy", "default")).statusCode(400)
                .body(containsString("InvalidInstanceState"));
    }

    private static ValidatableResponse changePlacement(User user, String instance, Map<String, String> change) {
        return user.query("ec2", "ModifyInstancePlacement").formParam("Version", "2016-11-15")
                .formParam("InstanceId", instance).formParams(change).post("/").then();
    }

    private static ValidatableResponse placedLaunch(User user, Map<String, String> placement) {
        return runInstancesDryRun(user, "c5.large").formParams(placement).post("/").then();
    }

    private static ValidatableResponse tagResource(User user, String id) {
        return user.query("ec2", "CreateTags").formParam("Version", "2016-11-15").formParam("ResourceId.1", id)
                .formParam("Tag.1.Key", "stage").formParam("Tag.1.Value", "test").post("/").then();
    }

    /** A placement group tagged {@code team}, which an administrator makes, deleted after the test; its id. */
    private String placementGroup(String name, String team, String strategy) {
        RequestSpecification request = adminEc2("CreatePlacementGroup").formParam("GroupName", name)
                .formParam("Strategy", strategy).formParam("TagSpecification.1.ResourceType", "placement-group")
                .formParam("TagSpecification.1.Tag.1.Key", "team").formParam("TagSpecification.1.Tag.1.Value", team);
        String id = ("spread".equals(strategy) ? request.formParam("SpreadLevel", "rack") : request).post("/").then()
                .statusCode(200).extract().path("CreatePlacementGroupResponse.placementGroup.groupId");
        cleanup.register(() -> adminEc2("DeletePlacementGroup").formParam("GroupName", name).post("/").then()
                .statusCode(200));
        return id;
    }

    /** A key pair named {@code name}, tagged {@code team}, which an administrator makes, deleted after the test. */
    private String keyPair(String name, String team) {
        String id = adminEc2("CreateKeyPair").formParam("KeyName", name)
                .formParam("TagSpecification.1.ResourceType", "key-pair")
                .formParam("TagSpecification.1.Tag.1.Key", "team")
                .formParam("TagSpecification.1.Tag.1.Value", team).post("/").then().statusCode(200).extract()
                .path("CreateKeyPairResponse.keyPairId");
        cleanup.register(() -> adminEc2("DeleteKeyPair").formParam("KeyPairId", id).post("/").then().statusCode(200));
        return id;
    }

    private static ValidatableResponse deleteKeyPair(User user, Map<String, String> named) {
        return user.query("ec2", "DeleteKeyPair").formParam("Version", "2016-11-15").formParams(named).post("/").then();
    }

    private static RequestSpecification adminEc2(String action) {
        return admin("ec2").formParam("Action", action).formParam("Version", "2016-11-15");
    }

    /** A subnet of {@code cidr} in {@code vpc}, which an administrator creates, deleted after the test; its id. */
    private String subnetOf(String vpc, String cidr) {
        String subnet = adminEc2("CreateSubnet").formParam("VpcId", vpc).formParam("CidrBlock", cidr).post("/").then()
                .statusCode(200).extract().path("CreateSubnetResponse.subnet.subnetId");
        cleanup.register(() -> adminEc2("DeleteSubnet").formParam("SubnetId", subnet).post("/").then()
                .statusCode(200));
        return subnet;
    }

    private static ValidatableResponse replaceAcl(User user, String association, String acl) {
        return user.query("ec2", "ReplaceNetworkAclAssociation").formParam("Version", "2016-11-15")
                .formParam("AssociationId", association).formParam("NetworkAclId", acl).post("/").then();
    }

    /** An instance profile holding no role, which an administrator creates, removed after the test; its name. */
    private String instanceProfile() {
        String name = "res-profile-" + suffix();
        cleanup.register(() -> EnforcementFixtures.removeInstanceProfile(baseUri.getPort(), auth(ADMIN, "iam"), name));
        admin("iam").formParam("Action", "CreateInstanceProfile").formParam("InstanceProfileName", name)
                .post("/").then().statusCode(200);
        return name;
    }

    /**
     * The id of the association of {@code profile} with an instance tagged {@code department}, which an administrator
     * launches and associates, the instance terminated after the test.
     */
    private String associatedInstance(String profile, String department) {
        String instanceId = admin("ec2").formParam("Action", "RunInstances").formParam("Version", "2016-11-15")
                .formParam("ImageId", "ami-0abcdef1234567890").formParam("InstanceType", "t3.micro")
                .formParam("MinCount", "1").formParam("MaxCount", "1")
                .formParam("TagSpecification.1.ResourceType", "instance")
                .formParam("TagSpecification.1.Tag.1.Key", "department")
                .formParam("TagSpecification.1.Tag.1.Value", department).post("/").then().statusCode(200).extract()
                .path("RunInstancesResponse.instancesSet.item.instanceId");
        cleanup.register(() -> admin("ec2").formParam("Action", "TerminateInstances").formParam("Version", "2016-11-15")
                .formParam("InstanceId.1", instanceId).post("/").then().statusCode(200));
        return admin("ec2").formParam("Action", "AssociateIamInstanceProfile").formParam("Version", "2016-11-15")
                .formParam("InstanceId", instanceId).formParam("IamInstanceProfile.Name", profile).post("/").then()
                .statusCode(200).extract()
                .path("AssociateIamInstanceProfileResponse.iamInstanceProfileAssociation.associationId");
    }

    private static ValidatableResponse replaceProfile(User user, String association, String profile) {
        return user.query("ec2", "ReplaceIamInstanceProfileAssociation").formParam("Version", "2016-11-15")
                .formParam("AssociationId", association).formParam("IamInstanceProfile.Name", profile).post("/")
                .then();
    }

    private static ValidatableResponse detachProfile(User user, String association) {
        return user.query("ec2", "DisassociateIamInstanceProfile").formParam("Version", "2016-11-15")
                .formParam("AssociationId", association).post("/").then();
    }

    /**
     * EC2 Instance Connect's SendSSHPublicKey and SendSerialConsoleSSHPublicKey are checked on the instance their
     * {@code InstanceId} names, under the ARN EC2 gives it, so a grant on one instance does not reach another.
     */
    @Test
    void anInstanceConnectKeyIsCheckedOnTheInstanceItIsSentTo() {
        String instanceId = admin("ec2").formParam("Action", "RunInstances").formParam("Version", "2016-11-15")
                .formParam("ImageId", "ami-0abcdef1234567890").formParam("InstanceType", "t3.micro")
                .formParam("MinCount", "1").formParam("MaxCount", "1").post("/").then().statusCode(200).extract()
                .path("RunInstancesResponse.instancesSet.item.instanceId");
        cleanup.register(() -> admin("ec2").formParam("Action", "TerminateInstances").formParam("Version", "2016-11-15")
                .formParam("InstanceId.1", instanceId).post("/").then().statusCode(200));
        // Mock mode settles a launch on the first DescribeInstances; a key needs a running instance.
        admin("ec2").formParam("Action", "DescribeInstances").formParam("Version", "2016-11-15")
                .formParam("InstanceId.1", instanceId).post("/").then().statusCode(200);
        String instance = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":instance/";

        User user = user("res-instance-connect");
        user.policy(allowOn("ec2-instance-connect:SendSSHPublicKey", instance + instanceId) + ","
                + allowOn("ec2-instance-connect:SendSerialConsoleSSHPublicKey", instance + instanceId));
        sendSshPublicKey(user, "SendSSHPublicKey", instanceId).statusCode(200);
        refusedJson(sendSshPublicKey(user, "SendSSHPublicKey", "i-0000000000000000f"),
                "ec2-instance-connect:SendSSHPublicKey");
        refusedJson(sendSshPublicKey(user, "SendSerialConsoleSSHPublicKey", "i-0000000000000000f"),
                "ec2-instance-connect:SendSerialConsoleSSHPublicKey");
    }

    /**
     * RunInstances is checked on each security group its {@code SecurityGroupId.N} names, or its primary network
     * interface's {@code NetworkInterface.1.SecurityGroupId.N} does, so a deny on one holds against a grant on
     * {@code *}. Its {@code Placement.GroupId} is the placement group's id, so a deny on a security group of the same
     * id does not reach a launch naming it there, which the handler refuses.
     */
    @Test
    void runInstancesIsCheckedOnItsSecurityGroupsAndNotOnItsPlacementGroupId() {
        String group = admin("ec2").formParam("Action", "CreateSecurityGroup").formParam("Version", "2016-11-15")
                .formParam("GroupName", "res-launch-" + suffix()).formParam("GroupDescription", "launch")
                .post("/").then().statusCode(200).extract().path("CreateSecurityGroupResponse.groupId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteSecurityGroup").formParam("Version", "2016-11-15")
                .formParam("GroupId", group).post("/").then().statusCode(200));

        User user = user("res-run-instances");
        user.policy(allowOn("ec2:RunInstances", "*") + ","
                + denyOn("ec2:RunInstances", "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":security-group/" + group));
        refused(runInstancesDryRun(user).formParam("SecurityGroupId.1", group).post("/").then(), "ec2:RunInstances");
        refused(runInstancesDryRun(user).formParam("NetworkInterface.1.DeviceIndex", "0")
                .formParam("NetworkInterface.1.SecurityGroupId.1", group).post("/").then(), "ec2:RunInstances");
        runInstancesDryRun(user).formParam("Placement.GroupId", group).post("/").then().statusCode(400)
                .body(containsString("InvalidPlacementGroupId.Malformed"));
    }

    /**
     * A launch naming a launch template takes the template's parameters where it gives none of its own, as botocore
     * documents RunInstances' {@code LaunchTemplate}, and is checked on the resources they name: a deny on the
     * template's security group refuses a launch giving no group of its own, and not one giving another, as the EC2
     * handler reads it (not the SDK's {@code SecurityGroupIds}, which it ignores, nor a list numbered from past 1), nor
     * one onto an existing interface, which has its own groups; a deny on its image refuses a launch giving a blank
     * image, which the handler replaces with it. Each resource
     * carries {@code ec2:LaunchTemplate}, the template's ARN, whether the launch names it by its id or its name, and
     * {@code ec2:IsLaunchTemplateResource}, true unless the
     * request names the resource itself, so the EC2 user guide's policy allowing a launch "only if they use a specific
     * launch template" lets such a launch through and refuses one overriding the template's group.
     */
    @Test
    void runInstancesTakesTheResourcesOfItsLaunchTemplateWhereItGivesNoneOfItsOwn() {
        String group = securityGroup("res-template-");
        String other = securityGroup("res-override-");
        String templateName = "res-template-" + suffix();
        String template = admin("ec2").formParam("Action", "CreateLaunchTemplate").formParam("Version", "2016-11-15")
                .formParam("LaunchTemplateName", templateName)
                .formParam("LaunchTemplateData.ImageId", "ami-0abcdef1234567890")
                .formParam("LaunchTemplateData.SecurityGroupId.1", group)
                .post("/").then().statusCode(200).extract()
                .path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteLaunchTemplate")
                .formParam("Version", "2016-11-15").formParam("LaunchTemplateId", template).post("/").then()
                .statusCode(200));

        User denied = user("res-template-group");
        denied.policy(allowOn("ec2:RunInstances", "*") + ","
                + denyOn("ec2:RunInstances", "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":security-group/" + group));
        refused(templateLaunchDryRun(denied, template).post("/").then(), "ec2:RunInstances");
        // A launch naming the template by its name takes its group as one naming it by its id does.
        refused(denied.query("ec2", "RunInstances").formParam("Version", "2016-11-15")
                .formParam("LaunchTemplate.LaunchTemplateName", templateName).formParam("MinCount", "1")
                .formParam("MaxCount", "1").formParam("DryRun", "true").post("/").then(), "ec2:RunInstances");
        // The SDK's spelling, which the EC2 handler does not read, leaves the template's group in place.
        refused(templateLaunchDryRun(denied, template).formParam("SecurityGroupIds.1", other).post("/").then(),
                "ec2:RunInstances");
        // Nor does a list numbered from past 1, which the handler reads as no group of the request's.
        refused(templateLaunchDryRun(denied, template).formParam("SecurityGroupId.2", other).post("/").then(),
                "ec2:RunInstances");
        templateLaunchDryRun(denied, template).formParam("SecurityGroupId.1", other)
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        // A launch onto an existing interface has that interface's groups, not the template's.
        String eni = admin("ec2").formParam("Action", "CreateNetworkInterface").formParam("Version", "2016-11-15")
                .formParam("SubnetId", Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT)).post("/").then()
                .statusCode(200).extract().path("CreateNetworkInterfaceResponse.networkInterface.networkInterfaceId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteNetworkInterface")
                .formParam("Version", "2016-11-15").formParam("NetworkInterfaceId", eni).post("/").then()
                .statusCode(200));
        templateLaunchDryRun(denied, template).formParam("NetworkInterface.1.DeviceIndex", "0")
                .formParam("NetworkInterface.1.NetworkInterfaceId", eni)
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        // A blank image is no image of the request's: the launch takes the template's, and is checked on it.
        User noImage = user("res-template-image");
        noImage.policy(allowOn("ec2:RunInstances", "*") + ","
                + denyOn("ec2:RunInstances", "arn:aws:ec2:" + REGION + "::image/ami-0abcdef1234567890"));
        refused(templateLaunchDryRun(noImage, template).formParam("ImageId", "").post("/").then(),
                "ec2:RunInstances");
        templateLaunchDryRun(noImage, template).formParam("ImageId", "ami-0fedcba9876543210")
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));

        User onlyTheTemplate = user("res-template-only");
        onlyTheTemplate.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":\"*\","
                + "\"Condition\":{\"ArnLike\":{\"ec2:LaunchTemplate\":\"arn:aws:ec2:" + REGION + ":" + ACCOUNT
                + ":launch-template/" + template + "\"},\"Bool\":{\"ec2:IsLaunchTemplateResource\":\"true\"}}}");
        templateLaunchDryRun(onlyTheTemplate, template).post("/").then().statusCode(412)
                .body(containsString("DryRunOperation"));
        // A launch naming the template by its name is given its ARN as one naming its id is.
        onlyTheTemplate.query("ec2", "RunInstances").formParam("Version", "2016-11-15")
                .formParam("LaunchTemplate.LaunchTemplateName", templateName).formParam("MinCount", "1")
                .formParam("MaxCount", "1").formParam("DryRun", "true").post("/").then().statusCode(412)
                .body(containsString("DryRunOperation"));
        refused(templateLaunchDryRun(onlyTheTemplate, template).formParam("SecurityGroupId.1", other)
                .post("/").then(), "ec2:RunInstances");
    }

    /**
     * A fleet's configs are read under the wire name botocore gives CreateFleet's list, by its handler as by its
     * authorization: configs sent as {@code LaunchTemplateConfig.N}, ModifyFleet's name for its list, launch nothing,
     * where they launched from a template the authorization had not read.
     */
    @Test
    void createFleetLaunchesFromNoConfigItsAuthorizationDoesNotRead() {
        String template = admin("ec2").formParam("Action", "CreateLaunchTemplate").formParam("Version", "2016-11-15")
                .formParam("LaunchTemplateName", "res-fleet-wire-" + suffix())
                .formParam("LaunchTemplateData.ImageId", "ami-0abcdef1234567890")
                .formParam("LaunchTemplateData.InstanceType", "t3.micro")
                .post("/").then().statusCode(200).extract()
                .path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteLaunchTemplate")
                .formParam("Version", "2016-11-15").formParam("LaunchTemplateId", template).post("/").then()
                .statusCode(200));

        User denied = user("res-fleet-wire");
        denied.policy(allowOn("ec2:CreateFleet", "*") + ","
                + denyOn("ec2:CreateFleet", "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":launch-template/" + template));
        refused(fleetDryRun(denied, "LaunchTemplateConfigs", template).post("/").then(), "ec2:CreateFleet");
        fleetDryRun(denied, "LaunchTemplateConfig", template).post("/").then().statusCode(400)
                .body(containsString("MissingParameter"));
    }

    /**
     * A fleet's launches are checked as {@code ec2:RunInstances} on the resources each takes from its config's launch
     * template, as the Service Authorization Reference's CreateFleet says ("To specify resource-level permissions for
     * resources specified in a launch template, you must include the resources in the RunInstances action
     * statement"): a caller allowed {@code ec2:CreateFleet} alone is refused, as is one denied the template's group,
     * image or subnet; an override giving its own image or subnet takes the template's no more, being checked as
     * {@code ec2:CreateFleet} on its own. Each resource carries {@code ec2:LaunchTemplate}, the template's ARN, whether
     * the config names it by its id or its name, and {@code ec2:IsLaunchTemplateResource}, true.
     */
    @Test
    void createFleetIsCheckedAsRunInstancesOnWhatItsLaunchTemplatesGive() {
        String group = securityGroup("res-fleet-template-");
        String subnet = Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT);
        String templateName = "res-fleet-template-" + suffix();
        String template = admin("ec2").formParam("Action", "CreateLaunchTemplate").formParam("Version", "2016-11-15")
                .formParam("LaunchTemplateName", templateName)
                .formParam("LaunchTemplateData.ImageId", "ami-0abcdef1234567890")
                .formParam("LaunchTemplateData.InstanceType", "t3.micro")
                .formParam("LaunchTemplateData.NetworkInterface.1.DeviceIndex", "0")
                .formParam("LaunchTemplateData.NetworkInterface.1.SubnetId", subnet)
                .formParam("LaunchTemplateData.NetworkInterface.1.SecurityGroupId.1", group)
                .post("/").then().statusCode(200).extract()
                .path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteLaunchTemplate")
                .formParam("Version", "2016-11-15").formParam("LaunchTemplateId", template).post("/").then()
                .statusCode(200));
        String prefix = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":";
        String image = "arn:aws:ec2:" + REGION + "::image/ami-0abcdef1234567890";

        User fleetOnly = user("res-fleet-only");
        fleetOnly.policy(allowOn("ec2:CreateFleet", "*"));
        refused(fleetDryRun(fleetOnly, "LaunchTemplateConfigs", template).post("/").then(), "ec2:RunInstances");

        User noGroup = user("res-fleet-group");
        noGroup.policy(allowOn("ec2:CreateFleet", "*") + "," + allowOn("ec2:RunInstances", "*") + ","
                + denyOn("ec2:RunInstances", prefix + "security-group/" + group));
        fleetDryRun(noGroup, "LaunchTemplateConfigs", template).post("/").then().statusCode(403)
                .body(containsString("not authorized to perform: ec2:RunInstances on resource: " + prefix
                        + "security-group/" + group));

        User noImage = user("res-fleet-image");
        noImage.policy(allowOn("ec2:CreateFleet", "*") + "," + allowOn("ec2:RunInstances", "*") + ","
                + denyOn("ec2:RunInstances", image));
        refused(fleetDryRun(noImage, "LaunchTemplateConfigs", template).post("/").then(), "ec2:RunInstances");
        fleetDryRun(noImage, "LaunchTemplateConfigs", template)
                .formParam("LaunchTemplateConfigs.1.Overrides.1.ImageId", "ami-0fedcba9876543210")
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));

        User noSubnet = user("res-fleet-subnet");
        noSubnet.policy(allowOn("ec2:CreateFleet", "*") + "," + allowOn("ec2:RunInstances", "*") + ","
                + denyOn("ec2:RunInstances", prefix + "subnet/" + subnet));
        refused(fleetDryRun(noSubnet, "LaunchTemplateConfigs", template).post("/").then(), "ec2:RunInstances");
        fleetDryRun(noSubnet, "LaunchTemplateConfigs", template)
                .formParam("LaunchTemplateConfigs.1.Overrides.1.SubnetId",
                        Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT))
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));

        User onlyTheTemplate = user("res-fleet-template-only");
        onlyTheTemplate.policy(allowOn("ec2:CreateFleet", "*") + ",{\"Effect\":\"Allow\",\"Action\":"
                + "\"ec2:RunInstances\",\"Resource\":\"*\",\"Condition\":{\"ArnLike\":{\"ec2:LaunchTemplate\":\""
                + prefix + "launch-template/" + template + "\"},\"Bool\":{\"ec2:IsLaunchTemplateResource\":\"true\"}}}");
        fleetDryRun(onlyTheTemplate, "LaunchTemplateConfigs", template).post("/").then().statusCode(412)
                .body(containsString("DryRunOperation"));
        onlyTheTemplate.query("ec2", "CreateFleet").formParam("Version", "2016-11-15").formParam("Type", "instant")
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateName", templateName)
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1")
                .formParam("TargetCapacitySpecification.TotalTargetCapacity", "1")
                .formParam("TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                .formParam("DryRun", "true").post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        User anotherTemplate = user("res-fleet-other-template");
        anotherTemplate.policy(allowOn("ec2:CreateFleet", "*") + ",{\"Effect\":\"Allow\",\"Action\":"
                + "\"ec2:RunInstances\",\"Resource\":\"*\",\"Condition\":{\"ArnLike\":{\"ec2:LaunchTemplate\":\""
                + prefix + "launch-template/lt-0123456789abcdef0\"}}}");
        refused(fleetDryRun(anotherTemplate, "LaunchTemplateConfigs", template).post("/").then(),
                "ec2:RunInstances");
    }

    /**
     * A launch is checked on what RunInstances uses beside what it names, as the Service Authorization Reference's
     * scenarios of the action require: the network interface and the root volume it makes, and the VPC's default
     * security group where it names none. The EC2 user guide's policy allowing launches from two AMIs lists
     * {@code volume/*}, {@code security-group/*} and {@code network-interface/*} for that, so a policy leaving out
     * either made resource refuses every launch, and one allowing a single group refuses a launch taking the default.
     */
    @Test
    void runInstancesIsCheckedOnTheResourcesItMakesAndTheDefaultGroupItTakes() {
        String other = securityGroup("res-used-");
        String own = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":";
        List<String> guide = List.of("arn:aws:ec2:" + REGION + "::image/ami-*", own + "instance/*", own + "volume/*",
                own + "key-pair/*", own + "security-group/*", own + "subnet/*", own + "network-interface/*");
        User allowed = user("res-used-guide");
        allowed.policy(allowOn("ec2:RunInstances", guide));
        runInstancesDryRun(allowed).post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        for (String left : List.of(own + "volume/*", own + "network-interface/*")) {
            User without = user("res-used-" + left.substring(left.lastIndexOf(':') + 1, left.indexOf('/')));
            without.policy(allowOn("ec2:RunInstances", guide.stream().filter(arn -> !arn.equals(left)).toList()));
            refused(runInstancesDryRun(without).post("/").then(), "ec2:RunInstances");
        }
        User oneGroup = user("res-used-group");
        oneGroup.policy(allowOn("ec2:RunInstances", guide.stream()
                .map(arn -> arn.equals(own + "security-group/*") ? own + "security-group/" + other : arn).toList()));
        refused(runInstancesDryRun(oneGroup).post("/").then(), "ec2:RunInstances");
        runInstancesDryRun(oneGroup).formParam("SecurityGroupId.1", other)
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        // A launch onto an existing interface makes none and takes that interface's groups, not the default.
        String eni = networkInterface(Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT));
        User onto = user("res-used-eni");
        onto.policy(allowOn("ec2:RunInstances", guide.stream()
                .map(arn -> arn.equals(own + "security-group/*") ? own + "security-group/" + other
                        : arn.equals(own + "network-interface/*") ? own + "network-interface/" + eni : arn).toList()));
        refused(runInstancesDryRun(onto).post("/").then(), "ec2:RunInstances");
        runInstancesDryRun(onto).formParam("NetworkInterface.1.DeviceIndex", "0")
                .formParam("NetworkInterface.1.NetworkInterfaceId", eni)
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
    }

    /**
     * The EC2 User Guide's policy that "allows users to launch instances using only the specified subnet" lists that
     * subnet beside the other resources of a launch, and with it "the group can't launch instances into any another
     * subnet": one naming no subnet is checked on the one it is placed in, its zone's or its existing interface's.
     */
    @Test
    void theGuidesPolicyKeepingLaunchesToOneSubnetChecksTheSubnetTheLaunchIsPlacedIn() {
        String own = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":";
        String allowed = Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT);
        User user = user("res-placed-subnet");
        user.policy(allowOn("ec2:RunInstances", List.of("arn:aws:ec2:" + REGION + "::image/ami-*",
                own + "network-interface/*", own + "instance/*", own + "subnet/" + allowed, own + "volume/*",
                own + "key-pair/*", own + "security-group/*")));
        for (Map<String, String> into : List.of(Map.of("SubnetId", allowed),
                Map.of("Placement.AvailabilityZone", REGION + "b"),
                Map.of("NetworkInterface.1.DeviceIndex", "0", "NetworkInterface.1.NetworkInterfaceId",
                        networkInterface(allowed)))) {
            runInstancesDryRun(user).formParams(into).post("/").then().statusCode(412)
                    .body(containsString("DryRunOperation"));
        }
        for (Map<String, String> into : List.of(Map.<String, String>of(),
                Map.of("Placement.AvailabilityZone", REGION + "a"),
                Map.of("NetworkInterface.1.DeviceIndex", "0", "NetworkInterface.1.NetworkInterfaceId",
                        networkInterface(Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT))))) {
            refused(runInstancesDryRun(user).formParams(into).post("/").then(), "ec2:RunInstances");
        }
    }

    /**
     * The EC2 User Guide's policy denying a launch into any subnet but one, "by denying permission to create a network
     * interface, except where subnet subnet-12345678 is specified": the launch into that subnet goes through, and one
     * into another subnet is refused, as the interface the launch makes carries the subnet it is made in.
     */
    @Test
    void theGuidesPolicyKeepingLaunchesToOneSubnetChecksTheInterfaceTheLaunchMakes() {
        String own = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":";
        String allowed = Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT);
        User user = user("res-made-subnet");
        user.policy("{\"Effect\":\"Deny\",\"Action\":\"ec2:RunInstances\",\"Resource\":[\"" + own
                + "network-interface/*\"],\"Condition\":{\"ArnNotEquals\":{\"ec2:Subnet\":\"" + own + "subnet/"
                + allowed + "\"}}}," + allowOn("ec2:RunInstances", List.of("arn:aws:ec2:" + REGION + "::image/ami-*",
                own + "network-interface/*", own + "instance/*", own + "subnet/*", own + "volume/*",
                own + "key-pair/*", own + "security-group/*")));
        runInstancesDryRun(user).formParam("SubnetId", allowed)
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(runInstancesDryRun(user).formParam("SubnetId", Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT))
                .post("/").then(), "ec2:RunInstances");
    }

    /**
     * The EC2 User Guide's policy that "allows users to launch instances only if the EBS volumes for the instance are
     * encrypted": a launch whose root volume is encrypted goes through, and one whose root volume is not, or which
     * makes another volume that is not, is refused, each volume the launch makes being checked on its own keys.
     */
    @Test
    void theGuidesPolicyAllowingOnlyEncryptedVolumesChecksEachVolumeTheLaunchMakes() {
        User user = user("res-made-encrypted");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":[\"arn:aws:ec2:*:*:volume/*\"],"
                + "\"Condition\":{\"Bool\":{\"ec2:Encrypted\":\"true\"}}}," + allowOn("ec2:RunInstances",
                List.of("arn:aws:ec2:*::image/ami-*", "arn:aws:ec2:*:*:network-interface/*",
                        "arn:aws:ec2:*:*:instance/*", "arn:aws:ec2:*:*:subnet/*", "arn:aws:ec2:*:*:key-pair/*",
                        "arn:aws:ec2:*:*:security-group/*")));
        runInstancesDryRun(user).formParam("BlockDeviceMapping.1.DeviceName", "/dev/xvda")
                .formParam("BlockDeviceMapping.1.Ebs.Encrypted", "true")
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(runInstancesDryRun(user).post("/").then(), "ec2:RunInstances");
        refused(runInstancesDryRun(user).formParam("BlockDeviceMapping.1.DeviceName", "/dev/xvda")
                .formParam("BlockDeviceMapping.1.Ebs.Encrypted", "true")
                .formParam("BlockDeviceMapping.2.DeviceName", "/dev/sdf")
                .formParam("BlockDeviceMapping.2.Ebs.VolumeSize", "10")
                .post("/").then(), "ec2:RunInstances");
    }

    /**
     * The EBS User Guide's condition allowing a volume "only if the volume size is less than 20 GiB", on the volumes a
     * launch makes, which the Service Reference gives {@code ec2:VolumeSize} for: a launch of the 8 GiB default root
     * goes through, and one whose root or another volume it makes is larger is refused.
     */
    @Test
    void theGuidesVolumeSizeConditionChecksEachVolumeTheLaunchMakes() {
        User user = user("res-made-size");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":[\"arn:aws:ec2:*:*:volume/*\"],"
                + "\"Condition\":{\"NumericLessThan\":{\"ec2:VolumeSize\":\"20\"}}}," + allowOn("ec2:RunInstances",
                List.of("arn:aws:ec2:*::image/ami-*", "arn:aws:ec2:*:*:network-interface/*",
                        "arn:aws:ec2:*:*:instance/*", "arn:aws:ec2:*:*:subnet/*", "arn:aws:ec2:*:*:key-pair/*",
                        "arn:aws:ec2:*:*:security-group/*")));
        runInstancesDryRun(user).post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(runInstancesDryRun(user).formParam("BlockDeviceMapping.1.DeviceName", "/dev/xvda")
                .formParam("BlockDeviceMapping.1.Ebs.VolumeSize", "30")
                .post("/").then(), "ec2:RunInstances");
        refused(runInstancesDryRun(user).formParam("BlockDeviceMapping.1.DeviceName", "/dev/sdf")
                .formParam("BlockDeviceMapping.1.Ebs.VolumeSize", "30")
                .post("/").then(), "ec2:RunInstances");
    }

    /**
     * A grant on the volumes a launch makes conditioned on their IOPS, throughput or parent snapshot, which the Service
     * Reference also gives a launch's volumes: each volume is checked on what it will hold, its type's baseline
     * included (the image's gp2 root holds 100 IOPS for its 8 GiB), and one made with none of the key's value (an st1
     * volume's IOPS, a gp2 volume's throughput) carries no key, so the grant refuses it. A Deny above a number of IOPS
     * refuses a gp2 volume whose size gives it more.
     */
    @Test
    void eachVolumeTheLaunchMakesIsCheckedOnItsIopsThroughputAndParentSnapshot() {
        String volume = admin("ec2").formParam("Action", "CreateVolume").formParam("Version", "2016-11-15")
                .formParam("AvailabilityZone", REGION + "a").formParam("Size", "8")
                .post("/").then().statusCode(200).extract().path("CreateVolumeResponse.volumeId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteVolume").formParam("Version", "2016-11-15")
                .formParam("VolumeId", volume).post("/").then().statusCode(200));
        String snapshot = admin("ec2").formParam("Action", "CreateSnapshot").formParam("Version", "2016-11-15")
                .formParam("VolumeId", volume).post("/").then().statusCode(200)
                .extract().path("CreateSnapshotResponse.snapshotId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteSnapshot").formParam("Version", "2016-11-15")
                .formParam("SnapshotId", snapshot).post("/").then().statusCode(200));

        User iops = volumesOnlyIf("res-made-iops", "{\"NumericLessThanEquals\":{\"ec2:VolumeIops\":\"3000\"}}");
        rootDryRun(iops, Map.of("VolumeType", "io1", "Iops", "3000", "VolumeSize", "100"))
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(rootDryRun(iops, Map.of("VolumeType", "io1", "Iops", "4000", "VolumeSize", "100"))
                .post("/").then(), "ec2:RunInstances");
        runInstancesDryRun(iops).post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(runInstancesDryRun(iops).formParam("BlockDeviceMapping.1.DeviceName", "/dev/sdf")
                .formParam("BlockDeviceMapping.1.Ebs.VolumeType", "st1")
                .formParam("BlockDeviceMapping.1.Ebs.VolumeSize", "125").post("/").then(), "ec2:RunInstances");

        User fast = user("res-made-fast");
        fast.policy(allowOn("ec2:RunInstances", "*") + "," + denyAbove3000Iops("ec2:RunInstances"));
        rootDryRun(fast, Map.of("VolumeType", "gp2", "VolumeSize", "1000"))
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(rootDryRun(fast, Map.of("VolumeType", "gp2", "VolumeSize", "1001"))
                .post("/").then(), "ec2:RunInstances");

        User throughput = volumesOnlyIf("res-made-throughput",
                "{\"NumericLessThanEquals\":{\"ec2:VolumeThroughput\":\"250\"}}");
        rootDryRun(throughput, Map.of("VolumeType", "gp3"))
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(rootDryRun(throughput, Map.of("VolumeType", "gp3", "Throughput", "500"))
                .post("/").then(), "ec2:RunInstances");
        // The image's gp2 root holds no throughput.
        refused(runInstancesDryRun(throughput).post("/").then(), "ec2:RunInstances");

        User parent = volumesOnlyIf("res-made-parent",
                "{\"ArnLike\":{\"ec2:ParentSnapshot\":\"arn:aws:ec2:*:*:snapshot/*\"}}");
        rootDryRun(parent, Map.of("SnapshotId", snapshot))
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(runInstancesDryRun(parent).post("/").then(), "ec2:RunInstances");
    }

    /**
     * CreateVolume is checked on the volume it makes with the keys the volume will hold, as the Service Reference
     * lists them on volume for CreateVolume: a gp3 the request names no IOPS for holds its 3000 and a gp2 3 for each GiB,
     * which a grant up to 3000 allows and one of io1 at 4000 does not; ec2:KmsKeyId is the key the request gives; ec2:AvailabilityZoneId is
     * the id of the zone it names. A dry run makes nothing.
     */
    @Test
    void aCreateVolumeIsCheckedOnTheKeysTheVolumeWillHold() {
        User iops = createVolumeOnlyIf("res-cv-iops", "{\"NumericLessThanEquals\":{\"ec2:VolumeIops\":\"3000\"}}");
        createVolumeDryRun(iops, Map.of("VolumeType", "gp3", "Size", "10"))
                .statusCode(412).body(containsString("DryRunOperation"));
        refused(createVolumeDryRun(iops, Map.of("VolumeType", "io1", "Size", "100", "Iops", "4000")),
                "ec2:CreateVolume");
        createVolumeDryRun(iops, Map.of("VolumeType", "gp2", "Size", "1000"))
                .statusCode(412).body(containsString("DryRunOperation"));
        refused(createVolumeDryRun(iops, Map.of("VolumeType", "gp2", "Size", "1001")), "ec2:CreateVolume");

        String key = "arn:aws:kms:" + REGION + ":" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
        User byKey = createVolumeOnlyIf("res-cv-kms", "{\"StringEquals\":{\"ec2:KmsKeyId\":\"" + key + "\"}}");
        createVolumeDryRun(byKey, Map.of("Size", "10", "Encrypted", "true", "KmsKeyId", key))
                .statusCode(412).body(containsString("DryRunOperation"));
        refused(createVolumeDryRun(byKey, Map.of("Size", "10")), "ec2:CreateVolume");

        User byZone = createVolumeOnlyIf("res-cv-zone",
                "{\"StringEquals\":{\"ec2:AvailabilityZoneId\":\"use1-az1\"}}");
        createVolumeDryRun(byZone, Map.of("Size", "10")).statusCode(412).body(containsString("DryRunOperation"));
        refused(createVolumeDryRun(byZone, Map.of("Size", "10", "AvailabilityZone", REGION + "b")),
                "ec2:CreateVolume");
    }

    /** A user allowed to create volumes only under {@code condition}. */
    private User createVolumeOnlyIf(String name, String condition) {
        User user = user(name);
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:CreateVolume\",\"Resource\":\"arn:aws:ec2:*:*:volume/*\","
                + "\"Condition\":" + condition + "}");
        return user;
    }

    /** A dry run of a CreateVolume in the Region's first zone, unless {@code parameters} name another. */
    private static ValidatableResponse createVolumeDryRun(User user, Map<String, String> parameters) {
        RequestSpecification request = user.query("ec2", "CreateVolume").formParam("Version", "2016-11-15")
                .formParam("DryRun", "true");
        if (!parameters.containsKey("AvailabilityZone")) {
            request.formParam("AvailabilityZone", REGION + "a");
        }
        parameters.forEach((name, value) -> request.formParam(name, value));
        return request.post("/").then();
    }

    /**
     * AttachVolume is checked on the volume it names with the keys EC2 holds for it, as the Service Reference lists
     * them on volume for AttachVolume: a Deny on its type refuses an attach of a gp3 volume, while a Deny on
     * ec2:KmsKeyId, "the ID of an AWS KMS key provided in the request" and listed on CreateVolume's volume alone,
     * matches no attach, even of a volume encrypted with that key; the attach then goes on to its own failure, the
     * instance being none. The volume keeps its type, IOPS and tags.
     */
    @Test
    void anAttachIsCheckedOnTheKeysTheVolumeHoldsThatAttachVolumeLists() {
        String key = admin("kms").contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "TrentService.CreateKey").body("{}")
                .post("/").then().statusCode(200).extract().path("KeyMetadata.Arn");
        String volume = admin("ec2").formParam("Action", "CreateVolume").formParam("Version", "2016-11-15")
                .formParam("AvailabilityZone", REGION + "a").formParam("Size", "8").formParam("VolumeType", "gp3")
                .formParam("Encrypted", "true").formParam("KmsKeyId", key)
                .formParam("TagSpecification.1.ResourceType", "volume")
                .formParam("TagSpecification.1.Tag.1.Key", "team").formParam("TagSpecification.1.Tag.1.Value", "data")
                .post("/").then().statusCode(200).extract().path("CreateVolumeResponse.volumeId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteVolume").formParam("Version", "2016-11-15")
                .formParam("VolumeId", volume).post("/").then().statusCode(200));

        User byKey = user("res-attach-kms");
        byKey.policy(allowOn("ec2:AttachVolume", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"ec2:AttachVolume\","
                + "\"Resource\":\"arn:aws:ec2:*:*:volume/*\",\"Condition\":{\"StringEquals\":{\"ec2:KmsKeyId\":\""
                + key + "\"}}}");
        attach(byKey, volume).statusCode(400).body(not(containsString("not authorized")));

        User byType = user("res-attach-type");
        byType.policy(allowOn("ec2:AttachVolume", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"ec2:AttachVolume\","
                + "\"Resource\":\"arn:aws:ec2:*:*:volume/*\",\"Condition\":{\"StringEquals\":{\"ec2:VolumeType\":"
                + "\"gp3\"}}}");
        refused(attach(byType, volume), "ec2:AttachVolume");

        admin("ec2").formParam("Action", "DescribeVolumes").formParam("Version", "2016-11-15")
                .formParam("VolumeId.1", volume).post("/").then().statusCode(200)
                .body(containsString("<volumeType>gp3</volumeType>")).body(containsString("<iops>3000</iops>"))
                .body(containsString("<key>team</key>")).body(containsString("<value>data</value>"));
    }

    /** A stored gp2 volume holds the IOPS its size gives it, so a Deny above fewer refuses its attach. */
    @Test
    void anAttachOfAGp2VolumeIsCheckedOnTheIopsItsSizeGives() {
        String large = createVolume("1001");
        String small = createVolume("1000");
        User fast = user("res-attach-fast");
        fast.policy(allowOn("ec2:AttachVolume", "*") + "," + denyAbove3000Iops("ec2:AttachVolume"));

        refused(attach(fast, large), "ec2:AttachVolume");
        attach(fast, small).statusCode(400).body(not(containsString("not authorized")));
    }

    private String createVolume(String size) {
        String volume = admin("ec2").formParam("Action", "CreateVolume").formParam("Version", "2016-11-15")
                .formParam("AvailabilityZone", REGION + "a").formParam("Size", size).formParam("VolumeType", "gp2")
                .post("/").then().statusCode(200).extract().path("CreateVolumeResponse.volumeId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteVolume").formParam("Version", "2016-11-15")
                .formParam("VolumeId", volume).post("/").then().statusCode(200));
        return volume;
    }

    private static String denyAbove3000Iops(String action) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"arn:aws:ec2:*:*:volume/*\","
                + "\"Condition\":{\"NumericGreaterThan\":{\"ec2:VolumeIops\":\"3000\"}}}";
    }

    private static ValidatableResponse attach(User user, String volume) {
        return user.query("ec2", "AttachVolume").formParam("Version", "2016-11-15").formParam("VolumeId", volume)
                .formParam("InstanceId", "i-0123456789abcdef0").formParam("Device", "/dev/sdf").post("/").then();
    }

    /**
     * A launch is checked on its volumes with the keys the Service Reference lists on volume for RunInstances, which
     * leave out ec2:KmsKeyId, "the ID of an AWS KMS key provided in the request" listed on CreateVolume's volume alone:
     * a Deny on it matches no launch, even one whose volume is encrypted with that key, while a Deny on the volume's
     * type still refuses a launch making one of that type.
     */
    @Test
    void aDenyOnAKeyTheLaunchDoesNotListOnItsVolumesMatchesNoLaunch() {
        String key = "arn:aws:kms:" + REGION + ":" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
        User byKey = user("res-unlisted-kms");
        byKey.policy(allowOn("ec2:RunInstances", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"ec2:RunInstances\","
                + "\"Resource\":\"arn:aws:ec2:*:*:volume/*\",\"Condition\":{\"StringEquals\":{\"ec2:KmsKeyId\":\""
                + key + "\"}}}");
        rootDryRun(byKey, Map.of("Encrypted", "true", "KmsKeyId", key))
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));

        User byType = user("res-listed-type");
        byType.policy(allowOn("ec2:RunInstances", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"ec2:RunInstances\","
                + "\"Resource\":\"arn:aws:ec2:*:*:volume/*\",\"Condition\":{\"StringEquals\":{\"ec2:VolumeType\":"
                + "\"io1\"}}}");
        refused(rootDryRun(byType, Map.of("VolumeType", "io1", "Iops", "3000", "VolumeSize", "100"))
                .post("/").then(), "ec2:RunInstances");
        rootDryRun(byType, Map.of("VolumeType", "gp3"))
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
    }

    /**
     * A user allowed to launch, the volumes it makes only under {@code condition}, the launch's other resources and
     * the snapshots it reads freely.
     */
    private User volumesOnlyIf(String name, String condition) {
        User user = user(name);
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":[\"arn:aws:ec2:*:*:volume/*\"],"
                + "\"Condition\":" + condition + "}," + allowOn("ec2:RunInstances",
                List.of("arn:aws:ec2:*::image/ami-*", "arn:aws:ec2:*::snapshot/*",
                        "arn:aws:ec2:*:*:network-interface/*", "arn:aws:ec2:*:*:instance/*", "arn:aws:ec2:*:*:subnet/*",
                        "arn:aws:ec2:*:*:key-pair/*", "arn:aws:ec2:*:*:security-group/*")));
        return user;
    }

    /** A dry run of a launch whose root volume takes the EBS parameters {@code ebs}, as {@code user}. */
    private static RequestSpecification rootDryRun(User user, Map<String, String> ebs) {
        RequestSpecification request = runInstancesDryRun(user)
                .formParam("BlockDeviceMapping.1.DeviceName", "/dev/xvda");
        ebs.forEach((name, value) -> request.formParam("BlockDeviceMapping.1.Ebs." + name, value));
        return request;
    }

    /**
     * The EC2 User Guide's policy that "allows users to launch instances from all AMIs owned by Amazon" by testing
     * "whether ec2:Owner is amazon": a launch of the catalog's Amazon Linux image goes through, and one of an image the
     * account registers, owned by the account with no owner alias, is refused.
     */
    @Test
    void theGuidesAmazonOwnedImagePolicyChecksTheImagesOwner() {
        String image = admin("ec2").formParam("Action", "RegisterImage").formParam("Version", "2016-11-15")
                .formParam("Name", "res-image-" + suffix()).formParam("RootDeviceName", "/dev/xvda")
                .formParam("BlockDeviceMapping.1.DeviceName", "/dev/xvda")
                .formParam("BlockDeviceMapping.1.Ebs.VolumeSize", "8")
                .post("/").then().statusCode(200).extract().path("RegisterImageResponse.imageId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeregisterImage").formParam("Version", "2016-11-15")
                .formParam("ImageId", image).post("/").then().statusCode(200));
        String own = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":";
        User user = user("res-image-owner");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":[\"arn:aws:ec2:" + REGION
                + "::image/ami-*\"],\"Condition\":{\"StringEquals\":{\"ec2:Owner\":\"amazon\"}}},"
                + allowOn("ec2:RunInstances", List.of(own + "instance/*", own + "subnet/*", own + "volume/*",
                        own + "network-interface/*", own + "key-pair/*", own + "security-group/*")));
        runInstancesDryRun(user).post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(user.query("ec2", "RunInstances").formParam("Version", "2016-11-15").formParam("ImageId", image)
                .formParam("InstanceType", "t3.micro").formParam("MinCount", "1").formParam("MaxCount", "1")
                .formParam("DryRun", "true").post("/").then(), "ec2:RunInstances");
    }

    /**
     * The EC2 User Guide's policy that "allows users to launch instances using only the t2.micro or t2.small instance
     * type", and the one that "denies users permissions to launch any instances except t2.micro and t2.small instance
     * types", each on {@code instance/*}: the instances a launch makes carry the type it gives them, so a launch of
     * either type, or of none, which makes a t2.micro, goes through and one of another is refused.
     */
    @Test
    void theGuidesInstanceTypePoliciesCheckTheInstancesTheLaunchMakes() {
        String instances = "arn:aws:ec2:*:*:instance/*";
        List<String> others = List.of("arn:aws:ec2:*::image/ami-*", "arn:aws:ec2:*:*:subnet/*",
                "arn:aws:ec2:*:*:network-interface/*", "arn:aws:ec2:*:*:volume/*", "arn:aws:ec2:*:*:key-pair/*",
                "arn:aws:ec2:*:*:security-group/*");
        User allowing = user("res-made-type");
        allowing.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":[\"" + instances + "\"],"
                + "\"Condition\":{\"StringEquals\":{\"ec2:InstanceType\":[\"t2.micro\",\"t2.small\"]}}},"
                + allowOn("ec2:RunInstances", others));
        User denying = user("res-made-type-deny");
        denying.policy("{\"Effect\":\"Deny\",\"Action\":\"ec2:RunInstances\",\"Resource\":[\"" + instances + "\"],"
                + "\"Condition\":{\"StringNotEquals\":{\"ec2:InstanceType\":[\"t2.micro\",\"t2.small\"]}}},"
                + allowOn("ec2:RunInstances", others) + "," + allowOn("ec2:RunInstances", List.of(instances)));
        for (User user : List.of(allowing, denying)) {
            for (String type : Arrays.asList("t2.micro", "t2.small", null)) {
                runInstancesDryRun(user, type).post("/").then().statusCode(412)
                        .body(containsString("DryRunOperation"));
            }
            refused(runInstancesDryRun(user).post("/").then(), "ec2:RunInstances");
        }
    }

    /**
     * The EC2 User Guide's Require the use of IMDSv2 policy, {@code StringNotEquals} {@code ec2:MetadataHttpTokens}
     * {@code required} on {@code instance/*}: "If you do not specify that the instance requires IMDSv2, you get an
     * UnauthorizedOperation error when you call the RunInstances API." The instances a launch makes carry the tokens
     * setting it gives them, so a launch requiring tokens goes through and one leaving them optional, or giving none,
     * which makes instances with them optional, is refused.
     */
    @Test
    void theGuidesImdsV2PolicyRefusesALaunchNotRequiringTokens() {
        String instances = "arn:aws:ec2:*:*:instance/*";
        User user = user("res-made-imds");
        user.policy("{\"Effect\":\"Deny\",\"Action\":\"ec2:RunInstances\",\"Resource\":[\"" + instances + "\"],"
                + "\"Condition\":{\"StringNotEquals\":{\"ec2:MetadataHttpTokens\":\"required\"}}},"
                + allowOn("ec2:RunInstances", List.of("*")));
        runInstancesDryRun(user).formParam("MetadataOptions.HttpTokens", "required").post("/").then()
                .statusCode(412).body(containsString("DryRunOperation"));
        refused(runInstancesDryRun(user).formParam("MetadataOptions.HttpTokens", "optional").post("/").then(),
                "ec2:RunInstances");
        refused(runInstancesDryRun(user).post("/").then(), "ec2:RunInstances");
    }

    /**
     * A launch from a launch template naming no instance type or EBS optimization of its own makes instances of the
     * template's, which its check reads as the launch applies them: the guide's policy allowing only t2.micro or
     * t2.small lets a launch from a t2.small template through and refuses one from a t3.micro template unless the
     * launch gives a t2.micro of its own, and a grant conditioned on {@code ec2:EbsOptimized} lets a launch from a
     * template optimizing for EBS through and refuses one turning it off.
     */
    @Test
    void aLaunchFromATemplateIsCheckedOnTheTemplatesInstanceTypeAndEbsOptimization() {
        String small = launchTemplate(Map.of("InstanceType", "t2.small", "EbsOptimized", "true"));
        String large = launchTemplate(Map.of("InstanceType", "t3.micro"));
        String instances = "arn:aws:ec2:*:*:instance/*";
        List<String> others = List.of("arn:aws:ec2:*::image/ami-*", "arn:aws:ec2:*:*:subnet/*",
                "arn:aws:ec2:*:*:network-interface/*", "arn:aws:ec2:*:*:volume/*", "arn:aws:ec2:*:*:key-pair/*",
                "arn:aws:ec2:*:*:security-group/*", "arn:aws:ec2:*:*:launch-template/*");
        User typed = user("res-template-type");
        typed.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":[\"" + instances + "\"],"
                + "\"Condition\":{\"StringEquals\":{\"ec2:InstanceType\":[\"t2.micro\",\"t2.small\"]}}},"
                + allowOn("ec2:RunInstances", others));
        templateDryRun(typed, small).post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(templateDryRun(typed, large).post("/").then(), "ec2:RunInstances");
        templateDryRun(typed, large).formParam("InstanceType", "t2.micro").post("/").then().statusCode(412)
                .body(containsString("DryRunOperation"));

        User optimized = user("res-template-ebs");
        optimized.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":[\"" + instances
                + "\"],\"Condition\":{\"Bool\":{\"ec2:EbsOptimized\":\"true\"}}},"
                + allowOn("ec2:RunInstances", others));
        templateDryRun(optimized, small).post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(templateDryRun(optimized, small).formParam("EbsOptimized", "false").post("/").then(),
                "ec2:RunInstances");
        refused(templateDryRun(optimized, large).post("/").then(), "ec2:RunInstances");
    }

    /**
     * The automatic recovery and the AMD SEV-SNP of the instances a launch makes are its own, else its template's, and
     * without either automatic recovery is on: a denial of one reaches the launch wherever the value comes from.
     */
    @Test
    void aLaunchIsCheckedOnTheAutomaticRecoveryAndTheAmdSevSnpItsInstancesGet() {
        String plain = launchTemplate(Map.of("InstanceType", "m6a.large"));
        String all = "{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":\"*\"},";
        String deny = "{\"Effect\":\"Deny\",\"Action\":\"ec2:RunInstances\","
                + "\"Resource\":\"arn:aws:ec2:*:*:instance/*\",\"Condition\":{\"StringEquals\":{\"%s\":\"%s\"}}}";

        String recovery = "MaintenanceOptions.AutoRecovery";
        String unrecovered = launchTemplate(Map.of("InstanceType", "m6a.large", recovery, "disabled"));
        User recovering = user("res-template-recovery");
        recovering.policy(all + deny.formatted("ec2:InstanceAutoRecovery", "disabled"));
        admitted(templateDryRun(recovering, plain));
        refused(templateDryRun(recovering, plain).formParam(recovery, "disabled").post("/").then(),
                "ec2:RunInstances");
        refused(templateDryRun(recovering, unrecovered).post("/").then(), "ec2:RunInstances");
        admitted(templateDryRun(recovering, unrecovered).formParam(recovery, "default"));
        User unrecovering = user("res-template-no-recovery");
        unrecovering.policy(all + deny.formatted("ec2:InstanceAutoRecovery", "default"));
        refused(templateDryRun(unrecovering, plain).post("/").then(), "ec2:RunInstances");
        admitted(templateDryRun(unrecovering, unrecovered));

        String snp = "CpuOptions.AmdSevSnp";
        String confidential = launchTemplate(Map.of("InstanceType", "m6a.large", snp, "enabled"));
        User unconfidential = user("res-template-snp");
        unconfidential.policy(all + deny.formatted("ec2:CpuOptionsAmdSevSnp", "enabled"));
        admitted(templateDryRun(unconfidential, plain));
        refused(templateDryRun(unconfidential, plain).formParam(snp, "enabled").post("/").then(), "ec2:RunInstances");
        refused(templateDryRun(unconfidential, confidential).post("/").then(), "ec2:RunInstances");
        admitted(templateDryRun(unconfidential, confidential).formParam(snp, "disabled"));
    }

    /**
     * RunInstances acts on the license configurations the instance is launched under, its own, else its template's, and
     * StartInstances on those of the instance it starts.
     */
    @Test
    void aLaunchAndAStartAreCheckedOnTheLicenseConfigurationsOfTheInstance() {
        String licenses = "arn:aws:license-manager:" + REGION + ":" + ACCOUNT + ":license-configuration:";
        String license = licenses + "lic-0123456789abcdef0123456789abcdef";
        String other = licenses + "lic-fedcba9876543210fedcba9876543210";
        String named = "LicenseSpecification.1.LicenseConfigurationArn";
        String plain = launchTemplate(Map.of("InstanceType", "m5.large"));
        String licensed = launchTemplate(Map.of("InstanceType", "m5.large", named, license));
        User user = user("res-licensed");
        user.policy(allowOn("ec2:RunInstances", "*") + "," + denyOn("ec2:RunInstances", license));
        admitted(templateDryRun(user, plain));
        refused(templateDryRun(user, plain).formParam(named, license).post("/").then(), "ec2:RunInstances");
        refused(templateDryRun(user, licensed).post("/").then(), "ec2:RunInstances");
        admitted(templateDryRun(user, licensed).formParam(named, other));

        String unlicensedInstance = launched(plain);
        String licensedInstance = launched(licensed);
        String instances = allowOn("ec2:StartInstances", "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":instance/*");
        user.policy(instances);
        started(user, unlicensedInstance).statusCode(200);
        refused(started(user, licensedInstance), "ec2:StartInstances");
        refused(started(user, unlicensedInstance, licensedInstance), "ec2:StartInstances");
        user.policy(instances + "," + allowOn("ec2:StartInstances", license));
        started(user, unlicensedInstance, licensedInstance).statusCode(200);
        user.policy(allowOn("ec2:StartInstances", license));
        refused(started(user, licensedInstance), "ec2:StartInstances");
    }

    /** A start that names an instance twice asks for each instance with that instance's own condition keys. */
    @Test
    void aStartNamingAnInstanceTwiceIsCheckedOnTheTypeOfEachInstance() {
        String large = launched(launchTemplate(Map.of("InstanceType", "m5.large")));
        String small = launched(launchTemplate(Map.of("InstanceType", "t3.micro")));
        User user = user("res-started-twice");
        user.policy(startOf(large, "m5.large") + "," + startOf(small, "t3.micro"));
        started(user, large, small).statusCode(200);
        started(user, large, small, large).statusCode(200);
        user.policy(startOf(large, "m5.large") + "," + startOf(small, "m5.large"));
        refused(started(user, large, small, large), "ec2:StartInstances");
        refused(started(user, large, large, small), "ec2:StartInstances");
    }

    private static String startOf(String instance, String type) {
        String statement = allowOn("ec2:StartInstances",
                "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":instance/" + instance);
        return statement.substring(0, statement.length() - 1)
                + ",\"Condition\":{\"StringEquals\":{\"ec2:InstanceType\":\"" + type + "\"}}}";
    }

    /** An instance an administrator launches from {@code template}, terminated after the test; its id. */
    private String launched(String template) {
        String id = adminEc2("RunInstances").formParam("LaunchTemplate.LaunchTemplateId", template)
                .formParam("MinCount", "1").formParam("MaxCount", "1").post("/").then().statusCode(200).extract()
                .path("RunInstancesResponse.instancesSet.item.instanceId");
        cleanup.register(() -> adminEc2("TerminateInstances").formParam("InstanceId.1", id).post("/").then()
                .statusCode(200));
        return id;
    }

    private static ValidatableResponse started(User user, String... instances) {
        RequestSpecification request = user.query("ec2", "StartInstances").formParam("Version", "2016-11-15");
        for (int i = 0; i < instances.length; i++) {
            request.formParam("InstanceId." + (i + 1), instances[i]);
        }
        return request.post("/").then();
    }

    private static void admitted(RequestSpecification dryRun) {
        dryRun.post("/").then().statusCode(412).body(containsString("DryRunOperation"));
    }

    /** A launch template of the catalog image and {@code data}, made by the admin and removed after the test. */
    private String launchTemplate(Map<String, String> data) {
        RequestSpecification request = admin("ec2").formParam("Action", "CreateLaunchTemplate")
                .formParam("Version", "2016-11-15").formParam("LaunchTemplateName", "res-made-" + suffix())
                .formParam("LaunchTemplateData.ImageId", "ami-0abcdef1234567890");
        data.forEach((name, value) -> request.formParam("LaunchTemplateData." + name, value));
        String template = request.post("/").then().statusCode(200).extract()
                .path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteLaunchTemplate")
                .formParam("Version", "2016-11-15").formParam("LaunchTemplateId", template).post("/").then()
                .statusCode(200));
        return template;
    }

    /** A dry run of a RunInstances launching one instance from {@code template}, giving nothing of its own. */
    private static RequestSpecification templateDryRun(User user, String template) {
        return user.query("ec2", "RunInstances").formParam("Version", "2016-11-15")
                .formParam("LaunchTemplate.LaunchTemplateId", template).formParam("MinCount", "1")
                .formParam("MaxCount", "1").formParam("DryRun", "true");
    }

    /**
     * The EC2 User Guide's policy that "requires users to tag any instances and volumes that are created by
     * RunInstances" with two tags: a launch tagging both with them goes through, and one tagging neither is refused.
     */
    @Test
    void theGuidesPolicyRequiringTagsOnTheInstanceAndVolumeChecksTheVolumeTheLaunchMakes() {
        String own = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":";
        User user = user("res-made-tagged");
        user.policy(allowOn("ec2:RunInstances", List.of("arn:aws:ec2:" + REGION + "::image/*", own + "subnet/*",
                own + "network-interface/*", own + "security-group/*", own + "key-pair/*"))
                + ",{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":[\"" + own + "volume/*\",\""
                + own + "instance/*\"],\"Condition\":{\"StringEquals\":{\"aws:RequestTag/environment\":\"production\","
                + "\"aws:RequestTag/purpose\":\"webserver\"}}},{\"Effect\":\"Allow\",\"Action\":\"ec2:CreateTags\","
                + "\"Resource\":\"" + own + "*/*\",\"Condition\":{\"StringEquals\":"
                + "{\"ec2:CreateAction\":\"RunInstances\"}}}");
        RequestSpecification tagged = runInstancesDryRun(user);
        int spec = 1;
        for (String type : List.of("instance", "volume")) {
            tagged.formParam("TagSpecification." + spec + ".ResourceType", type)
                    .formParam("TagSpecification." + spec + ".Tag.1.Key", "environment")
                    .formParam("TagSpecification." + spec + ".Tag.1.Value", "production")
                    .formParam("TagSpecification." + spec + ".Tag.2.Key", "purpose")
                    .formParam("TagSpecification." + spec + ".Tag.2.Value", "webserver");
            spec++;
        }
        tagged.post("/").then().statusCode(412).body(containsString("DryRunOperation"));
        refused(runInstancesDryRun(user).post("/").then(), "ec2:RunInstances");
    }

    /** An Allow of {@code action} on each of {@code resources}. */
    private static String allowOn(String action, List<String> resources) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":[\""
                + String.join("\",\"", resources) + "\"]}";
    }

    /** A security group the admin makes, named with {@code prefix}, removed after the test. */
    private String securityGroup(String prefix) {
        String group = admin("ec2").formParam("Action", "CreateSecurityGroup").formParam("Version", "2016-11-15")
                .formParam("GroupName", prefix + suffix()).formParam("GroupDescription", "launch")
                .post("/").then().statusCode(200).extract().path("CreateSecurityGroupResponse.groupId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteSecurityGroup")
                .formParam("Version", "2016-11-15").formParam("GroupId", group).post("/").then().statusCode(200));
        return group;
    }

    /** A dry run of a RunInstances launching one instance from the launch template {@code template}. */
    private static RequestSpecification templateLaunchDryRun(User user, String template) {
        return user.query("ec2", "RunInstances").formParam("Version", "2016-11-15")
                .formParam("LaunchTemplate.LaunchTemplateId", template).formParam("InstanceType", "t3.micro")
                .formParam("MinCount", "1").formParam("MaxCount", "1").formParam("DryRun", "true");
    }

    /**
     * A dry run of an instant CreateFleet launching one instance from {@code template}, its config sent under
     * {@code list}.
     */
    private static RequestSpecification fleetDryRun(User user, String list, String template) {
        return user.query("ec2", "CreateFleet").formParam("Version", "2016-11-15").formParam("Type", "instant")
                .formParam(list + ".1.LaunchTemplateSpecification.LaunchTemplateId", template)
                .formParam(list + ".1.LaunchTemplateSpecification.Version", "1")
                .formParam("TargetCapacitySpecification.TotalTargetCapacity", "1")
                .formParam("TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                .formParam("DryRun", "true");
    }

    /** A dry run of a RunInstances launching one instance, as {@code user}. */
    private static RequestSpecification runInstancesDryRun(User user) {
        return runInstancesDryRun(user, "t3.micro");
    }

    /**
     * A dry run of a RunInstances launching one instance of {@code instanceType}, or of the default type where it is
     * null, as {@code user}.
     */
    private static RequestSpecification runInstancesDryRun(User user, String instanceType) {
        RequestSpecification request = user.query("ec2", "RunInstances").formParam("Version", "2016-11-15")
                .formParam("ImageId", "ami-0abcdef1234567890").formParam("MinCount", "1").formParam("MaxCount", "1")
                .formParam("DryRun", "true");
        return instanceType == null ? request : request.formParam("InstanceType", instanceType);
    }

    private static ValidatableResponse sendSshPublicKey(User user, String operation, String instanceId) {
        return user.json("ec2-instance-connect", "AWSEC2InstanceConnectService." + operation, "1.1")
                .body("{\"InstanceId\":\"" + instanceId + "\",\"InstanceOSUser\":\"ec2-user\",\"SSHPublicKey\":"
                        + "\"ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl "
                        + "user@host\"}").post("/").then();
    }

    /**
     * CreateTags and DeleteTags check each VPC endpoint their {@code ResourceId} list names on the endpoint's ARN, its
     * {@code vpce-} prefix taken from the EC2 API reference, so a grant on one endpoint does not reach another in the
     * batch, and a deny on it holds against a grant on {@code *} before any member of the batch is tagged.
     */
    @Test
    void aVpcEndpointIsTaggedOnItsArn() {
        String vpc = admin("ec2").formParam("Action", "CreateVpc").formParam("Version", "2016-11-15")
                .formParam("CidrBlock", "10.71.0.0/16").post("/").then().statusCode(200).extract()
                .path("CreateVpcResponse.vpc.vpcId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteVpc").formParam("Version", "2016-11-15")
                .formParam("VpcId", vpc).post("/"));
        String endpoint = vpcEndpoint(vpc);
        String other = vpcEndpoint(vpc);
        String arn = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":vpc-endpoint/" + endpoint;

        User user = user("res-vpce");
        user.policy(allowOn("ec2:CreateTags", arn) + "," + allowOn("ec2:DeleteTags", arn));
        ec2Tags(user, "CreateTags", endpoint).statusCode(200);
        ec2Tags(user, "DeleteTags", endpoint).statusCode(200);
        refused(ec2Tags(user, "CreateTags", endpoint, other), "ec2:CreateTags");
        refused(ec2Tags(user, "DeleteTags", other), "ec2:DeleteTags");

        user.policy(allowOn("ec2:CreateTags", "*") + "," + denyOn("ec2:CreateTags", arn));
        refused(ec2Tags(user, "CreateTags", other, endpoint), "ec2:CreateTags");
        admin("ec2").formParam("Action", "DescribeTags").formParam("Version", "2016-11-15")
                .formParam("Filter.1.Name", "resource-id").formParam("Filter.1.Value.1", other).post("/").then()
                .statusCode(200).body(not(containsString("<key>team</key>")));
        ec2Tags(user, "CreateTags", other).statusCode(200);
    }

    /**
     * CreateTags and DeleteTags check each volume their {@code ResourceId} list names on the volume's ARN, its
     * {@code vol-} prefix taken from botocore, where they checked it on {@code *}: a deny on one volume holds against a
     * grant on {@code *} before any member of the batch is tagged, a grant on one volume does not reach another, and
     * CreateTags is checked on the volume's own keys, its type among them.
     */
    @Test
    void aVolumeIsTaggedOnItsArn() {
        String volume = adminVolume("gp3");
        String other = adminVolume("gp2");
        String arn = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":volume/" + volume;

        User user = user("res-vol-tags");
        user.policy(allowOn("ec2:CreateTags", "*") + "," + denyOn("ec2:CreateTags", arn));
        refused(ec2Tags(user, "CreateTags", other, volume), "ec2:CreateTags");
        admin("ec2").formParam("Action", "DescribeTags").formParam("Version", "2016-11-15")
                .formParam("Filter.1.Name", "resource-id").formParam("Filter.1.Value.1", other).post("/").then()
                .statusCode(200).body(not(containsString("<key>team</key>")));
        ec2Tags(user, "CreateTags", other).statusCode(200);

        user.policy(allowOn("ec2:CreateTags", arn) + "," + allowOn("ec2:DeleteTags", arn));
        ec2Tags(user, "CreateTags", volume).statusCode(200);
        ec2Tags(user, "DeleteTags", volume).statusCode(200);
        refused(ec2Tags(user, "DeleteTags", other), "ec2:DeleteTags");

        User byType = user("res-vol-tag-type");
        byType.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:CreateTags\",\"Resource\":\"arn:aws:ec2:*:*:volume/*\","
                + "\"Condition\":{\"StringEquals\":{\"ec2:VolumeType\":\"gp3\"}}}");
        ec2Tags(byType, "CreateTags", volume).statusCode(200);
        refused(ec2Tags(byType, "CreateTags", other), "ec2:CreateTags");
    }

    /**
     * CreateTags and DeleteTags check a resource of any type on its own ARN, not on {@code *}: a VPC, a subnet, and a
     * key pair, whose ARN ends in its name. Its tags and keys are the check's, each resource's its own.
     */
    @Test
    void aResourceOfAnyTypeIsTaggedOnItsArn() {
        String vpc = vpcOf("10.76.0.0/16");
        String subnet = subnetOf(vpc, "10.76.1.0/24");
        String name = "res-key-" + suffix();
        String key = adminEc2("CreateKeyPair").formParam("KeyName", name).post("/").then().statusCode(200).extract()
                .path("CreateKeyPairResponse.keyPairId");
        cleanup.register(() -> adminEc2("DeleteKeyPair").formParam("KeyPairId", key).post("/").then().statusCode(200));
        Map<String, String> arns = Map.of(vpc, ec2Arn("vpc/" + vpc), subnet, ec2Arn("subnet/" + subnet),
                key, ec2Arn("key-pair/" + name));

        User user = user("res-any-tags");
        for (String operation : List.of("CreateTags", "DeleteTags")) {
            String action = "ec2:" + operation;
            arns.forEach((id, arn) -> {
                user.policy(allowOn(action, arn));
                ec2Tags(user, operation, id).statusCode(200);
                arns.keySet().stream().filter(other -> !other.equals(id))
                        .forEach(other -> refused(ec2Tags(user, operation, id, other), action));
                user.policy(allowOn(action, "*") + "," + denyOn(action, arn));
                refused(ec2Tags(user, operation, id), action);
            });
        }

        tag(vpc, "owner", "one");
        tag(subnet, "owner", "two");
        user.policy(("{\"Effect\":\"Allow\",\"Action\":\"ec2:CreateTags\",\"Resource\":\"%s\",\"Condition\":"
                + "{\"StringEquals\":{\"ec2:ResourceTag/owner\":\"one\"}}}").formatted(ec2Arn("*")));
        ec2Tags(user, "CreateTags", vpc).statusCode(200);
        refused(ec2Tags(user, "CreateTags", vpc, subnet), "ec2:CreateTags");
        tag(subnet, "owner", "one");
        ec2Tags(user, "CreateTags", vpc, subnet).statusCode(200);
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:CreateTags\",\"Resource\":\"*\",\"Condition\":"
                + "{\"ArnEquals\":{\"ec2:Vpc\":\"" + ec2Arn("vpc/" + vpc) + "\"}}}");
        ec2Tags(user, "CreateTags", subnet).statusCode(200);
        refused(ec2Tags(user, "CreateTags", key), "ec2:CreateTags");
    }

    /**
     * CreateFlowLogs is checked on each thing it is to log, and on the flow log it makes. The bucket is none, so that
     * the call answers without making one.
     */
    @Test
    void aFlowLogIsMadeOnTheArnOfWhatItLogs() {
        String vpc = vpcOf("10.77.0.0/16");
        String subnet = subnetOf(vpc, "10.77.1.0/24");
        String action = "ec2:CreateFlowLogs";
        String log = allowOn(action, ec2Arn("vpc-flow-log/*")) + "," + allowOn("logs:CreateLogDelivery", "*");
        User user = user("res-flow-log");
        for (String[] of : new String[][] {{"VPC", vpc, "vpc/"}, {"Subnet", subnet, "subnet/"}}) {
            String arn = ec2Arn(of[2] + of[1]);
            user.policy(allowOn(action, "*") + "," + denyOn(action, arn));
            refused(flowLog(user, of[0], of[1]), action);
            user.policy(log);
            refused(flowLog(user, of[0], of[1]), action);
            user.policy(log + "," + allowOn(action, arn));
            flowLog(user, of[0], of[1]).statusCode(200).body(containsString("does not exist"));
        }
    }

    private static ValidatableResponse flowLog(User user, String type, String id) {
        return user.query("ec2", "CreateFlowLogs").formParam("Version", "2016-11-15")
                .formParam("ResourceType", type).formParam("ResourceId.1", id).formParam("TrafficType", "ALL")
                .formParam("LogDestinationType", "s3")
                .formParam("LogDestination", "arn:aws:s3:::res-flow-log-" + suffix()).post("/").then();
    }

    private String adminVolume(String type) {
        String id = admin("ec2").formParam("Action", "CreateVolume").formParam("Version", "2016-11-15")
                .formParam("AvailabilityZone", REGION + "a").formParam("Size", "8").formParam("VolumeType", type)
                .post("/").then().statusCode(200).extract().path("CreateVolumeResponse.volumeId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteVolume").formParam("Version", "2016-11-15")
                .formParam("VolumeId", id).post("/").then().statusCode(200));
        return id;
    }

    private String vpcEndpoint(String vpc) {
        String id = admin("ec2").formParam("Action", "CreateVpcEndpoint").formParam("Version", "2016-11-15")
                .formParam("VpcId", vpc).formParam("ServiceName", "com.amazonaws." + REGION + ".s3")
                .formParam("VpcEndpointType", "Gateway").post("/").then().statusCode(200).extract()
                .path("CreateVpcEndpointResponse.vpcEndpoint.vpcEndpointId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteVpcEndpoints").formParam("Version", "2016-11-15")
                .formParam("VpcEndpointId.1", id).post("/"));
        return id;
    }

    private static ValidatableResponse ec2Tags(User user, String operation, String... ids) {
        RequestSpecification request = user.query("ec2", operation).formParam("Version", "2016-11-15")
                .formParam("Tag.1.Key", "team").formParam("Tag.1.Value", "data");
        for (int i = 0; i < ids.length; i++) {
            request.formParam("ResourceId." + (i + 1), ids[i]);
        }
        return request.post("/").then();
    }

    @Test
    void aCloudMapNamespaceAndServiceAreCheckedOnTheArnsTheirIdsGive() {
        String namespaceId = cloudMapNamespace("res-ns-" + suffix());
        String namespaceArn = adminJson("servicediscovery", "Route53AutoNaming_v20170314.GetNamespace")
                .body("{\"Id\":\"" + namespaceId + "\"}").post("/").then().statusCode(200).extract().path("Namespace.Arn");
        assertEquals("arn:aws:servicediscovery:" + REGION + ":" + ACCOUNT + ":namespace/" + namespaceId, namespaceArn);
        Map<String, String> service = adminJson("servicediscovery", "Route53AutoNaming_v20170314.CreateService")
                .body("{\"Name\":\"res-svc\",\"NamespaceId\":\"" + namespaceId + "\"}").post("/").then().statusCode(200)
                .extract().path("Service");
        cleanup.register(() -> adminJson("servicediscovery", "Route53AutoNaming_v20170314.DeleteService")
                .body("{\"Id\":\"" + service.get("Id") + "\"}").post("/"));
        assertEquals("arn:aws:servicediscovery:" + REGION + ":" + ACCOUNT + ":service/" + service.get("Id"),
                service.get("Arn"));

        User user = user("res-cloud-map");
        user.policy(allowOn("servicediscovery:GetNamespace", namespaceArn) + ","
                + allowOn("servicediscovery:GetService", service.get("Arn")));
        cloudMap(user, "GetNamespace", namespaceId).statusCode(200);
        refusedJson(cloudMap(user, "GetNamespace", "ns-" + suffix()), "servicediscovery:GetNamespace");
        cloudMap(user, "GetService", service.get("Id")).statusCode(200);
        refusedJson(cloudMap(user, "GetService", "srv-" + suffix()), "servicediscovery:GetService");
    }

    @Test
    void aCertificateIsCheckedOnItsArn() {
        String arn = certificate(null);
        assertTrue(arn.startsWith("arn:aws:acm:" + REGION + ":" + ACCOUNT + ":certificate/"), arn);

        User user = user("res-certificate");
        user.policy(allowOn("acm:DescribeCertificate", arn));
        describeCertificate(user, arn).statusCode(200);
        refusedJson(describeCertificate(user, "arn:aws:acm:" + REGION + ":" + ACCOUNT + ":certificate/" + UUID.randomUUID()),
                "acm:DescribeCertificate");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags ACM holds on the certificate a request names, as a tag call
     * leaves them, so an allow on one team's tag lets the caller read that team's certificate and not another's, and
     * a deny on it holds, also for the certificate's id under another Region's ARN, which is checked in the request's
     * Region too, where the handler reads it.
     */
    @Test
    void anAcmResourceTagConditionReadsTheTagsOfTheCertificate() {
        String tagged = certificate(teamTag("web"));
        String other = certificate(teamTag("web"));
        adminJson("acm", "CertificateManager.AddTagsToCertificate").body("{\"CertificateArn\":\"" + tagged
                + "\",\"Tags\":" + teamTag("data") + "}").post("/").then().statusCode(200);

        User user = user("res-acm-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"acm:DescribeCertificate\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        describeCertificate(user, tagged).statusCode(200);
        refusedJson(describeCertificate(user, other), "acm:DescribeCertificate");

        User denied = user("res-acm-tag-deny");
        denied.policy(allowOn("acm:DescribeCertificate", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"acm:DescribeCertificate\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":"
                + "{\"aws:ResourceTag/team\":\"data\"}}}");
        refusedJson(describeCertificate(denied, tagged), "acm:DescribeCertificate");
        describeCertificate(denied, other).statusCode(200);
        refusedJson(describeCertificate(denied, tagged.replace(":" + REGION + ":", ":eu-west-1:")),
                "acm:DescribeCertificate");
    }

    /** The ARN of a certificate an administrator requests, with the {@code tags} list if any, deleted afterwards. */
    private String certificate(String tags) {
        String arn = adminJson("acm", "CertificateManager.RequestCertificate")
                .body("{\"DomainName\":\"res-" + suffix() + ".example.com\"" + (tags == null ? "" : ",\"Tags\":" + tags)
                        + "}").post("/").then().statusCode(200).extract().path("CertificateArn");
        cleanup.register(() -> adminJson("acm", "CertificateManager.DeleteCertificate")
                .body("{\"CertificateArn\":\"" + arn + "\"}").post("/"));
        return arn;
    }

    /**
     * A pipeline is checked on the ARN its name gives, a request naming it by a bare {@code name} too, and a webhook
     * on {@code webhook:<name>}, the ARN CodePipeline gives it.
     */
    @Test
    void aPipelineAndAWebhookAreCheckedOnTheArnsTheirNamesGive() {
        String name = "res-pipeline-" + suffix();
        createPipeline(name, null);
        String pipelineArn = adminJson("codepipeline", "CodePipeline_20150709.GetPipeline")
                .body("{\"name\":\"" + name + "\"}").post("/").then().statusCode(200).extract().path("metadata.pipelineArn");
        assertEquals("arn:aws:codepipeline:" + REGION + ":" + ACCOUNT + ":" + name, pipelineArn);

        User user = user("res-pipeline");
        user.policy(allowOn("codepipeline:GetPipeline", pipelineArn) + ","
                + allowOn("codepipeline:GetPipelineState", pipelineArn));
        codePipeline(user, "GetPipeline", "{\"name\":\"" + name + "\"}").statusCode(200);
        codePipeline(user, "GetPipelineState", "{\"name\":\"" + name + "\"}").statusCode(200);
        refusedJson(codePipeline(user, "GetPipelineState", "{\"name\":\"" + name + "-other\"}"),
                "codepipeline:GetPipelineState");

        String hook = "res-hook-" + suffix();
        String hookArn = adminJson("codepipeline", "CodePipeline_20150709.PutWebhook").body("{\"webhook\":{\"name\":\""
                + hook + "\",\"targetPipeline\":\"" + name + "\",\"targetAction\":\"SourceAction\",\"filters\":"
                + "[{\"jsonPath\":\"$.ref\",\"matchEquals\":\"refs/heads/main\"}],\"authentication\":\"UNAUTHENTICATED\"}}")
                .post("/").then().statusCode(200).extract().path("webhook.arn");
        assertEquals("arn:aws:codepipeline:" + REGION + ":" + ACCOUNT + ":webhook:" + hook, hookArn);
        user.policy(allowOn("codepipeline:DeleteWebhook", hookArn));
        refusedJson(codePipeline(user, "DeleteWebhook", "{\"name\":\"" + hook + "-other\"}"), "codepipeline:DeleteWebhook");
        codePipeline(user, "DeleteWebhook", "{\"name\":\"" + hook + "\"}").statusCode(200);
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags CodePipeline holds on the pipeline a request names, as
     * TagResource leaves them, so an allow on one team's tag lets the caller read that team's pipeline and not
     * another's.
     */
    @Test
    void aCodePipelineResourceTagConditionReadsTheTagsOfThePipeline() {
        String web = "[{\"key\":\"team\",\"value\":\"web\"}]";
        String tagged = "res-pipeline-tagged-" + suffix();
        String other = "res-pipeline-other-" + suffix();
        createPipeline(tagged, web);
        createPipeline(other, web);
        adminJson("codepipeline", "CodePipeline_20150709.TagResource")
                .body("{\"resourceArn\":\"arn:aws:codepipeline:" + REGION + ":" + ACCOUNT + ":" + tagged
                        + "\",\"tags\":[{\"key\":\"team\",\"value\":\"data\"}]}")
                .post("/").then().statusCode(200);

        User user = user("res-pipeline-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"codepipeline:GetPipeline\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        codePipeline(user, "GetPipeline", "{\"name\":\"" + tagged + "\"}").statusCode(200);
        refusedJson(codePipeline(user, "GetPipeline", "{\"name\":\"" + other + "\"}"), "codepipeline:GetPipeline");
    }

    /** Creates the pipeline {@code name} as an administrator, with the {@code tags} list if any, deleted afterwards. */
    private void createPipeline(String name, String tags) {
        adminJson("codepipeline", "CodePipeline_20150709.CreatePipeline").body(pipeline(name, tags)).post("/")
                .then().statusCode(200);
        cleanup.register(() -> adminJson("codepipeline", "CodePipeline_20150709.DeletePipeline")
                .body("{\"name\":\"" + name + "\"}").post("/"));
    }

    /** {@code StartPipelineExecution} names its pipeline by a bare {@code name}, on which it is checked. */
    @Test
    void aPipelineExecutionIsCheckedOnThePipelineItsNameGives() {
        String name = "res-pipeline-" + suffix();
        User user = user("res-pipeline-start");
        user.policy(allowOn("codepipeline:StartPipelineExecution",
                "arn:aws:codepipeline:" + REGION + ":" + ACCOUNT + ":" + name));
        codePipeline(user, "StartPipelineExecution", "{\"name\":\"" + name + "\"}").statusCode(400)
                .body(containsString("PipelineNotFoundException"));
        refusedJson(codePipeline(user, "StartPipelineExecution", "{\"name\":\"" + name + "-other\"}"),
                "codepipeline:StartPipelineExecution");
    }

    /**
     * An update is checked on the pipeline its {@code pipeline.name} names, which it changes, not on one its
     * {@code roleArn} holds: a grant on one pipeline does not let a request naming another through by giving the
     * first's ARN as its role.
     */
    @Test
    void anUpdateIsCheckedOnThePipelineItNamesNotOneItsRoleHolds() {
        String allowed = "res-pipeline-" + suffix();
        String other = allowed + "-other";
        createPipeline(allowed, null);
        createPipeline(other, null);
        String allowedArn = "arn:aws:codepipeline:" + REGION + ":" + ACCOUNT + ":" + allowed;
        User user = user("res-pipeline-update");
        user.policy(allowOn("codepipeline:UpdatePipeline", allowedArn) + ","
                + allowOn("iam:PassRole", "arn:aws:iam::" + ACCOUNT + ":role/codepipeline-role"));
        refusedJson(codePipeline(user, "UpdatePipeline", pipeline(other).replace(
                "arn:aws:iam::" + ACCOUNT + ":role/codepipeline-role", allowedArn)), "codepipeline:UpdatePipeline");
        codePipeline(user, "UpdatePipeline", pipeline(allowed)).statusCode(200);
    }

    /** A webhook's tags are checked on the webhook, not on the pipeline it connects to, which they do not go on. */
    @Test
    void aWebhooksTagsAreCheckedOnTheWebhookNotItsPipeline() {
        String name = "res-pipeline-" + suffix();
        createPipeline(name, null);
        String hook = "res-hook-" + suffix();
        String codePipeline = "arn:aws:codepipeline:" + REGION + ":" + ACCOUNT + ":";
        User user = user("res-webhook-tags");
        user.policy(allowOn("codepipeline:PutWebhook", codePipeline + "webhook:" + hook) + ","
                + allowOn("codepipeline:PutWebhook", codePipeline + name) + ","
                + allowOn("codepipeline:TagResource", codePipeline + "webhook:*"));
        codePipeline(user, "PutWebhook", "{\"webhook\":{\"name\":\"" + hook + "\",\"targetPipeline\":\"" + name
                + "\",\"targetAction\":\"SourceAction\",\"filters\":[{\"jsonPath\":\"$.ref\",\"matchEquals\":"
                + "\"refs/heads/main\"}],\"authentication\":\"UNAUTHENTICATED\"},\"tags\":[{\"key\":\"a\",\"value\":\"b\"}]}")
                .statusCode(200);
        cleanup.register(() -> adminJson("codepipeline", "CodePipeline_20150709.DeleteWebhook")
                .body("{\"name\":\"" + hook + "\"}").post("/"));
    }

    /**
     * A service is created in the namespace its {@code DnsConfig.NamespaceId} names when the request gives no
     * {@code NamespaceId}, or a JSON null for it, as Cloud Map reads it, so a deny on that namespace holds.
     */
    @Test
    void aServiceIsCheckedOnTheNamespaceItsDnsConfigNames() {
        String namespaceId = cloudMapNamespace("res-ns-dns-" + suffix());
        User user = user("res-cloud-map-dns");
        user.policy(allowOn("servicediscovery:CreateService", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"servicediscovery:CreateService\",\"Resource\":\"arn:aws:servicediscovery:" + REGION + ":" + ACCOUNT
                + ":namespace/" + namespaceId + "\"}");
        String dnsConfig = "\"DnsConfig\":{\"NamespaceId\":\"" + namespaceId + "\",\"DnsRecords\":"
                + "[{\"Type\":\"A\",\"TTL\":60}]}";
        refusedJson(user.json("servicediscovery", "Route53AutoNaming_v20170314.CreateService", "1.1")
                .body("{\"Name\":\"res-svc\"," + dnsConfig + "}").post("/").then(), "servicediscovery:CreateService");
        refusedJson(user.json("servicediscovery", "Route53AutoNaming_v20170314.CreateService", "1.1")
                .body("{\"Name\":\"res-svc\",\"NamespaceId\":null," + dnsConfig + "}").post("/").then(),
                "servicediscovery:CreateService");
    }

    /**
     * {@code servicediscovery:NamespaceArn} holds the ARN of the namespace a CreateService is made in, which its
     * request gives by its ID or its ARN, in its {@code NamespaceId} or else its {@code DnsConfig}, so an allow on one
     * namespace takes no other, and a deny on it holds.
     */
    @Test
    void aServicesNamespaceSuppliesItsArnToAConditionOnIt() {
        String mine = cloudMapNamespace("res-ns-key-" + suffix());
        String other = cloudMapNamespace("res-ns-key-" + suffix());
        String arns = "arn:aws:servicediscovery:" + REGION + ":" + ACCOUNT + ":namespace/";
        String given = "\"Condition\":{\"ArnEquals\":{\"servicediscovery:NamespaceArn\":\"" + arns + mine + "\"}}}";
        User user = user("res-cloud-map-key");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"servicediscovery:CreateService\",\"Resource\":\"*\"," + given);
        String created = createService(user, "\"NamespaceId\":\"" + mine + "\"").statusCode(200).extract()
                .path("Service.Id");
        cleanup.register(() -> adminJson("servicediscovery", "Route53AutoNaming_v20170314.DeleteService")
                .body("{\"Id\":\"" + created + "\"}").post("/").then().statusCode(200));
        refusedJson(createService(user, "\"NamespaceId\":\"" + other + "\""), "servicediscovery:CreateService");
        refusedJson(createService(user, "\"NamespaceId\":\"" + other + "\",\"DnsConfig\":{\"NamespaceId\":\"" + mine
                + "\",\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":60}]}"), "servicediscovery:CreateService");

        user.policy(allowOn("servicediscovery:CreateService", "*")
                + ",{\"Effect\":\"Deny\",\"Action\":\"servicediscovery:CreateService\",\"Resource\":\"*\"," + given);
        for (String namespace : List.of("\"NamespaceId\":\"" + mine + "\"", "\"NamespaceId\":\"" + arns + mine + "\"",
                "\"DnsConfig\":{\"NamespaceId\":\"" + mine + "\",\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":60}]}")) {
            refusedJson(createService(user, namespace), "servicediscovery:CreateService");
        }
    }

    /** {@code servicediscovery:ServiceArn} holds the ARN of the service an instance request gives by its ID. */
    @Test
    void anInstancesServiceSuppliesItsArnToAConditionOnIt() {
        String namespaceId = cloudMapNamespace("res-ns-instances-" + suffix());
        String mine = cloudMapService(namespaceId, "data");
        String other = cloudMapService(namespaceId, "web");
        User user = user("res-cloud-map-instances");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"servicediscovery:ListInstances\",\"Resource\":\"*\","
                + "\"Condition\":{\"ArnEquals\":{\"servicediscovery:ServiceArn\":\"arn:aws:servicediscovery:" + REGION
                + ":" + ACCOUNT + ":service/" + mine + "\"}}}");
        listInstances(user, mine).statusCode(200);
        refusedJson(listInstances(user, other), "servicediscovery:ListInstances");
    }

    private static ValidatableResponse createService(User user, String namespace) {
        return user.json("servicediscovery", "Route53AutoNaming_v20170314.CreateService", "1.1")
                .body("{\"Name\":\"res-svc-" + suffix() + "\"," + namespace + "}").post("/").then();
    }

    private static ValidatableResponse listInstances(User user, String serviceId) {
        return user.json("servicediscovery", "Route53AutoNaming_v20170314.ListInstances", "1.1")
                .body("{\"ServiceId\":\"" + serviceId + "\"}").post("/").then();
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Cloud Map holds on the namespace or the service a request
     * names by its id, as a tag call or the create leaves them, so an allow on one team's tag lets the caller read that
     * team's namespace and service and not another's.
     */
    @Test
    void aCloudMapResourceTagConditionReadsTheTagsOfTheNamespaceAndTheService() {
        String tagged = cloudMapNamespace("res-ns-team-" + suffix());
        String other = cloudMapNamespace("res-ns-team-" + suffix());
        adminJson("servicediscovery", "Route53AutoNaming_v20170314.TagResource").body("{\"ResourceARN\":\""
                + "arn:aws:servicediscovery:" + REGION + ":" + ACCOUNT + ":namespace/" + tagged + "\",\"Tags\":"
                + teamTag("data") + "}").post("/").then().statusCode(200);
        String taggedService = cloudMapService(tagged, "data");
        String otherService = cloudMapService(other, "web");

        User user = user("res-cloud-map-team");
        user.policy(onTeam("servicediscovery:GetNamespace") + "," + onTeam("servicediscovery:GetService"));
        cloudMap(user, "GetNamespace", tagged).statusCode(200);
        refusedJson(cloudMap(user, "GetNamespace", other), "servicediscovery:GetNamespace");
        cloudMap(user, "GetService", taggedService).statusCode(200);
        refusedJson(cloudMap(user, "GetService", otherService), "servicediscovery:GetService");
    }

    /**
     * Cloud Map's handlers find a namespace by its id in every Region, so a request sent to another Region acts on it
     * and is checked with its tags: a deny on its team's tag holds there too.
     */
    @Test
    void aCloudMapTagDenyHoldsForARequestSentToAnotherRegion() {
        String namespaceId = cloudMapNamespace("res-ns-deny-" + suffix());
        adminJson("servicediscovery", "Route53AutoNaming_v20170314.TagResource").body("{\"ResourceARN\":\""
                + "arn:aws:servicediscovery:" + REGION + ":" + ACCOUNT + ":namespace/" + namespaceId + "\",\"Tags\":"
                + teamTag("data") + "}").post("/").then().statusCode(200);

        User user = user("res-cloud-map-deny");
        user.policy(allowOn("servicediscovery:GetNamespace", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"servicediscovery:GetNamespace\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":"
                + "{\"aws:ResourceTag/team\":\"data\"}}}");
        refusedJson(given().header("Authorization", auth(user.accessKeyId(), "us-west-2", "servicediscovery"))
                .header("X-Amz-Target", "Route53AutoNaming_v20170314.GetNamespace")
                .contentType("application/x-amz-json-1.1").body("{\"Id\":\"" + namespaceId + "\"}").post("/").then(),
                "servicediscovery:GetNamespace");
    }

    /** An allow of {@code action} on every resource whose {@code team} tag is {@code data}. */
    private static String onTeam(String action) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}";
    }

    /** A Cloud Map service in the namespace, tagged with the team when created and deleted after the test; its id. */
    private String cloudMapService(String namespaceId, String team) {
        String id = adminJson("servicediscovery", "Route53AutoNaming_v20170314.CreateService")
                .body("{\"Name\":\"res-svc-" + suffix() + "\",\"NamespaceId\":\"" + namespaceId + "\",\"Tags\":"
                        + teamTag(team) + "}").post("/").then().statusCode(200).extract().path("Service.Id");
        cleanup.register(() -> adminJson("servicediscovery", "Route53AutoNaming_v20170314.DeleteService")
                .body("{\"Id\":\"" + id + "\"}").post("/").then().statusCode(200));
        return id;
    }

    /** A service's tags are checked on the service it creates, not on the namespace it creates it in. */
    @Test
    void aServicesTagsAreCheckedOnTheServiceNotItsNamespace() {
        String namespaceId = cloudMapNamespace("res-ns-tags-" + suffix());
        String cloudMap = "arn:aws:servicediscovery:" + REGION + ":" + ACCOUNT + ":";
        User user = user("res-cloud-map-tags");
        user.policy(allowOn("servicediscovery:CreateService", cloudMap + "namespace/" + namespaceId) + ","
                + allowOn("servicediscovery:CreateService", cloudMap + "service/*") + ","
                + allowOn("servicediscovery:TagResource", cloudMap + "service/*"));
        String serviceId = user.json("servicediscovery", "Route53AutoNaming_v20170314.CreateService", "1.1")
                .body("{\"Name\":\"res-svc\",\"NamespaceId\":\"" + namespaceId + "\",\"Tags\":[{\"Key\":\"a\",\"Value\":\"b\"}]}")
                .post("/").then().statusCode(200).extract().path("Service.Id");
        cleanup.register(() -> adminJson("servicediscovery", "Route53AutoNaming_v20170314.DeleteService")
                .body("{\"Id\":\"" + serviceId + "\"}").post("/"));
    }

    /**
     * A custom action type is checked on {@code actiontype:Custom/...}, its owner being {@code Custom}, which the
     * request does not give, so a grant on the ARN CodePipeline gives it allows creating and deleting it.
     */
    @Test
    void aCustomActionTypeIsCheckedAsCustoms() {
        String provider = "Res" + suffix();
        String arn = "arn:aws:codepipeline:" + REGION + ":" + ACCOUNT + ":actiontype:Custom/Build/" + provider + "/1";
        User user = user("res-action-type");
        user.policy(allowOn("codepipeline:CreateCustomActionType", arn) + ","
                + allowOn("codepipeline:DeleteCustomActionType", arn));
        String type = "\"category\":\"Build\",\"provider\":\"" + provider + "\",\"version\":\"1\"";
        codePipeline(user, "CreateCustomActionType", "{" + type + ",\"inputArtifactDetails\":{\"minimumCount\":0,"
                + "\"maximumCount\":1},\"outputArtifactDetails\":{\"minimumCount\":0,\"maximumCount\":1}}")
                .statusCode(200).body("actionType.id.owner", equalTo("Custom"));
        refusedJson(codePipeline(user, "DeleteCustomActionType", "{" + type.replace(provider, provider + "x") + "}"),
                "codepipeline:DeleteCustomActionType");
        codePipeline(user, "DeleteCustomActionType", "{" + type + "}").statusCode(200);
    }

    /** A Cloud Map HTTP namespace, created for the test and deleted after it; its id. */
    private String cloudMapNamespace(String name) {
        adminJson("servicediscovery", "Route53AutoNaming_v20170314.CreateHttpNamespace")
                .body("{\"Name\":\"" + name + "\"}").post("/").then().statusCode(200);
        String id = adminJson("servicediscovery", "Route53AutoNaming_v20170314.ListNamespaces").body("{}")
                .post("/").then().statusCode(200).extract().path("Namespaces.find { it.Name == '" + name + "' }.Id");
        cleanup.register(() -> adminJson("servicediscovery", "Route53AutoNaming_v20170314.DeleteNamespace")
                .body("{\"Id\":\"" + id + "\"}").post("/"));
        return id;
    }

    /**
     * A build is checked on the project CodeBuild holds it under, and one it holds none of on {@code *}: nothing
     * botocore or the Service Reference says gives a build id's project. A project is checked on the ARN its name
     * gives, a list naming it by name and by ARN alike.
     */
    @Test
    void aBuildIsCheckedOnTheProjectItIsHeldUnder() {
        String project = "res-project-" + suffix();
        String arn = adminJson("codebuild", "CodeBuild_20161006.CreateProject").body("{\"name\":\"" + project
                + "\",\"source\":{\"type\":\"NO_SOURCE\",\"buildspec\":\"version: 0.2\"},\"artifacts\":{\"type\":"
                + "\"NO_ARTIFACTS\"},\"environment\":{\"type\":\"LINUX_CONTAINER\",\"image\":\"aws/codebuild/standard:7.0\","
                + "\"computeType\":\"BUILD_GENERAL1_SMALL\"},\"serviceRole\":\"arn:aws:iam::" + ACCOUNT
                + ":role/codebuild-role\"}").post("/").then().statusCode(200).extract().path("project.arn");
        cleanup.register(() -> adminJson("codebuild", "CodeBuild_20161006.DeleteProject")
                .body("{\"name\":\"" + project + "\"}").post("/"));
        assertEquals("arn:aws:codebuild:" + REGION + ":" + ACCOUNT + ":project/" + project, arn);

        User user = user("res-build");
        user.policy(allowOn("codebuild:BatchGetProjects", arn) + "," + allowOn("codebuild:BatchGetBuilds", arn) + ","
                + allowOn("codebuild:StopBuild", arn));
        codeBuild(user, "BatchGetProjects", "{\"names\":[\"" + project + "\"]}").statusCode(200);
        codeBuild(user, "BatchGetProjects", "{\"names\":[\"" + project + "\",\"" + arn + "\"]}").statusCode(200);
        // CodeBuild holds no build of these ids, so none names a project and each request is checked on *.
        refusedJson(codeBuild(user, "BatchGetBuilds", "{\"ids\":[\"" + project + ":1\"]}"), "codebuild:BatchGetBuilds");
        refusedJson(codeBuild(user, "StopBuild", "{\"id\":\"" + project + ":1\"}"), "codebuild:StopBuild");
        User any = user("res-build-any");
        any.policy(allowOn("codebuild:BatchGetBuilds", "*") + "," + allowOn("codebuild:StopBuild", "*"));
        codeBuild(any, "BatchGetBuilds", "{\"ids\":[\"" + project + ":1\"]}").statusCode(200);
        codeBuild(any, "StopBuild", "{\"id\":\"" + project + ":1\"}").statusCode(400)
                .body(containsString("ResourceNotFoundException"));
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags CodeBuild holds on a project and a report group, so an allow
     * on one team's tag lets the caller read that team's and not another's.
     */
    @Test
    void aCodeBuildResourceTagConditionReadsTheTagsOfTheProjectAndTheReportGroup() {
        String tagged = codeBuildProject("res-tag-project-" + suffix(), "data");
        String other = codeBuildProject("res-tag-project-" + suffix(), "web");
        String taggedGroup = codeBuildReportGroup("res-tag-group-" + suffix(), "data");
        String otherGroup = codeBuildReportGroup("res-tag-group-" + suffix(), "web");

        User user = user("res-codebuild-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":[\"codebuild:BatchGetProjects\","
                + "\"codebuild:BatchGetReportGroups\"],\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        codeBuild(user, "BatchGetProjects", "{\"names\":[\"" + tagged + "\"]}").statusCode(200);
        refusedJson(codeBuild(user, "BatchGetProjects", "{\"names\":[\"" + other + "\"]}"),
                "codebuild:BatchGetProjects");
        codeBuild(user, "BatchGetReportGroups", "{\"reportGroupArns\":[\"" + taggedGroup + "\"]}").statusCode(200);
        refusedJson(codeBuild(user, "BatchGetReportGroups", "{\"reportGroupArns\":[\"" + otherGroup + "\"]}"),
                "codebuild:BatchGetReportGroups");
    }

    private String codeBuildProject(String name, String team) {
        adminJson("codebuild", "CodeBuild_20161006.CreateProject").body("{\"name\":\"" + name
                + "\",\"source\":{\"type\":\"NO_SOURCE\",\"buildspec\":\"version: 0.2\"},"
                + "\"artifacts\":{\"type\":\"NO_ARTIFACTS\"},\"environment\":{\"type\":\"LINUX_CONTAINER\","
                + "\"image\":\"aws/codebuild/standard:7.0\",\"computeType\":\"BUILD_GENERAL1_SMALL\"},"
                + "\"serviceRole\":\"arn:aws:iam::" + ACCOUNT + ":role/codebuild-role\","
                + "\"tags\":[{\"key\":\"team\",\"value\":\"" + team + "\"}]}").post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("codebuild", "CodeBuild_20161006.DeleteProject")
                .body("{\"name\":\"" + name + "\"}").post("/"));
        return name;
    }

    private String codeBuildReportGroup(String name, String team) {
        String arn = adminJson("codebuild", "CodeBuild_20161006.CreateReportGroup").body("{\"name\":\"" + name
                + "\",\"type\":\"TEST\",\"exportConfig\":{\"exportConfigType\":\"NO_EXPORT\"},"
                + "\"tags\":[{\"key\":\"team\",\"value\":\"" + team + "\"}]}").post("/").then().statusCode(200)
                .extract().path("reportGroup.arn");
        cleanup.register(() -> adminJson("codebuild", "CodeBuild_20161006.DeleteReportGroup")
                .body("{\"arn\":\"" + arn + "\"}").post("/"));
        return arn;
    }

    /** A Managed Service for Apache Flink application is checked on the ARN its name gives. */
    @Test
    void anApplicationIsCheckedOnTheArnItsNameGives() {
        String name = "res-app-" + suffix();
        String arn = application(name, null);
        assertEquals("arn:aws:kinesisanalytics:" + REGION + ":" + ACCOUNT + ":application/" + name, arn);

        User user = user("res-application");
        user.policy(allowOn("kinesisanalytics:DescribeApplication", arn));
        describeApplication(user, name).statusCode(200);
        refusedJson(describeApplication(user, name + "-other"), "kinesisanalytics:DescribeApplication");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Managed Service for Apache Flink holds on the application a
     * request names, as TagResource leaves them, so an allow on one team's tag lets the caller describe that team's
     * application and not another's.
     */
    @Test
    void aKinesisAnalyticsResourceTagConditionReadsTheTagsOfTheApplication() {
        String web = "[{\"Key\":\"team\",\"Value\":\"web\"}]";
        String tagged = "res-app-tagged-" + suffix();
        String other = "res-app-other-" + suffix();
        String taggedArn = application(tagged, web);
        application(other, web);
        adminJson("kinesisanalytics", "KinesisAnalytics_20180523.TagResource")
                .body("{\"ResourceARN\":\"" + taggedArn + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}")
                .post("/").then().statusCode(200);

        User user = user("res-application-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"kinesisanalytics:DescribeApplication\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        describeApplication(user, tagged).statusCode(200);
        refusedJson(describeApplication(user, other), "kinesisanalytics:DescribeApplication");
    }

    /** An application's tag needs no value, and an {@code aws:ResourceTag} condition finds one as an empty value. */
    @Test
    void aKinesisAnalyticsResourceTagConditionFindsATagWithoutAValue() {
        String name = "res-app-no-value-" + suffix();
        application(name, "[{\"Key\":\"team\"}]");
        String every = "\"Action\":\"kinesisanalytics:DescribeApplication\",\"Resource\":\"*\"";
        String onTheTag = every + ",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"\"}}}";

        User allowed = user("res-application-allowed");
        allowed.policy("{\"Effect\":\"Allow\"," + onTheTag);
        describeApplication(allowed, name).statusCode(200);
        User denied = user("res-application-denied");
        denied.policy("{\"Effect\":\"Allow\"," + every + "},{\"Effect\":\"Deny\"," + onTheTag);
        refusedJson(describeApplication(denied, name), "kinesisanalytics:DescribeApplication");
    }

    /**
     * The ARN of the application {@code name} an administrator creates, with the {@code tags} list if any, deleted
     * afterwards.
     */
    private String application(String name, String tags) {
        String arn = adminJson("kinesisanalytics", "KinesisAnalytics_20180523.CreateApplication")
                .body("{\"ApplicationName\":\"" + name + "\",\"RuntimeEnvironment\":\"FLINK-1_18\","
                        + "\"ServiceExecutionRole\":\"arn:aws:iam::" + ACCOUNT + ":role/flink-role\""
                        + (tags == null ? "" : ",\"Tags\":" + tags) + "}")
                .post("/").then().statusCode(200).extract().path("ApplicationDetail.ApplicationARN");
        cleanup.register(() -> adminJson("kinesisanalytics", "KinesisAnalytics_20180523.DeleteApplication")
                .body("{\"ApplicationName\":\"" + name + "\",\"CreateTimestamp\":"
                        + adminJson("kinesisanalytics", "KinesisAnalytics_20180523.DescribeApplication")
                        .body("{\"ApplicationName\":\"" + name + "\"}").post("/").then().statusCode(200).extract()
                        .jsonPath(new JsonPathConfig(JsonPathConfig.NumberReturnType.BIG_DECIMAL))
                        .getString("ApplicationDetail.CreateTimestamp") + "}").post("/"));
        return arn;
    }

    /**
     * An Athena query listing is checked on the workgroup its request names, the primary one when it names none, as
     * its API reference says ("If a workgroup is not specified, a list of available query execution IDs for the
     * queries in the primary workgroup is returned"). A request no AWS source gives a default workgroup names none, so
     * a grant on the primary one does not cover it.
     */
    @Test
    void aQueryListingNamingNoWorkgroupIsCheckedOnThePrimaryOne() {
        String primary = "arn:aws:athena:" + REGION + ":" + ACCOUNT + ":workgroup/primary";
        User user = user("res-athena");
        user.policy(allowOn("athena:ListQueryExecutions", primary) + "," + allowOn("athena:GetWorkGroup", primary));
        send(user, "athena", "AmazonAthena.ListQueryExecutions", "1.1", "{}").statusCode(200);
        refusedJson(send(user, "athena", "AmazonAthena.GetWorkGroup", "1.1", "{}"), "athena:GetWorkGroup");
        refusedJson(send(user, "athena", "AmazonAthena.GetWorkGroup", "1.1", "{\"WorkGroup\":null}"),
                "athena:GetWorkGroup");
        send(user, "athena", "AmazonAthena.GetWorkGroup", "1.1", "{\"WorkGroup\":\"primary\"}").statusCode(200)
                .body("WorkGroup.Name", equalTo("primary"));
        refusedJson(send(user, "athena", "AmazonAthena.ListQueryExecutions", "1.1", "{\"WorkGroup\":\"res-other\"}"),
                "athena:ListQueryExecutions");
    }

    /**
     * An Athena query naming no workgroup runs in the primary one, and a named query naming none is saved there, so
     * each is checked on it: a Deny on the primary workgroup is not passed by leaving the member out.
     */
    @Test
    void aQueryNamingNoWorkgroupIsCheckedOnThePrimaryOne() {
        String primary = "arn:aws:athena:" + REGION + ":" + ACCOUNT + ":workgroup/primary";
        User user = user("res-athena-query");
        user.policy(allowOn("athena:StartQueryExecution", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"athena:StartQueryExecution\",\"Resource\":\"" + primary + "\"},"
                + allowOn("athena:CreateNamedQuery", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"athena:CreateNamedQuery\",\"Resource\":\"" + primary + "\"}");
        refusedJson(send(user, "athena", "AmazonAthena.StartQueryExecution", "1.1", "{\"QueryString\":\"SELECT 1\"}"),
                "athena:StartQueryExecution");
        refusedJson(send(user, "athena", "AmazonAthena.CreateNamedQuery", "1.1",
                "{\"Name\":\"res-named\",\"Database\":\"default\",\"QueryString\":\"SELECT 1\"}"),
                "athena:CreateNamedQuery");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Athena holds on a workgroup and a data catalog, so an allow
     * on one team's tag lets the caller read that team's and not another's.
     */
    @Test
    void anAthenaResourceTagConditionReadsTheTagsOfTheWorkgroupAndTheDataCatalog() {
        String workGroup = athenaTagged("CreateWorkGroup", "res-tag-wg-" + suffix(), "data");
        String otherWorkGroup = athenaTagged("CreateWorkGroup", "res-tag-wg-" + suffix(), "web");
        String catalog = athenaTagged("CreateDataCatalog", "res_tag_cat_" + suffix(), "data");
        String otherCatalog = athenaTagged("CreateDataCatalog", "res_tag_cat_" + suffix(), "web");

        User user = user("res-athena-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":[\"athena:GetWorkGroup\",\"athena:GetDataCatalog\"],"
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "athena", "AmazonAthena.GetWorkGroup", "1.1", "{\"WorkGroup\":\"" + workGroup + "\"}")
                .statusCode(200);
        refusedJson(send(user, "athena", "AmazonAthena.GetWorkGroup", "1.1", "{\"WorkGroup\":\"" + otherWorkGroup
                + "\"}"), "athena:GetWorkGroup");
        send(user, "athena", "AmazonAthena.GetDataCatalog", "1.1", "{\"Name\":\"" + catalog + "\"}").statusCode(200);
        refusedJson(send(user, "athena", "AmazonAthena.GetDataCatalog", "1.1", "{\"Name\":\"" + otherCatalog
                + "\"}"), "athena:GetDataCatalog");
    }

    /** An Athena workgroup or {@code LAMBDA} data catalog of the name, tagged with the team, deleted afterwards. */
    private String athenaTagged(String operation, String name, String team) {
        String body = "CreateWorkGroup".equals(operation) ? "{\"Name\":\"" + name + "\""
                : "{\"Name\":\"" + name + "\",\"Type\":\"LAMBDA\"";
        adminJson("athena", "AmazonAthena." + operation).body(body + ",\"Tags\":[{\"Key\":\"team\",\"Value\":\""
                + team + "\"}]}").post("/").then().statusCode(200);
        if ("CreateWorkGroup".equals(operation)) {
            cleanup.register(() -> adminJson("athena", "AmazonAthena.DeleteWorkGroup")
                    .body("{\"WorkGroup\":\"" + name + "\"}").post("/"));
        } else {
            cleanup.register(() -> adminJson("athena", "AmazonAthena.DeleteDataCatalog")
                    .body("{\"Name\":\"" + name + "\"}").post("/"));
        }
        return name;
    }

    /**
     * An Athena catalog read is checked on the catalog its {@code CatalogName} names, and Floci reads the metadata of
     * none but the account's Glue Data Catalog: a catalog of another type is refused, so a grant on it does not reach
     * the Glue data, nor does one on a Glue catalog reach {@code AwsDataCatalog}'s grant.
     */
    @Test
    void aCatalogReadIsCheckedOnTheCatalogItNamesAndReadsNoOther() {
        String catalogs = "arn:aws:athena:" + REGION + ":" + ACCOUNT + ":datacatalog/";
        String glue = "res-glue-" + suffix();
        String lambda = "res-lambda-" + suffix();
        for (String catalog : List.of("{\"Name\":\"" + glue + "\",\"Type\":\"GLUE\",\"Parameters\":{\"catalog-id\":\""
                        + ACCOUNT + "\"}}",
                "{\"Name\":\"" + lambda + "\",\"Type\":\"LAMBDA\",\"Parameters\":{\"function\":\"arn:aws:lambda:"
                        + REGION + ":" + ACCOUNT + ":function:meta\"}}")) {
            adminJson("athena", "AmazonAthena.CreateDataCatalog").body(catalog).post("/").then().statusCode(200);
        }
        for (String name : List.of(glue, lambda)) {
            cleanup.register(() -> adminJson("athena", "AmazonAthena.DeleteDataCatalog")
                    .body("{\"Name\":\"" + name + "\"}").post("/"));
        }
        User user = user("res-catalogs");
        user.policy(allowOn("athena:ListDatabases", catalogs + glue) + ","
                + allowOn("athena:ListDatabases", catalogs + lambda));
        send(user, "athena", "AmazonAthena.ListDatabases", "1.1", "{\"CatalogName\":\"" + glue + "\"}")
                .statusCode(200);
        send(user, "athena", "AmazonAthena.ListDatabases", "1.1", "{\"CatalogName\":\"" + lambda + "\"}")
                .statusCode(400).body("__type", equalTo("MetadataException"));
        refusedJson(send(user, "athena", "AmazonAthena.ListDatabases", "1.1", "{\"CatalogName\":\"AwsDataCatalog\"}"),
                "athena:ListDatabases");
        refusedJson(send(user, "athena", "AmazonAthena.ListDatabases", "1.1", "{\"CatalogName\":\"res-other\"}"),
                "athena:ListDatabases");
    }

    /**
     * An Athena request naming no catalog names none, as no AWS source gives it a default one: a grant on the Glue
     * catalog does not cover it, and a grant on every resource lets model validation reject its missing name, a deny
     * on the Glue catalog aside.
     */
    @Test
    void aCatalogRequestNamingNoCatalogIsCheckedOnNone() {
        String glue = "arn:aws:athena:" + REGION + ":" + ACCOUNT + ":datacatalog/AwsDataCatalog";
        User user = user("res-glue-catalog");
        user.policy(allowOn("athena:GetDataCatalog", glue) + "," + allowOn("athena:ListDatabases", glue));
        refusedJson(send(user, "athena", "AmazonAthena.GetDataCatalog", "1.1", "{}"), "athena:GetDataCatalog");
        refusedJson(send(user, "athena", "AmazonAthena.GetDataCatalog", "1.1", "{\"Name\":null}"),
                "athena:GetDataCatalog");
        refusedJson(send(user, "athena", "AmazonAthena.ListDatabases", "1.1", "{\"CatalogName\":null}"),
                "athena:ListDatabases");
        send(user, "athena", "AmazonAthena.GetDataCatalog", "1.1", "{\"Name\":\"AwsDataCatalog\"}").statusCode(200)
                .body("DataCatalog.Name", equalTo("AwsDataCatalog"));
        refusedJson(send(user, "athena", "AmazonAthena.GetDataCatalog", "1.1", "{\"Name\":\"res-other\"}"),
                "athena:GetDataCatalog");
        User denied = user("res-glue-denied");
        denied.policy(allowOn("athena:GetDataCatalog", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"athena:GetDataCatalog\",\"Resource\":\"" + glue + "\"}");
        send(denied, "athena", "AmazonAthena.GetDataCatalog", "1.1", "{}").statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
    }

    /**
     * A Data Exports export is checked on its ARN, and a create on every export, as AWS refuses it, and on the table
     * its query selects from, not on the ARN its {@code Export.ExportArn} gives, which is the new export's own. An
     * update is checked on both the export and the table.
     */
    @Test
    void anExportIsCheckedOnItsArnAndOnTheTableItsQuerySelectsFrom() {
        createBucketWithPolicy(DataExportFixtures.bucketPolicy(REPORT_BUCKET, ACCOUNT));
        String name = "res-export-" + suffix();
        String arn = adminJson("bcm-data-exports", "AWSBillingAndCostManagementDataExports.CreateExport")
                .body("{\"Export\":" + export(name, null) + "}").post("/").then().statusCode(200).extract()
                .path("ExportArn");
        cleanup.register(() -> adminJson("bcm-data-exports", "AWSBillingAndCostManagementDataExports.DeleteExport")
                .body("{\"ExportArn\":\"" + arn + "\"}").post("/"));
        String tables = "arn:aws:bcm-data-exports:" + REGION + ":" + ACCOUNT + ":table/";
        String table = tables + "COST_AND_USAGE_REPORT";
        String elsewhere = tables + "FOCUS_1_2_AWS";
        String every = "arn:aws:bcm-data-exports:" + REGION + ":" + ACCOUNT + ":export/*";

        User user = user("res-export");
        user.policy(allowOn("bcm-data-exports:GetExport", arn) + ","
                + allowOn("bcm-data-exports:CreateExport", elsewhere) + ","
                + allowOn("bcm-data-exports:CreateExport", every));
        send(user, "bcm-data-exports", "AWSBillingAndCostManagementDataExports.GetExport", "1.1",
                "{\"ExportArn\":\"" + arn + "\"}").statusCode(200);
        refusedJson(send(user, "bcm-data-exports", "AWSBillingAndCostManagementDataExports.GetExport", "1.1",
                "{\"ExportArn\":\"" + arn + "-other\"}"), "bcm-data-exports:GetExport");
        refusedJson(send(user, "bcm-data-exports", "AWSBillingAndCostManagementDataExports.CreateExport", "1.1",
                "{\"Export\":" + export(name + "-other", elsewhere) + "}"), "bcm-data-exports:CreateExport");

        user.policy(allowOn("bcm-data-exports:CreateExport", table) + ","
                + allowOn("bcm-data-exports:CreateExport", arn));
        refusedJson(send(user, "bcm-data-exports", "AWSBillingAndCostManagementDataExports.CreateExport", "1.1",
                "{\"Export\":" + export(name + "-other", null) + "}"), "bcm-data-exports:CreateExport");
        user.policy(allowOn("bcm-data-exports:CreateExport", table) + ","
                + allowOn("bcm-data-exports:CreateExport", every) + ","
                + allowOn("cur:PutReportDefinition", "*") + "," + allowOn("bcm-data-exports:UpdateExport", arn));
        String made = send(user, "bcm-data-exports", "AWSBillingAndCostManagementDataExports.CreateExport", "1.1",
                "{\"Export\":" + export(name + "-other", null) + "}").statusCode(200).extract().path("ExportArn");
        cleanup.register(() -> adminJson("bcm-data-exports", "AWSBillingAndCostManagementDataExports.DeleteExport")
                .body("{\"ExportArn\":\"" + made + "\"}").post("/"));
        String update = "{\"ExportArn\":\"" + arn + "\",\"Export\":" + export(name, null) + "}";
        refusedJson(send(user, "bcm-data-exports", "AWSBillingAndCostManagementDataExports.UpdateExport", "1.1", update),
                "bcm-data-exports:UpdateExport");
        user.policy(allowOn("bcm-data-exports:UpdateExport", arn) + ","
                + allowOn("bcm-data-exports:UpdateExport", table) + "," + allowOn("cur:PutReportDefinition", "*"));
        send(user, "bcm-data-exports", "AWSBillingAndCostManagementDataExports.UpdateExport", "1.1", update)
                .statusCode(200);
        user.policy(allowOn("bcm-data-exports:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"bcm-data-exports:*\","
                + "\"Resource\":\"" + table + "\"}");
        refusedJson(send(user, "bcm-data-exports", "AWSBillingAndCostManagementDataExports.CreateExport", "1.1",
                "{\"Export\":" + export(name + "-third", null) + "}"), "bcm-data-exports:CreateExport");
        refusedJson(send(user, "bcm-data-exports", "AWSBillingAndCostManagementDataExports.UpdateExport", "1.1", update),
                "bcm-data-exports:UpdateExport");
    }

    /**
     * An export of a Cost and Usage table needs {@code cur:PutReportDefinition} beside Data Exports' own action, to
     * make it and to change it: a user without it "will be blocked from creating or updating exports of these two
     * tables", as the user guide says. Without it, or with a Deny on it, nothing is made or changed. An export of
     * another table needs none.
     */
    @Test
    void anExportOfACostAndUsageTableNeedsPutReportDefinitionToo() {
        String create = "AWSBillingAndCostManagementDataExports.CreateExport";
        String update = "AWSBillingAndCostManagementDataExports.UpdateExport";
        createBucketWithPolicy(DataExportFixtures.bucketPolicy(REPORT_BUCKET, ACCOUNT));
        String name = "res-cur-export-" + suffix();
        String exports = allowOn("bcm-data-exports:*", "*");
        String put = allowOn("cur:PutReportDefinition", "*");
        User user = user("res-cur-export");
        for (String table : List.of("COST_AND_USAGE_REPORT", "COST_AND_USAGE_DASHBOARD")) {
            String export = "{\"Export\":" + export(name + table.substring(table.length() - 3), null)
                    .replace("COST_AND_USAGE_REPORT", table) + "}";
            for (String without : List.of(exports, exports + "," + allowOn("cur:DescribeReportDefinitions", "*"),
                    exports + "," + put + "," + put.replace("\"Allow\"", "\"Deny\""))) {
                user.policy(without);
                refusedJson(send(user, "bcm-data-exports", create, "1.1", export), "cur:PutReportDefinition");
            }
            adminJson("bcm-data-exports", "AWSBillingAndCostManagementDataExports.ListExports").body("{}").post("/")
                    .then().statusCode(200).body(not(containsString(name + table.substring(table.length() - 3))));
            user.policy(exports + "," + put);
            String made = madeExport(user, export);
            String changed = "{\"ExportArn\":\"" + made + "\"," + export.substring(1)
                    .replace("\"Name\":", "\"Description\":\"changed\",\"Name\":");
            for (String without : List.of(exports, exports + "," + put + "," + put.replace("\"Allow\"", "\"Deny\""))) {
                user.policy(without);
                refusedJson(send(user, "bcm-data-exports", update, "1.1", changed), "cur:PutReportDefinition");
            }
            storedExport(made).body("Export.Description", nullValue());
            user.policy(exports + "," + put);
            send(user, "bcm-data-exports", update, "1.1", changed).statusCode(200);
            storedExport(made).body("Export.Description", equalTo("changed"));
        }
        user.policy(exports);
        String focus = "{\"Export\":" + export(name + "-focus", null).replace("COST_AND_USAGE_REPORT", "FOCUS_1_2_AWS")
                + "}";
        String made = madeExport(user, focus);
        String same = "{\"ExportArn\":\"" + made + "\"," + focus.substring(1);
        send(user, "bcm-data-exports", update, "1.1", same).statusCode(200);
    }

    private void createBucketWithPolicy(String document) {
        EnforcementFixtures.createBucketWithPolicy(cleanup, baseUri.getPort(), auth(ADMIN, "s3"), REPORT_BUCKET,
                document);
    }

    private ValidatableResponse storedExport(String arn) {
        return adminJson("bcm-data-exports", "AWSBillingAndCostManagementDataExports.GetExport")
                .body("{\"ExportArn\":\"" + arn + "\"}").post("/").then().statusCode(200);
    }

    private String madeExport(User user, String export) {
        String made = send(user, "bcm-data-exports", "AWSBillingAndCostManagementDataExports.CreateExport", "1.1",
                export).statusCode(200).extract().path("ExportArn");
        cleanup.register(() -> adminJson("bcm-data-exports", "AWSBillingAndCostManagementDataExports.DeleteExport")
                .body("{\"ExportArn\":\"" + made + "\"}").post("/"));
        return made;
    }

    /** A Pricing Calculator workload estimate is checked on {@code workload-estimate/<id>}, with no Region. */
    @Test
    void aWorkloadEstimateIsCheckedOnTheArnItsIdGives() {
        String id = adminJson("bcm-pricing-calculator", "AWSBCMPricingCalculator.CreateWorkloadEstimate", "1.0")
                .body("{\"name\":\"res-estimate\",\"clientToken\":\"" + suffix() + "\"}").post("/").then()
                .statusCode(200).extract().path("id");
        cleanup.register(() -> adminJson("bcm-pricing-calculator", "AWSBCMPricingCalculator.DeleteWorkloadEstimate",
                "1.0").body("{\"identifier\":\"" + id + "\"}").post("/"));

        User user = user("res-estimate");
        user.policy(allowOn("bcm-pricing-calculator:GetWorkloadEstimate",
                "arn:aws:bcm-pricing-calculator::" + ACCOUNT + ":workload-estimate/" + id));
        send(user, "bcm-pricing-calculator", "AWSBCMPricingCalculator.GetWorkloadEstimate", "1.0",
                "{\"identifier\":\"" + id + "\"}").statusCode(200);
        refusedJson(send(user, "bcm-pricing-calculator", "AWSBCMPricingCalculator.GetWorkloadEstimate", "1.0",
                "{\"identifier\":\"" + UUID.randomUUID() + "\"}"), "bcm-pricing-calculator:GetWorkloadEstimate");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Pricing Calculator holds on the workload estimate a request
     * names by its id, the ones it was created with, so an allow on one team's tag lets the caller read that team's
     * estimate and not another's.
     */
    @Test
    void aPricingCalculatorResourceTagConditionReadsTheTagsOfTheWorkloadEstimate() {
        String tagged = workloadEstimate("data");
        String other = workloadEstimate("web");

        User user = user("res-estimate-team");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"bcm-pricing-calculator:GetWorkloadEstimate\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "bcm-pricing-calculator", "AWSBCMPricingCalculator.GetWorkloadEstimate", "1.0",
                "{\"identifier\":\"" + tagged + "\"}").statusCode(200);
        refusedJson(send(user, "bcm-pricing-calculator", "AWSBCMPricingCalculator.GetWorkloadEstimate", "1.0",
                "{\"identifier\":\"" + other + "\"}"), "bcm-pricing-calculator:GetWorkloadEstimate");
    }

    /** A workload estimate an administrator creates, tagged with {@code team}, deleted after the test; its id. */
    private String workloadEstimate(String team) {
        String id = adminJson("bcm-pricing-calculator", "AWSBCMPricingCalculator.CreateWorkloadEstimate", "1.0")
                .body("{\"name\":\"res-estimate-" + team + "\",\"clientToken\":\"" + suffix() + "\",\"tags\":"
                        + "{\"team\":\"" + team + "\"}}").post("/").then().statusCode(200).extract().path("id");
        cleanup.register(() -> adminJson("bcm-pricing-calculator", "AWSBCMPricingCalculator.DeleteWorkloadEstimate",
                "1.0").body("{\"identifier\":\"" + id + "\"}").post("/").then().statusCode(200));
        return id;
    }

    /**
     * A Cost Explorer anomaly monitor or subscription is checked on its ARN, which carries no Region, and a list of
     * them on each ARN its list gives.
     */
    @Test
    void anAnomalyMonitorOrSubscriptionIsCheckedOnItsArn() {
        String arn = adminJson("ce", "AWSInsightsIndexService.CreateAnomalyMonitor").body("{\"AnomalyMonitor\":"
                + "{\"MonitorName\":\"res-monitor\",\"MonitorType\":\"DIMENSIONAL\",\"MonitorDimension\":\"SERVICE\"}}")
                .post("/").then().statusCode(200).extract().path("MonitorArn");
        cleanup.register(() -> adminJson("ce", "AWSInsightsIndexService.DeleteAnomalyMonitor")
                .body("{\"MonitorArn\":\"" + arn + "\"}").post("/"));
        assertTrue(arn.startsWith("arn:aws:ce::" + ACCOUNT + ":anomalymonitor/"), arn);
        String subscription = adminJson("ce", "AWSInsightsIndexService.CreateAnomalySubscription")
                .body("{\"AnomalySubscription\":{\"SubscriptionName\":\"res-subscription\",\"Frequency\":\"DAILY\","
                        + "\"MonitorArnList\":[\"" + arn + "\"],\"Subscribers\":[{\"Address\":\"alerts@example.com\","
                        + "\"Type\":\"EMAIL\"}],\"ThresholdExpression\":{\"Dimensions\":{\"Key\":"
                        + "\"ANOMALY_TOTAL_IMPACT_ABSOLUTE\",\"Values\":[\"100\"],\"MatchOptions\":"
                        + "[\"GREATER_THAN_OR_EQUAL\"]}}}}")
                .post("/").then().statusCode(200).extract().path("SubscriptionArn");
        cleanup.register(() -> adminJson("ce", "AWSInsightsIndexService.DeleteAnomalySubscription")
                .body("{\"SubscriptionArn\":\"" + subscription + "\"}").post("/"));
        String otherMonitor = arn.substring(0, arn.lastIndexOf('/') + 1) + UUID.randomUUID();
        String otherSubscription = subscription.substring(0, subscription.lastIndexOf('/') + 1) + UUID.randomUUID();

        User user = user("res-monitor");
        user.policy(allowOn("ce:UpdateAnomalyMonitor", arn) + "," + allowOn("ce:GetAnomalyMonitors", arn) + ","
                + allowOn("ce:GetAnomalySubscriptions", subscription));
        send(user, "ce", "AWSInsightsIndexService.UpdateAnomalyMonitor", "1.1", "{\"MonitorArn\":\"" + arn
                + "\",\"MonitorName\":\"res-renamed\"}").statusCode(200);
        refusedJson(send(user, "ce", "AWSInsightsIndexService.UpdateAnomalyMonitor", "1.1", "{\"MonitorArn\":\""
                + otherMonitor + "\",\"MonitorName\":\"res-renamed\"}"), "ce:UpdateAnomalyMonitor");
        send(user, "ce", "AWSInsightsIndexService.GetAnomalyMonitors", "1.1", "{\"MonitorArnList\":[\"" + arn
                + "\"]}").statusCode(200);
        refusedJson(send(user, "ce", "AWSInsightsIndexService.GetAnomalyMonitors", "1.1", "{\"MonitorArnList\":[\""
                + arn + "\",\"" + otherMonitor + "\"]}"), "ce:GetAnomalyMonitors");
        send(user, "ce", "AWSInsightsIndexService.GetAnomalySubscriptions", "1.1", "{\"SubscriptionArnList\":[\""
                + subscription + "\"]}").statusCode(200);
        refusedJson(send(user, "ce", "AWSInsightsIndexService.GetAnomalySubscriptions", "1.1",
                "{\"SubscriptionArnList\":[\"" + otherSubscription + "\"]}"), "ce:GetAnomalySubscriptions");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Cost Explorer holds on the anomaly monitor a request names,
     * as TagResource leaves them, so an allow on one team's tag lets the caller read that team's monitor and not
     * another's.
     */
    @Test
    void aCostExplorerResourceTagConditionReadsTheTagsOfTheAnomalyMonitor() {
        String tagged = anomalyMonitor("[{\"Key\":\"team\",\"Value\":\"web\"}]");
        String other = anomalyMonitor("[{\"Key\":\"team\",\"Value\":\"web\"}]");
        adminJson("ce", "AWSInsightsIndexService.TagResource")
                .body("{\"ResourceArn\":\"" + tagged + "\",\"ResourceTags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}")
                .post("/").then().statusCode(200);

        User user = user("res-monitor-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ce:GetAnomalyMonitors\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "ce", "AWSInsightsIndexService.GetAnomalyMonitors", "1.1",
                "{\"MonitorArnList\":[\"" + tagged + "\"]}").statusCode(200);
        refusedJson(send(user, "ce", "AWSInsightsIndexService.GetAnomalyMonitors", "1.1",
                "{\"MonitorArnList\":[\"" + other + "\"]}"), "ce:GetAnomalyMonitors");
    }

    /** The ARN of a custom anomaly monitor an administrator creates with the {@code tags} list, deleted afterwards. */
    private String anomalyMonitor(String tags) {
        String arn = adminJson("ce", "AWSInsightsIndexService.CreateAnomalyMonitor").body("{\"AnomalyMonitor\":"
                + "{\"MonitorName\":\"res-monitor-" + suffix() + "\",\"MonitorType\":\"CUSTOM\","
                + "\"MonitorSpecification\":{\"Dimensions\":{\"Key\":\"LINKED_ACCOUNT\",\"Values\":[\"" + ACCOUNT
                + "\"]}}},\"ResourceTags\":" + tags + "}")
                .post("/").then().statusCode(200).extract().path("MonitorArn");
        cleanup.register(() -> adminJson("ce", "AWSInsightsIndexService.DeleteAnomalyMonitor")
                .body("{\"MonitorArn\":\"" + arn + "\"}").post("/"));
        return arn;
    }

    /**
     * A Cost Explorer cost read is checked on the billing view its {@code BillingViewArn} gives, and Floci answers the
     * costs of none but the caller's primary view: another is refused, so a grant on it does not reach the account's
     * costs, nor does one on the primary view reach another's.
     */
    @Test
    void aCostReadIsCheckedOnTheBillingViewItNamesAndAnswersNoOther() {
        String views = "arn:aws:billing::" + ACCOUNT + ":billingview/";
        User user = user("res-view");
        user.policy(allowOn("ce:GetCostAndUsage", views + "primary") + ","
                + allowOn("ce:GetCostAndUsage", views + "res-view"));
        send(user, "ce", "AWSInsightsIndexService.GetCostAndUsage", "1.1", costs(views + "primary")).statusCode(200);
        send(user, "ce", "AWSInsightsIndexService.GetCostAndUsage", "1.1", costs(views + "res-view")).statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
        refusedJson(send(user, "ce", "AWSInsightsIndexService.GetCostAndUsage", "1.1", costs(views + "res-other")),
                "ce:GetCostAndUsage");
        User primary = user("res-view-primary");
        primary.policy(allowOn("ce:GetCostAndUsage", views + "primary"));
        refusedJson(send(primary, "ce", "AWSInsightsIndexService.GetCostAndUsage", "1.1", costs(views + "res-view")),
                "ce:GetCostAndUsage");
        // A deny on the primary view is not sidestepped by naming it under another service, which IAM checks as *.
        User denied = user("res-view-denied");
        denied.policy(allowOn("ce:GetCostAndUsage", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"ce:GetCostAndUsage\","
                + "\"Resource\":\"" + views + "primary\"}");
        refusedJson(send(denied, "ce", "AWSInsightsIndexService.GetCostAndUsage", "1.1", costs(views + "primary")),
                "ce:GetCostAndUsage");
        send(denied, "ce", "AWSInsightsIndexService.GetCostAndUsage", "1.1",
                costs("arn:aws:ce::" + ACCOUNT + ":billingview/primary")).statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    /**
     * A trail is checked on {@code trail/<name>}: its status on the one its bare {@code Name} names, by its name or its
     * ARN, and its tags on the one the ARN in its {@code ResourceId} gives.
     */
    @Test
    void aTrailIsCheckedOnTheArnItsNameGives() {
        String name = "res-trail-" + suffix();
        String other = name + "-other";
        String arn = trail(name, null);
        trail(other, null);

        User user = user("res-trail");
        user.policy(allowOn("cloudtrail:GetTrailStatus", arn) + "," + allowOn("cloudtrail:AddTags", arn)
                + "," + allowOn("cloudtrail:GetTrail", arn));
        send(user, "cloudtrail", "CloudTrail_20131101.GetTrail", "1.1", "{\"Name\":\"" + name + "\"}")
                .statusCode(200);
        send(user, "cloudtrail", "CloudTrail_20131101.GetTrail", "1.1", "{\"Name\":\"" + arn + "\"}")
                .statusCode(200);
        refusedJson(send(user, "cloudtrail", "CloudTrail_20131101.GetTrail", "1.1",
                "{\"Name\":\"" + other + "\"}"), "cloudtrail:GetTrail");
        send(user, "cloudtrail", "CloudTrail_20131101.GetTrailStatus", "1.1", "{\"Name\":\"" + name + "\"}")
                .statusCode(200);
        send(user, "cloudtrail", "CloudTrail_20131101.GetTrailStatus", "1.1", "{\"Name\":\"" + arn + "\"}")
                .statusCode(200);
        refusedJson(send(user, "cloudtrail", "CloudTrail_20131101.GetTrailStatus", "1.1",
                "{\"Name\":\"" + other + "\"}"), "cloudtrail:GetTrailStatus");
        String tags = "\",\"TagsList\":[{\"Key\":\"a\",\"Value\":\"b\"}]}";
        send(user, "cloudtrail", "CloudTrail_20131101.AddTags", "1.1", "{\"ResourceId\":\"" + arn + tags)
                .statusCode(200);
        refusedJson(send(user, "cloudtrail", "CloudTrail_20131101.AddTags", "1.1",
                "{\"ResourceId\":\"" + arn + "-other" + tags), "cloudtrail:AddTags");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags CloudTrail holds on the trail a request names, as AddTags
     * leaves them, so an allow on one team's tag lets the caller read that team's trail status and not another's.
     */
    @Test
    void aCloudTrailResourceTagConditionReadsTheTagsOfTheTrail() {
        String web = "[{\"Key\":\"team\",\"Value\":\"web\"}]";
        String tagged = "res-trail-tagged-" + suffix();
        String other = "res-trail-untagged-" + suffix();
        String taggedArn = trail(tagged, web);
        trail(other, web);
        adminJson("cloudtrail", "CloudTrail_20131101.AddTags")
                .body("{\"ResourceId\":\"" + taggedArn + "\",\"TagsList\":[{\"Key\":\"team\",\"Value\":\"data\"}]}")
                .post("/").then().statusCode(200);

        User user = user("res-trail-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"cloudtrail:GetTrailStatus\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "cloudtrail", "CloudTrail_20131101.GetTrailStatus", "1.1", "{\"Name\":\"" + tagged + "\"}")
                .statusCode(200);
        refusedJson(send(user, "cloudtrail", "CloudTrail_20131101.GetTrailStatus", "1.1",
                "{\"Name\":\"" + other + "\"}"), "cloudtrail:GetTrailStatus");
    }

    /** The ARN of the trail {@code name} an administrator creates, with the {@code tags} list if any, deleted after. */
    private String trail(String name, String tags) {
        String logs = name + "-logs";
        EnforcementFixtures.createBucket(cleanup, baseUri.getPort(), auth(ADMIN, "s3"), logs);
        CloudTrailRequests.acceptLogFiles(admin("s3"), logs);
        adminJson("cloudtrail", "CloudTrail_20131101.CreateTrail")
                .body("{\"Name\":\"" + name + "\",\"S3BucketName\":\"" + logs + "\""
                        + (tags == null ? "" : ",\"TagsList\":" + tags) + "}")
                .post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("cloudtrail", "CloudTrail_20131101.DeleteTrail")
                .body("{\"Name\":\"" + name + "\"}").post("/"));
        return "arn:aws:cloudtrail:" + REGION + ":" + ACCOUNT + ":trail/" + name;
    }

    /** A CloudTrail dashboard is checked on the one its {@code DashboardId}, a name or an ARN, names. */
    @Test
    void aDashboardIsCheckedOnTheOneItsIdNames() {
        String dashboard = "arn:aws:cloudtrail:" + REGION + ":" + ACCOUNT + ":dashboard/res-denied";
        User user = user("res-dashboard");
        user.policy(allowOn("cloudtrail:GetDashboard", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"cloudtrail:GetDashboard\",\"Resource\":\"" + dashboard + "\"}");
        refusedJson(send(user, "cloudtrail", "CloudTrail_20131101.GetDashboard", "1.1",
                "{\"DashboardId\":\"res-denied\"}"), "cloudtrail:GetDashboard");
        refusedJson(send(user, "cloudtrail", "CloudTrail_20131101.GetDashboard", "1.1",
                "{\"DashboardId\":\"" + dashboard + "\"}"), "cloudtrail:GetDashboard");
        send(user, "cloudtrail", "CloudTrail_20131101.GetDashboard", "1.1", "{\"DashboardId\":\"res-other\"}")
                .body(not(containsString("not authorized")));
    }

    /**
     * A Global Accelerator accelerator is checked on its ARN, which carries no Region, and listing its custom routing
     * port mappings on it alone, not on the endpoint group whose ARN extends it.
     */
    @Test
    void anAcceleratorIsCheckedOnItsArnNotOnAnEndpointGroupOfIt() {
        String arn = accelerator(null);
        assertTrue(arn.startsWith("arn:aws:globalaccelerator::" + ACCOUNT + ":accelerator/"), arn);

        User user = user("res-accelerator");
        user.policy(allowOn("globalaccelerator:DescribeAccelerator", arn) + ","
                + allowOn("globalaccelerator:ListCustomRoutingPortMappings", arn));
        send(user, "globalaccelerator", "GlobalAccelerator_V20180706.DescribeAccelerator", "1.1",
                "{\"AcceleratorArn\":\"" + arn + "\"}").statusCode(200);
        refusedJson(send(user, "globalaccelerator", "GlobalAccelerator_V20180706.DescribeAccelerator", "1.1",
                "{\"AcceleratorArn\":\"" + arn + "-other\"}"), "globalaccelerator:DescribeAccelerator");
        send(user, "globalaccelerator", "GlobalAccelerator_V20180706.ListCustomRoutingPortMappings", "1.1",
                "{\"AcceleratorArn\":\"" + arn + "\",\"EndpointGroupArn\":\"" + arn
                        + "/listener/0123abcd/endpoint-group/0123456789ab\"}")
                .body(not(containsString("not authorized")));
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Global Accelerator holds on the accelerator a request names,
     * as TagResource leaves them, so an allow on one team's tag lets the caller describe that team's accelerator and
     * not another's.
     */
    @Test
    void aGlobalAcceleratorResourceTagConditionReadsTheTagsOfTheAccelerator() {
        String web = "[{\"Key\":\"team\",\"Value\":\"web\"}]";
        String tagged = accelerator(web);
        String other = accelerator(web);
        adminJson("globalaccelerator", "GlobalAccelerator_V20180706.TagResource")
                .body("{\"ResourceArn\":\"" + tagged + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}")
                .post("/").then().statusCode(200);

        User user = user("res-accelerator-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"globalaccelerator:DescribeAccelerator\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "globalaccelerator", "GlobalAccelerator_V20180706.DescribeAccelerator", "1.1",
                "{\"AcceleratorArn\":\"" + tagged + "\"}").statusCode(200);
        refusedJson(send(user, "globalaccelerator", "GlobalAccelerator_V20180706.DescribeAccelerator", "1.1",
                "{\"AcceleratorArn\":\"" + other + "\"}"), "globalaccelerator:DescribeAccelerator");
    }

    /**
     * The tag operations take a listener's ARN and an endpoint group's as well as an accelerator's, and are checked on
     * the one given: a deny on that ARN or on its tags holds beside an allow on every resource, and an allow on it
     * reaches no other.
     */
    @Test
    void globalAcceleratorTagsOfAListenerAndAnEndpointGroupAreCheckedOnTheirArns() {
        String accelerator = accelerator(null);
        String listener = globalAcceleratorChild("Listener", "\"AcceleratorArn\":\"" + accelerator
                + "\",\"Protocol\":\"TCP\",\"PortRanges\":[{\"FromPort\":80,\"ToPort\":80}]");
        String endpointGroup = globalAcceleratorChild("EndpointGroup", "\"ListenerArn\":\"" + listener
                + "\",\"EndpointGroupRegion\":\"us-east-1\"");
        String everyAction = allowOn("globalaccelerator:*", "*") + ",";
        User user = user("res-accelerator-children");

        for (String arn : List.of(listener, endpointGroup)) {
            user.policy(everyAction + denyOn("globalaccelerator:*", arn));
            refusedJson(tagCall(user, "TagResource", arn), "globalaccelerator:TagResource");
            refusedJson(tagCall(user, "UntagResource", arn), "globalaccelerator:UntagResource");
            refusedJson(tagCall(user, "ListTagsForResource", arn), "globalaccelerator:ListTagsForResource");
            tagCall(user, "TagResource", accelerator).statusCode(200);

            user.policy(allowOn("globalaccelerator:TagResource", arn));
            tagCall(user, "TagResource", arn).statusCode(200);
            refusedJson(tagCall(user, "TagResource", accelerator), "globalaccelerator:TagResource");

            user.policy(everyAction + "{\"Effect\":\"Deny\",\"Action\":\"globalaccelerator:UntagResource\","
                    + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
            refusedJson(tagCall(user, "UntagResource", arn), "globalaccelerator:UntagResource");
        }
        user.policy(allowOn("globalaccelerator:TagResource", listener));
        refusedJson(tagCall(user, "TagResource", endpointGroup), "globalaccelerator:TagResource");
    }

    /** A Global Accelerator tag operation on {@code arn}, one that takes a tag or a key with {@code team}. */
    private static ValidatableResponse tagCall(User user, String operation, String arn) {
        String members = switch (operation) {
            case "TagResource" -> ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]";
            case "UntagResource" -> ",\"TagKeys\":[\"team\"]";
            default -> "";
        };
        return send(user, "globalaccelerator", "GlobalAccelerator_V20180706." + operation, "1.1",
                "{\"ResourceArn\":\"" + arn + "\"" + members + "}");
    }

    /** The ARN of a listener or an endpoint group an administrator creates, deleted after. */
    private String globalAcceleratorChild(String type, String members) {
        String arn = adminJson("globalaccelerator", "GlobalAccelerator_V20180706.Create" + type)
                .body("{" + members + ",\"IdempotencyToken\":\"" + suffix() + "\"}")
                .post("/").then().statusCode(200).extract().path(type + "." + type + "Arn");
        cleanup.register(() -> adminJson("globalaccelerator", "GlobalAccelerator_V20180706.Delete" + type)
                .body("{\"" + type + "Arn\":\"" + arn + "\"}").post("/"));
        return arn;
    }

    /** The ARN of a disabled accelerator an administrator creates, with the {@code tags} list if any, deleted after. */
    private String accelerator(String tags) {
        String arn = adminJson("globalaccelerator", "GlobalAccelerator_V20180706.CreateAccelerator")
                .body("{\"Name\":\"res-accelerator\",\"IdempotencyToken\":\"" + suffix() + "\",\"Enabled\":false"
                        + (tags == null ? "" : ",\"Tags\":" + tags) + "}")
                .post("/").then().statusCode(200).extract().path("Accelerator.AcceleratorArn");
        cleanup.register(() -> adminJson("globalaccelerator", "GlobalAccelerator_V20180706.DeleteAccelerator")
                .body("{\"AcceleratorArn\":\"" + arn + "\"}").post("/"));
        return arn;
    }

    /** A Timestream for InfluxDB parameter group is checked on {@code db-parameter-group/<id>}, the id it was given. */
    @Test
    void aParameterGroupIsCheckedOnTheArnItsIdGives() {
        String id = influxParameterGroup(null);
        String arn = influxParameterGroupArn(id);

        User user = user("res-group");
        user.policy(allowOn("timestream-influxdb:GetDbParameterGroup", arn));
        send(user, "timestream-influxdb", "AmazonTimestreamInfluxDB.GetDbParameterGroup", "1.0",
                "{\"identifier\":\"" + id + "\"}").statusCode(200).body("arn", equalTo(arn));
        refusedJson(send(user, "timestream-influxdb", "AmazonTimestreamInfluxDB.GetDbParameterGroup", "1.0",
                "{\"identifier\":\"res" + suffix() + "\"}"), "timestream-influxdb:GetDbParameterGroup");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Timestream for InfluxDB holds on the resource a request
     * names, as TagResource leaves them, so an allow on one team's tag lets the caller read that team's parameter group
     * and not another's.
     */
    @Test
    void aTimestreamInfluxDbResourceTagConditionReadsTheTagsOfTheParameterGroup() {
        String tagged = influxParameterGroup("{\"team\":\"web\"}");
        String other = influxParameterGroup("{\"team\":\"web\"}");
        adminJson("timestream-influxdb", "AmazonTimestreamInfluxDB.TagResource", "1.0")
                .body("{\"resourceArn\":\"" + influxParameterGroupArn(tagged) + "\",\"tags\":{\"team\":\"data\"}}")
                .post("/").then().statusCode(200);

        User user = user("res-group-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"timestream-influxdb:GetDbParameterGroup\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "timestream-influxdb", "AmazonTimestreamInfluxDB.GetDbParameterGroup", "1.0",
                "{\"identifier\":\"" + tagged + "\"}").statusCode(200);
        refusedJson(send(user, "timestream-influxdb", "AmazonTimestreamInfluxDB.GetDbParameterGroup", "1.0",
                "{\"identifier\":\"" + other + "\"}"), "timestream-influxdb:GetDbParameterGroup");
    }

    /** The id of a parameter group an administrator creates, with the {@code tags} object if any. */
    private static String influxParameterGroup(String tags) {
        return adminJson("timestream-influxdb", "AmazonTimestreamInfluxDB.CreateDbParameterGroup", "1.0")
                .body("{\"name\":\"res-group-" + suffix() + "\"" + (tags == null ? "" : ",\"tags\":" + tags) + "}")
                .post("/").then().statusCode(200).extract().path("id");
    }

    private static String influxParameterGroupArn(String id) {
        return "arn:aws:timestream-influxdb:" + REGION + ":" + ACCOUNT + ":db-parameter-group/" + id;
    }

    /** A Timestream for InfluxDB cluster reboot is checked on each member instance its {@code instanceIds} names. */
    @Test
    void aClusterRebootIsCheckedOnTheInstancesItNames() {
        User user = user("res-reboot");
        user.policy(allowOn("timestream-influxdb:RebootDbCluster", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"timestream-influxdb:RebootDbCluster\",\"Resource\":\"arn:aws:timestream-influxdb:" + REGION + ":"
                + ACCOUNT + ":db-instance/resdenied\"}");
        refusedJson(send(user, "timestream-influxdb", "AmazonTimestreamInfluxDB.RebootDbCluster", "1.0",
                "{\"dbClusterId\":\"rescluster\",\"instanceIds\":[\"resallowed\",\"resdenied\"]}"),
                "timestream-influxdb:RebootDbCluster");
        send(user, "timestream-influxdb", "AmazonTimestreamInfluxDB.RebootDbCluster", "1.0",
                "{\"dbClusterId\":\"rescluster\",\"instanceIds\":[\"resallowed\"]}")
                .body(containsString("ResourceNotFoundException"));
    }

    /**
     * A budget is checked on {@code budget/<name>}, with no Region, the ARN Budgets tags it under, and an update on the
     * budget its {@code NewBudget} names, not on one its billing view ARN gives.
     */
    @Test
    void aBudgetIsCheckedOnTheArnItsNameGives() {
        String name = "res-budget-" + suffix();
        String other = name + "-other";
        String arn = createdBudget(name, null);
        createdBudget(other, null);
        adminJson("budgets", "AWSBudgetServiceGateway.TagResource").body("{\"ResourceARN\":\"" + arn
                + "\",\"ResourceTags\":[{\"Key\":\"a\",\"Value\":\"b\"}]}").post("/").then().statusCode(200);

        User user = user("res-budget");
        user.policy(allowOn("budgets:ViewBudget", arn) + "," + allowOn("budgets:ModifyBudget", arn));
        budgets(user, "DescribeBudget", "{\"AccountId\":\"" + ACCOUNT + "\",\"BudgetName\":\"" + name + "\"}")
                .statusCode(200);
        refusedJson(budgets(user, "DescribeBudget", "{\"AccountId\":\"" + ACCOUNT + "\",\"BudgetName\":\"" + other
                + "\"}"), "budgets:ViewBudget");
        refusedJson(budgets(user, "UpdateBudget", "{\"AccountId\":\"" + ACCOUNT + "\",\"NewBudget\":"
                + budget(other, arn) + "}"), "budgets:ModifyBudget");
        budgets(user, "UpdateBudget", "{\"AccountId\":\"" + ACCOUNT + "\",\"NewBudget\":" + budget(name, null) + "}")
                .statusCode(200);
    }

    /** A list of the account's webhooks is checked on every webhook of the Region, {@code webhook:*}. */
    @Test
    void aListOfWebhooksIsCheckedOnEveryWebhook() {
        String every = "arn:aws:codepipeline:" + REGION + ":" + ACCOUNT + ":webhook:*";
        String action = "codepipeline:ListWebhooks";
        User user = user("res-webhooks");

        user.policy(allowOn(action, every));
        send(user, "codepipeline", "CodePipeline_20150709.ListWebhooks", "1.1", "{}").statusCode(200);
        user.policy(allowOn(action, every.replace("*", "source")));
        refusedJson(send(user, "codepipeline", "CodePipeline_20150709.ListWebhooks", "1.1", "{}"),
                action + " on resource: " + every);
        user.policy(allowOn("codepipeline:*", "*") + "," + denyOn(action, every));
        refusedJson(send(user, "codepipeline", "CodePipeline_20150709.ListWebhooks", "1.1", "{}"),
                action + " on resource: " + every);
    }

    /**
     * A list of the account's budgets, of their notifications or of what a principal spent in each is checked on every
     * budget, {@code budget/*}.
     */
    @Test
    void aListOfBudgetsIsCheckedOnEveryBudget() {
        String arn = createdBudget("res-budget-listed-" + suffix(), null);
        String every = "arn:aws:budgets::" + ACCOUNT + ":budget/*";
        String account = "{\"AccountId\":\"" + ACCOUNT + "\"}";
        String spend = "{\"AccountId\":\"" + ACCOUNT + "\",\"Principal\":{\"Type\":\"IAM_PRINCIPAL\","
                + "\"Id\":\"arn:aws:iam::" + ACCOUNT + ":role/builder\"}}";
        User user = user("res-budget-list");

        for (String operation : List.of("DescribeBudgets", "DescribeBudgetNotificationsForAccount",
                "DescribeBudgetSpendForPrincipal")) {
            String request = operation.endsWith("ForPrincipal") ? spend : account;
            user.policy(allowOn("budgets:ViewBudget", every));
            budgets(user, operation, request).statusCode(200);
            user.policy(allowOn("budgets:ViewBudget", "*"));
            budgets(user, operation, request).statusCode(200);
            user.policy(allowOn("budgets:ViewBudget", arn));
            refusedJson(budgets(user, operation, request), "budgets:ViewBudget on resource: " + every);
            user.policy(allowOn("budgets:ViewBudget", "*") + "," + denyOn("budgets:ViewBudget", every));
            refusedJson(budgets(user, operation, request), "budgets:ViewBudget on resource: " + every);
        }
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Budgets holds on the budget a request names, as TagResource
     * leaves them, so an allow on one team's tag lets the caller read that team's budget and not another's.
     */
    @Test
    void aBudgetsResourceTagConditionReadsTheTagsOfTheBudget() {
        String web = "[{\"Key\":\"team\",\"Value\":\"web\"}]";
        String tagged = "res-budget-tagged-" + suffix();
        String other = "res-budget-untagged-" + suffix();
        String taggedArn = createdBudget(tagged, web);
        createdBudget(other, web);
        adminJson("budgets", "AWSBudgetServiceGateway.TagResource").body("{\"ResourceARN\":\"" + taggedArn
                + "\",\"ResourceTags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}").post("/").then().statusCode(200);

        User user = user("res-budget-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"budgets:ViewBudget\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        budgets(user, "DescribeBudget", "{\"AccountId\":\"" + ACCOUNT + "\",\"BudgetName\":\"" + tagged + "\"}")
                .statusCode(200);
        refusedJson(budgets(user, "DescribeBudget", "{\"AccountId\":\"" + ACCOUNT + "\",\"BudgetName\":\"" + other
                + "\"}"), "budgets:ViewBudget");
    }

    /** The ARN of the budget {@code name} an administrator creates, with the {@code tags} list if any. */
    private String createdBudget(String name, String tags) {
        adminJson("budgets", "AWSBudgetServiceGateway.CreateBudget")
                .body("{\"AccountId\":\"" + ACCOUNT + "\",\"Budget\":" + budget(name, null)
                        + (tags == null ? "" : ",\"ResourceTags\":" + tags) + "}")
                .post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("budgets", "AWSBudgetServiceGateway.DeleteBudget")
                .body("{\"AccountId\":\"" + ACCOUNT + "\",\"BudgetName\":\"" + name + "\"}").post("/"));
        return "arn:aws:budgets::" + ACCOUNT + ":budget/" + name;
    }

    /**
     * A Cost and Usage Report definition is checked on {@code definition/<name>}, a put on the one its
     * {@code ReportDefinition.ReportName} names and a modify on the one its {@code ReportName} names, neither on one
     * its billing view ARN gives.
     */
    @Test
    void aReportDefinitionIsCheckedOnTheArnItsNameGives() {
        String name = "res-report-" + suffix();
        String arn = "arn:aws:cur:" + REGION + ":" + ACCOUNT + ":definition/" + name;
        createBucketWithPolicy(CostAndUsageReportFixtures.bucketPolicy(REPORT_BUCKET, ACCOUNT));
        User user = user("res-report");
        user.policy(allowOn("cur:PutReportDefinition", arn) + "," + allowOn("cur:ModifyReportDefinition", arn) + ","
                + allowOn("cur:DeleteReportDefinition", arn));
        refusedJson(cur(user, "PutReportDefinition", "{\"ReportDefinition\":" + reportDefinition(name + "-other", arn)
                + "}"), "cur:PutReportDefinition");
        cur(user, "PutReportDefinition", "{\"ReportDefinition\":" + reportDefinition(name, null) + "}").statusCode(200);
        cur(user, "ModifyReportDefinition", "{\"ReportName\":\"" + name + "\",\"ReportDefinition\":"
                + reportDefinition(name, "arn:aws:billing::" + ACCOUNT + ":billingview/primary") + "}").statusCode(200);
        refusedJson(cur(user, "ModifyReportDefinition", "{\"ReportName\":\"" + name + "-other\",\"ReportDefinition\":"
                + reportDefinition(name + "-other", arn) + "}"), "cur:ModifyReportDefinition");
        cur(user, "DeleteReportDefinition", "{\"ReportName\":\"" + name + "\"}").statusCode(200);
    }

    /** A service quota is checked on {@code <service code>/<quota code>}, the ARN Service Quotas gives it. */
    @Test
    void aServiceQuotaIsCheckedOnItsArn() {
        String arn = adminJson("servicequotas", "ServiceQuotasV20190624.GetServiceQuota")
                .body("{\"ServiceCode\":\"codebuild\",\"QuotaCode\":\"L-2DC20C30\"}").post("/").then().statusCode(200)
                .extract().path("Quota.QuotaArn");
        assertEquals("arn:aws:servicequotas:" + REGION + ":" + ACCOUNT + ":codebuild/L-2DC20C30", arn);

        User user = user("res-quota");
        user.policy(allowOn("servicequotas:GetServiceQuota", arn));
        serviceQuota(user, "L-2DC20C30").statusCode(200);
        refusedJson(serviceQuota(user, "L-00000000"), "servicequotas:GetServiceQuota");
    }

    /**
     * A translation is checked on the terminology its {@code TerminologyNames} give, by the ARN Translate stores it
     * under, {@code terminology/<name>/LATEST}.
     */
    @Test
    void aTranslationIsCheckedOnTheTerminologyItNames() {
        String name = "res-terminology-" + suffix();
        String arn = "arn:aws:translate:" + REGION + ":" + ACCOUNT + ":terminology/" + name + "/LATEST";
        adminJson("translate", "AWSShineFrontendService_20170701.ImportTerminology")
                .body("{\"Name\":\"" + name + "\",\"MergeStrategy\":\"OVERWRITE\",\"TerminologyData\":{"
                        + "\"Format\":\"CSV\",\"File\":\"" + Base64.getEncoder()
                        .encodeToString("en,fr\nhello,bonjour\n".getBytes(StandardCharsets.UTF_8)) + "\"}}")
                .post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("translate", "AWSShineFrontendService_20170701.DeleteTerminology")
                .body("{\"Name\":\"" + name + "\"}").post("/").then().statusCode(200));
        String text = "\"Text\":\"hello\",\"SourceLanguageCode\":\"en\",\"TargetLanguageCode\":\"fr\"";
        String document = "\"Document\":{\"Content\":\""
                + Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8))
                + "\",\"ContentType\":\"text/plain\"},\"SourceLanguageCode\":\"en\",\"TargetLanguageCode\":\"fr\"";
        User user = user("res-terminology");
        user.policy(allowOn("translate:TranslateText", arn) + "," + allowOn("translate:TranslateDocument", arn));
        translate(user, "TranslateText", "{" + text + ",\"TerminologyNames\":[\"" + name + "\"]}").statusCode(200);
        refusedJson(translate(user, "TranslateText", "{" + text + ",\"TerminologyNames\":[\"" + name + "-other\"]}"),
                "translate:TranslateText");
        translate(user, "TranslateDocument", "{" + document + ",\"TerminologyNames\":[\"" + name + "\"]}")
                .statusCode(200);
        refusedJson(translate(user, "TranslateDocument", "{" + document + ",\"TerminologyNames\":[\"" + name
                + "-other\"]}"), "translate:TranslateDocument");
    }

    /**
     * A scalable target, named by its service namespace, resource id and scalable dimension, is checked on the ARN
     * Application Auto Scaling registered it under, which ends in the id it assigned, so a grant on that ARN allows
     * it, one on another target's does not, and a deny on it holds; registering a new one is checked with its id
     * open, and its tags by its ARN. Before, these were checked on {@code *}.
     */
    @Test
    void aScalableTargetIsCheckedOnTheArnItWasRegisteredUnder() {
        String target = scalableTarget("service/res-" + suffix() + "/web");
        String arn = registerScalableTarget(target);
        assertTrue(arn.startsWith(TARGETS), arn);

        User user = user("res-target");
        user.policy(allowOn("application-autoscaling:RegisterScalableTarget", arn));
        scaling(user, "RegisterScalableTarget", target + ",\"MaxCapacity\":3}").statusCode(200);
        user.policy(allowOn("application-autoscaling:RegisterScalableTarget", TARGETS + "other"));
        refusedJson(scaling(user, "RegisterScalableTarget", target + ",\"MaxCapacity\":3}"),
                "application-autoscaling:RegisterScalableTarget");
        // Its tags on an update are checked on the target too.
        user.policy(allowOn("application-autoscaling:RegisterScalableTarget", arn) + ","
                + allowOn("application-autoscaling:TagResource", TARGETS + "other"));
        refusedJson(scaling(user, "RegisterScalableTarget", target + ",\"Tags\":{\"team\":\"a\"}}"),
                "application-autoscaling:TagResource");
        user.policy(allowOn("application-autoscaling:RegisterScalableTarget", arn) + ","
                + allowOn("application-autoscaling:TagResource", arn));
        scaling(user, "RegisterScalableTarget", target + ",\"Tags\":{\"team\":\"a\"}}").statusCode(200);
        // A new target has no id yet, so it is checked on scalable-target/*, which a grant on another does not cover.
        String other = scalableTarget("service/res-" + suffix() + "/api");
        refusedJson(scaling(user, "RegisterScalableTarget", other + ",\"MinCapacity\":1,\"MaxCapacity\":2}"),
                "application-autoscaling:RegisterScalableTarget");
        user.policy(allowOn("application-autoscaling:RegisterScalableTarget", TARGETS + "*"));
        cleanup.register(() -> adminJson("application-autoscaling", "AnyScaleFrontendService.DeregisterScalableTarget")
                .body(other + "}").post("/"));
        scaling(user, "RegisterScalableTarget", other + ",\"MinCapacity\":1,\"MaxCapacity\":2}").statusCode(200);
        // A deny on the target holds, on a policy put on it and on its tags read by its ARN, and on no other target.
        user.policy(allowOn("application-autoscaling:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":["
                + "\"application-autoscaling:PutScalingPolicy\",\"application-autoscaling:ListTagsForResource\"],"
                + "\"Resource\":\"" + arn + "\"}");
        refusedJson(scaling(user, "PutScalingPolicy", target.replace("{", "{\"PolicyName\":\"p\","
                + "\"PolicyType\":\"StepScaling\",") + "}"), "application-autoscaling:PutScalingPolicy");
        refusedJson(scaling(user, "ListTagsForResource", "{\"ResourceARN\":\"" + arn + "\"}"),
                "application-autoscaling:ListTagsForResource");
        scaling(user, "DeregisterScalableTarget", other + "}").statusCode(200);
    }

    /**
     * The service namespace and the scalable dimension a request passes are condition keys, so an allow of one
     * service's targets, as AmazonDynamoDBFullAccess_v2 gives it, allows no other's, and a deny of a dimension holds.
     */
    @Test
    void aScalableTargetIsCheckedWithItsServiceAndDimensionAsConditionKeys() {
        String target = scalableTarget("service/res-" + suffix() + "/web");
        User user = user("res-target-keys");
        String allow = "{\"Effect\":\"Allow\",\"Action\":\"application-autoscaling:*\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"application-autoscaling:service-namespace\":\"%s\"}}}";
        user.policy(allow.formatted("dynamodb"));
        refusedJson(scaling(user, "RegisterScalableTarget", target + ",\"MinCapacity\":1,\"MaxCapacity\":2}"),
                "application-autoscaling:RegisterScalableTarget");
        user.policy(allow.formatted("ecs"));
        cleanup.register(() -> adminJson("application-autoscaling", "AnyScaleFrontendService.DeregisterScalableTarget")
                .body(target + "}").post("/"));
        scaling(user, "RegisterScalableTarget", target + ",\"MinCapacity\":1,\"MaxCapacity\":2}").statusCode(200);
        user.policy(allow.formatted("ecs") + ",{\"Effect\":\"Deny\",\"Action\":\"application-autoscaling:*\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{"
                + "\"application-autoscaling:scalable-dimension\":\"ecs:service:DesiredCount\"}}}");
        refusedJson(scaling(user, "DeregisterScalableTarget", target + "}"),
                "application-autoscaling:DeregisterScalableTarget");
        user.policy(allow.formatted("ecs"));
        scaling(user, "DeregisterScalableTarget", target + "}").statusCode(200);
    }

    @Test
    void scheduledActionWritesUseTargetArnAndDescribeRequiresWildcard() {
        User user = user("res-scheduled-actions");
        String resource = "service/res-" + suffix() + "/scheduled";
        try (ApplicationAutoScalingClient adminClient = AwsTestClients.create(ApplicationAutoScalingClient.builder(), ADMIN, Region.US_EAST_1);
                ApplicationAutoScalingClient client = AwsTestClients.create(ApplicationAutoScalingClient.builder(), user.accessKeyId(), Region.US_EAST_1)) {
            String arn = adminClient.registerScalableTarget(b -> b.serviceNamespace("ecs").resourceId(resource)
                    .scalableDimension("ecs:service:DesiredCount").minCapacity(0).maxCapacity(2)).scalableTargetARN();
            try {
                PutScheduledActionRequest put = PutScheduledActionRequest.builder().serviceNamespace("ecs").resourceId(resource)
                        .scalableDimension("ecs:service:DesiredCount").scheduledActionName("scheduled")
                        .schedule("at(2099-01-01T00:00:00)")
                        .scalableTargetAction(ScalableTargetAction.builder().minCapacity(0).build()).build();
                user.policy(allowOn("application-autoscaling:PutScheduledAction", TARGETS + "other"));
                assertEquals("AccessDeniedException", assertThrows(ApplicationAutoScalingException.class,
                        () -> client.putScheduledAction(put)).awsErrorDetails().errorCode());
                user.policy(allowOn("application-autoscaling:PutScheduledAction", arn));
                client.putScheduledAction(put);
                user.policy(allowOn("application-autoscaling:DescribeScheduledActions", arn));
                assertThrows(ApplicationAutoScalingException.class, () -> client.describeScheduledActions(b -> b.serviceNamespace("ecs").resourceId(resource)));
                user.policy(allowOn("application-autoscaling:DescribeScheduledActions", "*"));
                assertEquals(1, client.describeScheduledActions(b -> b.serviceNamespace("ecs").resourceId(resource)).scheduledActions().size());
                user.policy(allowOn("application-autoscaling:DeleteScheduledAction", TARGETS + "other"));
                assertThrows(ApplicationAutoScalingException.class, () -> client.deleteScheduledAction(b -> b.serviceNamespace("ecs")
                        .resourceId(resource).scalableDimension("ecs:service:DesiredCount").scheduledActionName("scheduled")));
                user.policy(allowOn("application-autoscaling:DeleteScheduledAction", arn));
                client.deleteScheduledAction(b -> b.serviceNamespace("ecs").resourceId(resource)
                        .scalableDimension("ecs:service:DesiredCount").scheduledActionName("scheduled"));
            } finally {
                adminClient.deregisterScalableTarget(b -> b.serviceNamespace("ecs").resourceId(resource).scalableDimension("ecs:service:DesiredCount"));
            }
        }
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Application Auto Scaling holds on the scalable target a
     * request names, so an allow on one team's tag lets the caller list that team's target's tags and not another's.
     */
    @Test
    void anApplicationAutoScalingResourceTagConditionReadsTheTagsOfTheScalableTarget() {
        String tagged = taggedScalableTarget("data");
        String other = taggedScalableTarget("web");

        User user = user("res-target-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"application-autoscaling:ListTagsForResource\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        scaling(user, "ListTagsForResource", "{\"ResourceARN\":\"" + tagged + "\"}").statusCode(200);
        refusedJson(scaling(user, "ListTagsForResource", "{\"ResourceARN\":\"" + other + "\"}"),
                "application-autoscaling:ListTagsForResource");
    }

    /** A scalable target the admin registers and tags with the team; its ARN. */
    private String taggedScalableTarget(String team) {
        String arn = registerScalableTarget(scalableTarget("service/res-" + suffix() + "/web"));
        adminJson("application-autoscaling", "AnyScaleFrontendService.TagResource").body("{\"ResourceARN\":\"" + arn
                + "\",\"Tags\":{\"team\":\"" + team + "\"}}").post("/").then().statusCode(200);
        return arn;
    }

    /** The members naming an ECS service's desired count as a scalable target, an open JSON object. */
    private static String scalableTarget(String resourceId) {
        return "{\"ServiceNamespace\":\"ecs\",\"ResourceId\":\"" + resourceId + "\","
                + "\"ScalableDimension\":\"ecs:service:DesiredCount\"";
    }

    /** Registers the scalable target as the admin and gives its ARN. */
    private String registerScalableTarget(String target) {
        String arn = adminJson("application-autoscaling", "AnyScaleFrontendService.RegisterScalableTarget")
                .body(target + ",\"MinCapacity\":1,\"MaxCapacity\":2}").post("/").then().statusCode(200)
                .extract().path("ScalableTargetARN");
        cleanup.register(() -> adminJson("application-autoscaling", "AnyScaleFrontendService.DeregisterScalableTarget")
                .body(target + "}").post("/"));
        return arn;
    }

    private static ValidatableResponse scaling(User user, String operation, String body) {
        return user.json("application-autoscaling", "AnyScaleFrontendService." + operation, "1.1").body(body).post("/")
                .then();
    }

    /**
     * A Data API request is checked on the cluster it names, or on the serverless workgroup its name or ARN finds,
     * whose ARN ends in the id Redshift Serverless gave it; one naming a workgroup there is none of is checked with
     * that id open. Before, these were checked on {@code *}.
     */
    @Test
    void aDataApiRequestIsCheckedOnTheClusterOrWorkgroupItNames() {
        runtime = StubbedMocks.install(RedshiftServerlessRuntime.class,
                RedshiftServerlessRuntimeMocks::startWithoutDocker);
        String name = "res-wg-" + suffix();
        String arn = createWorkgroup(name);
        assertTrue(arn.startsWith(WORKGROUPS), arn);

        User user = user("res-data");
        user.policy(allowOn("redshift-data:ListDatabases", arn) + ","
                + allowOn("redshift-data:ListDatabases", REDSHIFT + "cluster:res-cluster") + ","
                + allowOn("redshift:GetClusterCredentials", REDSHIFT + "db*:res-cluster/*"));
        // Authorized, an overlong database name is rejected by the Data API before connecting to the
        // mocked workgroup runtime. A missing cluster is likewise rejected by the Data API, not by IAM.
        String overlongDatabase = "a".repeat(64);
        for (String named : List.of(name, arn)) {
            listDatabases(user, "\"WorkgroupName\":\"" + named + "\"", overlongDatabase).statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("Message", equalTo("Database cannot exceed 63 UTF-8 bytes."));
        }
        listDatabases(user, "\"ClusterIdentifier\":\"res-cluster\",\"DbUser\":\"admin\"").statusCode(400)
                .body(containsString("was not found"));
        refusedJson(listDatabases(user, "\"ClusterIdentifier\":\"res-other\",\"DbUser\":\"admin\""),
                "redshift-data:ListDatabases");
        refusedJson(listDatabases(user, "\"WorkgroupName\":\"res-wg-missing\""), "redshift-data:ListDatabases");
        // A deny on the workgroup holds, whether a request names it by its name or by its ARN.
        user.policy(allowOn("redshift-data:*", "*") + ",{\"Effect\":\"Deny\","
                + "\"Action\":\"redshift-data:ListDatabases\",\"Resource\":\"" + arn + "\"}");
        for (String named : List.of(name, arn)) {
            refusedJson(listDatabases(user, "\"WorkgroupName\":\"" + named + "\""), "redshift-data:ListDatabases");
            refusedJson(listDatabases(user, "\"WorkgroupName\":\"" + named + "\"", overlongDatabase),
                    "redshift-data:ListDatabases");
        }
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Redshift Serverless holds on a namespace and a workgroup, so
     * an allow on one team's tag lets the caller read that team's and not another's.
     */
    @Test
    void aRedshiftServerlessResourceTagConditionReadsTheTagsOfTheNamespaceAndTheWorkgroup() {
        runtime = StubbedMocks.install(RedshiftServerlessRuntime.class,
                RedshiftServerlessRuntimeMocks::startWithoutDocker);
        String tagged = "res-tag-rss-" + suffix();
        String other = "res-tag-rss-" + suffix();
        taggedWorkgroup(tagged, "data");
        taggedWorkgroup(other, "web");

        User user = user("res-rss-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":[\"redshift-serverless:GetNamespace\","
                + "\"redshift-serverless:GetWorkgroup\"],\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        redshiftServerless(user, "GetNamespace", "{\"namespaceName\":\"" + tagged + "-ns\"}").statusCode(200);
        refusedJson(redshiftServerless(user, "GetNamespace", "{\"namespaceName\":\"" + other + "-ns\"}"),
                "redshift-serverless:GetNamespace");
        redshiftServerless(user, "GetWorkgroup", "{\"workgroupName\":\"" + tagged + "\"}").statusCode(200);
        refusedJson(redshiftServerless(user, "GetWorkgroup", "{\"workgroupName\":\"" + other + "\"}"),
                "redshift-serverless:GetWorkgroup");
    }

    /**
     * {@code GetCredentials} is checked on the workgroup its {@code workgroupName} names, and not also on the Express
     * workgroup, {@code workgroup/express/express-default}, the other resource type AWS lists for it, which the request
     * does not name: a caller allowed it on one workgroup alone gets that workgroup's credentials, and is refused
     * another's.
     */
    @Test
    void redshiftServerlessCredentialsAreCheckedOnTheWorkgroupTheRequestNamesAlone() {
        runtime = StubbedMocks.install(RedshiftServerlessRuntime.class, mock -> {
            RedshiftServerlessRuntimeMocks.startWithoutDocker(mock);
            when(mock.issueCredential(any(), any(), any(), any(), anyInt()))
                    .thenAnswer(invocation -> new TempCredential("admin", "temporary-password",
                            Instant.now().plusSeconds(900), List.of()));
        });
        String mine = "res-cred-rss-" + suffix();
        String other = "res-cred-rss-" + suffix();
        String arn = createWorkgroup(mine);
        createWorkgroup(other);

        User user = user("res-rss-creds");
        user.policy(allowOn("redshift-serverless:GetCredentials", arn));
        redshiftServerless(user, "GetCredentials", "{\"workgroupName\":\"" + mine + "\"}").statusCode(200);
        refusedJson(redshiftServerless(user, "GetCredentials", "{\"workgroupName\":\"" + other + "\"}"),
                "redshift-serverless:GetCredentials");
    }

    /** Creates a serverless workgroup and its namespace as the admin, both tagged with the team. */
    private void taggedWorkgroup(String name, String team) {
        String tags = ",\"tags\":[{\"key\":\"team\",\"value\":\"" + team + "\"}]";
        adminJson("redshift-serverless", "RedshiftServerless.CreateNamespace")
                .body("{\"namespaceName\":\"" + name + "-ns\",\"adminUsername\":\"admin\","
                        + "\"adminUserPassword\":\"Secret123!\"" + tags + "}").post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("redshift-serverless", "RedshiftServerless.DeleteNamespace")
                .body("{\"namespaceName\":\"" + name + "-ns\"}").post("/"));
        adminJson("redshift-serverless", "RedshiftServerless.CreateWorkgroup")
                .body("{\"workgroupName\":\"" + name + "\",\"namespaceName\":\"" + name + "-ns\"" + tags + "}")
                .post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("redshift-serverless", "RedshiftServerless.DeleteWorkgroup")
                .body("{\"workgroupName\":\"" + name + "\"}").post("/"));
    }

    private static ValidatableResponse redshiftServerless(User user, String operation, String body) {
        return user.json("redshift-serverless", "RedshiftServerless." + operation, "1.1").body(body).post("/").then();
    }

    /** Creates a serverless workgroup and its namespace as the admin and gives the workgroup's ARN. */
    private String createWorkgroup(String name) {
        adminJson("redshift-serverless", "RedshiftServerless.CreateNamespace")
                .body("{\"namespaceName\":\"" + name + "-ns\",\"adminUsername\":\"admin\","
                        + "\"adminUserPassword\":\"Secret123!\"}").post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("redshift-serverless", "RedshiftServerless.DeleteNamespace")
                .body("{\"namespaceName\":\"" + name + "-ns\"}").post("/"));
        String arn = adminJson("redshift-serverless", "RedshiftServerless.CreateWorkgroup")
                .body("{\"workgroupName\":\"" + name + "\",\"namespaceName\":\"" + name + "-ns\"}").post("/").then()
                .statusCode(200).extract().path("workgroup.workgroupArn");
        cleanup.register(() -> adminJson("redshift-serverless", "RedshiftServerless.DeleteWorkgroup")
                .body("{\"workgroupName\":\"" + name + "\"}").post("/"));
        return arn;
    }

    /** A ListDatabases of a database no workgroup or cluster has, on the target the members name. */
    private static ValidatableResponse listDatabases(User user, String members) {
        return listDatabases(user, members, "res-none");
    }

    private static ValidatableResponse listDatabases(User user, String members, String database) {
        return user.json("redshift-data", "RedshiftData.ListDatabases", "1.1")
                .body("{\"Database\":\"" + database + "\"," + members + "}").post("/").then();
    }

    /** A DataSync agent is checked on its ARN, which ends in the id DataSync gave it, to describe it or to tag it. */
    @Test
    void aDataSyncAgentIsCheckedOnItsArn() {
        String arn = dataSyncAgent(null);
        String agents = "arn:aws:datasync:" + REGION + ":" + ACCOUNT + ":agent/";
        assertTrue(arn.startsWith(agents + "agent-"), arn);
        String other = agents + "agent-0123456789abcdef0";

        User user = user("res-agent");
        user.policy(allowOn("datasync:DescribeAgent", arn) + "," + allowOn("datasync:TagResource", arn));
        dataSync(user, "DescribeAgent", "{\"AgentArn\":\"" + arn + "\"}").statusCode(200);
        refusedJson(dataSync(user, "DescribeAgent", "{\"AgentArn\":\"" + other + "\"}"), "datasync:DescribeAgent");
        String tags = "\",\"Tags\":[{\"Key\":\"a\",\"Value\":\"b\"}]}";
        dataSync(user, "TagResource", "{\"ResourceArn\":\"" + arn + tags).statusCode(200);
        refusedJson(dataSync(user, "TagResource", "{\"ResourceArn\":\"" + other + tags), "datasync:TagResource");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags DataSync holds on the agent a request names, as TagResource
     * leaves them, so an allow on one team's tag lets the caller describe that team's agent and not another's.
     */
    @Test
    void aDataSyncResourceTagConditionReadsTheTagsOfTheAgent() {
        String web = "[{\"Key\":\"team\",\"Value\":\"web\"}]";
        String tagged = dataSyncAgent(web);
        String other = dataSyncAgent(web);
        adminJson("datasync", "FmrsService.TagResource")
                .body("{\"ResourceArn\":\"" + tagged + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}")
                .post("/").then().statusCode(200);

        User user = user("res-agent-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"datasync:DescribeAgent\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        dataSync(user, "DescribeAgent", "{\"AgentArn\":\"" + tagged + "\"}").statusCode(200);
        refusedJson(dataSync(user, "DescribeAgent", "{\"AgentArn\":\"" + other + "\"}"), "datasync:DescribeAgent");
    }

    /** The ARN of an agent an administrator creates, with the {@code tags} list if any, deleted afterwards. */
    private String dataSyncAgent(String tags) {
        String arn = adminJson("datasync", "FmrsService.CreateAgent")
                .body("{\"ActivationKey\":\"RES-ACTIVATION\"" + (tags == null ? "" : ",\"Tags\":" + tags) + "}")
                .post("/").then().statusCode(200).extract().path("AgentArn");
        cleanup.register(() -> adminJson("datasync", "FmrsService.DeleteAgent")
                .body("{\"AgentArn\":\"" + arn + "\"}").post("/"));
        return arn;
    }

    /**
     * An EMR cluster is checked on {@code cluster/<id>}, the ARN EMR gives it, whether a request names it by its
     * {@code ClusterId} or among its {@code JobFlowIds}, and a tag request on the cluster its {@code ResourceId}
     * names, the one Floci tags, not on the one its {@code ClusterId} gives.
     */
    @Test
    void anEmrClusterIsCheckedOnTheArnItsIdGives() {
        String arn = emrCluster("res-emr");
        String id = arn.substring(arn.lastIndexOf('/') + 1);

        User user = user("res-emr");
        user.policy(allowOn("elasticmapreduce:DescribeCluster", arn) + ","
                + allowOn("elasticmapreduce:SetTerminationProtection", arn) + ","
                + allowOn("elasticmapreduce:AddTags", arn));
        emr(user, "DescribeCluster", "{\"ClusterId\":\"" + id + "\"}").statusCode(200);
        refusedJson(emr(user, "DescribeCluster", "{\"ClusterId\":\"j-RESOTHER\"}"), "elasticmapreduce:DescribeCluster");
        String unprotected = "],\"TerminationProtected\":false}";
        emr(user, "SetTerminationProtection", "{\"JobFlowIds\":[\"" + id + "\"" + unprotected).statusCode(200);
        refusedJson(emr(user, "SetTerminationProtection", "{\"JobFlowIds\":[\"" + id + "\",\"j-RESOTHER\""
                + unprotected), "elasticmapreduce:SetTerminationProtection");
        String tags = "\",\"Tags\":[{\"Key\":\"a\",\"Value\":\"b\"}]}";
        emr(user, "AddTags", "{\"ResourceId\":\"" + id + tags).statusCode(200);
        refusedJson(emr(user, "AddTags", "{\"ClusterId\":\"" + id + "\",\"ResourceId\":\"j-RESOTHER" + tags),
                "elasticmapreduce:AddTags");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags EMR holds on the cluster a request names, so an allow on one
     * team's tag lets the caller describe that team's cluster and not another's.
     */
    @Test
    void anEmrResourceTagConditionReadsTheTagsOfTheCluster() {
        String tagged = emrClusterId(emrCluster("res-emr-tag"), "data");
        String other = emrClusterId(emrCluster("res-emr-tag"), "web");

        User user = user("res-emr-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticmapreduce:DescribeCluster\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        emr(user, "DescribeCluster", "{\"ClusterId\":\"" + tagged + "\"}").statusCode(200);
        refusedJson(emr(user, "DescribeCluster", "{\"ClusterId\":\"" + other + "\"}"),
                "elasticmapreduce:DescribeCluster");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags EMR holds on the session a request names, those it started
     * with, so an allow on one team's tag lets the caller read that team's session and not another's.
     */
    @Test
    void anEmrResourceTagConditionReadsTheTagsOfTheSession() {
        String clusterId = adminJson("elasticmapreduce", "ElasticMapReduce.RunJobFlow")
                .body("{\"Name\":\"res-emr-sessions\",\"ReleaseLabel\":\"emr-spark-8.0.0\",\"Applications\":[{\"Name\":"
                        + "\"Spark\"}],\"SessionEnabled\":true,\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,"
                        + "\"InstanceGroups\":[{\"Name\":\"primary\",\"InstanceRole\":\"MASTER\",\"InstanceType\":"
                        + "\"m5.xlarge\",\"InstanceCount\":1}]}}")
                .post("/").then().statusCode(200).extract().path("JobFlowId");
        cleanup.register(() -> adminJson("elasticmapreduce", "ElasticMapReduce.TerminateJobFlows")
                .body("{\"JobFlowIds\":[\"" + clusterId + "\"]}").post("/"));
        String tagged = emrSession(clusterId, "data");
        String other = emrSession(clusterId, "web");

        User user = user("res-emr-session-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticmapreduce:GetSession\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        emr(user, "GetSession", "{\"ClusterId\":\"" + clusterId + "\",\"SessionId\":\"" + tagged + "\"}")
                .statusCode(200);
        refusedJson(emr(user, "GetSession", "{\"ClusterId\":\"" + clusterId + "\",\"SessionId\":\"" + other + "\"}"),
                "elasticmapreduce:GetSession");
    }

    /** The id of a session an administrator starts on the cluster, tagged with the team. */
    private static String emrSession(String clusterId, String team) {
        return adminJson("elasticmapreduce", "ElasticMapReduce.StartSession")
                .body("{\"ClusterId\":\"" + clusterId + "\",\"Name\":\"res-" + team + "\",\"Tags\":[{\"Key\":\"team\","
                        + "\"Value\":\"" + team + "\"}]}")
                .post("/").then().statusCode(200).extract().path("Id");
    }

    /** The id of the cluster {@code arn} names, tagged with the team by an administrator. */
    private static String emrClusterId(String arn, String team) {
        String id = arn.substring(arn.lastIndexOf('/') + 1);
        adminJson("elasticmapreduce", "ElasticMapReduce.AddTags").body("{\"ResourceId\":\"" + id
                + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"" + team + "\"}]}").post("/").then().statusCode(200);
        return id;
    }

    /**
     * A Rekognition stream processor is checked on the ARN its {@code Name} gives, and a moderation analysis on the
     * custom model whose ARN its {@code ProjectVersion} gives. Floci serves no stream processor and no custom model,
     * so an allowed request is answered by the handler, never by IAM.
     */
    @Test
    void aStreamProcessorIsCheckedOnTheArnItsNameGives() {
        String processor = "arn:aws:rekognition:" + REGION + ":" + ACCOUNT + ":streamprocessor/res-denied";
        String version = "arn:aws:rekognition:" + REGION + ":" + ACCOUNT + ":project/res/version/res-denied/1";
        User user = user("res-rekognition");
        user.policy(allowOn("rekognition:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"rekognition:*\","
                + "\"Resource\":[\"" + processor + "\",\"" + version + "\"]}");
        refusedJson(rekognition(user, "StartStreamProcessor", "{\"Name\":\"res-denied\"}"),
                "rekognition:StartStreamProcessor");
        rekognition(user, "StartStreamProcessor", "{\"Name\":\"res-other\"}")
                .body(not(containsString("not authorized")));
        String image = "{\"Image\":{\"Bytes\":\"AA==\"}";
        refusedJson(rekognition(user, "DetectModerationLabels", image + ",\"ProjectVersion\":\"" + version + "\"}"),
                "rekognition:DetectModerationLabels");
        rekognition(user, "DetectModerationLabels", image + "}").body(not(containsString("not authorized")));
    }

    /**
     * An EMR {@code ModifyInstanceGroups} naming its instance groups by their ids alone, with no {@code ClusterId} or
     * a null one, is checked on the cluster each group is in, the one EMR finds and modifies it in, so a grant on
     * another cluster does not reach it and a deny on its own holds; an {@code InstanceGroups} that is no list is
     * refused, not read as its values.
     */
    @Test
    void anInstanceGroupNamedWithoutItsClusterIsCheckedOnTheClusterItIsIn() {
        String arn = emrCluster("res-emr-groups");
        String group = adminJson("elasticmapreduce", "ElasticMapReduce.ListInstanceGroups")
                .body("{\"ClusterId\":\"" + arn.substring(arn.lastIndexOf('/') + 1) + "\"}").post("/").then()
                .statusCode(200).extract().path("InstanceGroups[0].Id");
        String modify = "{\"InstanceGroups\":[{\"InstanceGroupId\":\"" + group + "\",\"InstanceCount\":1}]}";

        User user = user("res-emr-groups");
        user.policy(allowOn("elasticmapreduce:ModifyInstanceGroups", arn));
        emr(user, "ModifyInstanceGroups", modify).statusCode(200);
        emr(user, "ModifyInstanceGroups", "{\"ClusterId\":null," + modify.substring(1)).statusCode(200);
        user.policy(allowOn("elasticmapreduce:ModifyInstanceGroups", arn.substring(0, arn.lastIndexOf('/') + 1)
                + "j-RESOTHER"));
        refusedJson(emr(user, "ModifyInstanceGroups", modify), "elasticmapreduce:ModifyInstanceGroups");
        user.policy(allowOn("elasticmapreduce:ModifyInstanceGroups", "*") + ",{\"Effect\":\"Deny\","
                + "\"Action\":\"elasticmapreduce:ModifyInstanceGroups\",\"Resource\":\"" + arn + "\"}");
        refusedJson(emr(user, "ModifyInstanceGroups", modify), "elasticmapreduce:ModifyInstanceGroups");
        // An InstanceGroups that is not a list names no group to the check, and EMR changes none.
        emr(user, "ModifyInstanceGroups", "{\"InstanceGroups\":{\"first\":{\"InstanceGroupId\":\"" + group
                + "\",\"InstanceCount\":1}}}").statusCode(400)
                .body(containsString("InstanceGroups must contain at least one instance group."));
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags IAM Identity Center holds on the permission set a request
     * names, so an allow on one team's tag lets the caller describe that team's permission set and not another's.
     */
    @Test
    void anIdentityCenterResourceTagConditionReadsTheTagsOfThePermissionSet() {
        String instance = ssoInstance();
        String tagged = taggedPermissionSet(instance, "data");
        String other = taggedPermissionSet(instance, "web");

        User user = user("res-sso-tags");
        user.policy(allowOn("sso:DescribePermissionSet", instance) + ",{\"Effect\":\"Allow\","
                + "\"Action\":\"sso:DescribePermissionSet\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        String describe = "{\"InstanceArn\":\"" + instance + "\",\"PermissionSetArn\":\"";
        ssoAdmin(user, "DescribePermissionSet", describe + tagged + "\"}").statusCode(200);
        refusedJson(ssoAdmin(user, "DescribePermissionSet", describe + other + "\"}"), "sso:DescribePermissionSet");
    }

    /** A permission set of the instance, tagged with the team by an administrator's TagResource. */
    private String taggedPermissionSet(String instance, String team) {
        String permissionSet = permissionSet(instance);
        adminJson("sso", "SWBExternalService.TagResource").body("{\"InstanceArn\":\"" + instance
                + "\",\"ResourceArn\":\"" + permissionSet + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"" + team
                + "\"}]}").post("/").then().statusCode(200);
        return permissionSet;
    }

    /**
     * {@code sso:ApplicationAccount} holds the account of the application a request names, as IAM Identity Center
     * holds it: an allow on the caller's account lets it describe the application, and one on another account does
     * not.
     */
    @Test
    void anApplicationsAccountIsReadFromTheApplicationIdentityCenterHolds() {
        String instance = ssoInstance();
        String application = adminJson("sso", "SWBExternalService.CreateApplication").body("{\"InstanceArn\":\""
                + instance + "\",\"ApplicationProviderArn\":\"arn:aws:sso::aws:applicationProvider/custom\","
                + "\"Name\":\"res-" + suffix() + "\"}").post("/").then().statusCode(200)
                .extract().path("ApplicationArn");
        cleanup.register(() -> adminJson("sso", "SWBExternalService.DeleteApplication")
                .body("{\"ApplicationArn\":\"" + application + "\"}").post("/"));

        User user = user("res-sso-application");
        String describe = "{\"ApplicationArn\":\"" + application + "\"}";
        user.policy(applicationAccountAllow("111111111111"));
        refusedJson(ssoAdmin(user, "DescribeApplication", describe), "sso:DescribeApplication");
        user.policy(applicationAccountAllow(ACCOUNT));
        ssoAdmin(user, "DescribeApplication", describe).statusCode(200).body("ApplicationAccount", equalTo(ACCOUNT));
    }

    /**
     * {@code sso:PrimaryRegion} holds the primary Region of the IAM Identity Center instance, read on an application
     * from the instance its ARN names: an allow on the instance's primary Region lets the caller describe the
     * application, which DescribeApplication acts on alone, and one on another Region does not.
     */
    @Test
    void anApplicationsPrimaryRegionIsReadFromTheInstanceItLiesIn() {
        String instance = ssoInstance();
        String primary = adminJson("sso", "SWBExternalService.DescribeInstance")
                .body("{\"InstanceArn\":\"" + instance + "\"}").post("/").then().statusCode(200)
                .extract().path("PrimaryRegion");
        String application = adminJson("sso", "SWBExternalService.CreateApplication").body("{\"InstanceArn\":\""
                + instance + "\",\"ApplicationProviderArn\":\"arn:aws:sso::aws:applicationProvider/custom\","
                + "\"Name\":\"res-" + suffix() + "\"}").post("/").then().statusCode(200)
                .extract().path("ApplicationArn");
        cleanup.register(() -> adminJson("sso", "SWBExternalService.DeleteApplication")
                .body("{\"ApplicationArn\":\"" + application + "\"}").post("/"));

        User user = user("res-sso-region");
        String describe = "{\"ApplicationArn\":\"" + application + "\"}";
        user.policy(primaryRegionAllow("ap-southeast-7".equals(primary) ? "eu-west-1" : "ap-southeast-7"));
        refusedJson(ssoAdmin(user, "DescribeApplication", describe), "sso:DescribeApplication");
        user.policy(primaryRegionAllow(primary));
        ssoAdmin(user, "DescribeApplication", describe).statusCode(200).body("ApplicationArn", equalTo(application));
    }

    private static String primaryRegionAllow(String region) {
        return describeApplicationAllow("sso:PrimaryRegion", region);
    }

    private static String applicationAccountAllow(String account) {
        return describeApplicationAllow("sso:ApplicationAccount", account);
    }

    /** An allow of {@code sso:DescribeApplication} on any application whose {@code key} equals {@code value}. */
    private static String describeApplicationAllow(String key, String value) {
        return "{\"Effect\":\"Allow\",\"Action\":\"sso:DescribeApplication\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"" + key + "\":\"" + value + "\"}}}";
    }

    /**
     * {@code ram:ResourceShareName} holds the name of the resource share a request names, as RAM holds it: an allow on
     * one share's name lets the caller update that share and not another.
     */
    @Test
    void aResourceSharesNameIsReadFromTheShareRamHolds() {
        String name = "res-named-" + suffix();
        String named = resourceShare(name);
        String other = resourceShare("res-other-" + suffix());

        User user = user("res-ram-name");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ram:UpdateResourceShare\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"ram:ResourceShareName\":\"" + name + "\"}}}");
        user.rest("ram").contentType("application/json").body("{\"resourceShareArn\":\"" + named
                + "\",\"allowExternalPrincipals\":false}").post("/updateresourceshare").then().statusCode(200);
        refused(user.rest("ram").contentType("application/json").body("{\"resourceShareArn\":\"" + other
                + "\",\"allowExternalPrincipals\":false}").post("/updateresourceshare").then(),
                "ram:UpdateResourceShare");
    }

    /**
     * The guardrails of AWS's example policies for RAM: a share open to accounts outside the organization, and one
     * with a principal or a resource that is not listed, are refused.
     */
    @Test
    void whatAResourceShareRequestAsksForReachesAPolicy() {
        String share = resourceShare("res-asked-" + suffix());
        String external = ",\"allowExternalPrincipals\":";
        User user = user("res-ram-asked");
        user.policy(allowOn("ram:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"ram:CreateResourceShare\","
                + "\"Resource\":\"*\",\"Condition\":{\"BoolIfExists\":{\"ram:RequestedAllowsExternalPrincipals\":"
                + "\"true\"}}},{\"Effect\":\"Deny\",\"Action\":\"ram:UpdateResourceShare\",\"Resource\":\"*\","
                + "\"Condition\":{\"Bool\":{\"ram:RequestedAllowsExternalPrincipals\":\"true\"}}}");
        String created = "\"name\":\"res-asked-" + suffix() + "\"";
        refused(ram(user, "createresourceshare", created), "ram:CreateResourceShare");
        for (String open : List.of("true", "\"true\"", "\"yes\"")) {
            refused(ram(user, "createresourceshare", created + external + open), "ram:CreateResourceShare");
            refused(ram(user, "updateresourceshare", named(share) + external + open), "ram:UpdateResourceShare");
        }
        ram(user, "updateresourceshare", named(share) + external + "1").statusCode(400)
                .body("__type", equalTo("SerializationException"));
        ram(user, "updateresourceshare", named(share) + external + "false").statusCode(200);
        ram(user, "updateresourceshare", named(share) + ",\"name\":\"res-asked\"").statusCode(200);

        String subnet = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":subnet/subnet-0a1b2c3d4e5f60718";
        user.policy(allowOn("ram:*", "*") + "," + denyOthers("StringNotEquals", "ram:RequestedPrincipals",
                "111111111111") + "," + denyOthers("ArnNotEquals", "ram:RequestedResourceArns", subnet));
        for (String asked : List.of("\"principals\":[\"111111111111\",\"222222222222\"]",
                "\"resourceArns\":[\"" + subnet + "\",\"" + subnet + "9\"]")) {
            refused(ram(user, "createresourceshare", created + external + "true," + asked), "ram:CreateResourceShare");
            refused(ram(user, "associateresourceshare", named(share) + "," + asked), "ram:AssociateResourceShare");
        }
    }

    private static ValidatableResponse ram(User user, String operation, String members) {
        return user.rest("ram").contentType("application/json").body("{" + members + "}").post("/" + operation).then();
    }

    private static String named(String share) {
        return "\"resourceShareArn\":\"" + share + "\"";
    }

    private static String denyOthers(String operator, String key, String value) {
        return "{\"Effect\":\"Deny\",\"Action\":[\"ram:CreateResourceShare\",\"ram:AssociateResourceShare\"],"
                + "\"Resource\":\"*\",\"Condition\":{\"ForAnyValue:" + operator + "\":{\"" + key + "\":\"" + value
                + "\"}}}";
    }

    /** A resource share of the name an administrator creates, deleted after the test. */
    private String resourceShare(String name) {
        String arn = admin("ram").contentType("application/json").body("{\"name\":\"" + name + "\"}")
                .post("/createresourceshare").then().statusCode(200).extract().path("resourceShare.resourceShareArn");
        cleanup.register(() -> admin("ram").queryParam("resourceShareArn", arn).delete("/deleteresourceshare"));
        return arn;
    }

    /**
     * An IAM Identity Center account assignment is checked on the account its {@code TargetId} names beside the
     * instance and the permission set, so a grant scoped to one account does not reach another, and a deny on an
     * account holds.
     */
    @Test
    void anAccountAssignmentIsCheckedOnTheAccountItsTargetIdNames() {
        String instance = ssoInstance();
        String permissionSet = permissionSet(instance);
        String assigned = assignment(instance, permissionSet, "111111111111");
        String other = assignment(instance, permissionSet, "222222222222");

        User user = user("res-sso");
        user.policy(allowOn("sso:CreateAccountAssignment", instance) + ","
                + allowOn("sso:CreateAccountAssignment", permissionSet) + ","
                + allowOn("sso:CreateAccountAssignment", "arn:aws:sso:::account/111111111111"));
        ssoAdmin(user, "CreateAccountAssignment", assigned).statusCode(200);
        cleanup.register(() -> adminJson("sso", "SWBExternalService.DeleteAccountAssignment").body(assigned)
                .post("/"));
        refusedJson(ssoAdmin(user, "CreateAccountAssignment", other), "sso:CreateAccountAssignment");
        user.policy(allowOn("sso:CreateAccountAssignment", "*") + ",{\"Effect\":\"Deny\","
                + "\"Action\":\"sso:CreateAccountAssignment\",\"Resource\":\"arn:aws:sso:::account/222222222222\"}");
        refusedJson(ssoAdmin(user, "CreateAccountAssignment", other), "sso:CreateAccountAssignment");
    }

    /** An assignment of the permission set to a group, in the account. */
    /**
     * Bulk provisioning checks the instance, permission set and each account whose provisioning it changes. The Service
     * Authorization Reference requires an {@code Account} resource for sso:ProvisionPermissionSet but does not say which
     * accounts AWS evaluates for {@code ALL_PROVISIONED_ACCOUNTS}; this reading is unmeasured, and stricter than or equal
     * to AWS's by design: a Deny on any provisioned account refuses the bulk call.
     */
    @Test
    void aPermissionSetProvisionedToAllItsAccountsIsCheckedOnEachOfThem() {
        String instance = ssoInstance();
        String permissionSet = permissionSet(instance);
        for (String account : List.of("111111111111", "222222222222")) {
            String assigned = assignment(instance, permissionSet, account);
            adminJson("sso", "SWBExternalService.CreateAccountAssignment").body(assigned).post("/").then()
                    .statusCode(200);
            cleanup.register(() -> adminJson("sso", "SWBExternalService.DeleteAccountAssignment").body(assigned)
                    .post("/"));
        }
        String provision = "{\"InstanceArn\":\"" + instance + "\",\"PermissionSetArn\":\"" + permissionSet + "\",";
        String all = provision + "\"TargetType\":\"ALL_PROVISIONED_ACCOUNTS\"}";
        String one = provision + "\"TargetType\":\"AWS_ACCOUNT\",\"TargetId\":\"111111111111\"}";

        User user = user("res-sso-provision");
        user.policy(allowOn("sso:ProvisionPermissionSet", instance) + ","
                + allowOn("sso:ProvisionPermissionSet", permissionSet) + ","
                + allowOn("sso:ProvisionPermissionSet", "arn:aws:sso:::account/111111111111"));
        ssoAdmin(user, "ProvisionPermissionSet", one).statusCode(200);
        refusedJson(ssoAdmin(user, "ProvisionPermissionSet", all), "sso:ProvisionPermissionSet");
        user.policy(allowOn("sso:ProvisionPermissionSet", "*") + ",{\"Effect\":\"Deny\","
                + "\"Action\":\"sso:ProvisionPermissionSet\",\"Resource\":\"arn:aws:sso:::account/222222222222\"}");
        refusedJson(ssoAdmin(user, "ProvisionPermissionSet", all), "sso:ProvisionPermissionSet");
        ssoAdmin(user, "ProvisionPermissionSet", one).statusCode(200);
        // A grant on both accounts covers it, a null TargetId naming no account of its own.
        user.policy(allowOn("sso:ProvisionPermissionSet", instance) + ","
                + allowOn("sso:ProvisionPermissionSet", permissionSet) + ","
                + allowOn("sso:ProvisionPermissionSet", "arn:aws:sso:::account/111111111111") + ","
                + allowOn("sso:ProvisionPermissionSet", "arn:aws:sso:::account/222222222222"));
        ssoAdmin(user, "ProvisionPermissionSet", provision + "\"TargetType\":\"ALL_PROVISIONED_ACCOUNTS\","
                + "\"TargetId\":null}").statusCode(200);
        String third = assignment(instance, permissionSet, "333333333333");
        adminJson("sso", "SWBExternalService.CreateAccountAssignment").body(third).post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("sso", "SWBExternalService.DeleteAccountAssignment").body(third).post("/"));
        refusedJson(ssoAdmin(user, "ProvisionPermissionSet", all), "sso:ProvisionPermissionSet");
    }

    /**
     * An IAM Identity Center permission set a request creates is checked on the permission sets of the instance its
     * {@code InstanceArn} names, {@code permissionSet/<instance id>/*}, so a grant on those lets it through and one on
     * another instance's does not.
     */
    @Test
    void aPermissionSetIsCreatedUnderTheInstanceItsRequestNames() {
        String instance = ssoInstance();
        String permissionSets = "arn:aws:sso:::permissionSet/";
        String create = "{\"InstanceArn\":\"" + instance + "\",\"Name\":\"res-" + suffix() + "\"}";

        User user = user("res-sso-create");
        user.policy(allowOn("sso:CreatePermissionSet", instance) + ","
                + allowOn("sso:CreatePermissionSet", permissionSets + "ssoins-0000000000000000/*"));
        refusedJson(ssoAdmin(user, "CreatePermissionSet", create), "sso:CreatePermissionSet");
        user.policy(allowOn("sso:CreatePermissionSet", instance) + ","
                + allowOn("sso:CreatePermissionSet", permissionSets + instance.substring(instance.lastIndexOf('/') + 1)
                + "/*"));
        String permissionSet = ssoAdmin(user, "CreatePermissionSet", create).statusCode(200).extract()
                .path("PermissionSet.PermissionSetArn");
        cleanup.register(() -> adminJson("sso", "SWBExternalService.DeletePermissionSet")
                .body("{\"InstanceArn\":\"" + instance + "\",\"PermissionSetArn\":\"" + permissionSet + "\"}")
                .post("/"));
    }

    /** A cluster an administrator runs, kept alive with no steps, terminated after the test; its ARN. */
    private String emrCluster(String name) {
        String arn = adminJson("elasticmapreduce", "ElasticMapReduce.RunJobFlow")
                .body("{\"Name\":\"" + name + "\",\"ReleaseLabel\":\"emr-7.5.0\",\"Instances\":{"
                        + "\"KeepJobFlowAliveWhenNoSteps\":true,\"InstanceGroups\":[{\"Name\":\"master\","
                        + "\"InstanceRole\":\"MASTER\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":1}]}}")
                .post("/").then().statusCode(200).extract().path("ClusterArn");
        String clusters = "arn:aws:elasticmapreduce:" + REGION + ":" + ACCOUNT + ":cluster/";
        assertTrue(arn.startsWith(clusters + "j-"), arn);
        String id = arn.substring(clusters.length());
        cleanup.register(() -> adminJson("elasticmapreduce", "ElasticMapReduce.TerminateJobFlows")
                .body("{\"JobFlowIds\":[\"" + id + "\"]}").post("/"));
        return arn;
    }

    /** The IAM Identity Center instance ListInstances gives. */
    private static String ssoInstance() {
        return adminJson("sso", "SWBExternalService.ListInstances").body("{}").post("/").then()
                .statusCode(200).extract().path("Instances[0].InstanceArn");
    }

    /** A permission set an administrator creates in the instance, deleted after the test. */
    private String permissionSet(String instance) {
        String permissionSet = adminJson("sso", "SWBExternalService.CreatePermissionSet")
                .body("{\"InstanceArn\":\"" + instance + "\",\"Name\":\"res-" + suffix() + "\"}").post("/").then()
                .statusCode(200).extract().path("PermissionSet.PermissionSetArn");
        cleanup.register(() -> adminJson("sso", "SWBExternalService.DeletePermissionSet")
                .body("{\"InstanceArn\":\"" + instance + "\",\"PermissionSetArn\":\"" + permissionSet + "\"}")
                .post("/"));
        return permissionSet;
    }

    private static String assignment(String instance, String permissionSet, String account) {
        return "{\"InstanceArn\":\"" + instance + "\",\"TargetId\":\"" + account + "\",\"TargetType\":\"AWS_ACCOUNT\","
                + "\"PermissionSetArn\":\"" + permissionSet + "\",\"PrincipalType\":\"GROUP\","
                + "\"PrincipalId\":\"11111111-2222-3333-4444-555555555555\"}";
    }

    private static ValidatableResponse dataSync(User user, String operation, String body) {
        return send(user, "datasync", "FmrsService." + operation, "1.1", body);
    }

    private static ValidatableResponse emr(User user, String operation, String body) {
        return send(user, "elasticmapreduce", "ElasticMapReduce." + operation, "1.1", body);
    }

    private static ValidatableResponse rekognition(User user, String operation, String body) {
        return send(user, "rekognition", "RekognitionService." + operation, "1.1", body);
    }

    private static ValidatableResponse ssoAdmin(User user, String operation, String body) {
        return send(user, "sso", "SWBExternalService." + operation, "1.1", body);
    }

    /** A monthly cost budget of the name, with a billing view ARN when one is given. */
    /**
     * A Redshift parameter group is checked on {@code parametergroup:<name>}, the ARN its handler tags it under, and a
     * tag request on the ARN its {@code ResourceName} gives, a member whose name does not end in Arn.
     */
    @Test
    void aRedshiftParameterGroupIsCheckedOnTheArnItsHandlerMints() {
        String name = "res-pg-" + suffix();
        admin("redshift").formParam("Action", "CreateClusterParameterGroup").formParam("Version", "2012-12-01")
                .formParam("ParameterGroupName", name).formParam("ParameterGroupFamily", "redshift-1.0")
                .formParam("Description", "d").post("/").then().statusCode(200);
        cleanup.register(() -> admin("redshift").formParam("Action", "DeleteClusterParameterGroup")
                .formParam("Version", "2012-12-01").formParam("ParameterGroupName", name).post("/"));
        String arn = REDSHIFT + "parametergroup:" + name;

        User user = user("res-redshift-pg");
        user.policy(allowOn("redshift:CreateTags", arn) + "," + allowOn("redshift:DescribeClusterParameters", arn));
        redshiftTag(user, arn).statusCode(200);
        refused(redshiftTag(user, arn + "-other"), "redshift:CreateTags");
        user.query("redshift", "DescribeClusterParameters").formParam("Version", "2012-12-01")
                .formParam("ParameterGroupName", name).post("/").then().statusCode(200);
        refused(user.query("redshift", "DescribeClusterParameters").formParam("Version", "2012-12-01")
                .formParam("ParameterGroupName", name + "-other").post("/").then(), "redshift:DescribeClusterParameters");
        admin("redshift").formParam("Action", "DescribeTags").formParam("Version", "2012-12-01")
                .formParam("ResourceName", arn).post("/").then().statusCode(200)
                .body("DescribeTagsResponse.DescribeTagsResult.TaggedResources.TaggedResource.ResourceName",
                        equalTo(arn));
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Redshift holds on the parameter group a request names, so an
     * allow on one team's tag lets the caller read that team's group and not another's.
     */
    @Test
    void aRedshiftResourceTagConditionReadsTheTagsOfTheParameterGroup() {
        String tagged = redshiftParameterGroup("res-tag-pg-" + suffix(), "data");
        String other = redshiftParameterGroup("res-tag-pg-" + suffix(), "web");

        User user = user("res-redshift-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"redshift:DescribeClusterParameters\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        describeClusterParameters(user, tagged).statusCode(200);
        refused(describeClusterParameters(user, other), "redshift:DescribeClusterParameters");
    }

    /** A Redshift parameter group of the name, tagged with the team, deleted afterwards. */
    private String redshiftParameterGroup(String name, String team) {
        admin("redshift").formParam("Action", "CreateClusterParameterGroup").formParam("Version", "2012-12-01")
                .formParam("ParameterGroupName", name).formParam("ParameterGroupFamily", "redshift-1.0")
                .formParam("Description", "d").formParam("Tags.Tag.1.Key", "team").formParam("Tags.Tag.1.Value", team)
                .post("/").then().statusCode(200);
        cleanup.register(() -> admin("redshift").formParam("Action", "DeleteClusterParameterGroup")
                .formParam("Version", "2012-12-01").formParam("ParameterGroupName", name).post("/"));
        return name;
    }

    private static ValidatableResponse describeClusterParameters(User user, String group) {
        return user.query("redshift", "DescribeClusterParameters").formParam("Version", "2012-12-01")
                .formParam("ParameterGroupName", group).post("/").then();
    }

    /** A Redshift cluster is checked on {@code cluster:<identifier>}, before the cluster is looked up. */
    @Test
    void aRedshiftClusterIsCheckedOnItsIdentifier() {
        String cluster = "res-cluster-" + suffix();
        User user = user("res-redshift-cluster");
        user.policy(allowOn("redshift:DescribeClusters", REDSHIFT + "cluster:" + cluster));
        describeCluster(user, cluster).statusCode(404).body(containsString("ClusterNotFound"));
        refused(describeCluster(user, cluster + "-other"), "redshift:DescribeClusters");
    }

    /**
     * A restore is checked on the snapshot of the cluster its {@code SnapshotClusterIdentifier} names, the cluster the
     * snapshot was taken from, and on the new cluster its {@code ClusterIdentifier} names.
     */
    @Test
    void aRedshiftRestoreIsCheckedOnTheSnapshotOfItsSourceCluster() {
        String source = "res-source-" + suffix();
        String restored = "res-restored-" + suffix();
        User user = user("res-redshift-restore");
        user.policy(allowOn("redshift:RestoreFromClusterSnapshot", REDSHIFT + "cluster:" + restored) + ","
                + allowOn("redshift:RestoreFromClusterSnapshot", REDSHIFT + "snapshot:" + source + "/snap"));
        restore(user, restored, source).statusCode(404).body(containsString("ClusterSnapshotNotFound"));

        user.policy(allowOn("redshift:RestoreFromClusterSnapshot", REDSHIFT + "cluster:" + restored) + ","
                + allowOn("redshift:RestoreFromClusterSnapshot", REDSHIFT + "snapshot:" + restored + "/snap"));
        refused(restore(user, restored, source), "redshift:RestoreFromClusterSnapshot");
    }

    @Test
    void aRedshiftRestoreWithOwnerAccountIsCheckedOnTheOwnerSnapshot() {
        String source = "res-source-" + suffix();
        String restored = "res-restored-" + suffix();
        String ownerAccount = "111122223333";
        String ownerSnapshotArn = "arn:aws:redshift:us-east-1:" + ownerAccount + ":snapshot:" + source + "/snap";
        User user = user("res-redshift-restore-owner");

        user.policy(allowOn("redshift:RestoreFromClusterSnapshot", REDSHIFT + "cluster:" + restored) + ","
                + allowOn("redshift:RestoreFromClusterSnapshot", ownerSnapshotArn));
        restoreWithOwner(user, restored, source, ownerAccount)
                .statusCode(404).body(containsString("ClusterSnapshotNotFound"));

        user.policy(allowOn("redshift:RestoreFromClusterSnapshot", REDSHIFT + "cluster:" + restored) + ","
                + allowOn("redshift:RestoreFromClusterSnapshot", "*") + ","
                + "{\"Effect\":\"Deny\",\"Action\":\"redshift:RestoreFromClusterSnapshot\",\"Resource\":\""
                + ownerSnapshotArn + "\"}");
        refused(restoreWithOwner(user, restored, source, ownerAccount), "redshift:RestoreFromClusterSnapshot");

        user.policy(allowOn("redshift:RestoreFromClusterSnapshot", REDSHIFT + "cluster:" + restored) + ","
                + allowOn("redshift:RestoreFromClusterSnapshot", REDSHIFT + "snapshot:" + source + "/snap"));
        refused(restoreWithOwner(user, restored, source, ownerAccount), "redshift:RestoreFromClusterSnapshot");
    }

    @Test
    void aRedshiftEndpointOfAnotherAccountsClusterIsCheckedOnTheOwnersCluster() {
        String cluster = "res-owned-" + suffix();
        String ownerAccount = "111122223333";
        String action = "redshift:CreateEndpointAccess";
        String ownerCluster = "arn:aws:redshift:us-east-1:" + ownerAccount + ":cluster:" + cluster;
        User user = user("res-redshift-endpoint-owner");

        user.policy(allowOn(action, ownerCluster));
        createEndpoint(user, cluster, ownerAccount).statusCode(400).body(containsString("AccessToClusterDenied"));
        refused(createEndpoint(user, cluster, null), action);

        user.policy(allowOn(action, "*") + ",{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\""
                + ownerCluster + "\"}");
        refused(createEndpoint(user, cluster, ownerAccount), action);

        user.policy(allowOn(action, REDSHIFT + "cluster:" + cluster));
        refused(createEndpoint(user, cluster, ownerAccount), action);
        createEndpoint(user, cluster, null).statusCode(404).body(containsString("ClusterNotFound"));
    }

    private static ValidatableResponse createEndpoint(User user, String cluster, String ownerAccount) {
        RequestSpecification request = user.query("redshift", "CreateEndpointAccess")
                .formParam("Version", "2012-12-01").formParam("ClusterIdentifier", cluster)
                .formParam("EndpointName", "res-endpoint").formParam("SubnetGroupName", "default");
        return (ownerAccount == null ? request : request.formParam("ResourceOwner", ownerAccount)).post("/").then();
    }

    private static ValidatableResponse restoreWithOwner(User user, String cluster, String snapshotCluster,
                                                        String ownerAccount) {
        return user.query("redshift", "RestoreFromClusterSnapshot").formParam("Version", "2012-12-01")
                .formParam("ClusterIdentifier", cluster).formParam("SnapshotIdentifier", "snap")
                .formParam("SnapshotClusterIdentifier", snapshotCluster)
                .formParam("OwnerAccount", ownerAccount).post("/").then();
    }

    private static ValidatableResponse redshiftTag(User user, String arn) {
        return user.query("redshift", "CreateTags").formParam("Version", "2012-12-01").formParam("ResourceName", arn)
                .formParam("Tags.Tag.1.Key", "team").formParam("Tags.Tag.1.Value", "data").post("/").then();
    }

    private static ValidatableResponse describeCluster(User user, String cluster) {
        return user.query("redshift", "DescribeClusters").formParam("Version", "2012-12-01")
                .formParam("ClusterIdentifier", cluster).post("/").then();
    }

    private static ValidatableResponse restore(User user, String cluster, String snapshotCluster) {
        return user.query("redshift", "RestoreFromClusterSnapshot").formParam("Version", "2012-12-01")
                .formParam("ClusterIdentifier", cluster).formParam("SnapshotIdentifier", "snap")
                .formParam("SnapshotClusterIdentifier", snapshotCluster).post("/").then();
    }

    /** A month's unblended cost of the billing view. */
    private static String costs(String billingViewArn) {
        return "{\"TimePeriod\":{\"Start\":\"2026-01-01\",\"End\":\"2026-02-01\"},\"Granularity\":\"MONTHLY\","
                + "\"Metrics\":[\"UnblendedCost\"],\"BillingViewArn\":\"" + billingViewArn + "\"}";
    }

    private static String budget(String name, String billingViewArn) {
        return "{\"BudgetName\":\"" + name + "\",\"BudgetType\":\"COST\",\"TimeUnit\":\"MONTHLY\",\"BudgetLimit\":"
                + "{\"Amount\":\"100\",\"Unit\":\"USD\"}" + (billingViewArn == null ? ""
                : ",\"BillingViewArn\":\"" + billingViewArn + "\"") + "}";
    }

    /** A daily Parquet report definition of the name, with a billing view ARN when one is given. */
    private static String reportDefinition(String name, String billingViewArn) {
        return "{\"ReportName\":\"" + name + "\",\"TimeUnit\":\"DAILY\",\"Format\":\"Parquet\",\"Compression\":\"Parquet\","
                + "\"AdditionalSchemaElements\":[\"RESOURCES\"],\"S3Bucket\":\"" + REPORT_BUCKET + "\","
                + "\"S3Prefix\":\"reports/\","
                + "\"S3Region\":\"" + REGION + "\"" + (billingViewArn == null ? ""
                : ",\"BillingViewArn\":\"" + billingViewArn + "\"") + "}";
    }

    private static ValidatableResponse budgets(User user, String operation, String body) {
        return user.json("budgets", "AWSBudgetServiceGateway." + operation, "1.1").body(body).post("/").then();
    }

    private static ValidatableResponse cur(User user, String operation, String body) {
        return user.json("cur", "AWSOrigamiServiceGatewayService." + operation, "1.1").body(body).post("/").then();
    }

    private static ValidatableResponse serviceQuota(User user, String quotaCode) {
        return user.json("servicequotas", "ServiceQuotasV20190624.GetServiceQuota", "1.1")
                .body("{\"ServiceCode\":\"codebuild\",\"QuotaCode\":\"" + quotaCode + "\"}").post("/").then();
    }

    private static ValidatableResponse translate(User user, String operation, String body) {
        return user.json("translate", "AWSShineFrontendService_20170701." + operation, "1.1").body(body).post("/")
                .then();
    }

    private static ValidatableResponse codeBuild(User user, String operation, String body) {
        return user.json("codebuild", "CodeBuild_20161006." + operation, "1.1").body(body).post("/").then();
    }

    private static ValidatableResponse describeApplication(User user, String name) {
        return user.json("kinesisanalytics", "KinesisAnalytics_20180523.DescribeApplication", "1.1")
                .body("{\"ApplicationName\":\"" + name + "\"}").post("/").then();
    }

    /** The user's JSON-protocol request to the target, {@code <prefix>.<operation>}, with the body. */
    /**
     * An {@code aws:ResourceTag} condition reads a Step Functions state machine's tags for the state machine, its
     * version and its execution, and an activity's own, so an allow on one team's tag lets the caller read that
     * team's and not another's.
     */
    @Test
    void aStepFunctionsResourceTagConditionReadsTheStateMachineTagsAndTheActivityTags() {
        String definition = "{\\\"StartAt\\\":\\\"Done\\\",\\\"States\\\":{\\\"Done\\\":{\\\"Type\\\":\\\"Pass\\\","
                + "\\\"End\\\":true}}}";
        String tagged = stateMachine("res-tag-sm-" + suffix(), definition, "data");
        String other = stateMachine("res-tag-sm-" + suffix(), definition, "web");
        String version = sfn("PublishStateMachineVersion", "{\"stateMachineArn\":\"" + tagged + "\"}")
                .statusCode(200).extract().path("stateMachineVersionArn");
        String execution = sfn("StartExecution", "{\"stateMachineArn\":\"" + tagged + "\"}")
                .statusCode(200).extract().path("executionArn");
        String otherExecution = sfn("StartExecution", "{\"stateMachineArn\":\"" + other + "\"}")
                .statusCode(200).extract().path("executionArn");
        String activity = activity("res-tag-act-" + suffix(), "data");
        String otherActivity = activity("res-tag-act-" + suffix(), "web");

        User user = user("res-sfn-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":[\"states:DescribeStateMachine\",\"states:DescribeExecution\","
                + "\"states:DescribeActivity\"],\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        describe(user, "DescribeStateMachine", "stateMachineArn", tagged).statusCode(200);
        describe(user, "DescribeStateMachine", "stateMachineArn", version).statusCode(200);
        refusedJson(describe(user, "DescribeStateMachine", "stateMachineArn", other), "states:DescribeStateMachine");
        describe(user, "DescribeExecution", "executionArn", execution).statusCode(200);
        refusedJson(describe(user, "DescribeExecution", "executionArn", otherExecution), "states:DescribeExecution");
        describe(user, "DescribeActivity", "activityArn", activity).statusCode(200);
        refusedJson(describe(user, "DescribeActivity", "activityArn", otherActivity), "states:DescribeActivity");
    }

    private String stateMachine(String name, String definition, String team) {
        String arn = sfn("CreateStateMachine", "{\"name\":\"" + name + "\",\"definition\":\"" + definition
                + "\",\"roleArn\":\"arn:aws:iam::" + ACCOUNT + ":role/sfn\",\"tags\":[{\"key\":\"team\",\"value\":\""
                + team + "\"}]}").statusCode(200).extract().path("stateMachineArn");
        cleanup.register(() -> sfn("DeleteStateMachine", "{\"stateMachineArn\":\"" + arn + "\"}"));
        return arn;
    }

    private String activity(String name, String team) {
        String arn = sfn("CreateActivity", "{\"name\":\"" + name + "\",\"tags\":[{\"key\":\"team\",\"value\":\""
                + team + "\"}]}").statusCode(200).extract().path("activityArn");
        cleanup.register(() -> sfn("DeleteActivity", "{\"activityArn\":\"" + arn + "\"}"));
        return arn;
    }

    private static ValidatableResponse sfn(String operation, String body) {
        return adminJson("states", "AWSStepFunctions." + operation, "1.0").body(body).post("/").then();
    }

    private static ValidatableResponse describe(User user, String operation, String member, String arn) {
        return send(user, "states", "AWSStepFunctions." + operation, "1.0", "{\"" + member + "\":\"" + arn + "\"}");
    }

    /**
     * A Glue table is checked on the account's catalog, its database and itself, the types AWS gives
     * {@code glue:GetTable}, so a grant on all three allows it, the same grant refuses another table of the database,
     * a grant leaving out the catalog refuses it, and a deny scoped to the table holds under an allow on everything.
     */
    @Test
    void aGlueTableIsCheckedOnTheCatalogItsDatabaseAndItself() {
        String database = "res_db_" + suffix();
        String glueArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT + ":";
        glue("CreateDatabase", "{\"DatabaseInput\":{\"Name\":\"" + database + "\"}}").statusCode(200);
        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        glue("CreateTable", "{\"DatabaseName\":\"" + database + "\",\"TableInput\":{\"Name\":\"orders\"}}")
                .statusCode(200);
        cleanup.register(() -> glue("DeleteTable", "{\"DatabaseName\":\"" + database + "\",\"Name\":\"orders\"}"));
        String catalog = allowOn("glue:GetTable", glueArn + "catalog");
        String scoped = allowOn("glue:GetTable", glueArn + "database/" + database) + ","
                + allowOn("glue:GetTable", glueArn + "table/" + database + "/orders");

        User user = user("res-glue-table");
        user.policy(catalog + "," + scoped);
        getTable(user, database, "orders").statusCode(200);
        refusedJson(getTable(user, database, "other"), "glue:GetTable");
        user.policy(scoped);
        refusedJson(getTable(user, database, "orders"), "glue:GetTable");
        user.policy(allowOn("glue:GetTable", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"glue:GetTable\",\"Resource\":\""
                + glueArn + "table/" + database + "/orders\"}");
        refusedJson(getTable(user, database, "orders"), "glue:GetTable");
    }

    /**
     * A schema whose request names no registry is made in the default one, so CreateSchema is checked on that registry
     * beside the schema: it takes a grant on both, one on another registry does not stand in for it, and a deny on the
     * default registry holds, also where the request gives an empty {@code RegistryId}. A request that names a registry
     * is checked on that one and not on the default.
     */
    @Test
    void aGlueSchemaNamingNoRegistryIsCheckedOnTheDefaultOne() {
        String glueArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT + ":";
        String registry = "res-registry-" + suffix();
        String schema = "res-schema-" + suffix();
        String own = "{\"RegistryId\":{\"RegistryName\":\"" + registry + "\"}";
        glue("CreateRegistry", "{\"RegistryName\":\"" + registry + "\"}").statusCode(200);
        cleanup.register(() -> glue("DeleteRegistry", own + "}"));
        String rest = "\"SchemaName\":\"" + schema + "\",\"DataFormat\":\"JSON\",\"Compatibility\":\"NONE\","
                + "\"SchemaDefinition\":\"{\\\"type\\\":\\\"object\\\"}\"}";
        String onSchema = allowOn("glue:CreateSchema", glueArn + "schema/" + schema);
        String onDefault = glueArn + "registry/default-registry";

        User user = user("res-glue-schema");
        user.policy(onSchema + "," + allowOn("glue:CreateSchema", glueArn + "registry/" + registry));
        refusedJson(glue(user, "CreateSchema", "{" + rest), "glue:CreateSchema");
        glue(user, "CreateSchema", own + "," + rest).statusCode(200).body("RegistryName", equalTo(registry));
        user.policy(allowOn("glue:CreateSchema", "*") + "," + denyOn("glue:CreateSchema", onDefault));
        for (String none : List.of("{", "{\"RegistryId\":{},", "{\"RegistryId\":null,",
                "{\"RegistryId\":{\"RegistryName\":\"\"},")) {
            refusedJson(glue(user, "CreateSchema", none + rest), "glue:CreateSchema");
        }
        user.policy(onSchema + "," + allowOn("glue:CreateSchema", onDefault));
        cleanup.register(() -> glue("DeleteSchema", "{\"SchemaId\":{\"RegistryName\":\"default-registry\","
                + "\"SchemaName\":\"" + schema + "\"}}"));
        glue(user, "CreateSchema", "{" + rest).statusCode(200).body("RegistryName", equalTo("default-registry"));
    }

    /**
     * Deleting a Glue database deletes the tables and the user-defined functions in it, so it takes a grant on all of
     * them beside the catalog's and the database's, however the request spells the database, and none of them denied.
     */
    @Test
    void aGlueDatabaseIsDeletedOnlyByWhoMayDeleteAllItHolds() {
        String database = "res_held_" + suffix();
        String glueArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT + ":";
        glue("CreateDatabase", "{\"DatabaseInput\":{\"Name\":\"" + database + "\"}}").statusCode(200);
        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        String delete = "{\"Name\":\"" + database.toUpperCase(Locale.ROOT) + "\"}";
        List<String> needed = List.of(glueArn + "catalog", glueArn + "database/" + database,
                glueArn + "table/" + database + "/*", glueArn + "userDefinedFunction/" + database + "/*");

        User user = user("res-glue-held");
        for (String missing : needed) {
            user.policy(allowOn("glue:DeleteDatabase", needed.stream().filter(arn -> !arn.equals(missing)).toList()));
            refusedJson(glue(user, "DeleteDatabase", delete), "glue:DeleteDatabase on resource: " + missing);
        }
        String table = glueArn + "table/" + database + "/orders";
        String function = glueArn + "userDefinedFunction/" + database + "/mask";
        String denied = allowOn("glue:DeleteDatabase", "*") + "," + denyOn("glue:DeleteDatabase", table) + ","
                + denyOn("glue:DeleteDatabase", function);
        user.policy(denied);
        glue("CreateTable", "{\"DatabaseName\":\"" + database + "\",\"TableInput\":{\"Name\":\"orders\"}}")
                .statusCode(200);
        refusedJson(glue(user, "DeleteDatabase", delete), "glue:DeleteDatabase on resource: " + table);
        glue("DeleteTable", "{\"DatabaseName\":\"" + database + "\",\"Name\":\"orders\"}").statusCode(200);
        glue("CreateUserDefinedFunction", "{\"DatabaseName\":\"" + database + "\",\"FunctionInput\":"
                + "{\"FunctionName\":\"mask\"}}").statusCode(200);
        refusedJson(glue(user, "DeleteDatabase", delete), "glue:DeleteDatabase on resource: " + function);

        user.policy(allowOn("glue:DeleteDatabase", needed));
        glue(user, "DeleteDatabase", delete).statusCode(200);
    }

    /**
     * Glue finds a database, a table and a function by its name in any case and stores it in lower case, so a request
     * is checked on the stored name however it spells it: an allow and a deny on it both hold, for a name, for the
     * name a create gives and for a whole ARN, whose tags are the stored resource's.
     */
    @Test
    void aGlueNameIsCheckedInTheLowerCaseGlueStoresItIn() {
        String database = "res_case_" + suffix();
        String spelled = database.toUpperCase(Locale.ROOT);
        String glueArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT + ":";
        String table = glueArn + "table/" + database + "/orders";
        String function = glueArn + "userDefinedFunction/" + database + "/mask";
        glue("CreateDatabase", "{\"DatabaseInput\":{\"Name\":\"" + database + "\"}}").statusCode(200);
        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        glue("CreateTable", "{\"DatabaseName\":\"" + database + "\",\"TableInput\":{\"Name\":\"orders\"}}")
                .statusCode(200);
        glue("CreateUserDefinedFunction", "{\"DatabaseName\":\"" + database + "\",\"FunctionInput\":{"
                + "\"FunctionName\":\"mask\",\"ClassName\":\"example.Mask\"}}").statusCode(200);
        glue("TagResource", "{\"ResourceArn\":\"" + glueArn + "database/" + database
                + "\",\"TagsToAdd\":{\"team\":\"data\"}}").statusCode(200);

        String getFunction = "{\"DatabaseName\":\"" + spelled + "\",\"FunctionName\":\"Mask\"}";
        User user = user("res-glue-case");
        user.policy(allowOn("glue:GetTable", List.of(glueArn + "catalog", glueArn + "database/" + database, table))
                + "," + allowOn("glue:GetUserDefinedFunction",
                List.of(glueArn + "catalog", glueArn + "database/" + database, function)));
        getTable(user, spelled, "Orders").statusCode(200);
        glue(user, "GetUserDefinedFunction", getFunction).statusCode(200);

        user.policy(allowOn("glue:*", "*") + "," + denyOn("glue:*", table) + "," + denyOn("glue:*", function));
        refusedJson(getTable(user, spelled, "Orders"), "glue:GetTable");
        refusedJson(glue(user, "DeleteTable", "{\"DatabaseName\":\"" + spelled + "\",\"Name\":\"Orders\"}"),
                "glue:DeleteTable");
        refusedJson(glue(user, "BatchDeleteTable", "{\"DatabaseName\":\"" + spelled
                + "\",\"TablesToDelete\":[\"Orders\"]}"), "glue:BatchDeleteTable");
        refusedJson(glue(user, "GetUserDefinedFunction", getFunction), "glue:GetUserDefinedFunction");
        refusedJson(glue(user, "DeleteUserDefinedFunction", getFunction), "glue:DeleteUserDefinedFunction");

        String denied = "res_case_new_" + suffix();
        String spelledArn = "{\"ResourceArn\":\"" + glueArn + "database/" + spelled + "\"";
        user.policy(allowOn("glue:*", "*") + "," + denyOn("glue:CreateDatabase", glueArn + "database/" + denied) + ","
                + denyOn("glue:TagResource", glueArn + "database/" + database));
        refusedJson(glue(user, "CreateDatabase", "{\"DatabaseInput\":{\"Name\":\"" + denied.toUpperCase(Locale.ROOT)
                + "\"}}"), "glue:CreateDatabase");
        refusedJson(glue(user, "TagResource", spelledArn + ",\"TagsToAdd\":{\"team\":\"web\"}}"),
                "glue:TagResource");
        glue(user, "GetTags", spelledArn + "}").statusCode(200).body("Tags.team", equalTo("data"));

        user.policy(allowOn("glue:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"glue:GetDatabase\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        refusedJson(glue(user, "GetDatabase", "{\"Name\":\"" + spelled + "\"}"), "glue:GetDatabase");
    }

    /** A Glue database is checked on the catalog and {@code database/<name>}, and a job on {@code job/<name>}. */
    /**
     * A request is checked on an ARN two structures deep in it too, of a type the Service Reference lists for its
     * action: Glue's CreateCatalog on the Redshift catalog its {@code CatalogInput.TargetRedshiftCatalog} names, so a
     * deny on that catalog refuses the create.
     */
    @Test
    void aGlueCatalogCreateIsCheckedOnTheRedshiftCatalogItTargets() {
        String glueArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT + ":";
        String target = glueArn + "catalog/res-target-" + suffix();
        String name = "res-catalog-" + suffix();
        String create = "{\"Name\":\"" + name + "\",\"CatalogInput\":{\"TargetRedshiftCatalog\":{\"CatalogArn\":\""
                + target + "\"}}}";

        User user = user("res-glue-catalog");
        user.policy(allowOn("glue:CreateCatalog", "*") + "," + denyOn("glue:CreateCatalog", target));
        refusedJson(send(user, "glue", "AWSGlue.CreateCatalog", "1.1", create), "glue:CreateCatalog");
        user.policy(allowOn("glue:CreateCatalog", "*") + "," + denyOn("glue:CreateCatalog", target + "-other"));
        send(user, "glue", "AWSGlue.CreateCatalog", "1.1", create).statusCode(200);
        cleanup.register(() -> glue("DeleteCatalog", "{\"CatalogId\":\"" + name + "\"}"));

        // Tagged, it is tagging the catalog it makes, not the one it targets, which a deny on tagging leaves alone.
        String tagged = "res-catalog-tagged-" + suffix();
        String createTagged = "{\"Name\":\"" + tagged + "\",\"Tags\":{\"team\":\"data\"},\"CatalogInput\":{"
                + "\"TargetRedshiftCatalog\":{\"CatalogArn\":\"" + target + "\"}}}";
        user.policy(allowOn("glue:CreateCatalog", "*") + "," + allowOn("glue:TagResource", "*") + ","
                + denyOn("glue:TagResource", target));
        send(user, "glue", "AWSGlue.CreateCatalog", "1.1", createTagged).statusCode(200);
        cleanup.register(() -> glue("DeleteCatalog", "{\"CatalogId\":\"" + tagged + "\"}"));
    }

    @Test
    void aGlueDatabaseAndAJobAreCheckedOnTheArnsGlueGivesThem() {
        String database = "res_db_" + suffix();
        String job = "res-job-" + suffix();
        String glueArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT + ":";
        glue("CreateDatabase", "{\"DatabaseInput\":{\"Name\":\"" + database + "\"}}").statusCode(200);
        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        glue("CreateJob", "{\"Name\":\"" + job + "\",\"Role\":\"arn:aws:iam::" + ACCOUNT + ":role/glue\","
                + "\"Command\":{\"Name\":\"glueetl\",\"ScriptLocation\":\"s3://scripts/job.py\"}}").statusCode(200);
        cleanup.register(() -> glue("DeleteJob", "{\"JobName\":\"" + job + "\"}"));

        User user = user("res-glue-db");
        user.policy(allowOn("glue:GetDatabase", glueArn + "catalog") + ","
                + allowOn("glue:GetDatabase", glueArn + "database/" + database) + ","
                + allowOn("glue:GetJob", glueArn + "job/" + job));
        send(user, "glue", "AWSGlue.GetDatabase", "1.1", "{\"Name\":\"" + database + "\"}").statusCode(200);
        refusedJson(send(user, "glue", "AWSGlue.GetDatabase", "1.1", "{\"Name\":\"" + database + "_other\"}"),
                "glue:GetDatabase");
        send(user, "glue", "AWSGlue.GetJob", "1.1", "{\"JobName\":\"" + job + "\"}").statusCode(200);
        refusedJson(send(user, "glue", "AWSGlue.GetJob", "1.1", "{\"JobName\":\"" + job + "-other\"}"), "glue:GetJob");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Glue holds on the resource a request names, a job's and a
     * schema registry's, so an allow on one team's tag lets the caller read that team's job and registry and not
     * another's.
     */
    @Test
    void aGlueResourceTagConditionReadsTheTagsOfTheJobAndTheRegistry() {
        String tagged = "res-tag-job-" + suffix();
        String other = "res-tag-job-" + suffix();
        String jobRest = "\",\"Role\":\"arn:aws:iam::" + ACCOUNT + ":role/glue\","
                + "\"Command\":{\"Name\":\"glueetl\",\"ScriptLocation\":\"s3://scripts/job.py\"}";
        glue("CreateJob", "{\"Name\":\"" + tagged + jobRest + ",\"Tags\":{\"team\":\"data\"}}").statusCode(200);
        cleanup.register(() -> glue("DeleteJob", "{\"JobName\":\"" + tagged + "\"}"));
        glue("CreateJob", "{\"Name\":\"" + other + jobRest + ",\"Tags\":{\"team\":\"web\"}}").statusCode(200);
        cleanup.register(() -> glue("DeleteJob", "{\"JobName\":\"" + other + "\"}"));
        String taggedRegistry = "res-tag-reg-" + suffix();
        String otherRegistry = "res-tag-reg-" + suffix();
        glue("CreateRegistry", "{\"RegistryName\":\"" + taggedRegistry + "\",\"Tags\":{\"team\":\"data\"}}")
                .statusCode(200);
        cleanup.register(() -> glue("DeleteRegistry", "{\"RegistryId\":{\"RegistryName\":\"" + taggedRegistry
                + "\"}}"));
        glue("CreateRegistry", "{\"RegistryName\":\"" + otherRegistry + "\"}").statusCode(200);
        cleanup.register(() -> glue("DeleteRegistry", "{\"RegistryId\":{\"RegistryName\":\"" + otherRegistry
                + "\"}}"));

        User user = user("res-glue-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":[\"glue:GetJob\",\"glue:GetRegistry\"],\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "glue", "AWSGlue.GetJob", "1.1", "{\"JobName\":\"" + tagged + "\"}").statusCode(200);
        refusedJson(send(user, "glue", "AWSGlue.GetJob", "1.1", "{\"JobName\":\"" + other + "\"}"), "glue:GetJob");
        send(user, "glue", "AWSGlue.GetRegistry", "1.1", "{\"RegistryId\":{\"RegistryName\":\"" + taggedRegistry
                + "\"}}").statusCode(200);
        refusedJson(send(user, "glue", "AWSGlue.GetRegistry", "1.1", "{\"RegistryId\":{\"RegistryName\":\""
                + otherRegistry + "\"}}"), "glue:GetRegistry");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags DynamoDB holds on the table a request names, as created and
     * as tagged later, so an allow on one team's tag lets the caller describe that team's tables and not another's.
     */
    @Test
    void aDynamoDbResourceTagConditionReadsTheTagsOfTheTable() {
        String tagged = dynamoDbTable("res-tag-ddb-" + suffix(), "data");
        String other = dynamoDbTable("res-tag-ddb-" + suffix(), "web");

        User user = user("res-ddb-tags");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"dynamodb:DescribeTable\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        send(user, "dynamodb", "DynamoDB_20120810.DescribeTable", "1.0", "{\"TableName\":\"" + tagged + "\"}")
                .statusCode(200);
        refusedJson(send(user, "dynamodb", "DynamoDB_20120810.DescribeTable", "1.0", "{\"TableName\":\"" + other
                + "\"}"), "dynamodb:DescribeTable");

        adminJson("dynamodb", "DynamoDB_20120810.TagResource", "1.0").body("{\"ResourceArn\":\"arn:aws:dynamodb:"
                + REGION + ":" + ACCOUNT + ":table/" + other + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}")
                .post("/").then().statusCode(200);
        send(user, "dynamodb", "DynamoDB_20120810.DescribeTable", "1.0", "{\"TableName\":\"" + other + "\"}")
                .statusCode(200);
    }

    /** A DynamoDB table of the name, keyed on {@code id} and tagged with the team, deleted afterwards. */
    private String dynamoDbTable(String name, String team) {
        adminJson("dynamodb", "DynamoDB_20120810.CreateTable", "1.0").body("{\"TableName\":\"" + name + "\","
                + "\"KeySchema\":[{\"AttributeName\":\"id\",\"KeyType\":\"HASH\"}],"
                + "\"AttributeDefinitions\":[{\"AttributeName\":\"id\",\"AttributeType\":\"S\"}],"
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"" + team + "\"}]}")
                .post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("dynamodb", "DynamoDB_20120810.DeleteTable", "1.0")
                .body("{\"TableName\":\"" + name + "\"}").post("/"));
        return name;
    }

    /**
     * What Glue's batch deletes name, the tables of {@code TablesToDelete} and the connections of
     * {@code ConnectionNameList}, is checked one by one, so a deny scoped to one of them holds under an allow on
     * everything.
     */
    @Test
    void aGlueBatchDeleteIsCheckedOnEachTableAndConnectionItNames() {
        String database = "res_db_" + suffix();
        String glueArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT + ":";
        glue("CreateDatabase", "{\"DatabaseInput\":{\"Name\":\"" + database + "\"}}").statusCode(200);
        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));

        User user = user("res-glue-batch");
        user.policy(allowOn("glue:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":[\"glue:BatchDeleteTable\","
                + "\"glue:BatchDeleteConnection\"],\"Resource\":[\"" + glueArn + "table/" + database + "/kept\",\""
                + glueArn + "connection/kept-" + database + "\"]}");
        refusedJson(send(user, "glue", "AWSGlue.BatchDeleteTable", "1.1", "{\"DatabaseName\":\"" + database
                + "\",\"TablesToDelete\":[\"gone\",\"kept\"]}"), "glue:BatchDeleteTable");
        send(user, "glue", "AWSGlue.BatchDeleteTable", "1.1", "{\"DatabaseName\":\"" + database
                + "\",\"TablesToDelete\":[\"gone\"]}").statusCode(200);
        refusedJson(send(user, "glue", "AWSGlue.BatchDeleteConnection", "1.1", "{\"ConnectionNameList\":[\"gone-"
                + database + "\",\"kept-" + database + "\"]}"), "glue:BatchDeleteConnection");
        send(user, "glue", "AWSGlue.BatchDeleteConnection", "1.1", "{\"ConnectionNameList\":[\"gone-" + database
                + "\"]}").statusCode(200);
    }

    /**
     * A Glue database's creation is checked on the catalog and the database its {@code DatabaseInput.Name} names, and
     * a connection's tags on the connection its {@code ConnectionInput.Name} names, the resource they go on.
     */
    @Test
    void aGlueCreateIsCheckedOnWhatItsInputNames() {
        String database = "res_db_" + suffix();
        String connection = "res-conn-" + suffix();
        String glueArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT + ":";
        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        cleanup.register(() -> glue("DeleteConnection", "{\"ConnectionName\":\"" + connection + "\"}"));

        User user = user("res-glue-create");
        user.policy(allowOn("glue:CreateDatabase", glueArn + "catalog") + ","
                + allowOn("glue:CreateDatabase", glueArn + "database/" + database));
        refusedJson(send(user, "glue", "AWSGlue.CreateDatabase", "1.1",
                "{\"DatabaseInput\":{\"Name\":\"" + database + "_other\"}}"), "glue:CreateDatabase");
        send(user, "glue", "AWSGlue.CreateDatabase", "1.1", "{\"DatabaseInput\":{\"Name\":\"" + database + "\"}}")
                .statusCode(200);

        String create = "{\"ConnectionInput\":{\"Name\":\"" + connection + "\",\"ConnectionType\":\"JDBC\","
                + "\"ConnectionProperties\":{\"JDBC_CONNECTION_URL\":\"jdbc:postgresql://db:5432/app\"}},"
                + "\"Tags\":{\"team\":\"data\"}}";
        user.policy(allowOn("glue:CreateConnection", "*") + "," + allowOn("glue:TagResource", "*")
                + ",{\"Effect\":\"Deny\",\"Action\":\"glue:TagResource\",\"Resource\":\"" + glueArn + "connection/"
                + connection + "\"}");
        refusedJson(send(user, "glue", "AWSGlue.CreateConnection", "1.1", create), "glue:TagResource");
        user.policy(allowOn("glue:CreateConnection", "*") + ","
                + allowOn("glue:TagResource", glueArn + "connection/" + connection));
        send(user, "glue", "AWSGlue.CreateConnection", "1.1", create).statusCode(200);
    }

    /** A Glue workflow run is checked on the workflow its {@code Name} names. */
    @Test
    void aGlueWorkflowRunIsCheckedOnItsWorkflow() {
        String workflow = "res-wf-" + suffix();
        User user = user("res-glue-run");
        user.policy(allowOn("glue:GetWorkflowRun", "arn:aws:glue:" + REGION + ":" + ACCOUNT + ":workflow/" + workflow));
        refusedJson(send(user, "glue", "AWSGlue.GetWorkflowRun", "1.1",
                "{\"Name\":\"" + workflow + "-other\",\"RunId\":\"wr_0\"}"), "glue:GetWorkflowRun");
        send(user, "glue", "AWSGlue.GetWorkflowRun", "1.1", "{\"Name\":\"" + workflow + "\",\"RunId\":\"wr_0\"}")
                .body(not(containsString("AccessDeniedException")));
    }

    /**
     * A CloudWatch alarm is checked on the ARN CloudWatch mints for it, {@code alarm:<name>}: a grant on one alarm lets
     * the caller create it and not another, and a deny on one alarm refuses a request whose list names it, while the
     * same request naming another alarm goes through.
     */
    @Test
    void aCloudWatchAlarmIsCheckedOnTheArnCloudWatchGivesIt() {
        String alarm = "res-alarm-" + suffix();
        String other = alarm + "-other";
        String alarmArn = "arn:aws:cloudwatch:" + REGION + ":" + ACCOUNT + ":alarm:" + alarm;
        cleanup.register(() -> admin("monitoring").formParam("Action", "DeleteAlarms").formParam("Version", "2010-08-01")
                .formParam("AlarmNames.member.1", alarm).formParam("AlarmNames.member.2", other).post("/"));
        User user = user("res-cw-alarm");
        user.policy(allowOn("cloudwatch:PutMetricAlarm", alarmArn));
        putMetricAlarm(user.query("monitoring", "PutMetricAlarm"), alarm).statusCode(200);
        refused(putMetricAlarm(user.query("monitoring", "PutMetricAlarm"), other), "cloudwatch:PutMetricAlarm");

        putMetricAlarm(admin("monitoring").formParam("Action", "PutMetricAlarm"), other).statusCode(200);
        user.policy(allowOn("cloudwatch:DisableAlarmActions", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"cloudwatch:DisableAlarmActions\",\"Resource\":\"" + alarmArn + "\"}");
        refused(user.query("monitoring", "DisableAlarmActions").formParam("Version", "2010-08-01")
                .formParam("AlarmNames.member.1", other).formParam("AlarmNames.member.2", alarm).post("/").then(),
                "cloudwatch:DisableAlarmActions");
        user.query("monitoring", "DisableAlarmActions").formParam("Version", "2010-08-01")
                .formParam("AlarmNames.member.1", other).post("/").then().statusCode(200);
    }

    /**
     * A CloudWatch dashboard is checked on its ARN, which has no Region, as AWS gives it and CloudWatch mints it, so a
     * grant on one dashboard lets the caller write and read it and not another.
     */
    @Test
    void aCloudWatchDashboardIsCheckedOnItsArnWithoutARegion() {
        String dashboard = "res-dash-" + suffix();
        cleanup.register(() -> admin("monitoring").formParam("Action", "DeleteDashboards")
                .formParam("Version", "2010-08-01").formParam("DashboardNames.member.1", dashboard).post("/"));
        User user = user("res-cw-dash");
        user.policy(allowOn("cloudwatch:PutDashboard", "arn:aws:cloudwatch::" + ACCOUNT + ":dashboard/" + dashboard)
                + "," + allowOn("cloudwatch:GetDashboard", "arn:aws:cloudwatch::" + ACCOUNT + ":dashboard/" + dashboard));
        putDashboard(user, dashboard).statusCode(200);
        refused(putDashboard(user, dashboard + "-other"), "cloudwatch:PutDashboard");
        user.query("monitoring", "GetDashboard").formParam("Version", "2010-08-01").formParam("DashboardName", dashboard)
                .post("/").then().statusCode(200).body(containsString(":dashboard/" + dashboard));
    }

    private static ValidatableResponse putMetricAlarm(RequestSpecification request, String name) {
        return request.formParam("Version", "2010-08-01").formParam("AlarmName", name).formParam("Namespace", "Res")
                .formParam("MetricName", "Requests").formParam("Statistic", "Sum").formParam("Period", "60")
                .formParam("EvaluationPeriods", "1").formParam("Threshold", "1")
                .formParam("ComparisonOperator", "GreaterThanThreshold").post("/").then();
    }

    private static ValidatableResponse putDashboard(User user, String name) {
        return user.query("monitoring", "PutDashboard").formParam("Version", "2010-08-01")
                .formParam("DashboardName", name).formParam("DashboardBody", "{\"widgets\":[]}").post("/").then();
    }

    /**
     * An AWS Config rule is checked on the ARN Config stores it under, which ends in the id Config minted for it and
     * not in its name, so a grant on that ARN lets the caller act on the rule a request names by name, and not on
     * another.
     */
    @Test
    void aConfigRuleIsCheckedOnTheArnConfigStoresItUnder() {
        String rule = "res-rule-" + suffix();
        config("PutConfigRule", "{\"ConfigRule\":{\"ConfigRuleName\":\"" + rule + "\",\"Source\":{\"Owner\":\"AWS\","
                + "\"SourceIdentifier\":\"S3_BUCKET_VERSIONING_ENABLED\"}}}").statusCode(200);
        cleanup.register(() -> config("DeleteConfigRule", "{\"ConfigRuleName\":\"" + rule + "\"}"));
        String arn = config("DescribeConfigRules", "{\"ConfigRuleNames\":[\"" + rule + "\"]}").statusCode(200)
                .extract().jsonPath().getString("ConfigRules[0].ConfigRuleArn");
        assertTrue(arn.startsWith("arn:aws:config:" + REGION + ":" + ACCOUNT + ":config-rule/config-rule-"), arn);

        User user = user("res-config-rule");
        user.policy(allowOn("config:GetComplianceDetailsByConfigRule", arn));
        send(user, "config", "StarlingDoveService.GetComplianceDetailsByConfigRule", "1.1",
                "{\"ConfigRuleName\":\"" + rule + "\"}").statusCode(200);
        refusedJson(send(user, "config", "StarlingDoveService.GetComplianceDetailsByConfigRule", "1.1",
                "{\"ConfigRuleName\":\"" + rule + "-other\"}"), "config:GetComplianceDetailsByConfigRule");
    }

    /**
     * A PutConfigRule naming one rule by its id and another by its name updates the rule its id names, as the
     * PutConfigRule reference lets an update name its rule by id, so the rule it is checked on is the one it changes:
     * a grant on the first rule does not let the caller change the second.
     */
    @Test
    void aConfigRulePutUpdatesTheRuleItsIdNames() {
        String first = configRule("res-rule-a-" + suffix());
        String second = configRule("res-rule-b-" + suffix());
        JsonNode firstRule = describeConfigRule(first);
        User user = user("res-config-put");
        user.policy(allowOn("config:PutConfigRule", firstRule.path("ConfigRuleArn").asString()));

        send(user, "config", "StarlingDoveService.PutConfigRule", "1.1", "{\"ConfigRule\":{\"ConfigRuleId\":\""
                + firstRule.path("ConfigRuleId").asString() + "\",\"ConfigRuleName\":\"" + second + "\","
                + "\"Description\":\"changed\",\"Source\":{\"Owner\":\"AWS\","
                + "\"SourceIdentifier\":\"S3_BUCKET_VERSIONING_ENABLED\"}}}").statusCode(200);
        assertEquals("changed", describeConfigRule(first).path("Description").asString());
        assertTrue(!"changed".equals(describeConfigRule(second).path("Description").asString()));
    }

    /** A put that gives no ARN and no id updates the rule of its name, so it is checked on that one. */
    @Test
    void aConfigRulePutByNameIsCheckedOnTheRuleItUpdates() {
        String put = "config:PutConfigRule";
        String rule = configRule("res-rule-n-" + suffix());
        String arn = describeConfigRule(rule).path("ConfigRuleArn").asString();
        User user = user("res-config-name");

        user.policy(allowOn(put, "*") + "," + denyOn(put, arn));
        refusedJson(putConfigRule(user, "\"ConfigRuleName\":\"" + rule + "\""), put);
        refusedJson(putConfigRule(user, "\"ConfigRuleId\":\"\",\"ConfigRuleName\":\"" + rule + "\""), put);
        putConfigRule(user, "\"ConfigRuleId\":\" \",\"ConfigRuleName\":\"" + rule + "\"").statusCode(400);
        assertTrue(!"changed".equals(describeConfigRule(rule).path("Description").asString()));
        String made = "res-rule-m-" + suffix();
        cleanup.register(() -> config("DeleteConfigRule", "{\"ConfigRuleName\":\"" + made + "\"}"));
        putConfigRule(user, "\"ConfigRuleName\":\"" + made + "\"").statusCode(200);

        user.policy(allowOn(put, arn));
        putConfigRule(user, "\"ConfigRuleName\":\"" + rule + "\"").statusCode(200);
        assertEquals("changed", describeConfigRule(rule).path("Description").asString());
        refusedJson(putConfigRule(user, "\"ConfigRuleName\":\"" + made + "\""), put);
        refusedJson(putConfigRule(user, "\"ConfigRuleName\":\"" + made + "-new\""), put);
    }

    private static ValidatableResponse putConfigRule(User user, String named) {
        return send(user, "config", "StarlingDoveService.PutConfigRule", "1.1", "{\"ConfigRule\":{" + named
                + ",\"Description\":\"changed\",\"Source\":{\"Owner\":\"AWS\","
                + "\"SourceIdentifier\":\"S3_BUCKET_VERSIONING_ENABLED\"}}}");
    }

    /** An evaluation runs the rules its request lists by name: it is checked on each of them, or with none on any. */
    @Test
    void configRulesAreEvaluatedOnlyByWhoMayEvaluateEachOfThem() {
        String start = "config:StartConfigRulesEvaluation";
        String first = configRule("res-eval-a-" + suffix());
        String second = configRule("res-eval-b-" + suffix());
        String arn = describeConfigRule(first).path("ConfigRuleArn").asString();
        String both = "\"" + first + "\",\"" + second + "\"";
        User user = user("res-config-eval");

        user.policy(allowOn(start, arn));
        evaluate(user, "\"" + first + "\"").statusCode(200);
        refusedJson(evaluate(user, both), start);
        refusedJson(evaluate(user, ""), start);
        user.policy(allowOn(start, "*") + "," + denyOn(start, arn));
        refusedJson(evaluate(user, both), start);
        evaluate(user, "\"" + second + "\"").statusCode(200);
    }

    /** A rule's remediation is changed, read and deleted by the rule's name, and checked on the ARN it has. */
    @Test
    void aRemediationIsCheckedOnTheArnConfigStoresItUnder() {
        String put = "config:PutRemediationConfigurations";
        String describe = "config:DescribeRemediationConfigurations";
        String delete = "config:DeleteRemediationConfiguration";
        String first = configRule("res-remedy-a-" + suffix());
        String second = configRule("res-remedy-b-" + suffix());
        config("PutRemediationConfigurations", remediations(first, second)).statusCode(200);
        cleanup.register(() -> config("DeleteRemediationConfiguration", "{\"ConfigRuleName\":\"" + second + "\"}"));
        String arn = config("DescribeRemediationConfigurations", "{\"ConfigRuleNames\":[\"" + first + "\"]}")
                .statusCode(200).extract().jsonPath().getString("RemediationConfigurations[0].Arn");
        User user = user("res-config-remedy");

        user.policy(String.join(",", allowOn(put, "*"), allowOn(describe, "*"), allowOn(delete, "*"),
                denyOn("config:*", arn)));
        refusedJson(remedy(user, "PutRemediationConfigurations", remediations(second, first)), put);
        refusedJson(remedy(user, "DescribeRemediationConfigurations", "{\"ConfigRuleNames\":[\"" + first + "\"]}"),
                describe);
        refusedJson(remedy(user, "DeleteRemediationConfiguration", "{\"ConfigRuleName\":\"" + first + "\"}"), delete);
        remedy(user, "PutRemediationConfigurations", remediations(second)).statusCode(200);

        user.policy(String.join(",", allowOn(put, arn), allowOn(describe, arn), allowOn(delete, arn)));
        refusedJson(remedy(user, "PutRemediationConfigurations", remediations(second)), put);
        remedy(user, "PutRemediationConfigurations", remediations(first)).statusCode(200);
        remedy(user, "DescribeRemediationConfigurations", "{\"ConfigRuleNames\":[\"" + first + "\"]}").statusCode(200);
        remedy(user, "DeleteRemediationConfiguration", "{\"ConfigRuleName\":\"" + first + "\"}").statusCode(200);
        refusedJson(remedy(user, "PutRemediationConfigurations", remediations(first)), put);
    }

    private static String remediations(String... rules) {
        return "{\"RemediationConfigurations\":[" + Stream.of(rules).map(rule -> "{\"ConfigRuleName\":\"" + rule
                + "\",\"TargetType\":\"SSM_DOCUMENT\",\"TargetId\":\"AWS-RestartEC2Instance\"}")
                .collect(Collectors.joining(",")) + "]}";
    }

    private static ValidatableResponse remedy(User user, String operation, String body) {
        return send(user, "config", "StarlingDoveService." + operation, "1.1", body);
    }

    private static ValidatableResponse evaluate(User user, String rules) {
        return send(user, "config", "StarlingDoveService.StartConfigRulesEvaluation", "1.1",
                "{\"ConfigRuleNames\":[" + rules + "]}");
    }

    /**
     * An AWS Config aggregation authorization is checked on the ARN Config gives it, in the caller's account with the
     * account and Region it authorizes in its path, so a grant on that ARN lets the caller put it and not another, and
     * a deny on it keeps it.
     */
    @Test
    void aConfigAggregationAuthorizationIsCheckedOnTheArnConfigGivesIt() {
        String region = "eu-west-" + (1 + (int) (System.nanoTime() % 3));
        cleanup.register(() -> config("DeleteAggregationAuthorization",
                "{\"AuthorizedAccountId\":\"111122223333\",\"AuthorizedAwsRegion\":\"" + region + "\"}"));
        User user = user("res-config-aggregation");
        user.policy(allowOn("config:PutAggregationAuthorization", "arn:aws:config:" + REGION + ":" + ACCOUNT
                + ":aggregation-authorization/111122223333/" + region));
        String arn = send(user, "config", "StarlingDoveService.PutAggregationAuthorization", "1.1",
                "{\"AuthorizedAccountId\":\"111122223333\",\"AuthorizedAwsRegion\":\"" + region + "\"}")
                .statusCode(200).extract().jsonPath().getString("AggregationAuthorization.AggregationAuthorizationArn");
        assertEquals("arn:aws:config:" + REGION + ":" + ACCOUNT + ":aggregation-authorization/111122223333/" + region,
                arn);
        refusedJson(send(user, "config", "StarlingDoveService.PutAggregationAuthorization", "1.1",
                "{\"AuthorizedAccountId\":\"444455556666\",\"AuthorizedAwsRegion\":\"" + region + "\"}"),
                "config:PutAggregationAuthorization");
        String delete = "config:DeleteAggregationAuthorization";
        String body = "{\"AuthorizedAccountId\":\"111122223333\",\"AuthorizedAwsRegion\":\"" + region + "\"}";
        user.policy(allowOn(delete, "*") + "," + denyOn(delete, arn));
        refusedJson(send(user, "config", "StarlingDoveService.DeleteAggregationAuthorization", "1.1", body), delete);
        user.policy(allowOn(delete, arn));
        send(user, "config", "StarlingDoveService.DeleteAggregationAuthorization", "1.1", body).statusCode(200);
    }

    /**
     * An AWS Config recorder put is checked on the recorder its ConfigurationRecorder structure names, the ARN Config
     * stores it under, so a grant on that ARN lets the caller update it, and a grant on another refuses it.
     */
    @Test
    void aConfigRecorderPutIsCheckedOnTheRecorderItsStructureNames() {
        String role = "arn:aws:iam::" + ACCOUNT + ":role/res-config-role";
        String body = "{\"ConfigurationRecorder\":{\"name\":\"default\",\"roleARN\":\"" + role + "\"}}";
        config("PutConfigurationRecorder", body).statusCode(200);
        cleanup.register(() -> config("DeleteConfigurationRecorder", "{\"ConfigurationRecorderName\":\"default\"}"));
        String arn = config("DescribeConfigurationRecorders", "{}").statusCode(200).extract().jsonPath()
                .getString("ConfigurationRecorders[0].arn");
        User user = user("res-config-recorder");
        user.policy(allowOn("config:PutConfigurationRecorder", arn) + "," + allowOn("iam:PassRole", role));
        send(user, "config", "StarlingDoveService.PutConfigurationRecorder", "1.1", body).statusCode(200);
        user.policy(allowOn("config:PutConfigurationRecorder", arn + "0") + "," + allowOn("iam:PassRole", role));
        refusedJson(send(user, "config", "StarlingDoveService.PutConfigurationRecorder", "1.1", body),
                "config:PutConfigurationRecorder");
    }

    /** A config rule of the name, created as the admin and deleted after the test; its name. */
    private String configRule(String name) {
        config("PutConfigRule", "{\"ConfigRule\":{\"ConfigRuleName\":\"" + name + "\",\"Source\":{\"Owner\":\"AWS\","
                + "\"SourceIdentifier\":\"S3_BUCKET_VERSIONING_ENABLED\"}}}").statusCode(200);
        cleanup.register(() -> config("DeleteConfigRule", "{\"ConfigRuleName\":\"" + name + "\"}"));
        return name;
    }

    private static JsonNode describeConfigRule(String name) {
        try {
            return JacksonConfig.jsonMapper().readTree(config("DescribeConfigRules", "{\"ConfigRuleNames\":[\"" + name
                    + "\"]}").statusCode(200).extract().asString()).path("ConfigRules").path(0);
        } catch (JacksonException e) {
            throw new UncheckedIOException(JacksonExceptions.asIOException(e));
        }
    }

    /**
     * An AWS Config conformance pack is checked on the ARN Config stores it under, its name followed by the id Config
     * minted for it, so a grant on that ARN lets the caller update the pack, and a pack Config holds none of is checked
     * on its name with the id open.
     */
    @Test
    void aConfigConformancePackIsCheckedOnTheArnConfigStoresItUnder() {
        String pack = "res-pack-" + suffix();
        String body = "\",\"TemplateS3Uri\":\"s3://templates/pack.yaml\"}";
        config("PutConformancePack", "{\"ConformancePackName\":\"" + pack + body).statusCode(200);
        cleanup.register(() -> config("DeleteConformancePack", "{\"ConformancePackName\":\"" + pack + "\"}"));
        String arn = config("DescribeConformancePacks", "{\"ConformancePackNames\":[\"" + pack + "\"]}")
                .statusCode(200).extract().jsonPath().getString("ConformancePackDetails[0].ConformancePackArn");

        User user = user("res-config-pack");
        user.policy(allowOn("config:PutConformancePack", arn));
        send(user, "config", "StarlingDoveService.PutConformancePack", "1.1",
                "{\"ConformancePackName\":\"" + pack + body).statusCode(200);
        refusedJson(send(user, "config", "StarlingDoveService.PutConformancePack", "1.1",
                "{\"ConformancePackName\":\"" + pack + "-other" + body), "config:PutConformancePack");
    }

    private static ValidatableResponse config(String operation, String body) {
        return adminJson("config", "StarlingDoveService." + operation).body(body).post("/").then();
    }

    /**
     * A DMS subnet group a request names by its identifier is checked on the ARN that identifier gives,
     * {@code arn:aws:dms:<region>:<account>:subgrp:<identifier>}, so a grant on the subnet groups' pattern lets the
     * request reach DMS, which answers that the group does not exist, and a grant on another type's refuses it.
     */
    @Test
    void aDmsSubnetGroupIsCheckedOnTheFormatTheReferenceGivesIt() {
        String body = "{\"ReplicationSubnetGroupIdentifier\":\"res-dms-missing-" + suffix() + "\"}";
        User user = user("res-dms");
        user.policy(allowOn("dms:DeleteReplicationSubnetGroup", "arn:aws:dms:" + REGION + ":" + ACCOUNT + ":subgrp:*"));
        send(user, "dms", "AmazonDMSv20160101.DeleteReplicationSubnetGroup", "1.1", body).statusCode(400)
                .body(containsString("ResourceNotFoundFault"));
        user.policy(allowOn("dms:DeleteReplicationSubnetGroup", "arn:aws:dms:" + REGION + ":" + ACCOUNT + ":rep:*"));
        refusedJson(send(user, "dms", "AmazonDMSv20160101.DeleteReplicationSubnetGroup", "1.1", body),
                "dms:DeleteReplicationSubnetGroup");
    }

    /**
     * A recovery point a request names by its ARN is checked on that ARN, the account in the place the AWS Backup
     * Developer Guide gives it: a grant on one recovery point's ARN lets the caller describe that one and not another.
     */
    @Test
    void aBackupRecoveryPointIsCheckedOnTheArnItsRequestNames() {
        String vault = "res-backup-" + suffix();
        admin("backup").contentType("application/json").body("{}").put("/backup-vaults/" + vault).then()
                .statusCode(200);
        cleanup.register(() -> admin("backup").delete("/backup-vaults/" + vault));
        List<String> jobs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            jobs.add(admin("backup").contentType("application/json").body("""
                    {"BackupVaultName":"%s","IamRoleArn":"arn:aws:iam::%s:role/backup",
                     "ResourceArn":"arn:aws:dynamodb:%s:%s:table/res-backup-%d"}""".formatted(vault, ACCOUNT, REGION,
                    ACCOUNT, i)).put("/backup-jobs").then().statusCode(200).extract().path("BackupJobId"));
        }
        List<String> arns = new ArrayList<>();
        for (String job : jobs) {
            String arn = await().atMost(Duration.ofSeconds(10)).until(
                    () -> admin("backup").get("/backup-jobs/" + job).then().statusCode(200).extract()
                            .<String>path("RecoveryPointArn"),
                    found -> found != null && !found.isEmpty());
            cleanup.register(() -> admin("backup").delete("/backup-vaults/" + vault + "/recovery-points/" + arn));
            arns.add(arn);
        }
        User user = user("res-backup-point");
        user.policy(allowOn("backup:DescribeRecoveryPoint", arns.get(0)));
        refused(user.rest("backup").get("/backup-vaults/" + vault + "/recovery-points/" + arns.get(1)).then(),
                "backup:DescribeRecoveryPoint");
        user.rest("backup").get("/backup-vaults/" + vault + "/recovery-points/" + arns.get(0)).then().statusCode(200)
                .body("RecoveryPointArn", equalTo(arns.get(0)));
    }

    /**
     * A DMS endpoint a request names by its ARN is checked on that ARN, the format the DMS User Guide gives it: a grant
     * on one endpoint's ARN lets the caller delete that endpoint and not another.
     */
    @Test
    void aDmsEndpointIsCheckedOnTheArnItsRequestNames() {
        String[] arns = new String[2];
        for (int i = 0; i < 2; i++) {
            String body = "{\"EndpointIdentifier\":\"res-dms-" + i + "-" + suffix()
                    + "\",\"EndpointType\":\"source\",\"EngineName\":\"mysql\"}";
            String arn = adminJson("dms", "AmazonDMSv20160101.CreateEndpoint").body(body).post("/").then()
                    .statusCode(200).extract().path("Endpoint.EndpointArn");
            cleanup.register(() -> adminJson("dms", "AmazonDMSv20160101.DeleteEndpoint")
                    .body("{\"EndpointArn\":\"" + arn + "\"}").post("/"));
            arns[i] = arn;
        }
        User user = user("res-dms-endpoint");
        user.policy(allowOn("dms:DeleteEndpoint", arns[0]));
        refusedJson(send(user, "dms", "AmazonDMSv20160101.DeleteEndpoint", "1.1",
                "{\"EndpointArn\":\"" + arns[1] + "\"}"), "dms:DeleteEndpoint");
        send(user, "dms", "AmazonDMSv20160101.DeleteEndpoint", "1.1", "{\"EndpointArn\":\"" + arns[0] + "\"}")
                .statusCode(200);
    }

    /**
     * DMS stores a subnet group's identifier in lower case, the identifier its ARN ends in, so a create naming the
     * group in another case is checked on that lower-case ARN: a grant on it lets the caller create the group.
     */
    @Test
    void aDmsSubnetGroupCreatedInAnotherCaseIsCheckedOnItsStoredArn() {
        String id = "res-dms-group-" + suffix();
        cleanup.register(() -> adminJson("dms", "AmazonDMSv20160101.DeleteReplicationSubnetGroup")
                .body("{\"ReplicationSubnetGroupIdentifier\":\"" + id + "\"}").post("/"));
        User user = user("res-dms-group");
        user.policy(allowOn("dms:CreateReplicationSubnetGroup",
                "arn:aws:dms:" + REGION + ":" + ACCOUNT + ":subgrp:" + id));
        send(user, "dms", "AmazonDMSv20160101.CreateReplicationSubnetGroup", "1.1",
                "{\"ReplicationSubnetGroupIdentifier\":\"" + id.toUpperCase(Locale.ROOT)
                        + "\",\"ReplicationSubnetGroupDescription\":\"case\",\"SubnetIds\":[\""
                        + Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT) + "\",\""
                        + Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT) + "\"]}")
                .statusCode(200);
    }

    /**
     * AWS answers a DMS create with an ARN ending in an id DMS mints, not in the identifier the request gives it, so
     * the instance a create makes is checked with that id open ({@code rep:*}): a grant naming the identifier does
     * not cover the create, and a grant on the instances' pattern does.
     */
    @Test
    void aDmsCreateIsCheckedOnTheInstanceWithItsMintedIdOpen() {
        String id = "res-dms-made-" + suffix();
        String body = "{\"ReplicationInstanceIdentifier\":\"" + id
                + "\",\"ReplicationInstanceClass\":\"dms.t3.micro\"}";
        String prefix = "arn:aws:dms:" + REGION + ":" + ACCOUNT + ":";
        // The instance goes into the default subnet group, which the create is checked on too.
        String group = allowOn("dms:CreateReplicationInstance", prefix + "subgrp:default");
        User user = user("res-dms-made");
        user.policy(allowOn("dms:CreateReplicationInstance", prefix + "rep:" + id) + "," + group);
        refusedJson(send(user, "dms", "AmazonDMSv20160101.CreateReplicationInstance", "1.1", body),
                "dms:CreateReplicationInstance");
        user.policy(allowOn("dms:CreateReplicationInstance", prefix + "rep:*") + "," + group);
        String arn = send(user, "dms", "AmazonDMSv20160101.CreateReplicationInstance", "1.1", body).statusCode(200)
                .extract().path("ReplicationInstance.ReplicationInstanceArn");
        cleanup.register(() -> adminJson("dms", "AmazonDMSv20160101.DeleteReplicationInstance")
                .body("{\"ReplicationInstanceArn\":\"" + arn + "\"}").post("/"));
    }

    /**
     * AWS answers a {@code CreateReplicationTask} with a task ARN ending in an id DMS mints, so the tags it carries are
     * checked for tagging on the task with that id open ({@code task:*}): a grant to tag the task its identifier names
     * does not cover them, and a grant on the tasks' pattern does.
     */
    @Test
    void aDmsTaskCreatedWithTagsIsTaggedWithItsMintedIdOpen() {
        String suffix = suffix();
        String[] endpoints = new String[2];
        for (int i = 0; i < 2; i++) {
            String type = i == 0 ? "source" : "target";
            String arn = adminJson("dms", "AmazonDMSv20160101.CreateEndpoint")
                    .body("{\"EndpointIdentifier\":\"res-dms-" + type + "-" + suffix + "\",\"EndpointType\":\"" + type
                            + "\",\"EngineName\":\"mysql\"}")
                    .post("/").then().statusCode(200).extract().path("Endpoint.EndpointArn");
            cleanup.register(() -> adminJson("dms", "AmazonDMSv20160101.DeleteEndpoint")
                    .body("{\"EndpointArn\":\"" + arn + "\"}").post("/"));
            endpoints[i] = arn;
        }
        String instance = adminJson("dms", "AmazonDMSv20160101.CreateReplicationInstance")
                .body("{\"ReplicationInstanceIdentifier\":\"res-dms-task-rep-" + suffix
                        + "\",\"ReplicationInstanceClass\":\"dms.t3.micro\"}")
                .post("/").then().statusCode(200).extract().path("ReplicationInstance.ReplicationInstanceArn");
        cleanup.register(() -> adminJson("dms", "AmazonDMSv20160101.DeleteReplicationInstance")
                .body("{\"ReplicationInstanceArn\":\"" + instance + "\"}").post("/"));
        String id = "res-dms-task-" + suffix;
        String mappings = "{\"rules\":[{\"rule-type\":\"selection\",\"rule-id\":\"1\",\"rule-name\":\"1\","
                + "\"object-locator\":{\"schema-name\":\"%\",\"table-name\":\"%\"},\"rule-action\":\"include\"}]}";
        String body = "{\"ReplicationTaskIdentifier\":\"" + id + "\",\"SourceEndpointArn\":\"" + endpoints[0]
                + "\",\"TargetEndpointArn\":\"" + endpoints[1] + "\",\"ReplicationInstanceArn\":\"" + instance
                + "\",\"MigrationType\":\"full-load\",\"TableMappings\":\"" + mappings.replace("\"", "\\\"")
                + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}";
        String tasks = "arn:aws:dms:" + REGION + ":" + ACCOUNT + ":task:";
        User user = user("res-dms-task");
        user.policy(allowOn("dms:CreateReplicationTask", "*") + "," + allowOn("dms:AddTagsToResource", tasks + id));
        refusedJson(send(user, "dms", "AmazonDMSv20160101.CreateReplicationTask", "1.1", body),
                "dms:AddTagsToResource");
        user.policy(allowOn("dms:CreateReplicationTask", "*") + "," + allowOn("dms:AddTagsToResource", tasks + "*"));
        String task = send(user, "dms", "AmazonDMSv20160101.CreateReplicationTask", "1.1", body).statusCode(200)
                .extract().path("ReplicationTask.ReplicationTaskArn");
        cleanup.register(() -> adminJson("dms", "AmazonDMSv20160101.DeleteReplicationTask")
                .body("{\"ReplicationTaskArn\":\"" + task + "\"}").post("/"));
    }

    /**
     * A replication instance whose create names no subnet group goes into the account's {@code default} one, so the
     * create is checked on that group: a grant on the instances alone refuses it, and one on the default group too
     * lets it through.
     */
    @Test
    void aDmsCreateNamingNoSubnetGroupIsCheckedOnTheDefaultOne() {
        String body = "{\"ReplicationInstanceIdentifier\":\"res-dms-default-" + suffix()
                + "\",\"ReplicationInstanceClass\":\"dms.t3.micro\"}";
        String prefix = "arn:aws:dms:" + REGION + ":" + ACCOUNT + ":";
        User user = user("res-dms-default");
        user.policy(allowOn("dms:CreateReplicationInstance", prefix + "rep:*"));
        refusedJson(send(user, "dms", "AmazonDMSv20160101.CreateReplicationInstance", "1.1", body),
                "dms:CreateReplicationInstance");
        user.policy(allowOn("dms:CreateReplicationInstance", prefix + "rep:*") + ","
                + allowOn("dms:CreateReplicationInstance", prefix + "subgrp:default"));
        String arn = send(user, "dms", "AmazonDMSv20160101.CreateReplicationInstance", "1.1", body).statusCode(200)
                .extract().path("ReplicationInstance.ReplicationInstanceArn");
        cleanup.register(() -> adminJson("dms", "AmazonDMSv20160101.DeleteReplicationInstance")
                .body("{\"ReplicationInstanceArn\":\"" + arn + "\"}").post("/"));
    }

    /**
     * A replication instance a modify names by its ARN and by its identifier, unchanged, is checked on that ARN: DMS
     * finds the instance under the identifier, whose ARN ends in the id DMS minted, so a grant on the instance's ARN
     * lets the caller modify it.
     */
    @Test
    void aDmsReplicationInstanceNamedByItsIdentifierIsCheckedOnItsArn() {
        String id = "res-dms-rep-" + suffix();
        String arn = adminJson("dms", "AmazonDMSv20160101.CreateReplicationInstance")
                .body("{\"ReplicationInstanceIdentifier\":\"" + id
                        + "\",\"ReplicationInstanceClass\":\"dms.t3.micro\"}")
                .post("/").then().statusCode(200).extract().path("ReplicationInstance.ReplicationInstanceArn");
        cleanup.register(() -> adminJson("dms", "AmazonDMSv20160101.DeleteReplicationInstance")
                .body("{\"ReplicationInstanceArn\":\"" + arn + "\"}").post("/"));
        User user = user("res-dms-rep");
        user.policy(allowOn("dms:ModifyReplicationInstance", arn));
        send(user, "dms", "AmazonDMSv20160101.ModifyReplicationInstance", "1.1", "{\"ReplicationInstanceArn\":\""
                + arn + "\",\"ReplicationInstanceIdentifier\":\"" + id + "\",\"ApplyImmediately\":true}")
                .statusCode(200);
    }

    /**
     * An ElastiCache parameter group is checked on the ARN ElastiCache mints for it, {@code parametergroup:<name>}, so a
     * grant on one lets the caller create it and not another.
     */
    @Test
    void anElastiCacheParameterGroupIsCheckedOnTheArnItsNameGives() {
        String group = "res-pg-" + suffix();
        cleanup.register(() -> admin("elasticache").formParam("Action", "DeleteCacheParameterGroup")
                .formParam("Version", "2015-02-02").formParam("CacheParameterGroupName", group).post("/"));
        User user = user("res-elasticache");
        user.policy(allowOn("elasticache:CreateCacheParameterGroup",
                "arn:aws:elasticache:" + REGION + ":" + ACCOUNT + ":parametergroup:" + group));
        createCacheParameterGroup(user, group).statusCode(200);
        refused(createCacheParameterGroup(user, group + "-other"), "elasticache:CreateCacheParameterGroup");
    }

    /**
     * An ElastiCache user group's change is checked on each user it adds or removes too, so a deny scoped to one user
     * refuses a change that adds that user, and not one that adds another.
     */
    @Test
    void anElastiCacheUserGroupChangeIsCheckedOnTheUsersItAdds() {
        User user = user("res-elasticache-users");
        user.policy(allowOn("elasticache:ModifyUserGroup", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"elasticache:ModifyUserGroup\",\"Resource\":\"arn:aws:elasticache:" + REGION + ":" + ACCOUNT
                + ":user:res-denied\"}");
        refused(user.query("elasticache", "ModifyUserGroup").formParam("Version", "2015-02-02")
                .formParam("UserGroupId", "res-group").formParam("UserIdsToAdd.member.1", "res-denied").post("/")
                .then(), "elasticache:ModifyUserGroup");
        user.query("elasticache", "ModifyUserGroup").formParam("Version", "2015-02-02")
                .formParam("UserGroupId", "res-group").formParam("UserIdsToAdd.member.1", "res-other").post("/")
                .then().body(not(containsString("not authorized to perform")));
    }

    private static ValidatableResponse createCacheParameterGroup(User user, String name) {
        return user.query("elasticache", "CreateCacheParameterGroup").formParam("Version", "2015-02-02")
                .formParam("CacheParameterGroupName", name).formParam("CacheParameterGroupFamily", "redis7")
                .formParam("Description", "res").post("/").then();
    }

    /**
     * An Identity Store user is checked on the identity store and on the user its id names, so a grant on both lets the
     * caller read that user and not another.
     */
    @Test
    void anIdentityStoreUserIsCheckedOnItsStoreAndItself() {
        String store = "d-1234567890";
        String allowed = identityStoreUser(store);
        String other = identityStoreUser(store);
        User user = user("res-identitystore");
        user.policy(allowOn("identitystore:DescribeUser", "arn:aws:identitystore::" + ACCOUNT + ":identitystore/" + store)
                + "," + allowOn("identitystore:DescribeUser", "arn:aws:identitystore:::user/" + allowed));
        send(user, "identitystore", "AWSIdentityStore.DescribeUser", "1.1",
                "{\"IdentityStoreId\":\"" + store + "\",\"UserId\":\"" + allowed + "\"}").statusCode(200);
        refusedJson(send(user, "identitystore", "AWSIdentityStore.DescribeUser", "1.1",
                "{\"IdentityStoreId\":\"" + store + "\",\"UserId\":\"" + other + "\"}"),
                "identitystore:DescribeUser");
    }

    /**
     * An organization's identity store is the management account's, and takes no resource-based policy, so a member
     * account's caller reads it on its own grant alone, on the store's ARN, whether the request names the store by its
     * id or by that ARN; a grant on another store reads neither way.
     */
    @Test
    void aMemberAccountReadsItsOrganizationsIdentityStoreOnItsOwnGrant() {
        OrganizationsFixture organizations = new OrganizationsFixture();
        organizations.request(ACCOUNT, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}").post("/").then()
                .statusCode(200);
        cleanup.register(organizations::cleanup);
        String account = organizations.createAccount(ACCOUNT, "res-store-" + suffix() + "@example.com", "Store");
        String arn = adminJson("identitystore", "AWSIdentityStore.ListIdentityStores").body("{}").post("/").then()
                .statusCode(200).extract().path("IdentityStores[0].IdentityStoreArn");
        String id = arn.substring(arn.lastIndexOf('/') + 1);
        User member = userIn(account, "res-store-member");
        String describe = "identitystore:DescribeIdentityStore";
        for (String store : List.of(id, arn)) {
            String body = "{\"IdentityStoreId\":\"" + store + "\"}";
            member.policy(allowOn(describe, arn));
            send(member, "identitystore", "AWSIdentityStore.DescribeIdentityStore", "1.1", body).statusCode(200)
                    .body("IdentityStoreArn", equalTo(arn));
            member.policy(allowOn(describe, arn + "0"));
            refusedJson(send(member, "identitystore", "AWSIdentityStore.DescribeIdentityStore", "1.1", body), describe);
        }
    }

    /**
     * An Identity Store membership is checked on its group and its user too, which the Service Authorization Reference
     * requires its actions on and its record holds, so a deny on one group refuses reading a membership of it and not
     * one of another group.
     */
    @Test
    void anIdentityStoreMembershipIsCheckedOnItsGroupAndItsUser() {
        String store = "d-1234567890";
        String member = identityStoreUser(store);
        String denied = identityStoreGroup(store, "res-denied-" + suffix());
        String inDenied = identityStoreMembership(store, denied, member);
        String inOther = identityStoreMembership(store, identityStoreGroup(store, "res-other-" + suffix()), member);
        User user = user("res-identitystore-membership");
        user.policy(allowOn("identitystore:DescribeGroupMembership", "*") + ","
                + denyOn("identitystore:DescribeGroupMembership", "arn:aws:identitystore:::group/" + denied));
        refusedJson(send(user, "identitystore", "AWSIdentityStore.DescribeGroupMembership", "1.1",
                "{\"IdentityStoreId\":\"" + store + "\",\"MembershipId\":\"" + inDenied + "\"}"),
                "identitystore:DescribeGroupMembership");
        send(user, "identitystore", "AWSIdentityStore.DescribeGroupMembership", "1.1",
                "{\"IdentityStoreId\":\"" + store + "\",\"MembershipId\":\"" + inOther + "\"}").statusCode(200);
    }

    /**
     * An Identity Store lookup is checked on what it finds, which the Service Authorization Reference requires it on:
     * {@code GetUserId} on the user its alternate identifier names, {@code GetGroupMembershipId} on the membership of
     * its group and member, so a deny on one refuses that lookup and not another's.
     */
    @Test
    void anIdentityStoreLookupIsCheckedOnWhatItFinds() {
        String store = "d-1234567890";
        String deniedName = "res-denied-" + suffix();
        String denied = identityStoreUser(store, deniedName);
        String otherName = "res-other-" + suffix();
        String other = identityStoreUser(store, otherName);
        String group = identityStoreGroup(store, "res-group-" + suffix());
        String deniedMembership = identityStoreMembership(store, group, denied);
        identityStoreMembership(store, group, other);
        User user = user("res-identitystore-lookup");
        String membershipArn = "arn:aws:identitystore:::membership/" + deniedMembership;
        user.policy(allowOn("identitystore:GetUserId", "*") + "," + allowOn("identitystore:GetGroupMembershipId", "*")
                + "," + denyOn("identitystore:GetUserId", "arn:aws:identitystore:::user/" + denied) + ","
                + denyOn("identitystore:GetGroupMembershipId", membershipArn));
        refusedJson(getUserId(user, store, deniedName), "identitystore:GetUserId");
        getUserId(user, store, otherName).statusCode(200).body("UserId", equalTo(other));
        refusedJson(getGroupMembershipId(user, store, group, denied), "identitystore:GetGroupMembershipId");
        getGroupMembershipId(user, store, group, other).statusCode(200);
    }

    private static ValidatableResponse getUserId(User user, String store, String userName) {
        return send(user, "identitystore", "AWSIdentityStore.GetUserId", "1.1", "{\"IdentityStoreId\":\"" + store
                + "\",\"AlternateIdentifier\":{\"UniqueAttribute\":{\"AttributePath\":\"userName\","
                + "\"AttributeValue\":\"" + userName + "\"}}}");
    }

    private static ValidatableResponse getGroupMembershipId(User user, String store, String group, String member) {
        return send(user, "identitystore", "AWSIdentityStore.GetGroupMembershipId", "1.1", "{\"IdentityStoreId\":\""
                + store + "\",\"GroupId\":\"" + group + "\",\"MemberId\":{\"UserId\":\"" + member + "\"}}");
    }

    /** A group of the identity store, created as the admin and deleted after the test; its id. */
    private String identityStoreGroup(String store, String displayName) {
        String groupId = adminJson("identitystore", "AWSIdentityStore.CreateGroup")
                .body("{\"IdentityStoreId\":\"" + store + "\",\"DisplayName\":\"" + displayName + "\"}")
                .post("/").then().statusCode(200).extract().path("GroupId");
        cleanup.register(() -> adminJson("identitystore", "AWSIdentityStore.DeleteGroup")
                .body("{\"IdentityStoreId\":\"" + store + "\",\"GroupId\":\"" + groupId + "\"}").post("/"));
        return groupId;
    }

    /** The membership of a user in a group of the identity store, created as the admin; its id. */
    private String identityStoreMembership(String store, String group, String member) {
        return adminJson("identitystore", "AWSIdentityStore.CreateGroupMembership")
                .body("{\"IdentityStoreId\":\"" + store + "\",\"GroupId\":\"" + group + "\",\"MemberId\":{"
                        + "\"UserId\":\"" + member + "\"}}")
                .post("/").then().statusCode(200).extract().path("MembershipId");
    }

    /** A user of the identity store, created as the admin and deleted after the test; its id. */
    private String identityStoreUser(String store) {
        return identityStoreUser(store, "res-" + suffix());
    }

    /** A user of the identity store of that name, created as the admin and deleted after the test; its id. */
    private String identityStoreUser(String store, String userName) {
        String userId = adminJson("identitystore", "AWSIdentityStore.CreateUser")
                .body("{\"IdentityStoreId\":\"" + store + "\",\"UserName\":\"" + userName + "\","
                        + "\"DisplayName\":\"Res\"}")
                .post("/").then().statusCode(200).extract().path("UserId");
        cleanup.register(() -> adminJson("identitystore", "AWSIdentityStore.DeleteUser")
                .body("{\"IdentityStoreId\":\"" + store + "\",\"UserId\":\"" + userId + "\"}").post("/"));
        return userId;
    }

    /**
     * A MemoryDB ACL is checked on the ARN its name gives, {@code acl/<name>}, the one MemoryDB mints, so a grant on one
     * lets the caller describe it and not another.
     */
    @Test
    void aMemoryDbAclIsCheckedOnTheArnItsNameGives() {
        String acl = "res-acl-" + suffix();
        adminJson("memorydb", "AmazonMemoryDB.CreateACL")
                .body("{\"ACLName\":\"" + acl + "\",\"UserNames\":[]}").post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("memorydb", "AmazonMemoryDB.DeleteACL")
                .body("{\"ACLName\":\"" + acl + "\"}").post("/"));
        User user = user("res-memorydb");
        user.policy(allowOn("memorydb:DescribeAcls", "arn:aws:memorydb:" + REGION + ":" + ACCOUNT + ":acl/" + acl));
        send(user, "memorydb", "AmazonMemoryDB.DescribeACLs", "1.1", "{\"ACLName\":\"" + acl + "\"}")
                .statusCode(200);
        refusedJson(send(user, "memorydb", "AmazonMemoryDB.DescribeACLs", "1.1",
                "{\"ACLName\":\"" + acl + "-other\"}"), "memorydb:DescribeAcls");
    }

    /**
     * A Route 53 Resolver firewall domain list is checked on the ARN its id gives, {@code firewall-domain-list/<id>},
     * the one Route 53 Resolver mints, so a grant on one lets the caller read it and not another.
     */
    @Test
    void aRoute53ResolverDomainListIsCheckedOnTheArnItsIdGives() {
        String allowed = domainList("res-fdl-" + suffix());
        String other = domainList("res-fdl-other-" + suffix());
        User user = user("res-resolver");
        user.policy(allowOn("route53resolver:GetFirewallDomainList",
                "arn:aws:route53resolver:" + REGION + ":" + ACCOUNT + ":firewall-domain-list/" + allowed));
        send(user, "route53resolver", "Route53Resolver.GetFirewallDomainList", "1.1",
                "{\"FirewallDomainListId\":\"" + allowed + "\"}").statusCode(200);
        refusedJson(send(user, "route53resolver", "Route53Resolver.GetFirewallDomainList", "1.1",
                "{\"FirewallDomainListId\":\"" + other + "\"}"), "route53resolver:GetFirewallDomainList");
    }

    /**
     * A managed firewall domain list, which AWS owns, is checked on the ARN Route 53 Resolver gives it, so a grant on
     * the ARN ListFirewallDomainLists returns lets the caller read that list.
     */
    @Test
    void aManagedRoute53ResolverDomainListIsCheckedOnTheArnTheServiceGivesIt() {
        String id = adminJson("route53resolver", "Route53Resolver.ListFirewallDomainLists").body("{}").post("/")
                .then().statusCode(200).extract().path("FirewallDomainLists.find { it.ManagedOwnerName != null }.Id");
        String arn = adminJson("route53resolver", "Route53Resolver.ListFirewallDomainLists").body("{}").post("/")
                .then().statusCode(200).extract()
                .path("FirewallDomainLists.find { it.Id == '" + id + "' }.Arn");
        User user = user("res-resolver-managed");
        user.policy(allowOn("route53resolver:GetFirewallDomainList", arn));
        send(user, "route53resolver", "Route53Resolver.GetFirewallDomainList", "1.1",
                "{\"FirewallDomainListId\":\"" + id + "\"}").statusCode(200);
    }

    /** A rule association, read by its own id, is checked on the rule it associates. */
    @Test
    void aRoute53ResolverRuleAssociationIsCheckedOnItsRule() {
        String admin = auth(ACCOUNT, REGION, "route53resolver");
        String[] rules = new String[2];
        String[] associations = new String[2];
        for (int i = 0; i < 2; i++) {
            String name = "res-rule-" + suffix();
            String rule = Route53ResolverRequests.createRule(name, "SYSTEM", name + ".example.com", admin);
            String vpc = "\"VPCId\":\"vpc-default\",\"ResolverRuleId\":\"" + rule + "\"";
            rules[i] = rule;
            associations[i] = Route53ResolverRequests.call("AssociateResolverRule", "{" + vpc + "}", admin)
                    .statusCode(200).extract().path("ResolverRuleAssociation.Id");
            cleanup.register(() -> {
                Route53ResolverRequests.call(baseUri.getPort(), "DisassociateResolverRule", "{" + vpc + "}", admin);
                Route53ResolverRequests.call(baseUri.getPort(), "DeleteResolverRule",
                        "{\"ResolverRuleId\":\"" + rule + "\"}", admin);
            });
        }
        User user = user("res-resolver-association");
        user.policy(allowOn("route53resolver:GetResolverRuleAssociation",
                "arn:aws:route53resolver:" + REGION + ":" + ACCOUNT + ":resolver-rule/" + rules[0]));
        send(user, "route53resolver", "Route53Resolver.GetResolverRuleAssociation", "1.1",
                "{\"ResolverRuleAssociationId\":\"" + associations[0] + "\"}").statusCode(200);
        refusedJson(send(user, "route53resolver", "Route53Resolver.GetResolverRuleAssociation", "1.1",
                "{\"ResolverRuleAssociationId\":\"" + associations[1] + "\"}"),
                "route53resolver:GetResolverRuleAssociation");
    }

    /** A firewall domain list of the name, created as the admin and deleted after the test; its id. */
    private String domainList(String name) {
        String id = adminJson("route53resolver", "Route53Resolver.CreateFirewallDomainList")
                .body("{\"CreatorRequestId\":\"" + name + "\",\"Name\":\"" + name + "\"}")
                .post("/").then().statusCode(200).extract().path("FirewallDomainList.Id");
        cleanup.register(() -> adminJson("route53resolver", "Route53Resolver.DeleteFirewallDomainList")
                .body("{\"FirewallDomainListId\":\"" + id + "\"}").post("/"));
        return id;
    }

    /**
     * A WAF v2 update is checked on the web ACL its {@code Scope}, {@code Name} and {@code Id} name: a grant on one web
     * ACL's ARN updates it and refuses another. A tag call is checked on the resource its {@code ResourceARN} names, an
     * {@code aws:ResourceTag} condition reading the tags WAF v2 keeps on it.
     */
    @Test
    void aWafV2UpdateIsCheckedOnTheWebAclItNames() {
        JsonPath data = webAcl("data");
        JsonPath web = webAcl("web");
        User user = user("res-waf");
        String update = "wafv2:UpdateWebACL";
        user.policy(allowOn(update, data.getString("Summary.ARN")));
        wafV2(user, "UpdateWebACL", updateWebAcl(data)).statusCode(200);
        refusedJson(wafV2(user, "UpdateWebACL", updateWebAcl(web)), update);

        String tags = "wafv2:ListTagsForResource";
        user.policy(onTeam(tags));
        wafV2(user, "ListTagsForResource", "{\"ResourceARN\":\"" + data.getString("Summary.ARN") + "\"}")
                .statusCode(200);
        refusedJson(wafV2(user, "ListTagsForResource", "{\"ResourceARN\":\"" + web.getString("Summary.ARN") + "\"}"),
                tags);
    }

    /** GetWebACL reads the web ACL its {@code ARN} names, so it is checked on that one, whatever else it names. */
    @Test
    void aWafV2LookupByArnIsCheckedOnTheWebAclOfTheArn() {
        JsonPath data = webAcl("data");
        JsonPath web = webAcl("web");
        User user = user("res-waf-arn");
        String get = "wafv2:GetWebACL";
        user.policy(allowOn(get, data.getString("Summary.ARN")));
        wafV2(user, "GetWebACL", "{\"ARN\":\"" + data.getString("Summary.ARN") + "\"}").statusCode(200)
                .body("WebACL.Id", equalTo(data.getString("Summary.Id")));
        String other = "\"ARN\":\"" + web.getString("Summary.ARN") + "\"";
        refusedJson(wafV2(user, "GetWebACL", "{" + other + "}"), get);
        refusedJson(wafV2(user, "GetWebACL", "{" + webAclKey(data) + "," + other + "}"), get);
    }

    /** A regional web ACL allowing every request, tagged with the team, deleted afterwards; its summary. */
    private JsonPath webAcl(String team) {
        JsonPath acl = adminJson("wafv2", "AWSWAF_20190729.CreateWebACL").body("{\"Name\":\"res-waf-" + team + "-"
                        + suffix() + "\",\"Scope\":\"REGIONAL\",\"DefaultAction\":{\"Allow\":{}}," + WAF_VISIBILITY
                        + ",\"Tags\":" + teamTag(team) + "}")
                .post("/").then().statusCode(200).extract().jsonPath();
        cleanup.register(() -> {
            String lockToken = adminJson("wafv2", "AWSWAF_20190729.GetWebACL").body("{" + webAclKey(acl) + "}")
                    .post("/").then().extract().path("LockToken");
            adminJson("wafv2", "AWSWAF_20190729.DeleteWebACL")
                    .body("{" + webAclKey(acl) + ",\"LockToken\":\"" + lockToken + "\"}").post("/");
        });
        return acl;
    }

    /** An UpdateWebACL request for the web ACL of the summary, giving the lock token it was made with. */
    private static String updateWebAcl(JsonPath acl) {
        return "{" + webAclKey(acl) + ",\"LockToken\":\"" + acl.getString("Summary.LockToken") + "\","
                + "\"DefaultAction\":{\"Allow\":{}}," + WAF_VISIBILITY + "}";
    }

    /** The members naming the regional web ACL of the summary: its name, scope and id. */
    private static String webAclKey(JsonPath acl) {
        return "\"Name\":\"" + acl.getString("Summary.Name") + "\",\"Scope\":\"REGIONAL\",\"Id\":\""
                + acl.getString("Summary.Id") + "\"";
    }

    private static ValidatableResponse wafV2(User user, String action, String body) {
        return send(user, "wafv2", "AWSWAF_20190729." + action, "1.1", body);
    }

    /**
     * A SageMaker model is checked on the ARN its name gives, {@code model/<name>}, so a grant on one lets the request
     * reach SageMaker, which answers that the model does not exist, and the same grant refuses another.
     */
    @Test
    void aSageMakerModelIsCheckedOnTheArnItsNameGives() {
        String model = "res-model-" + suffix();
        User user = user("res-sagemaker");
        user.policy(allowOn("sagemaker:DescribeModel", "arn:aws:sagemaker:" + REGION + ":" + ACCOUNT + ":model/" + model));
        send(user, "sagemaker", "SageMaker.DescribeModel", "1.1", "{\"ModelName\":\"" + model + "\"}")
                .statusCode(400).body(containsString("Could not find model"));
        refusedJson(send(user, "sagemaker", "SageMaker.DescribeModel", "1.1",
                "{\"ModelName\":\"" + model + "-other\"}"), "sagemaker:DescribeModel");
    }

    /** A differently cased request name resolves to the same stored profile ARN for IAM before the handler acts. */
    @Test
    void aSageMakerProfileCaseAliasCannotBypassAnExplicitDeny() {
        String domainId = adminJson("sagemaker", "SageMaker.CreateDomain")
                .body("{\"DomainName\":\"res-domain-" + suffix() + "\",\"AuthMode\":\"IAM\","
                        + "\"DefaultUserSettings\":{}}")
                .post("/").then().statusCode(200).extract().path("DomainId");
        cleanup.register(() -> adminJson("sagemaker", "SageMaker.DeleteDomain")
                .body("{\"DomainId\":\"" + domainId + "\"}").post("/"));
        String name = "Alice-" + suffix();
        String alias = name.toLowerCase(Locale.ROOT);
        String arn = adminJson("sagemaker", "SageMaker.CreateUserProfile")
                .body("{\"DomainId\":\"" + domainId + "\",\"UserProfileName\":\"" + name + "\"}")
                .post("/").then().statusCode(200).extract().path("UserProfileArn");
        cleanup.register(() -> adminJson("sagemaker", "SageMaker.DeleteUserProfile")
                .body("{\"DomainId\":\"" + domainId + "\",\"UserProfileName\":\"" + name + "\"}")
                .post("/"));

        User user = user("res-sagemaker-profile-case");
        user.policy(allowOn("sagemaker:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"sagemaker:*\","
                + "\"Resource\":\"" + arn + "\"}");
        String nameRequest = "{\"DomainId\":\"" + domainId + "\",\"UserProfileName\":\"" + alias + "\"}";
        refusedJson(send(user, "sagemaker", "SageMaker.DescribeUserProfile", "1.1", nameRequest),
                "sagemaker:DescribeUserProfile");
        refusedJson(send(user, "sagemaker", "SageMaker.UpdateUserProfile", "1.1", nameRequest),
                "sagemaker:UpdateUserProfile");
        refusedJson(send(user, "sagemaker", "SageMaker.ListTags", "1.1",
                "{\"ResourceArn\":\"" + arn.replace(name, alias) + "\"}"), "sagemaker:ListTags");
        refusedJson(send(user, "sagemaker", "SageMaker.DeleteUserProfile", "1.1", nameRequest),
                "sagemaker:DeleteUserProfile");
        adminJson("sagemaker", "SageMaker.DescribeUserProfile").body(nameRequest)
                .post("/").then().statusCode(200);
    }

    /**
     * A SageMaker create that tags what it makes also needs {@code sagemaker:AddTags}, which the Service Reference
     * lists among CreateModel's authorized actions: a caller allowed the create alone is refused it with tags, and
     * one allowed AddTags too is not.
     */
    @Test
    void aTaggedSageMakerCreateAlsoNeedsAddTags() {
        String model = "res-tagged-model-" + suffix();
        String request = "{\"ModelName\":\"" + model + "\",\"ExecutionRoleArn\":\"arn:aws:iam::" + ACCOUNT
                + ":role/res-sagemaker-role\",\"PrimaryContainer\":{\"Image\":\"example/model:1\"},"
                + "\"Tags\":[{\"Key\":\"team\",\"Value\":\"a\"}]}";
        cleanup.register(() -> adminJson("sagemaker", "SageMaker.DeleteModel")
                .body("{\"ModelName\":\"" + model + "\"}").post("/"));
        User creator = user("res-sagemaker-create");
        creator.policy(allowOn("sagemaker:CreateModel", "*") + "," + allowOn("iam:PassRole", "*"));
        refusedJson(send(creator, "sagemaker", "SageMaker.CreateModel", "1.1", request), "sagemaker:AddTags");
        User tagger = user("res-sagemaker-tag");
        tagger.policy(allowOn("sagemaker:CreateModel", "*") + "," + allowOn("iam:PassRole", "*") + ","
                + allowOn("sagemaker:AddTags", "*"));
        send(tagger, "sagemaker", "SageMaker.CreateModel", "1.1", request)
                .body(not(containsString("not authorized to perform")));
    }

    /**
     * A tagged SageMaker CreateEndpoint needs {@code sagemaker:AddTags} on the endpoint it makes alone, not on the
     * endpoint configuration it runs: a caller allowed to tag the new endpoint creates it, one allowed to tag the
     * configuration alone is refused.
     */
    @Test
    void aTaggedSageMakerEndpointNeedsAddTagsOnTheEndpointAlone() {
        String endpoint = "res-tagged-endpoint-" + suffix();
        String config = "res-endpoint-config-" + suffix();
        String prefix = "arn:aws:sagemaker:" + REGION + ":" + ACCOUNT + ":";
        String request = "{\"EndpointName\":\"" + endpoint + "\",\"EndpointConfigName\":\"" + config + "\","
                + "\"Tags\":[{\"Key\":\"team\",\"Value\":\"a\"}]}";
        String create = allowOn("sagemaker:CreateEndpoint", prefix + "endpoint/" + endpoint) + ","
                + allowOn("sagemaker:CreateEndpoint", prefix + "endpoint-config/" + config);
        cleanup.register(() -> adminJson("sagemaker", "SageMaker.DeleteEndpoint")
                .body("{\"EndpointName\":\"" + endpoint + "\"}").post("/"));
        User endpointTagger = user("res-sagemaker-endpoint-tag");
        endpointTagger.policy(create + "," + allowOn("sagemaker:AddTags", prefix + "endpoint/" + endpoint));
        send(endpointTagger, "sagemaker", "SageMaker.CreateEndpoint", "1.1", request)
                .body(not(containsString("not authorized to perform")));
        User configTagger = user("res-sagemaker-config-tag");
        configTagger.policy(create + "," + allowOn("sagemaker:AddTags", prefix + "endpoint-config/" + config));
        refusedJson(send(configTagger, "sagemaker", "SageMaker.CreateEndpoint", "1.1", request), "sagemaker:AddTags");
    }

    /**
     * A Lightsail instance a request names by its name is checked on the ARN Lightsail stores for it, carrying the id
     * it mints ({@code Instance/<id>}), as the table asks the service to find it: a grant on one instance's ARN reboots
     * it and refuses another. An {@code aws:ResourceTag} condition reads the tags Lightsail keeps on the instance.
     */
    @Test
    void aLightsailInstanceIsCheckedOnTheArnLightsailStoresForItsName() {
        String data = lightsailInstance("data");
        String web = lightsailInstance("web");
        User user = user("res-lightsail");
        String reboot = "lightsail:RebootInstance";
        user.policy(allowOn(reboot, lightsailInstanceArn(data)));
        lightsail(user, "RebootInstance", "{\"instanceName\":\"" + data + "\"}").statusCode(200);
        refusedJson(lightsail(user, "RebootInstance", "{\"instanceName\":\"" + web + "\"}"), reboot);

        String stop = "lightsail:StopInstance";
        user.policy(onTeam(stop));
        lightsail(user, "StopInstance", "{\"instanceName\":\"" + data + "\"}").statusCode(200);
        refusedJson(lightsail(user, "StopInstance", "{\"instanceName\":\"" + web + "\"}"), stop);
    }

    /** A Lightsail instance tagged with the team, deleted afterwards; its name. */
    private String lightsailInstance(String team) {
        String name = "res-ls-" + team + "-" + suffix();
        adminJson("lightsail", "Lightsail_20161128.CreateInstances").body("{\"instanceNames\":[\"" + name + "\"],"
                        + "\"availabilityZone\":\"" + REGION + "a\",\"blueprintId\":\"ubuntu_22_04\","
                        + "\"bundleId\":\"nano_3_0\",\"tags\":[{\"key\":\"team\",\"value\":\"" + team + "\"}]}")
                .post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("lightsail", "Lightsail_20161128.DeleteInstance")
                .body("{\"instanceName\":\"" + name + "\"}").post("/"));
        return name;
    }

    /** The ARN Lightsail answers for the instance of the name. */
    private static String lightsailInstanceArn(String name) {
        return adminJson("lightsail", "Lightsail_20161128.GetInstance").body("{\"instanceName\":\"" + name + "\"}")
                .post("/").then().statusCode(200).extract().path("instance.arn");
    }

    private static ValidatableResponse lightsail(User user, String action, String body) {
        return send(user, "lightsail", "Lightsail_20161128." + action, "1.1", body);
    }

    /**
     * A Transcribe transcription job is checked on the ARN its name gives, {@code transcription-job/<name>}, so a grant
     * on one lets the request reach Transcribe, which answers that the job does not exist, and refuses another.
     */
    @Test
    void aTranscriptionJobIsCheckedOnTheArnItsNameGives() {
        String job = "res-job-" + suffix();
        User user = user("res-transcribe");
        user.policy(allowOn("transcribe:GetTranscriptionJob",
                "arn:aws:transcribe:" + REGION + ":" + ACCOUNT + ":transcription-job/" + job));
        send(user, "transcribe", "Transcribe.GetTranscriptionJob", "1.1", "{\"TranscriptionJobName\":\"" + job + "\"}")
                .statusCode(400).body(containsString("The requested job couldn't be found."));
        refusedJson(send(user, "transcribe", "Transcribe.GetTranscriptionJob", "1.1",
                "{\"TranscriptionJobName\":\"" + job + "-other\"}"), "transcribe:GetTranscriptionJob");
    }

    /**
     * A Transfer Family server is checked on the ARN its id gives, {@code server/<id>}, so a grant on one lets the
     * request reach the service, which answers that the server does not exist, and refuses another.
     */
    @Test
    void aTransferServerIsCheckedOnTheArnItsIdGives() {
        String server = "s-0123456789abcdef0";
        User user = user("res-transfer");
        user.policy(allowOn("transfer:DescribeServer", "arn:aws:transfer:" + REGION + ":" + ACCOUNT + ":server/" + server));
        send(user, "transfer", "TransferService.DescribeServer", "1.1", "{\"ServerId\":\"" + server + "\"}")
                .body(containsString("ResourceNotFoundException"));
        refusedJson(send(user, "transfer", "TransferService.DescribeServer", "1.1",
                "{\"ServerId\":\"s-0123456789abcdef1\"}"), "transfer:DescribeServer");
    }

    /**
     * An Organizations request naming an account or an OU by its id alone is checked on the ARN its organization holds
     * for it, which carries the organization's id beside the one the request gives
     * ({@code account/o-<organization>/<account>}): a grant on one account's ARN reads it and refuses another, and an
     * {@code aws:ResourceTag} condition reads the tags Organizations keeps on an OU. A member's request on an OU is
     * judged across accounts, refused on the member's own grant alone and allowed where the organization's resource
     * policy grants it too. The handshake inviting an account is the management account's, and the invitee is a party
     * to it: its own grant on the handshake reads it and declines it, whatever the organization's resource policy
     * says, and a grant of one of the two does not give the other.
     */
    @Test
    void anOrganizationsRequestIsCheckedOnTheResourceItsIdNames() {
        OrganizationsFixture organizations = new OrganizationsFixture();
        organizations.request(ORGANIZATION_OWNER, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}").post("/").then()
                .statusCode(200);
        cleanup.register(organizations::cleanup);
        String dev = organizations.createAccount(ORGANIZATION_OWNER, "res-dev-" + suffix() + "@example.com", "Dev");
        String ops = organizations.createAccount(ORGANIZATION_OWNER, "res-ops-" + suffix() + "@example.com", "Ops");
        String root = organizations.request(ORGANIZATION_OWNER, "ListRoots", "{}").post("/").then().statusCode(200)
                .extract().path("Roots[0].Id");
        JsonPath dataUnit = organizations.request(ORGANIZATION_OWNER, "CreateOrganizationalUnit",
                organizationalUnit(root, "data")).post("/").then().statusCode(200).extract().jsonPath();
        String data = dataUnit.getString("OrganizationalUnit.Id");
        String web = organizations.request(ORGANIZATION_OWNER, "CreateOrganizationalUnit", organizationalUnit(root,
                "web")).post("/").then().statusCode(200).extract().path("OrganizationalUnit.Id");
        String devArn = organizations.request(ORGANIZATION_OWNER, "DescribeAccount", "{\"AccountId\":\"" + dev + "\"}")
                .post("/").then().statusCode(200).extract().path("Account.Arn");

        User user = userIn(ORGANIZATION_OWNER, "res-org");
        String account = "organizations:DescribeAccount";
        user.policy(allowOn(account, devArn));
        organizations(user, "DescribeAccount", "{\"AccountId\":\"" + dev + "\"}").statusCode(200);
        refusedJson(organizations(user, "DescribeAccount", "{\"AccountId\":\"" + ops + "\"}"), account);
        String unit = "organizations:DescribeOrganizationalUnit";
        user.policy(onTeam(unit));
        organizations(user, "DescribeOrganizationalUnit", "{\"OrganizationalUnitId\":\"" + data + "\"}")
                .statusCode(200);
        refusedJson(organizations(user, "DescribeOrganizationalUnit", "{\"OrganizationalUnitId\":\"" + web + "\"}"),
                unit);

        User member = userIn(dev, "res-member");
        member.policy(allowOn(unit, "*"));
        refusedJson(organizations(member, "DescribeOrganizationalUnit", "{\"OrganizationalUnitId\":\"" + data + "\"}"),
                unit);
        organizations.request(ORGANIZATION_OWNER, "PutResourcePolicy",
                delegation(dev, unit, dataUnit.getString("OrganizationalUnit.Arn"))).post("/").then().statusCode(200);
        cleanup.register(() -> organizations.request(ORGANIZATION_OWNER, "DeleteResourcePolicy", "{}").post("/"));
        organizations(member, "DescribeOrganizationalUnit", "{\"OrganizationalUnitId\":\"" + data + "\"}")
                .statusCode(200);
        refusedJson(organizations(member, "DescribeOrganizationalUnit", "{\"OrganizationalUnitId\":\"" + web + "\"}"),
                unit);

        // AWS's delegation example names the policies it manages by an ARN of no organization.
        String describe = "organizations:DescribePolicy";
        String managed = "{\"PolicyId\":\"p-FullAWSAccess\"}";
        user.policy(allowOn(describe, ManagedPolicyArns.FULL_AWS_ACCESS));
        organizations(user, "DescribePolicy", managed).statusCode(200)
                .body("Policy.PolicySummary.Arn", equalTo(ManagedPolicyArns.FULL_AWS_ACCESS));
        user.policy(allowOn(describe, ManagedPolicyArns.SERVICE_CONTROL_POLICIES + "p-other"));
        refusedJson(organizations(user, "DescribePolicy", managed), describe);
        member.policy(allowOn(describe, "*"));
        refusedJson(organizations(member, "DescribePolicy", managed), describe);
        organizations.request(ORGANIZATION_OWNER, "PutResourcePolicy", delegation(dev, describe, ManagedPolicyArns.SERVICE_CONTROL_POLICIES + "*"))
                .post("/").then().statusCode(200);
        organizations(member, "DescribePolicy", managed).statusCode(200);
        organizations.request(ORGANIZATION_OWNER, "DeleteResourcePolicy", "{}").post("/").then().statusCode(200);
        refusedJson(organizations(member, "DescribePolicy", managed), describe);

        JsonPath invitation = organizations.request(ORGANIZATION_OWNER, "InviteAccountToOrganization",
                "{\"Target\":{\"Id\":\"" + INVITEE + "\",\"Type\":\"ACCOUNT\"}}").post("/").then().statusCode(200)
                .extract().jsonPath();
        String handshake = "{\"HandshakeId\":\"" + invitation.getString("Handshake.Id") + "\"}";
        cleanup.register(() -> organizations.request(ORGANIZATION_OWNER, "CancelHandshake", handshake).post("/"));
        User invitee = userIn(INVITEE, "res-invitee");
        String read = "organizations:DescribeHandshake";
        String decline = "organizations:DeclineHandshake";
        String handshakeArn = invitation.getString("Handshake.Arn");
        invitee.policy(allowOn(read, handshakeArn) + "," + allowOn(decline, handshakeArn + "0"));
        organizations(invitee, "DescribeHandshake", handshake).statusCode(200);
        refusedJson(organizations(invitee, "DeclineHandshake", handshake), decline);
        invitee.policy(allowOn(decline, handshakeArn));
        refusedJson(organizations(invitee, "DescribeHandshake", handshake), read);
        organizations(invitee, "DeclineHandshake", handshake).statusCode(200)
                .body("Handshake.State", equalTo("DECLINED"));
    }

    /**
     * The handshake inviting an account is read by that account's root and by no other account: it is the management
     * account's, the invitee being a party to it, so the invitee's own policies decide, which the root of its account
     * passes. An account the invitation does not name finds no handshake by its id, so Organizations itself refuses
     * its root, and a user of that account allowed everything, as it refuses any caller that is no party to one.
     */
    @Test
    void aHandshakeIsReadByTheRootOfTheAccountItInvitesAndByNoOtherAccount() {
        OrganizationsFixture organizations = new OrganizationsFixture();
        organizations.request(ORGANIZATION_OWNER, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}").post("/").then()
                .statusCode(200);
        cleanup.register(organizations::cleanup);
        String invitation = organizations.request(ORGANIZATION_OWNER, "InviteAccountToOrganization",
                "{\"Target\":{\"Id\":\"" + INVITEE + "\",\"Type\":\"ACCOUNT\"}}").post("/").then().statusCode(200)
                .extract().path("Handshake.Id");
        String handshake = "{\"HandshakeId\":\"" + invitation + "\"}";
        cleanup.register(() -> organizations.request(ORGANIZATION_OWNER, "CancelHandshake", handshake).post("/"));

        organizations.request(ORGANIZATION_OWNER, "DescribeHandshake", handshake).post("/").then().statusCode(200);
        organizations.request(INVITEE, "DescribeHandshake", handshake).post("/").then().statusCode(200)
                .body("Handshake.Id", equalTo(invitation));
        String notAParty = "You don't have permission to view this handshake.";
        organizations.request(BYSTANDER, "DescribeHandshake", handshake).post("/").then().statusCode(400)
                .body("__type", equalTo("AccessDeniedException")).body("message", equalTo(notAParty));
        User bystander = userIn(BYSTANDER, "res-bystander");
        bystander.policy(allowOn("organizations:*", "*"));
        organizations(bystander, "DescribeHandshake", handshake).statusCode(400)
                .body("__type", equalTo("AccessDeniedException")).body("message", equalTo(notAParty));
    }

    /**
     * The organization's resource policy is another account's policy on the handshake an invited account reads, so
     * its Allow naming a user of that account, or the account's root, grants the user nothing without the user's own
     * grant, whatever the user's other policies are, while a Deny in it refuses the user whatever its own grant says.
     * The root of the invited account is not a user: its own policies are unchecked, and a Deny naming a user does
     * not reach it.
     */
    @Test
    void anOrganizationsPolicyAloneDoesNotLetAnInviteeUserReadItsHandshake() {
        OrganizationsFixture organizations = new OrganizationsFixture();
        organizations.request(ORGANIZATION_OWNER, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}").post("/").then()
                .statusCode(200);
        cleanup.register(organizations::cleanup);
        JsonPath invitation = organizations.request(ORGANIZATION_OWNER, "InviteAccountToOrganization",
                "{\"Target\":{\"Id\":\"" + INVITEE + "\",\"Type\":\"ACCOUNT\"}}").post("/").then().statusCode(200)
                .extract().jsonPath();
        String handshake = "{\"HandshakeId\":\"" + invitation.getString("Handshake.Id") + "\"}";
        cleanup.register(() -> organizations.request(ORGANIZATION_OWNER, "CancelHandshake", handshake).post("/"));
        String handshakeArn = invitation.getString("Handshake.Arn");
        String read = "organizations:DescribeHandshake";
        User invitee = userIn(INVITEE, "res-policy-invitee");
        String inviteeArn = "arn:aws:iam::" + INVITEE + ":user/" + invitee.name();
        invitee.policy(allowOn("organizations:ListRoots", "*"));

        organizations.request(ORGANIZATION_OWNER, "PutResourcePolicy",
                organizationPolicy("Allow", inviteeArn, read, handshakeArn)).post("/").then().statusCode(200);
        cleanup.register(() -> organizations.request(ORGANIZATION_OWNER, "DeleteResourcePolicy", "{}").post("/"));
        refusedJson(organizations(invitee, "DescribeHandshake", handshake), read);
        organizations.request(ORGANIZATION_OWNER, "PutResourcePolicy", delegation(INVITEE, read, handshakeArn))
                .post("/").then().statusCode(200);
        refusedJson(organizations(invitee, "DescribeHandshake", handshake), read);

        invitee.policy(allowOn(read, handshakeArn));
        organizations(invitee, "DescribeHandshake", handshake).statusCode(200);
        organizations.request(ORGANIZATION_OWNER, "PutResourcePolicy",
                organizationPolicy("Allow", inviteeArn, read, handshakeArn)).post("/").then().statusCode(200);
        organizations(invitee, "DescribeHandshake", handshake).statusCode(200);

        organizations.request(ORGANIZATION_OWNER, "PutResourcePolicy",
                organizationPolicy("Deny", inviteeArn, read, handshakeArn)).post("/").then().statusCode(200);
        refusedJson(organizations(invitee, "DescribeHandshake", handshake), read);
        organizations.request(INVITEE, "DescribeHandshake", handshake).post("/").then().statusCode(200);
    }

    /** PutResourcePolicy's body: a delegation policy letting the account run the action on the resource. */
    private static String delegation(String account, String action, String resource) {
        return organizationPolicy("Allow", "arn:aws:iam::" + account + ":root", action, resource);
    }

    /** PutResourcePolicy's body: one statement of the effect, for the principal's ARN, on the action and resource. */
    private static String organizationPolicy(String effect, String principal, String action, String resource) {
        return "{\"Content\":\"{\\\"Version\\\":\\\"2012-10-17\\\",\\\"Statement\\\":[{\\\"Effect\\\":\\\"" + effect
                + "\\\",\\\"Principal\\\":{\\\"AWS\\\":\\\"" + principal + "\\\"},"
                + "\\\"Action\\\":\\\"" + action + "\\\",\\\"Resource\\\":\\\"" + resource + "\\\"}]}\"}";
    }

    /** CreateOrganizationalUnit's body: an OU under the parent, named and tagged after the team. */
    private static String organizationalUnit(String parent, String team) {
        return "{\"ParentId\":\"" + parent + "\",\"Name\":\"res-" + team + "\",\"Tags\":" + teamTag(team) + "}";
    }

    private static ValidatableResponse organizations(User user, String action, String body) {
        return send(user, "organizations", "AWSOrganizationsV20161128." + action, "1.1", body);
    }

    /**
     * An Athena query execution is checked on its workgroup in the Region it was started in, whichever Region the
     * request is sent to: a grant on another Region's workgroup of the same name does not reach it, a deny on its own
     * workgroup is not passed by through another Region, and a grant on its own workgroup lets the caller read it.
     */
    @Test
    void anAthenaQueryExecutionIsCheckedOnItsWorkgroupInTheRegionItRunsIn() {
        String id = adminJson("athena", "AmazonAthena.StartQueryExecution")
                .body("{\"QueryString\":\"DROP TABLE IF EXISTS no_such_table\",\"WorkGroup\":\"primary\"}")
                .post("/").then().statusCode(200).extract().path("QueryExecutionId");
        String other = "eu-west-1";
        String primary = ":" + ACCOUNT + ":workgroup/primary";
        String body = "{\"QueryExecutionId\":\"" + id + "\"}";
        User user = user("res-athena-execution");
        user.policy(allowOn("athena:GetQueryExecution", "arn:aws:athena:" + other + primary));
        refusedJson(getQueryExecutionIn(user, other, body), "athena:GetQueryExecution");
        user.policy(allowOn("athena:GetQueryExecution", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"athena:GetQueryExecution\",\"Resource\":\"arn:aws:athena:" + REGION + primary + "\"}");
        refusedJson(getQueryExecutionIn(user, other, body), "athena:GetQueryExecution");
        user.policy(allowOn("athena:GetQueryExecution", "arn:aws:athena:" + REGION + primary));
        send(user, "athena", "AmazonAthena.GetQueryExecution", "1.1", body).statusCode(200);
    }

    private static ValidatableResponse getQueryExecutionIn(User user, String region, String body) {
        return given().header("Authorization", auth(user.accessKeyId(), region, "athena"))
                .header("X-Amz-Target", "AmazonAthena.GetQueryExecution").contentType("application/x-amz-json-1.1")
                .body(body).post("/").then();
    }

    /**
     * An Athena named query is checked on the workgroup it runs in, which its request names only by the query's id, so a
     * grant on that workgroup lets the caller read it and a grant on another does not.
     */
    @Test
    void anAthenaNamedQueryIsCheckedOnTheWorkgroupItRunsIn() {
        String id = adminJson("athena", "AmazonAthena.CreateNamedQuery")
                .body("{\"Name\":\"res-" + suffix() + "\",\"Database\":\"db\",\"QueryString\":\"select 1\","
                        + "\"WorkGroup\":\"primary\"}")
                .post("/").then().statusCode(200).extract().path("NamedQueryId");
        cleanup.register(() -> adminJson("athena", "AmazonAthena.DeleteNamedQuery")
                .body("{\"NamedQueryId\":\"" + id + "\"}").post("/"));
        String workgroups = "arn:aws:athena:" + REGION + ":" + ACCOUNT + ":workgroup/";
        User user = user("res-athena");
        user.policy(allowOn("athena:GetNamedQuery", workgroups + "primary"));
        send(user, "athena", "AmazonAthena.GetNamedQuery", "1.1", "{\"NamedQueryId\":\"" + id + "\"}")
                .statusCode(200);
        user.policy(allowOn("athena:GetNamedQuery", workgroups + "reports"));
        refusedJson(send(user, "athena", "AmazonAthena.GetNamedQuery", "1.1", "{\"NamedQueryId\":\"" + id + "\"}"),
                "athena:GetNamedQuery");
    }

    /**
     * A batch of Athena named queries is checked on the workgroup each of them runs in: a deny on one workgroup, or a
     * grant on the other alone, refuses a batch with a query of it. An id Athena holds none of adds no workgroup, and a
     * batch of none but those is checked as one naming none.
     */
    @Test
    void aBatchOfAthenaNamedQueriesIsCheckedOnTheWorkgroupOfEach() {
        String group = "res-" + suffix();
        adminJson("athena", "AmazonAthena.CreateWorkGroup").body("{\"Name\":\"" + group + "\"}")
                .post("/").then().statusCode(200);
        cleanup.register(() -> adminJson("athena", "AmazonAthena.DeleteWorkGroup")
                .body("{\"WorkGroup\":\"" + group + "\",\"RecursiveDeleteOption\":true}").post("/"));
        String own = athenaNamedQuery(group);
        String primary = athenaNamedQuery("primary");
        String missing = UUID.randomUUID().toString();
        String batch = "athena:BatchGetNamedQuery";
        String workgroups = "arn:aws:athena:" + REGION + ":" + ACCOUNT + ":workgroup/";
        User user = user("res-athena-batch");

        user.policy(allowOn(batch, workgroups + group));
        batchGetNamedQuery(user, own, missing).statusCode(200).body("NamedQueries.NamedQueryId", contains(own))
                .body("UnprocessedNamedQueryIds.NamedQueryId", contains(missing));
        refusedJson(batchGetNamedQuery(user, primary), batch);
        refusedJson(batchGetNamedQuery(user, own, primary), batch);
        refusedJson(batchGetNamedQuery(user, missing), batch);

        user.policy(allowOn(batch, "*") + "," + denyOn(batch, workgroups + group));
        refusedJson(batchGetNamedQuery(user, own), batch);
        refusedJson(batchGetNamedQuery(user, primary, own), batch);
        batchGetNamedQuery(user, primary).statusCode(200).body("NamedQueries.NamedQueryId", contains(primary));
        batchGetNamedQuery(user, missing).statusCode(200).body("NamedQueries", empty());
    }

    private String athenaNamedQuery(String workgroup) {
        String id = adminJson("athena", "AmazonAthena.CreateNamedQuery")
                .body("{\"Name\":\"res-" + suffix() + "\",\"Database\":\"db\",\"QueryString\":\"select 1\","
                        + "\"WorkGroup\":\"" + workgroup + "\"}")
                .post("/").then().statusCode(200).extract().path("NamedQueryId");
        cleanup.register(() -> adminJson("athena", "AmazonAthena.DeleteNamedQuery")
                .body("{\"NamedQueryId\":\"" + id + "\"}").post("/"));
        return id;
    }

    private static ValidatableResponse batchGetNamedQuery(User user, String... ids) {
        return send(user, "athena", "AmazonAthena.BatchGetNamedQuery", "1.1",
                "{\"NamedQueryIds\":[\"" + String.join("\",\"", ids) + "\"]}");
    }

    /**
     * A Network Firewall request is checked on the firewall it names by its name or its ARN, the ARN Floci mints
     * ({@code firewall/<name>}): with no grant the read is refused, a grant on one firewall reads it and refuses
     * another, and a deny on one refuses it beside an allow on every resource. An {@code aws:ResourceTag} condition
     * reads the tags Network Firewall keeps on the firewall, and on the firewall policy a tag call names by its ARN.
     */
    @Test
    void aNetworkFirewallRequestIsCheckedOnTheFirewallItNames() {
        String policy = firewallPolicy("data");
        String otherPolicy = firewallPolicy("web");
        String tagged = networkFirewall(policy, "data");
        String other = networkFirewall(policy, "web");
        String firewalls = "arn:aws:network-firewall:" + REGION + ":" + ACCOUNT + ":firewall/";
        String describe = "network-firewall:DescribeFirewall";

        User user = user("res-nfw");
        user.policy(allowOn("network-firewall:ListFirewalls", "*"));
        refusedJson(describeFirewall(user, "{\"FirewallName\":\"" + tagged + "\"}"), describe);
        user.policy(allowOn(describe, firewalls + tagged));
        describeFirewall(user, "{\"FirewallName\":\"" + tagged + "\"}").statusCode(200);
        describeFirewall(user, "{\"FirewallArn\":\"" + firewalls + tagged + "\"}").statusCode(200);
        refusedJson(describeFirewall(user, "{\"FirewallName\":\"" + other + "\"}"), describe);
        refusedJson(describeFirewall(user, "{\"FirewallArn\":\"" + firewalls + other + "\"}"), describe);

        user.policy(allowOn(describe, "*") + "," + denyOn(describe, firewalls + tagged));
        refusedJson(describeFirewall(user, "{\"FirewallName\":\"" + tagged + "\"}"), describe);
        describeFirewall(user, "{\"FirewallName\":\"" + other + "\"}").statusCode(200);

        user.policy(onTeam(describe) + "," + onTeam("network-firewall:ListTagsForResource"));
        describeFirewall(user, "{\"FirewallName\":\"" + tagged + "\"}").statusCode(200);
        refusedJson(describeFirewall(user, "{\"FirewallName\":\"" + other + "\"}"), describe);
        send(user, "network-firewall", NFW_API + "ListTagsForResource", "1.0", "{\"ResourceArn\":\"" + policy + "\"}")
                .statusCode(200);
        refusedJson(send(user, "network-firewall", NFW_API + "ListTagsForResource", "1.0",
                "{\"ResourceArn\":\"" + otherPolicy + "\"}"), "network-firewall:ListTagsForResource");
    }

    /**
     * A Network Firewall rule group is checked on the ARN a request names it by, and one named by its name and type
     * on {@code *}, as the table reads it. A firewall a request makes is checked on the firewall policy it names as
     * well as on itself: a grant on every firewall alone refuses the create, and one on the policy beside it lets it
     * run, tagging the firewall it makes as a grant of {@code TagResource} lets it.
     */
    @Test
    void aNetworkFirewallRuleGroupIsCheckedOnItsArnAndACreateOnThePolicyItNames() {
        String edge = ruleGroup();
        String core = ruleGroup();
        String rules = "network-firewall:DescribeRuleGroup";
        User user = user("res-nfw-rules");
        user.policy(allowOn(rules, edge));
        describeRuleGroup(user, "{\"RuleGroupArn\":\"" + edge + "\"}").statusCode(200);
        refusedJson(describeRuleGroup(user, "{\"RuleGroupArn\":\"" + core + "\"}"), rules);
        refusedJson(describeRuleGroup(user, "{\"RuleGroupName\":\"" + edge.substring(edge.lastIndexOf('/') + 1)
                + "\",\"Type\":\"STATEFUL\"}"), rules);

        String policy = firewallPolicy("data");
        String firewalls = "arn:aws:network-firewall:" + REGION + ":" + ACCOUNT + ":firewall/";
        String create = "network-firewall:CreateFirewall";
        String name = deletedAfterwards("res-nfw-made-" + suffix());
        String request = firewallRequest(name, policy, teamTag("data"));
        String tagging = allowOn("network-firewall:TagResource", firewalls + "*");
        user.policy(allowOn(create, firewalls + "*") + "," + tagging);
        refusedJson(send(user, "network-firewall", NFW_API + "CreateFirewall", "1.0", request), create);
        user.policy(allowOn(create, firewalls + "*") + "," + allowOn(create, policy) + "," + tagging);
        send(user, "network-firewall", NFW_API + "CreateFirewall", "1.0", request).statusCode(200);
    }

    /**
     * Network Firewall's CreateRuleGroup is checked on the rule group its {@code Type} and {@code RuleGroupName} give,
     * and so are its tags: a grant on another name or on a stateless group of that name doesn't allow a stateful one.
     */
    @Test
    void aRuleGroupIsCreatedAndTaggedOnTheOneItsTypeNames() {
        User user = user("res-nfw-group");
        String create = "network-firewall:CreateRuleGroup";
        String tag = "network-firewall:TagResource";
        String name = "res-nfw-group-" + suffix();
        String groups = "arn:aws:network-firewall:" + REGION + ":" + ACCOUNT + ":";
        String stateful = groups + "stateful-rulegroup/" + name;
        String stateless = groups + "stateless-rulegroup/" + name;
        String request = "{\"RuleGroupName\":\"" + name + "\",\"Type\":\"STATEFUL\",\"Capacity\":10,\"Tags\":"
                + teamTag("blue") + "}";
        for (String other : List.of(stateful + "-other", stateless)) {
            user.policy(allowOn(create, other) + "," + allowOn(tag, "*"));
            refusedJson(send(user, "network-firewall", NFW_API + "CreateRuleGroup", "1.0", request), create);
            user.policy(allowOn(create, stateful) + "," + allowOn(tag, other));
            refusedJson(send(user, "network-firewall", NFW_API + "CreateRuleGroup", "1.0", request), tag);
        }
        user.policy(allowOn(create, stateful) + "," + allowOn(tag, stateful));
        cleanup.register(() -> adminJson("network-firewall", NFW_API + "DeleteRuleGroup", "1.0")
                .body("{\"RuleGroupArn\":\"" + stateful + "\"}").post("/"));
        send(user, "network-firewall", NFW_API + "CreateRuleGroup", "1.0", request).statusCode(200);
    }

    /** A Network Firewall stateful rule group, deleted afterwards; its ARN. */
    private String ruleGroup() {
        String arn = adminJson("network-firewall", NFW_API + "CreateRuleGroup", "1.0")
                .body("{\"RuleGroupName\":\"res-nfw-rules-" + suffix() + "\",\"Type\":\"STATEFUL\",\"Capacity\":10}")
                .post("/").then().statusCode(200).extract().path("RuleGroupResponse.RuleGroupArn");
        cleanup.register(() -> adminJson("network-firewall", NFW_API + "DeleteRuleGroup", "1.0")
                .body("{\"RuleGroupArn\":\"" + arn + "\"}").post("/"));
        return arn;
    }

    /** A Network Firewall firewall policy passing every packet, tagged with the team, deleted afterwards; its ARN. */
    private String firewallPolicy(String team) {
        String arn = adminJson("network-firewall", NFW_API + "CreateFirewallPolicy", "1.0")
                .body("{\"FirewallPolicyName\":\"res-nfw-policy-" + suffix() + "\",\"FirewallPolicy\":"
                        + "{\"StatelessDefaultActions\":[\"aws:pass\"],\"StatelessFragmentDefaultActions\":"
                        + "[\"aws:pass\"]},\"Tags\":" + teamTag(team) + "}")
                .post("/").then().statusCode(200).extract().path("FirewallPolicyResponse.FirewallPolicyArn");
        cleanup.register(() -> adminJson("network-firewall", NFW_API + "DeleteFirewallPolicy", "1.0")
                .body("{\"FirewallPolicyArn\":\"" + arn + "\"}").post("/"));
        return arn;
    }

    /** A firewall on the policy, tagged with the team, without delete protection, deleted afterwards; its name. */
    private String networkFirewall(String policy, String team) {
        String name = deletedAfterwards("res-nfw-" + suffix());
        adminJson("network-firewall", NFW_API + "CreateFirewall", "1.0")
                .body(firewallRequest(name, policy, teamTag(team))).post("/").then().statusCode(200);
        return name;
    }

    /** The name of a firewall, which is deleted afterwards if a request makes it. */
    private String deletedAfterwards(String name) {
        cleanup.register(() -> adminJson("network-firewall", NFW_API + "DeleteFirewall", "1.0")
                .body("{\"FirewallName\":\"" + name + "\"}").post("/"));
        return name;
    }

    /** A CreateFirewall request for a firewall of the name on the policy, without delete protection, with the tags. */
    private static String firewallRequest(String name, String policy, String tags) {
        return "{\"FirewallName\":\"" + name + "\",\"FirewallPolicyArn\":\"" + policy + "\",\"VpcId\":\"vpc-1\","
                + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-1\"}],\"DeleteProtection\":false,\"Tags\":" + tags + "}";
    }

    private static ValidatableResponse describeFirewall(User user, String body) {
        return send(user, "network-firewall", NFW_API + "DescribeFirewall", "1.0", body);
    }

    private static ValidatableResponse describeRuleGroup(User user, String body) {
        return send(user, "network-firewall", NFW_API + "DescribeRuleGroup", "1.0", body);
    }

    private static ValidatableResponse glue(String operation, String body) {
        return adminJson("glue", "AWSGlue." + operation).body(body).post("/").then();
    }

    private static ValidatableResponse glue(User user, String operation, String body) {
        return send(user, "glue", "AWSGlue." + operation, "1.1", body);
    }

    private static ValidatableResponse getTable(User user, String database, String table) {
        return send(user, "glue", "AWSGlue.GetTable", "1.1",
                "{\"DatabaseName\":\"" + database + "\",\"Name\":\"" + table + "\"}");
    }

    private static ValidatableResponse send(User user, String service, String target, String version, String body) {
        return user.json(service, target, version).body(body).post("/").then();
    }

    /** A Data Exports export of the name reading the cost and usage table, with an export ARN when one is given. */
    private static String export(String name, String exportArn) {
        return "{\"Name\":\"" + name + "\"," + (exportArn == null ? "" : "\"ExportArn\":\"" + exportArn + "\",")
                + "\"DataQuery\":{\"QueryStatement\":\"SELECT * FROM COST_AND_USAGE_REPORT\"},"
                + "\"DestinationConfigurations\":{\"S3Destination\":{\"S3Bucket\":\"" + REPORT_BUCKET + "\","
                + "\"S3Prefix\":\"out/\","
                + "\"S3Region\":\"" + REGION + "\",\"S3OutputConfigurations\":{\"Format\":\"PARQUET\",\"Compression\":"
                + "\"PARQUET\",\"OutputType\":\"CUSTOM\",\"Overwrite\":\"OVERWRITE_REPORT\"}}},"
                + "\"RefreshCadence\":{\"Frequency\":\"SYNCHRONOUS\"}}";
    }

    /** A JSON request signed as the root of {@code account}, which owns what it makes there. */
    private static RequestSpecification ownerJson(String account, String service, String target) {
        return given().header("Authorization", auth(account, REGION, service)).header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1");
    }

    private static RequestSpecification adminJson(String service, String target) {
        return adminJson(service, target, "1.1");
    }

    private static RequestSpecification adminJson(String service, String target, String version) {
        return admin(service).header("X-Amz-Target", target).contentType("application/x-amz-json-" + version);
    }

    private static ValidatableResponse describeDeliveryStream(User user, String name) {
        return user.json("firehose", "Firehose_20150804.DescribeDeliveryStream", "1.1")
                .body("{\"DeliveryStreamName\":\"" + name + "\"}").post("/").then();
    }

    private static ValidatableResponse describeIdentityPool(User user, String id) {
        return user.json("cognito-identity", "AWSCognitoIdentityService.DescribeIdentityPool", "1.1")
                .body("{\"IdentityPoolId\":\"" + id + "\"}").post("/").then();
    }

    private static ValidatableResponse cloudMap(User user, String operation, String id) {
        return user.json("servicediscovery", "Route53AutoNaming_v20170314." + operation, "1.1")
                .body("{\"Id\":\"" + id + "\"}").post("/").then();
    }

    private static ValidatableResponse describeCertificate(User user, String arn) {
        return user.json("acm", "CertificateManager.DescribeCertificate", "1.1")
                .body("{\"CertificateArn\":\"" + arn + "\"}").post("/").then();
    }

    private static ValidatableResponse codePipeline(User user, String operation, String body) {
        return user.json("codepipeline", "CodePipeline_20150709." + operation, "1.1").body(body).post("/").then();
    }

    /** A pipeline with a source and a build stage, the two stages CodePipeline requires. */
    private static String pipeline(String name) {
        return pipeline(name, null);
    }

    /** A CreatePipeline or UpdatePipeline body for the pipeline {@code name}, with the {@code tags} list if any. */
    private static String pipeline(String name, String tags) {
        return "{\"pipeline\":{\"name\":\"" + name + "\",\"roleArn\":\"arn:aws:iam::" + ACCOUNT + ":role/codepipeline-role\","
                + "\"artifactStore\":{\"type\":\"S3\",\"location\":\"codepipeline-artifacts\"},\"stages\":["
                + "{\"name\":\"Source\",\"actions\":[{\"name\":\"SourceAction\",\"actionTypeId\":{\"category\":\"Source\","
                + "\"owner\":\"AWS\",\"provider\":\"S3\",\"version\":\"1\"},\"runOrder\":1}]},"
                + "{\"name\":\"Build\",\"actions\":[{\"name\":\"BuildAction\",\"actionTypeId\":{\"category\":\"Build\","
                + "\"owner\":\"AWS\",\"provider\":\"CodeBuild\",\"version\":\"1\"},\"runOrder\":1}]}]}"
                + (tags == null ? "" : ",\"tags\":" + tags) + "}";
    }

    private static RequestSpecification tagged(RequestSpecification request) {
        return request.formParam("Tags.member.1.Key", "elbv2.k8s.aws/cluster").formParam("Tags.member.1.Value", "c");
    }

    private static ValidatableResponse modifyAttributes(User user, String arn) {
        return user.query("elasticloadbalancing", "ModifyTargetGroupAttributes").formParam("Version", "2015-12-01")
                .formParam("TargetGroupArn", arn).formParam("Attributes.member.1.Key", "deregistration_delay.timeout_seconds")
                .formParam("Attributes.member.1.Value", "30").post("/").then();
    }

    private static ValidatableResponse createTargetGroup(User user, String name) {
        return user.query("elasticloadbalancing", "CreateTargetGroup").formParam("Version", "2015-12-01")
                .formParam("Name", name).formParam("Protocol", "HTTP").formParam("Port", "80")
                .formParam("TargetType", "ip").formParam("VpcId", "vpc-0a1b2c3d4e5f60718").post("/").then();
    }

    private static ValidatableResponse createListener(User user) {
        return tagged(user.query("elasticloadbalancing", "CreateListener").formParam("Version", "2015-12-01")
                .formParam("LoadBalancerArn", ELB + "loadbalancer/app/res-none/0123456789abcdef")
                .formParam("Protocol", "HTTP").formParam("Port", "80")
                .formParam("DefaultActions.member.1.Type", "fixed-response")
                .formParam("DefaultActions.member.1.FixedResponseConfig.StatusCode", "200")).post("/").then();
    }

    private static ValidatableResponse createRule(User user) {
        return tagged(user.query("elasticloadbalancing", "CreateRule").formParam("Version", "2015-12-01")
                .formParam("ListenerArn", ELB + "listener/app/res-none/0123456789abcdef/0123456789abcdef")
                .formParam("Priority", "1").formParam("Conditions.member.1.Field", "path-pattern")
                .formParam("Conditions.member.1.Values.member.1", "/x")
                .formParam("Actions.member.1.Type", "fixed-response")
                .formParam("Actions.member.1.FixedResponseConfig.StatusCode", "200")).post("/").then();
    }

    private String createStateMachine(String name) {
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", name + "-role",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"lambda:*\",\"Resource\":\"*\"}]}");
        String arn = admin("states").header("X-Amz-Target", "AWSStepFunctions.CreateStateMachine")
                .contentType("application/x-amz-json-1.0")
                .body("{\"name\":\"" + name + "\",\"roleArn\":\"" + role + "\",\"definition\":\"" + PASS + "\"}")
                .post("/").then().statusCode(200).extract().path("stateMachineArn");
        cleanup.register(() -> admin("states").header("X-Amz-Target", "AWSStepFunctions.DeleteStateMachine")
                .contentType("application/x-amz-json-1.0").body("{\"stateMachineArn\":\"" + arn + "\"}").post("/"));
        return arn;
    }

    /**
     * A rule is checked with the literal strings its event pattern gives the event's fields, as {@code events:source}
     * and {@code events:detail-type}, and a rule's targets with their ARNs, as {@code events:TargetArn}, as the
     * EventBridge user guide gives them: a pattern leaving the source out names none, so a {@code Null} check
     * refuses it, and every source and every target ARN must be allowed.
     */
    @Test
    void anEventBridgeRuleIsCheckedWithItsPatternsSourcesAndItsTargetsArns() {
        User user = user("events-conditions");
        String rule = "conditions-" + suffix();
        cleanup.register(() -> admin("events").header("X-Amz-Target", "AWSEvents.DeleteRule")
                .contentType("application/x-amz-json-1.1").body("{\"Name\":\"" + rule + "\",\"Force\":true}")
                .post("/"));
        String sources = "{\"Effect\":\"Allow\",\"Action\":\"events:PutRule\",\"Resource\":\"*\",\"Condition\":{"
                + "\"Null\":{\"events:source\":\"false\"},\"ForAllValues:StringEquals\":{\"events:source\":"
                + "[\"aws.ec2\",\"aws.health\"]}}}";
        user.policy(sources);
        patternRule(user, rule, "{\"source\":[\"aws.ec2\"]}").statusCode(200);
        patternRule(user, rule, "{\"source\":[\"aws.ec2\",\"aws.health\"]}").statusCode(200);
        refusedJson(patternRule(user, rule, "{\"source\":[\"aws.ec2\",\"aws.s3\"]}"), "events:PutRule");
        refusedJson(patternRule(user, rule, "{\"detail-type\":[\"EC2 Instance State-change Notification\"]}"),
                "events:PutRule");

        // An explicit deny on one source holds against an allow of every rule.
        user.policy(allowOn("events:PutRule", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"events:PutRule\","
                + "\"Resource\":\"*\",\"Condition\":{\"ForAnyValue:StringEquals\":{\"events:source\":\"aws.s3\"}}}");
        patternRule(user, rule, "{\"source\":[\"aws.ec2\"]}").statusCode(200);
        refusedJson(patternRule(user, rule, "{\"source\":[\"aws.ec2\",\"aws.s3\"]}"), "events:PutRule");

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"events:PutRule\",\"Resource\":\"*\",\"Condition\":{"
                + "\"ForAllValues:StringEquals\":{\"events:detail-type\":"
                + "\"EC2 Instance State-change Notification\"}}}");
        patternRule(user, rule, "{\"source\":[\"aws.ec2\"],\"detail-type\":[\"EC2 Instance State-change "
                + "Notification\"]}").statusCode(200);
        refusedJson(patternRule(user, rule, "{\"detail-type\":[\"AWS API Call via CloudTrail\"]}"), "events:PutRule");

        String queue = "arn:aws:sqs:us-east-1:" + ACCOUNT + ":";
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"events:PutTargets\",\"Resource\":\"*\",\"Condition\":{"
                + "\"ForAllValues:ArnLike\":{\"events:TargetArn\":\"" + queue + "allowed-*\"}}}");
        targets(user, rule, queue + "allowed-a", queue + "allowed-b").statusCode(200);
        refusedJson(targets(user, rule, queue + "allowed-a", queue + "other"), "events:PutTargets");
    }

    /**
     * A publish is checked with each entry's source and detail type, as {@code events:source} and
     * {@code events:detail-type}, as the EventBridge user guide supplies them on {@code PutEvents}. Every entry must
     * be allowed, and a deny on one entry's source refuses the whole request. Each entry is checked on its own, as
     * AWS refuses each entry on its own, so a policy with a plain {@code StringEquals} holds for every entry, not only
     * the first.
     */
    @Test
    void anEventBridgePublishIsCheckedWithEachEntrysSourceAndDetailType() {
        User user = user("events-publish");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"events:PutEvents\",\"Resource\":\"*\",\"Condition\":{"
                + "\"ForAllValues:StringEquals\":{\"events:source\":\"com.example.store\","
                + "\"events:detail-type\":[\"orderCreated\",\"orderShipped\"]}}}");
        publish(user, "com.example.store", "orderCreated").statusCode(200);
        publish(user, "com.example.store", "orderCreated", "com.example.store", "orderShipped").statusCode(200);
        refusedJson(publish(user, "com.example.store", "orderCreated", "com.example.other", "orderCreated"),
                "events:PutEvents");
        refusedJson(publish(user, "com.example.store", "orderCancelled"), "events:PutEvents");

        user.policy(allowOn("events:PutEvents", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"events:PutEvents\","
                + "\"Resource\":\"*\",\"Condition\":{\"ForAnyValue:StringEquals\":{\"events:source\":"
                + "\"com.example.blocked\"}}}");
        publish(user, "com.example.store", "orderCreated").statusCode(200);
        refusedJson(publish(user, "com.example.store", "orderCreated", "com.example.blocked", "orderCreated"),
                "events:PutEvents");

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"events:PutEvents\",\"Resource\":\"*\",\"Condition\":{"
                + "\"StringEquals\":{\"events:source\":\"com.example.store\"}}}");
        publish(user, "com.example.store", "orderCreated", "com.example.store", "orderShipped").statusCode(200);
        refusedJson(publish(user, "com.example.store", "orderCreated", "com.example.other", "orderCreated"),
                "events:PutEvents");
        user.policy(allowOn("events:PutEvents", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"events:PutEvents\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"events:detail-type\":\"orderCancelled\"}}}");
        refusedJson(publish(user, "com.example.store", "orderCreated", "com.example.store", "orderCancelled"),
                "events:PutEvents");
        // An entry giving neither key reaches the handler, which answers for it, as any other does.
        user.json("events", "AWSEvents.PutEvents", "1.1").body("{\"Entries\":[{\"Source\":\"com.example.store\","
                + "\"DetailType\":\"orderCreated\",\"Detail\":\"{}\"},{\"Detail\":\"{}\"}]}").post("/").then()
                .statusCode(200).body("FailedEntryCount", equalTo(1));
    }

    /** An entry's source is checked on the bus that entry goes to, not on the bus of another entry. */
    @Test
    void anEventIsCheckedWithItsSourceOnTheBusItGoesTo() {
        String bus = "res-bus-" + suffix();
        admin("events").header("X-Amz-Target", "AWSEvents.CreateEventBus").contentType("application/x-amz-json-1.1")
                .body("{\"Name\":\"" + bus + "\"}").post("/").then().statusCode(200);
        cleanup.register(() -> admin("events").header("X-Amz-Target", "AWSEvents.DeleteEventBus")
                .contentType("application/x-amz-json-1.1").body("{\"Name\":\"" + bus + "\"}").post("/"));
        User user = user("events-each-bus");
        user.policy(allowSource("event-bus/" + bus, "com.example.store") + ","
                + allowSource("event-bus/default", "com.example.other"));

        String own = event("com.example.store", bus);
        String byDefault = "{\"Source\":\"com.example.other\",\"DetailType\":\"made\",\"Detail\":\"{}\"}";
        putEntries(user, own, byDefault).statusCode(200).body("FailedEntryCount", equalTo(0));
        putEntries(user, byDefault, own).statusCode(200).body("FailedEntryCount", equalTo(0));
        refusedJson(putEntries(user, own, event("com.example.other", bus)), "events:PutEvents");
        refusedJson(putEntries(user, byDefault, own, event("com.example.store", "default")), "events:PutEvents");
    }

    private static String allowSource(String bus, String source) {
        return "{\"Effect\":\"Allow\",\"Action\":\"events:PutEvents\",\"Resource\":\"" + EVENTS + bus
                + "\",\"Condition\":{\"StringEquals\":{\"events:source\":\"" + source + "\"}}}";
    }

    private static String event(String source, String bus) {
        return "{\"Source\":\"" + source + "\",\"DetailType\":\"made\",\"Detail\":\"{}\",\"EventBusName\":\"" + bus
                + "\"}";
    }

    private static ValidatableResponse putEntries(User user, String... entries) {
        return user.json("events", "AWSEvents.PutEvents", "1.1")
                .body("{\"Entries\":[" + String.join(",", entries) + "]}").post("/").then();
    }

    /** {@code PutEvents} of an entry on the default bus for each source and detail type pair, as {@code user}. */
    private static ValidatableResponse publish(User user, String... pairs) {
        StringBuilder entries = new StringBuilder();
        for (int i = 0; i < pairs.length; i += 2) {
            entries.append(i == 0 ? "" : ",").append("{\"Source\":\"").append(pairs[i]).append("\",\"DetailType\":\"")
                    .append(pairs[i + 1]).append("\",\"Detail\":\"{}\"}");
        }
        return user.json("events", "AWSEvents.PutEvents", "1.1").body("{\"Entries\":[" + entries + "]}").post("/")
                .then();
    }

    /** {@code PutRule} of a rule of the name on the default bus with the event pattern, as {@code user}. */
    private static ValidatableResponse patternRule(User user, String name, String pattern) {
        return user.json("events", "AWSEvents.PutRule", "1.1").body("{\"Name\":\"" + name + "\",\"EventPattern\":\""
                + pattern.replace("\"", "\\\"") + "\"}").post("/").then();
    }

    /** {@code PutTargets} of one target for each ARN on the rule, as {@code user}. */
    private static ValidatableResponse targets(User user, String rule, String... arns) {
        StringBuilder targets = new StringBuilder();
        for (int i = 0; i < arns.length; i++) {
            targets.append(i == 0 ? "" : ",").append("{\"Id\":\"t").append(i).append("\",\"Arn\":\"").append(arns[i])
                    .append("\"}");
        }
        return user.json("events", "AWSEvents.PutTargets", "1.1").body("{\"Rule\":\"" + rule + "\",\"Targets\":["
                + targets + "]}").post("/").then();
    }

    /** Puts a rule of the name on the bus {@code bus} names, a JSON member or none, and gives its ARN. */
    private String putRule(String name, String bus) {
        String arn = admin("events").header("X-Amz-Target", "AWSEvents.PutRule").contentType("application/x-amz-json-1.1")
                .body("{\"Name\":\"" + name + "\",\"ScheduleExpression\":\"rate(1 hour)\"" + bus + "}")
                .post("/").then().statusCode(200).extract().path("RuleArn");
        cleanup.register(() -> admin("events").header("X-Amz-Target", "AWSEvents.DeleteRule")
                .contentType("application/x-amz-json-1.1").body("{\"Name\":\"" + name + "\"" + bus + "}").post("/"));
        return arn;
    }

    private static ValidatableResponse describeByName(User user, String operation, String name) {
        return user.json("events", "AWSEvents." + operation, "1.1").body("{\"Name\":\"" + name + "\"}").post("/").then();
    }

    private static ValidatableResponse describeRule(User user, String name, String bus) {
        return user.json("events", "AWSEvents.DescribeRule", "1.1").body("{\"Name\":\"" + name + "\"" + bus + "}")
                .post("/").then();
    }

    /** Publishes an event for each of {@code buses}, the bus of its entry as a JSON member or none. */
    private static ValidatableResponse putEvents(User user, String... buses) {
        StringBuilder entries = new StringBuilder();
        for (String bus : buses) {
            entries.append(entries.isEmpty() ? "" : ",")
                    .append("{\"Source\":\"res.test\",\"DetailType\":\"t\",\"Detail\":\"{}\"").append(bus).append('}');
        }
        return user.json("events", "AWSEvents.PutEvents", "1.1").body("{\"Entries\":[" + entries + "]}")
                .post("/").then();
    }

    private String createEventBusV2(String name) throws IOException {
        String arn = CBOR_MAPPER.readTree(admin("events").header("smithy-protocol", "rpc-v2-cbor")
                .contentType("application/cbor").accept("application/cbor")
                .body(CBOR_MAPPER.writeValueAsBytes(Map.of("Name", name)))
                .post("/service/AWSEventsV2/operation/CreateEventBus").then().statusCode(200).extract().asByteArray())
                .path("EventBusArn").asString();
        cleanup.register(() -> deleteEventBusV2(arn));
        return arn;
    }

    private static void deleteEventBusV2(String arn) {
        try {
            admin("events").header("smithy-protocol", "rpc-v2-cbor").contentType("application/cbor")
                    .accept("application/cbor").body(CBOR_MAPPER.writeValueAsBytes(Map.of("EventBusArn", arn)))
                    .post("/service/AWSEventsV2/operation/DeleteEventBus");
        } catch (JacksonException e) {
            throw new UncheckedIOException(JacksonExceptions.asIOException(e));
        }
    }

    private static void deleteSubscriberV2(String arn) {
        try {
            admin("events").header("smithy-protocol", "rpc-v2-cbor").contentType("application/cbor")
                    .accept("application/cbor").body(CBOR_MAPPER.writeValueAsBytes(Map.of("SubscriberArn", arn)))
                    .post("/service/AWSEventsV2/operation/DeleteSubscriber");
        } catch (JacksonException e) {
            throw new UncheckedIOException(JacksonExceptions.asIOException(e));
        }
    }

    /** One event published to the EventBridge V2 bus. */
    private static Map<String, Object> putEventsV2(String bus) {
        return Map.of("EventBusArn", bus, "Entries", List.of(Map.of("Source", "res.test", "DetailType", "t",
                "Detail", "{}")));
    }

    /** One JSON event published raw to the EventBridge V2 bus. */
    private static Map<String, Object> putRawEventsV2(String bus) {
        return Map.of("EventBusArn", bus, "Entries", List.of(Map.of("Data", "{}".getBytes(StandardCharsets.UTF_8),
                "SystemMetadata", Map.of("ContentType", "application/json"))));
    }

    private static ValidatableResponse eventsV2(User user, String operation, Map<String, ?> body) throws IOException {
        return user.cbor("events").body(CBOR_MAPPER.writeValueAsBytes(body))
                .post("/service/AWSEventsV2/operation/" + operation).then();
    }

    /** EventBridge V2 writes its modeled AccessDeniedException with a {@code Message} member and the full shape id. */
    private static void refusedEventsV2(ValidatableResponse response) throws IOException {
        JsonNode error = CBOR_MAPPER.readTree(response.statusCode(403).extract().asByteArray());
        assertEquals("com.amazon.nexus.v20250515.exceptions#AccessDeniedException", error.path("__type").asString());
        assertEquals("Access denied.", error.path("Message").asString());
        assertFalse(error.has("message"), error.toString());
    }

    private static String publishVersion(String arn) {
        return admin("states").header("X-Amz-Target", "AWSStepFunctions.PublishStateMachineVersion")
                .contentType("application/x-amz-json-1.0").body("{\"stateMachineArn\":\"" + arn + "\"}")
                .post("/").then().statusCode(200).extract().path("stateMachineVersionArn");
    }

    /** A CreateStateMachine or UpdateStateMachine with the members given, the Pass definition and {@code publish}. */
    private static ValidatableResponse writeStateMachine(User user, String operation, String members, boolean publish) {
        return user.json("states", "AWSStepFunctions." + operation, "1.0").body("{" + members + ",\"definition\":\""
                + PASS + "\",\"publish\":" + publish + "}").post("/").then();
    }

    /** An alias {@code PROD} routing every execution to the version. */
    private static ValidatableResponse createAlias(String accessKeyId, String version) {
        return given().header("Authorization", auth(accessKeyId, "states"))
                .header("X-Amz-Target", "AWSStepFunctions.CreateStateMachineAlias")
                .contentType("application/x-amz-json-1.0").body("{\"name\":\"PROD\",\"routingConfiguration\":"
                        + "[{\"stateMachineVersionArn\":\"" + version + "\",\"weight\":100}]}").post("/").then();
    }

    private static ValidatableResponse setRulePriority(User user, String rule) {
        return user.query("elasticloadbalancing", "SetRulePriorities").formParam("Version", "2015-12-01")
                .formParam("RulePriorities.member.1.RuleArn", rule).formParam("RulePriorities.member.1.Priority", "5")
                .post("/").then();
    }

    private static ValidatableResponse describeStateMachine(User user, String arn) {
        return user.json("states", "AWSStepFunctions.DescribeStateMachine", "1.0")
                .body("{\"stateMachineArn\":\"" + arn + "\"}").post("/").then();
    }

    private static ValidatableResponse startExecution(User user, String arn) {
        return user.json("states", "AWSStepFunctions.StartExecution", "1.0")
                .body("{\"stateMachineArn\":\"" + arn + "\"}").post("/").then();
    }

    /** A key of the account, made as the administrator. */
    private String createPaymentKey() {
        return admin("payment-cryptography").header("X-Amz-Target", "PaymentCryptographyControlPlane.CreateKey")
                .contentType("application/x-amz-json-1.0").body("{\"KeyAttributes\":{\"KeyAlgorithm\":\"AES_256\","
                        + "\"KeyClass\":\"SYMMETRIC_KEY\",\"KeyUsage\":\"TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY\","
                        + "\"KeyModesOfUse\":{\"Encrypt\":true,\"Decrypt\":true}},\"Exportable\":true}")
                .post("/").then().statusCode(200).extract().path("Key.KeyArn");
    }

    /** An alias naming a key, made as the administrator. */
    private static ValidatableResponse createPaymentAlias(String alias, String key) {
        return admin("payment-cryptography").header("X-Amz-Target", "PaymentCryptographyControlPlane.CreateAlias")
                .contentType("application/x-amz-json-1.0")
                .body("{\"AliasName\":\"" + alias + "\",\"KeyArn\":\"" + key + "\"}").post("/").then();
    }

    /** A tagging request naming its key the way the request gives it. */
    private static ValidatableResponse tagPaymentKey(User user, String resource) {
        return user.json("payment-cryptography", "PaymentCryptographyControlPlane.TagResource", "1.0")
                .body("{\"ResourceArn\":\"" + resource + "\",\"Tags\":[{\"Key\":\"owner\",\"Value\":\"team\"}]}")
                .post("/").then();
    }

    /** A read of the key a request names by its id, its alias or its ARN. */
    private static ValidatableResponse getPaymentKey(User user, String identifier) {
        return user.json("payment-cryptography", "PaymentCryptographyControlPlane.GetKey", "1.0")
                .body("{\"KeyIdentifier\":\"" + identifier + "\"}").post("/").then();
    }

    private static ValidatableResponse describeUserPool(User user, String id) {
        return user.json("cognito-idp", "AWSCognitoIdentityProviderService.DescribeUserPool", "1.1")
                .body("{\"UserPoolId\":\"" + id + "\"}").post("/").then();
    }

    private static ValidatableResponse describeRepositories(User user, String name) {
        return describeRepositoriesWith(user, "{\"repositoryNames\":[\"" + name + "\"]}");
    }

    private static ValidatableResponse describeRepositoriesWith(User user, String body) {
        return user.json("ecr", "AmazonEC2ContainerRegistry_V20150921.DescribeRepositories", "1.1")
                .body(body).post("/").then();
    }

    /**
     * An Elastic Beanstalk environment a request names by its name alone is checked under the ARN its application's
     * name is part of, which Elastic Beanstalk finds, and an {@code aws:ResourceTag} condition reads the tags it keeps
     * on the environment.
     */
    @Test
    void anElasticBeanstalkEnvironmentNamedByItsNameIsCheckedUnderItsApplication() {
        String application = beanstalkApplication();
        String mine = beanstalkEnvironment(application, "data");
        String other = beanstalkEnvironment(application, "web");

        User user = user("res-eb");
        user.policy(allowOn("elasticbeanstalk:UpdateEnvironment", "arn:aws:elasticbeanstalk:" + REGION + ":" + ACCOUNT
                + ":environment/" + application + "/" + mine));
        updateEnvironment(user, mine).statusCode(200);
        refused(updateEnvironment(user, other), "elasticbeanstalk:UpdateEnvironment");

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticbeanstalk:UpdateEnvironment\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        updateEnvironment(user, mine).statusCode(200);
        refused(updateEnvironment(user, other), "elasticbeanstalk:UpdateEnvironment");
    }

    /**
     * An Elastic Beanstalk environment a request names by its id alone, its name left out, is checked on the ARN of
     * the environment of that id, which Elastic Beanstalk finds; a name given beside the id names the environment
     * instead, and the handler refuses an id that is not that environment's.
     */
    @Test
    void anElasticBeanstalkEnvironmentNamedByItsIdIsCheckedOnTheOneOfThatId() {
        String application = beanstalkApplication();
        String mine = beanstalkEnvironment(application, "data");
        String other = beanstalkEnvironment(application, "web");

        User user = user("res-eb-id");
        user.policy(allowOn("elasticbeanstalk:UpdateEnvironment", "arn:aws:elasticbeanstalk:" + REGION + ":" + ACCOUNT
                + ":environment/" + application + "/" + mine));
        updateEnvironmentById(user, beanstalkEnvironmentId(mine)).statusCode(200);
        refused(updateEnvironmentById(user, beanstalkEnvironmentId(other)), "elasticbeanstalk:UpdateEnvironment");
        beanstalk(user, "UpdateEnvironment").formParam("EnvironmentName", mine)
                .formParam("EnvironmentId", beanstalkEnvironmentId(other)).formParam("Description", "checked")
                .post("/").then().statusCode(400).body(containsString("InvalidParameterValue"));
    }

    /**
     * {@code elasticbeanstalk:InApplication} holds the ARN of the application an environment lies in, whether the
     * request names the environment by its name or by its id, so a policy allowing only the environments of one
     * application refuses one of another.
     */
    @Test
    void anElasticBeanstalkEnvironmentIsCheckedOnTheApplicationItLiesIn() {
        String application = beanstalkApplication();
        String elsewhere = beanstalkApplication();
        String mine = beanstalkEnvironment(application, "data");
        String other = beanstalkEnvironment(elsewhere, "data");

        User user = user("res-eb-in-app");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticbeanstalk:UpdateEnvironment\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"elasticbeanstalk:InApplication\":\"arn:aws:elasticbeanstalk:"
                + REGION + ":" + ACCOUNT + ":application/" + application + "\"}}}");
        updateEnvironment(user, mine).statusCode(200);
        updateEnvironmentById(user, beanstalkEnvironmentId(mine)).statusCode(200);
        refused(updateEnvironment(user, other), "elasticbeanstalk:UpdateEnvironment");
        refused(updateEnvironmentById(user, beanstalkEnvironmentId(other)), "elasticbeanstalk:UpdateEnvironment");
    }

    /**
     * Names holding a {@code /} are read as the resource Elastic Beanstalk holds: version {@code v/1} of an application
     * whose name holds a {@code /} lies in that application, not the one its name begins with, and is the version an
     * UpdateEnvironment naming its environment alone deploys, so a policy on the right application allows its delete,
     * one on the other refuses it, and a Deny on the version refuses the deploy.
     */
    @Test
    void anElasticBeanstalkNameHoldingASlashIsReadAsTheResourceElasticBeanstalkHolds() {
        String outer = beanstalkApplication();
        String application = outer + "/team";
        admin("elasticbeanstalk").formParam("Action", "CreateApplication").formParam("Version", "2010-12-01")
                .formParam("ApplicationName", application).post("/").then().statusCode(200);
        cleanup.register(() -> admin("elasticbeanstalk").formParam("Action", "DeleteApplication")
                .formParam("Version", "2010-12-01").formParam("ApplicationName", application)
                .formParam("TerminateEnvByForce", "true").post("/"));
        admin("elasticbeanstalk").formParam("Action", "CreateApplicationVersion").formParam("Version", "2010-12-01")
                .formParam("ApplicationName", application).formParam("VersionLabel", "v/1").post("/").then()
                .statusCode(200);
        String environment = beanstalkEnvironment(application, "data");
        String prefix = "arn:aws:elasticbeanstalk:" + REGION + ":" + ACCOUNT + ":";
        User user = user("res-eb-slash");

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticbeanstalk:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"elasticbeanstalk:UpdateEnvironment\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"elasticbeanstalk:FromApplicationVersion\":\"" + prefix
                + "applicationversion/" + application + "/v/1\"}}}");
        refused(beanstalk(user, "UpdateEnvironment").formParam("EnvironmentName", environment)
                .formParam("VersionLabel", "v/1").post("/").then(), "elasticbeanstalk:UpdateEnvironment");
        for (String lying : List.of(outer, application)) {
            user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticbeanstalk:DeleteApplicationVersion\","
                    + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"elasticbeanstalk:InApplication\":\""
                    + prefix + "application/" + lying + "\"}}}");
            ValidatableResponse delete = beanstalk(user, "DeleteApplicationVersion")
                    .formParam("ApplicationName", application).formParam("VersionLabel", "v/1").post("/").then();
            if (lying.equals(outer)) {
                refused(delete, "elasticbeanstalk:DeleteApplicationVersion");
            } else {
                delete.statusCode(200);
            }
        }
    }

    /**
     * A name of spaces beside an environment's id names no environment, so the request is refused rather than acting
     * on the environment the id names, which a policy denies.
     */
    @Test
    void anElasticBeanstalkEnvironmentNamedBySpacesIsNotTheOneItsIdNames() {
        String application = beanstalkApplication();
        String environment = beanstalkEnvironment(application, "data");
        User user = user("res-eb-blank");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticbeanstalk:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"elasticbeanstalk:UpdateEnvironment\",\"Resource\":\""
                + "arn:aws:elasticbeanstalk:" + REGION + ":" + ACCOUNT + ":environment/" + application + "/"
                + environment + "\"}");
        String id = beanstalkEnvironmentId(environment);
        beanstalk(user, "UpdateEnvironment").formParam("EnvironmentName", "    ").formParam("EnvironmentId", id)
                .formParam("Description", "spaces").post("/").then().statusCode(not(200));
        refused(updateEnvironmentById(user, id), "elasticbeanstalk:UpdateEnvironment");
        admin("elasticbeanstalk").formParam("Action", "DescribeEnvironments").formParam("Version", "2010-12-01")
                .formParam("EnvironmentNames.member.1", environment).post("/").then().statusCode(200)
                .body(not(containsString("spaces")));
    }

    /**
     * UpdateEnvironment's {@code elasticbeanstalk:FromApplicationVersion} holds the ARN of the version its
     * {@code VersionLabel} names in the environment's application, whether the request names that application or the
     * environment alone, and CreateConfigurationTemplate's and CreateEnvironment's
     * {@code elasticbeanstalk:FromSolutionStack} the ARN of the solution stack their {@code SolutionStackName} names: a
     * policy denying one version refuses a deploy of it and lets another through, and one allowing templates or
     * environments on one stack refuses another.
     */
    @Test
    void anElasticBeanstalkDeployOrTemplateIsCheckedOnTheVersionOrStackItNames() {
        String application = beanstalkApplication();
        String environment = beanstalkEnvironment(application, "data");
        for (String label : List.of("v1", "v2")) {
            admin("elasticbeanstalk").formParam("Action", "CreateApplicationVersion").formParam("Version", "2010-12-01")
                    .formParam("ApplicationName", application).formParam("VersionLabel", label).post("/").then()
                    .statusCode(200);
        }
        String prefix = "arn:aws:elasticbeanstalk:" + REGION + ":";
        User user = user("res-eb-from");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticbeanstalk:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"elasticbeanstalk:UpdateEnvironment\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"elasticbeanstalk:FromApplicationVersion\":\"" + prefix + ACCOUNT
                + ":applicationversion/" + application + "/v2\"}}}");
        beanstalk(user, "UpdateEnvironment").formParam("EnvironmentName", environment).formParam("VersionLabel", "v1")
                .post("/").then().statusCode(200);
        refused(beanstalk(user, "UpdateEnvironment").formParam("EnvironmentName", environment)
                .formParam("VersionLabel", "v2").post("/").then(), "elasticbeanstalk:UpdateEnvironment");
        refused(beanstalk(user, "UpdateEnvironment").formParam("ApplicationName", application)
                .formParam("EnvironmentName", environment).formParam("VersionLabel", "v2").post("/").then(),
                "elasticbeanstalk:UpdateEnvironment");

        String stack = "64bit Amazon Linux 2023 v4.3.0 running Python 3.11";
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticbeanstalk:CreateConfigurationTemplate\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"elasticbeanstalk:FromSolutionStack\":\""
                + prefix + ":solutionstack/" + stack + "\"}}}");
        beanstalk(user, "CreateConfigurationTemplate").formParam("ApplicationName", application)
                .formParam("TemplateName", "on").formParam("SolutionStackName", stack).post("/").then()
                .statusCode(200);
        refused(beanstalk(user, "CreateConfigurationTemplate").formParam("ApplicationName", application)
                .formParam("TemplateName", "off").formParam("SolutionStackName", stack.replace("3.11", "3.12"))
                .post("/").then(), "elasticbeanstalk:CreateConfigurationTemplate");

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticbeanstalk:CreateEnvironment\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"elasticbeanstalk:FromSolutionStack\":\""
                + prefix + ":solutionstack/" + stack + "\"}}}");
        beanstalk(user, "CreateEnvironment").formParam("ApplicationName", application)
                .formParam("EnvironmentName", "res-eb-on-" + suffix()).formParam("SolutionStackName", stack)
                .post("/").then().statusCode(200);
        refused(beanstalk(user, "CreateEnvironment").formParam("ApplicationName", application)
                .formParam("EnvironmentName", "res-eb-off-" + suffix())
                .formParam("SolutionStackName", stack.replace("3.11", "3.12")).post("/").then(),
                "elasticbeanstalk:CreateEnvironment");
    }

    /**
     * RDS stores a subnet group's name in lower case, so a Deny on {@code subgrp:prod} refuses a delete naming it
     * {@code PROD}, which the group's handler would otherwise find as {@code prod}.
     */
    @Test
    void aDenyOnAnRdsSubnetGroupHoldsWhateverCaseTheRequestNamesItIn() {
        User user = user("res-rds-case");
        user.policy(allowOn("rds:DeleteDBSubnetGroup", "*") + "," + denyOn("rds:DeleteDBSubnetGroup",
                "arn:aws:rds:" + REGION + ":" + ACCOUNT + ":subgrp:prod"));
        for (String name : List.of("prod", "PROD", "Prod")) {
            refused(user.query("rds", "DeleteDBSubnetGroup").formParam("Version", "2014-10-31")
                    .formParam("DBSubnetGroupName", name).post("/").then(), "rds:DeleteDBSubnetGroup");
        }
    }

    /**
     * An Elastic Beanstalk application, application version or configuration template is checked on its own ARN, which
     * the members of the request naming it fill: the application's name, and the version's label or the template's
     * name after it.
     */
    @Test
    void anElasticBeanstalkApplicationVersionOrTemplateIsCheckedOnItsOwnArn() {
        String application = beanstalkApplication();
        String other = beanstalkApplication();
        for (String label : List.of("v1", "v2")) {
            admin("elasticbeanstalk").formParam("Action", "CreateApplicationVersion").formParam("Version", "2010-12-01")
                    .formParam("ApplicationName", application).formParam("VersionLabel", label)
                    .post("/").then().statusCode(200);
        }
        admin("elasticbeanstalk").formParam("Action", "CreateConfigurationTemplate").formParam("Version", "2010-12-01")
                .formParam("ApplicationName", application).formParam("TemplateName", "mine")
                .formParam("SolutionStackName", "64bit Amazon Linux 2023 v4.3.0 running Python 3.11")
                .post("/").then().statusCode(200);
        String arn = "arn:aws:elasticbeanstalk:" + REGION + ":" + ACCOUNT + ":";
        User user = user("res-eb-app");

        user.policy(allowOn("elasticbeanstalk:UpdateApplication", arn + "application/" + application));
        beanstalk(user, "UpdateApplication").formParam("ApplicationName", application)
                .formParam("Description", "checked").post("/").then().statusCode(200);
        refused(beanstalk(user, "UpdateApplication").formParam("ApplicationName", other)
                .formParam("Description", "checked").post("/").then(), "elasticbeanstalk:UpdateApplication");

        user.policy(allowOn("elasticbeanstalk:DescribeConfigurationSettings",
                arn + "configurationtemplate/" + application + "/mine"));
        beanstalk(user, "DescribeConfigurationSettings").formParam("ApplicationName", application)
                .formParam("TemplateName", "mine").post("/").then().statusCode(200);
        refused(beanstalk(user, "DescribeConfigurationSettings").formParam("ApplicationName", application)
                        .formParam("TemplateName", "theirs").post("/").then(),
                "elasticbeanstalk:DescribeConfigurationSettings");

        user.policy(allowOn("elasticbeanstalk:DeleteApplicationVersion",
                arn + "applicationversion/" + application + "/v1"));
        refused(beanstalk(user, "DeleteApplicationVersion").formParam("ApplicationName", application)
                .formParam("VersionLabel", "v2").post("/").then(), "elasticbeanstalk:DeleteApplicationVersion");
        beanstalk(user, "DeleteApplicationVersion").formParam("ApplicationName", application)
                .formParam("VersionLabel", "v1").post("/").then().statusCode(200);
    }

    /** Creates an application as the admin, deleted with its environments after the test, and returns its name. */
    private String beanstalkApplication() {
        String application = "res-eb-" + suffix();
        admin("elasticbeanstalk").formParam("Action", "CreateApplication").formParam("Version", "2010-12-01")
                .formParam("ApplicationName", application).post("/").then().statusCode(200);
        cleanup.register(() -> admin("elasticbeanstalk").formParam("Action", "DeleteApplication")
                .formParam("Version", "2010-12-01").formParam("ApplicationName", application)
                .formParam("TerminateEnvByForce", "true").post("/"));
        return application;
    }

    /** An Elastic Beanstalk request of {@code action} as {@code user}, its members still to give. */
    private static RequestSpecification beanstalk(User user, String action) {
        return user.query("elasticbeanstalk", action).formParam("Version", "2010-12-01");
    }

    /** Creates an environment of the application as the admin, tagged with {@code team}, and returns its name. */
    private static String beanstalkEnvironment(String application, String team) {
        String name = "res-eb-" + suffix();
        admin("elasticbeanstalk").formParam("Action", "CreateEnvironment").formParam("Version", "2010-12-01")
                .formParam("ApplicationName", application).formParam("EnvironmentName", name)
                .formParam("Tags.member.1.Key", "team").formParam("Tags.member.1.Value", team)
                .post("/").then().statusCode(200);
        return name;
    }

    /** The id Elastic Beanstalk gave the environment of that name, as the admin describes it. */
    private static String beanstalkEnvironmentId(String name) {
        return admin("elasticbeanstalk").formParam("Action", "DescribeEnvironments").formParam("Version", "2010-12-01")
                .formParam("EnvironmentNames.member.1", name).post("/").then().statusCode(200).extract().xmlPath()
                .getString("DescribeEnvironmentsResponse.DescribeEnvironmentsResult.Environments.member.EnvironmentId");
    }

    /** An UpdateEnvironment naming the environment by its id alone, as {@code user}. */
    private static ValidatableResponse updateEnvironmentById(User user, String id) {
        return beanstalk(user, "UpdateEnvironment")
                .formParam("EnvironmentId", id).formParam("Description", "checked").post("/").then();
    }

    /** An UpdateEnvironment naming the environment by its name alone, as {@code user}. */
    private static ValidatableResponse updateEnvironment(User user, String name) {
        return beanstalk(user, "UpdateEnvironment")
                .formParam("EnvironmentName", name).formParam("Description", "checked").post("/").then();
    }

    /** A Query service refuses with {@code AccessDenied}, a 403, naming the permission that is missing. */
    private static void refused(ValidatableResponse response, String action) {
        response.statusCode(403).body(containsString("not authorized to perform: " + written(action)));
    }

    /** A JSON-protocol service refuses with {@code AccessDeniedException}, which those protocols send as a 400, and SQS as a 403. */
    private static void refusedJson(ValidatableResponse response, String action) {
        response.statusCode(action.startsWith("sqs:") ? 403 : 400).body(containsString("AccessDeniedException"))
                .body(containsString("not authorized to perform: " + written(action))).body(not(containsString("NotFound")));
    }

    private static String allowOn(String action, String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static String denyOn(String action, String resource) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private User user(String name) {
        return userIn(ADMIN, name);
    }

    /** An IAM user of the account whose root key is {@code root}, which that root makes. */
    private User userIn(String root, String name) {
        String userName = name + "-" + suffix();
        return new User(root, userName, EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(root, "iam"),
                userName).accessKeyId());
    }

    private static RequestSpecification admin(String service) {
        return given().header("Authorization", auth(ADMIN, service));
    }

    /** An IAM user of the account whose root key is {@code root}, whose one inline policy each test replaces. */
    private record User(String root, String name, String accessKeyId) {

        void policy(String statements) {
            given().header("Authorization", auth(root, "iam")).formParam("Action", "PutUserPolicy")
                    .formParam("UserName", name)
                    .formParam("PolicyName", "p")
                    .formParam("PolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}")
                    .post("/").then().statusCode(200);
        }

        RequestSpecification query(String service, String action) {
            return given().header("Authorization", auth(accessKeyId, service)).formParam("Action", action);
        }

        RequestSpecification rest(String service) {
            return given().header("Authorization", auth(accessKeyId, service));
        }

        RequestSpecification json(String service, String target, String version) {
            return given().header("Authorization", auth(accessKeyId, service)).header("X-Amz-Target", target)
                    .contentType("application/x-amz-json-" + version);
        }

        RequestSpecification cbor(String service) {
            return given().header("Authorization", auth(accessKeyId, service)).header("smithy-protocol", "rpc-v2-cbor")
                    .contentType("application/cbor").accept("application/cbor");
        }
    }
}

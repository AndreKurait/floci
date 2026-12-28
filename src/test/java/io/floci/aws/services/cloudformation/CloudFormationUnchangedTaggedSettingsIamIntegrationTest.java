package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * As {@link CloudFormationUnchangedSettingsIamIntegrationTest}, for one setting of many types: it is changed outside
 * the stack, and stays as it is when an update changes the tags alone, or a setting that has another action, for a
 * caller who may do just that.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationUnchangedTaggedSettingsIamIntegrationTest extends CloudFormationEnforcementFixture {

    /** The services that speak version 1.0 of the JSON protocol, not 1.1. */
    private static final Set<String> JSON_1_0 = Set.of("monitoring", "payment-cryptography", "states");
    private static final String LIST = ",'Tags':[{'Key':'team','Value':'red'}]";
    /** The version of the resource, which some services take with a change. */
    private static final Pattern VERSION = Pattern.compile("\"(?:Version|currentVersion)\":\"([^\"]+)\"");
    private static final String MAP = ",'Tags':{'team':'red'}";
    /** The types of which an update makes one that is gone again, and what puts it. */
    private static final Map<String, String> GONE = Map.of("AWS::CloudWatch::Alarm", "MetricAlarm",
            "AWS::CloudWatch::CompositeAlarm", "CompositeAlarm", "AWS::CloudWatch::InsightRule", "InsightRule");

    /** The types of {@link #gone} that a rollback deletes again, and the action that does. */
    private static final Map<String, String> TAKES = Map.of(
            "AWS::ApplicationAutoScaling::ScalableTarget", "application-autoscaling:DeregisterScalableTarget",
            "AWS::CloudWatch::CompositeAlarm", "cloudwatch:DeleteAlarms",
            "AWS::CloudWatch::InsightRule", "cloudwatch:DeleteInsightRules",
            "AWS::ServiceCatalog::PortfolioShare", "servicecatalog:DeletePortfolioShare");

    @ParameterizedTest
    @MethodSource({"stores", "watchers", "devices", "networks", "deployments", "gateways", "others"})
    void aSettingStaysAsTheUpdateFindsIt(Kept kept) {
        String role = role();
        Names names = new Names("kept-" + suffix.toLowerCase(), account, role, "");
        kept.before.forEach(call -> send(call, names));
        String template = names.template(kept);
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Names made = new Names(names.name, account, role, physicalId());
        Matcher version = VERSION.matcher(send(kept.read, made));
        send(version.find() ? kept.change.at(version.group(1)) : kept.change, made);
        assertThat(send(kept.read, made), containsString(kept.outside));

        if (kept.tagAction != null) {
            String retagged = template.replace("\"red\"", "\"blue\"");
            assertTrue(!retagged.equals(template));
            deploy("UpdateStack", caller(STACKS_ONLY, allow(kept.tagAction, "iam:PassRole")), retagged,
                    "UPDATE_COMPLETE");
            assertThat(send(kept.read, made), containsString(kept.outside));
            template = retagged;
        }
        if (kept.action != null) {
            String changed = template.replace(names.in(kept.given), names.in(kept.changed));
            assertTrue(!changed.equals(template));
            deploy("UpdateStack", caller(STACKS_ONLY, allow(kept.action, "iam:PassRole")), changed,
                    "UPDATE_COMPLETE");
            assertThat(send(kept.read, made), containsString(kept.outside));
        }
    }

    /** An update makes a resource that was deleted outside the stack again, which takes more than what it changes. */
    @ParameterizedTest
    @MethodSource("gone")
    void aResourceThatIsGoneIsMadeAgainOnlyWithTheRightTo(Kept gone) {
        Names names = new Names("gone-" + suffix.toLowerCase(), account, "", "");
        String template = names.template(gone);
        String changed = template.replace(names.in(gone.given), names.in(gone.changed));
        assertTrue(!changed.equals(template));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Names made = new Names(names.name, account, "", physicalId());
        send(gone.change, made);

        deploy("UpdateStack", caller(STACKS_ONLY, allow(gone.tagAction)), changed, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + gone.action));
        assertThat(send(gone.read, made), not(containsString(made.fill(gone.outside))));

        deploy("UpdateStack", caller(STACKS_ONLY, allow(gone.tagAction, gone.action)), changed, "UPDATE_COMPLETE");
        assertThat(send(gone.read, made), containsString(made.fill(gone.outside)));
    }

    /** The rollback of such an update deletes the resource again, which takes more than what the update did. */
    @ParameterizedTest
    @MethodSource("madeAgain")
    void aResourceThatIsMadeAgainIsRolledBackOnlyByWhoMayDeleteIt(Kept gone) {
        String role = role();
        Names names = new Names("again-" + suffix.toLowerCase(), account, role, "");
        String template = names.template(gone);
        String changed = template.replace(names.in(gone.given), names.in(gone.changed));
        assertTrue(!changed.equals(template));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Names made = new Names(names.name, account, role, physicalId());
        send(gone.change, made);
        String there = made.fill(gone.outside);
        assertThat(send(gone.read, made), not(containsString(there)));

        assertUndoRefused(caller(allow("*"), statement("Deny", "sns:CreateTopic", "*"),
                statement("Deny", gone.takes, "*")), changed, gone.takes);
        assertThat(send(gone.read, made), containsString(there));

        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(send(gone.read, made), not(containsString(there)));
    }

    /**
     * AWS's page of {@code AWS::ApiGateway::Deployment} has "Update requires: No interruption" for its description and
     * its stage's, and the update handler of its public schema {@code apigateway:PATCH} and no {@code apigateway:POST}.
     * For another stage, Floci makes another deployment and deletes the one before.
     */
    @Test
    void anUpdateMakesAnotherDeploymentOnlyWithTheRightTo() {
        String template = """
                {"Resources":{"Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"api"}},
                "Method":{"Type":"AWS::ApiGateway::Method","Properties":{"RestApiId":{"Ref":"Api"},
                "ResourceId":{"Fn::GetAtt":["Api","RootResourceId"]},"HttpMethod":"GET","AuthorizationType":"NONE",
                "Integration":{"Type":"MOCK"}}},
                "Resource":{"Type":"AWS::ApiGateway::Deployment","DependsOn":"Method","Properties":{
                "RestApiId":{"Ref":"Api"},"Description":"first","StageName":"live",
                "StageDescription":{"Description":"before"}}}},
                "Outputs":{"Id":{"Value":{"Ref":"Resource"}}}}""";
        String described = template.replace("first", "second");
        String stageDescribed = described.replace("before", "after");
        String changed = stageDescribed.replace("live", "later");
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        String first = physicalId();

        deploy("UpdateStack", caller(STACKS_ONLY, allow("apigateway:PATCH")), described, "UPDATE_COMPLETE");
        assertEquals(first, physicalId());

        String stages = "arn:aws:apigateway:us-east-1::/restapis/*/stages/live";
        Map<String, String> besideStages = caller(STACKS_ONLY, allow("apigateway:PATCH"),
                statement("Deny", "apigateway:PATCH", stages));
        deploy("UpdateStack", besideStages, stageDescribed, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: apigateway:PATCH"));
        cfn("UpdateStack", caller(STACKS_ONLY, statement("Allow", "apigateway:PATCH", stages)))
                .formParam("DisableRollback", "true")
                .formParam("TemplateBody", failingAfter("Resource", stageDescribed))
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_FAILED", root.get("Authorization"));
        cfn("RollbackStack", besideStages).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_FAILED", root.get("Authorization"));
        continueRollback(caller(STACKS_ONLY, statement("Allow", "apigateway:PATCH", stages)),
                "UPDATE_ROLLBACK_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "apigateway:PATCH", stages)), stageDescribed,
                "UPDATE_COMPLETE");
        assertEquals(first, physicalId());

        deploy("UpdateStack", caller(STACKS_ONLY, allow("apigateway:PATCH", "apigateway:DELETE")), changed,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: apigateway:POST"));
        assertEquals(first, physicalId());

        deploy("UpdateStack", caller(STACKS_ONLY, allow("apigateway:PATCH", "apigateway:DELETE", "apigateway:POST")),
                changed, "UPDATE_COMPLETE");
        assertNotEquals(first, physicalId());
    }

    /** AWS has no update action for these types: a change puts the whole resource, or deletes it and makes it again. */
    @ParameterizedTest
    @MethodSource("withoutAnUpdateAction")
    void aChangeOfAResourceWithoutAnUpdateActionNeedsWhatMakesIt(Kept kept) {
        Names names = new Names("kept-" + suffix.toLowerCase(), account, "", "");
        String template = names.template(kept);
        String changed = template.replace(names.in(kept.given), names.in(kept.changed));
        assertTrue(!changed.equals(template));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Names made = new Names(names.name, account, "", physicalId());

        List<String> allowed = new ArrayList<>(List.of("sts:GetCallerIdentity"));
        for (String action : kept.action.split(",")) {
            deploy("UpdateStack", caller(STACKS_ONLY, allow(allowed.toArray(String[]::new))), changed,
                    "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("is not authorized to perform: " + action));
            assertThat(send(kept.read, made), containsString(kept.outside));
            allowed.add(action);
        }

        deploy("UpdateStack", caller(STACKS_ONLY, allow(allowed.toArray(String[]::new))), changed, "UPDATE_COMPLETE");
        assertThat(send(kept.read, made), not(containsString(kept.outside)));
    }

    static Stream<Kept> withoutAnUpdateAction() {
        return Stream.of(
                kept("AWS::Glue::SecurityConfiguration", """
                        'Name':'{name}','EncryptionConfiguration':{'S3Encryptions':[{'S3EncryptionMode':'SSE-S3'}]}""")
                        .read(json("glue", "AWSGlue.GetSecurityConfiguration", "{'Name':'{name}'}"), "SSE-S3")
                        .then("SSE-S3", "DISABLED",
                                "glue:CreateSecurityConfiguration,glue:DeleteSecurityConfiguration"),
                kept("AWS::CloudFront::MonitoringSubscription", """
                        'DistributionId':{'Ref':'Site'},'MonitoringSubscription':{'RealtimeMetricsSubscriptionConfig':
                        {'RealtimeMetricsSubscriptionStatus':'Enabled'}}""")
                        .with("""
                                'Site':{'Type':'AWS::CloudFront::Distribution','Properties':{'DistributionConfig':{
                                'Enabled':true,'Origins':[{'Id':'site','DomainName':'site.s3.us-east-1.amazonaws.com',
                                'S3OriginConfig':{}}],'DefaultCacheBehavior':{'TargetOriginId':'site',
                                'ViewerProtocolPolicy':'allow-all','ForwardedValues':{'QueryString':false}}}}}""",
                                "${Site}")
                        .read(rest("cloudfront", "GET", "/2020-05-31/distributions/{ref}/monitoring-subscription",
                                null), "Status>Enabled<")
                        .then("'Enabled'}", "'Disabled'}", "cloudfront:CreateMonitoringSubscription"));
    }

    /** An update puts a dashboard's body without its tags, but gives them to one that it has to make again. */
    @Test
    void aDashboardThatIsGoneIsMadeAgainOnlyWithTheRightToGiveItsTags() {
        Names names = new Names("gone-" + suffix.toLowerCase(), account, "", "");
        String template = resource("AWS::CloudWatch::Dashboard", names.in(
                "'DashboardName':'{name}','DashboardBody':'{\\'widgets\\':[]}'" + LIST));
        String changed = template.replace("\\\"widgets", "\\\"start\\\":\\\"-PT9H\\\",\\\"widgets");
        assertTrue(!changed.equals(template));
        String watch = "GraniteServiceVersion20100801.";
        Call list = json("monitoring", watch + "ListDashboards", "{'DashboardNamePrefix':'{name}'}");
        String untagged = """
                {"Effect":"Allow","Action":"cloudwatch:PutDashboard","Resource":"*",
                "Condition":{"Null":{"aws:RequestTag/team":"true"}}}""";
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, untagged), changed, "UPDATE_COMPLETE");
        send(json("monitoring", watch + "DeleteDashboards", "{'DashboardNames':['{name}']}"), names);

        deploy("UpdateStack", caller(STACKS_ONLY, untagged), template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: cloudwatch:PutDashboard"));
        assertThat(send(list, names), not(containsString(names.name)));

        deploy("UpdateStack", caller(STACKS_ONLY, allow("cloudwatch:PutDashboard", "cloudwatch:TagResource")),
                template, "UPDATE_COMPLETE");
        assertThat(send(list, names), containsString(names.name));
    }

    static Stream<Kept> gone() {
        String watch = "GraniteServiceVersion20100801.";
        String catalog = "AWS242ServiceCatalogService.";
        return Stream.concat(watchers().filter(kept -> GONE.containsKey(kept.type)).map(kept -> kept.then("'red'",
                "'blue'", "cloudwatch:Put" + GONE.get(kept.type)).read(kept.read, "{name}").change(json("monitoring",
                        watch + (kept.type.endsWith("Rule") ? "DeleteInsightRules" : "DeleteAlarms"),
                        kept.type.endsWith("Rule") ? "{'RuleNames':['{name}']}" : "{'AlarmNames':['{name}']}"))),
                Stream.of(kept("AWS::ApiGatewayV2::DomainName", """
                        'DomainName':'{name}.example.com','DomainNameConfigurations':[{'EndpointType':'REGIONAL',
                        'CertificateArn':'arn:aws:acm:us-east-1:{account}:certificate/test'}]""" + MAP)
                        .tags("apigateway:PATCH")
                        .change(rest("apigateway", "DELETE", "/v2/domainnames/{ref}", null))
                        .read(rest("apigateway", "GET", "/v2/domainnames", null), "{name}")
                        .then("certificate/test", "certificate/other", "apigateway:POST"),
                kept("AWS::ApplicationAutoScaling::ScalableTarget", """
                        'ServiceNamespace':'ecs','ResourceId':'service/{name}/{name}',
                        'ScalableDimension':'ecs:service:DesiredCount','MinCapacity':1,'MaxCapacity':9""" + MAP)
                        .tags("application-autoscaling:TagResource")
                        .change(json("application-autoscaling", "AnyScaleFrontendService.DeregisterScalableTarget", """
                                {'ServiceNamespace':'ecs','ResourceId':'service/{name}/{name}',
                                'ScalableDimension':'ecs:service:DesiredCount'}"""))
                        .read(json("application-autoscaling", "AnyScaleFrontendService.DescribeScalableTargets",
                                "{'ServiceNamespace':'ecs'}"), "service/{name}/{name}")
                        .then("'red'", "'blue'", "application-autoscaling:RegisterScalableTarget"),
                kept("AWS::ServiceCatalog::PortfolioShare", """
                        'PortfolioId':{'Ref':'Shelf'},'AccountId':'222222222222','ShareTagOptions':true""")
                        .with("""
                                'Shelf':{'Type':'AWS::ServiceCatalog::Portfolio','Properties':{
                                'DisplayName':'{name}','ProviderName':'p'}}""", "${Shelf}")
                        .tags("servicecatalog:UpdatePortfolioShare")
                        .change(json("servicecatalog", catalog + "DeletePortfolioShare",
                                "{'PortfolioId':'{ref}','AccountId':'222222222222'}"))
                        .read(json("servicecatalog", catalog + "ListPortfolioAccess", "{'PortfolioId':'{ref}'}"),
                                "222222222222")
                        .then("'ShareTagOptions':true", "'ShareTagOptions':false",
                                "servicecatalog:CreatePortfolioShare")));
    }

    /** Those of {@link #gone} whose rollback does not put the settings before the update, and two an update puts. */
    static Stream<Kept> madeAgain() {
        String watch = "GraniteServiceVersion20100801.";
        return Stream.concat(gone().filter(kept -> TAKES.containsKey(kept.type))
                .map(kept -> kept.takes(TAKES.get(kept.type))), Stream.of(
                kept("AWS::CloudWatch::Dashboard", "'DashboardName':'{name}','DashboardBody':'{}'")
                        .change(json("monitoring", watch + "DeleteDashboards", "{'DashboardNames':['{name}']}"))
                        .read(json("monitoring", watch + "ListDashboards", "{}"), "{name}")
                        .then("'{}'", "'{\\\"widgets\\\":[]}'", "cloudwatch:PutDashboard")
                        .takes("cloudwatch:DeleteDashboards"),
                kept("AWS::AutoScaling::LifecycleHook", """
                        'AutoScalingGroupName':{'Ref':'Group'},'LifecycleHookName':'{name}',
                        'LifecycleTransition':'autoscaling:EC2_INSTANCE_LAUNCHING','HeartbeatTimeout':60""")
                        .with("""
                                'Launch':{'Type':'AWS::AutoScaling::LaunchConfiguration','Properties':{
                                'ImageId':'ami-12345678','InstanceType':'t3.micro'}},
                                'Group':{'Type':'AWS::AutoScaling::AutoScalingGroup','Properties':{
                                'MinSize':'0','MaxSize':'0','AvailabilityZones':['us-east-1a'],
                                'LaunchConfigurationName':{'Ref':'Launch'}}}""", "${Group}")
                        .change(query("autoscaling", "DeleteLifecycleHook", "Version", "2011-01-01",
                                "AutoScalingGroupName", "{ref}", "LifecycleHookName", "{name}"))
                        .read(query("autoscaling", "DescribeLifecycleHooks", "Version", "2011-01-01",
                                "AutoScalingGroupName", "{ref}"), "{name}")
                        .then("'HeartbeatTimeout':60", "'HeartbeatTimeout':90", "autoscaling:PutLifecycleHook")
                        .takes("autoscaling:DeleteLifecycleHook"),
                kept("AWS::Logs::MetricFilter", """
                        'LogGroupName':{'Ref':'Group'},'FilterName':'{name}','FilterPattern':'first',
                        'MetricTransformations':[{'MetricName':'lines','MetricNamespace':'app','MetricValue':'1'}]""")
                        .with("'Group':{'Type':'AWS::Logs::LogGroup'}", "${Group}")
                        .change(json("logs", "Logs_20140328.DeleteMetricFilter",
                                "{'logGroupName':'{ref}','filterName':'{name}'}"))
                        .read(json("logs", "Logs_20140328.DescribeMetricFilters", "{'logGroupName':'{ref}'}"),
                                "{name}")
                        .then("'first'", "'second'", "logs:PutMetricFilter")
                        .takes("logs:DeleteMetricFilter"),
                kept("AWS::Logs::SubscriptionFilter", """
                        'LogGroupName':{'Ref':'Group'},'FilterName':'{name}','FilterPattern':'first',
                        'DestinationArn':{'Fn::GetAtt':['Reader','Arn']}""")
                        .with("""
                                'Group':{'Type':'AWS::Logs::LogGroup','DependsOn':'Invoke'},
                                'Reader':{'Type':'AWS::Lambda::Function','Properties':{'Role':'{role}',
                                'Runtime':'python3.13','Handler':'index.handler',
                                'Code':{'ZipFile':'def handler(event, context): pass'}}},
                                'Invoke':{'Type':'AWS::Lambda::Permission','Properties':{
                                'Action':'lambda:InvokeFunction','FunctionName':{'Ref':'Reader'},
                                'Principal':'logs.amazonaws.com'}}""", "${Group}")
                        .change(json("logs", "Logs_20140328.DeleteSubscriptionFilter",
                                "{'logGroupName':'{ref}','filterName':'{name}'}"))
                        .read(json("logs", "Logs_20140328.DescribeSubscriptionFilters", "{'logGroupName':'{ref}'}"),
                                "{name}")
                        .then("'first'", "'second'", "logs:PutSubscriptionFilter")
                        .takes("logs:DeleteSubscriptionFilter")));
    }

    /** A role that the services of the cases may assume. */
    private String role() {
        return EnforcementFixtures.createRole(cleanup, port(), account, "/", "given-" + suffix, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"*","Service":[
                  "bedrock-agentcore.amazonaws.com","codedeploy.amazonaws.com","firehose.amazonaws.com",
                  "lambda.amazonaws.com","logs.amazonaws.com","malware-protection-plan.guardduty.amazonaws.com",
                  "pipes.amazonaws.com",
                  "states.amazonaws.com","streams.metrics.cloudwatch.amazonaws.com","transfer.amazonaws.com"]},
                  "Action":"sts:AssumeRole"}]}""", EnforcementFixtures.policyOf(allow("*")));
    }

    private String physicalId() {
        return CfnRequests.cfn("DescribeStacks", stack).headers(root).when().post("/").then().statusCode(200).extract()
                .xmlPath().getString("DescribeStacksResponse.DescribeStacksResult.Stacks.member.Outputs.member"
                        + ".OutputValue");
    }

    static Stream<Kept> stores() {
        return Stream.of(
                kept("AWS::SSM::Parameter", "'Name':'/{name}','Type':'String','Value':'template'" + MAP)
                        .tags("ssm:AddTagsToResource")
                        .change(json("ssm", "AmazonSSM.PutParameter",
                                "{'Name':'/{name}','Value':'outside','Overwrite':true}"))
                        .read(json("ssm", "AmazonSSM.GetParameter", "{'Name':'/{name}'}"), "\"outside\""),
                kept("AWS::SSM::PatchBaseline", "'Name':'{name}','Description':'template'" + LIST)
                        .tags("ssm:AddTagsToResource")
                        .change(json("ssm", "AmazonSSM.UpdatePatchBaseline",
                                "{'BaselineId':'{ref}','Description':'outside'}"))
                        .read(json("ssm", "AmazonSSM.GetPatchBaseline", "{'BaselineId':'{ref}'}"), "outside"),
                kept("AWS::CodeArtifact::Repository", """
                        'DomainName':'{name}','RepositoryName':'app','Description':'first','PermissionsPolicyDocument':
                        {'Version':'2012-10-17','Statement':[{'Sid':'template','Effect':'Allow','Principal':'*',
                        'Action':'codeartifact:DescribeRepository','Resource':'*'}]}""" + LIST)
                        .before(rest("codeartifact", "POST", "/v1/domain?domain={name}", "{}"))
                        .tags("codeartifact:TagResource")
                        .change(rest("codeartifact", "PUT",
                                "/v1/repository/permissions/policy?domain={name}&repository=app", """
                                {'policyDocument':'{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[{
                                \\"Sid\\":\\"outside\\",\\"Effect\\":\\"Deny\\",\\"Principal\\":\\"*\\",
                                \\"Action\\":\\"codeartifact:DeleteRepository\\",
                                \\"Resource\\":\\"*\\"}]}'}""".replace("\n", "")))
                        .read(rest("codeartifact", "GET",
                                "/v1/repository/permissions/policy?domain={name}&repository=app", null), "outside")
                        .then("'first'", "'second'", "codeartifact:UpdateRepository"),
                kept("AWS::CodeArtifact::PackageGroup", """
                        'DomainName':'{name}','Pattern':'/npm/team/*','Description':'template',
                        'OriginConfiguration':{'Restrictions':{'Publish':{'RestrictionMode':'BLOCK'}}}""" + LIST)
                        .before(rest("codeartifact", "POST", "/v1/domain?domain={name}", "{}"))
                        .tags("codeartifact:TagResource")
                        .change(rest("codeartifact", "PUT", "/v1/package-group?domain={name}",
                                "{'packageGroup':'/npm/team/*','description':'outside'}"))
                        .read(rest("codeartifact", "GET",
                                "/v1/package-group?domain={name}&package-group=%2Fnpm%2Fteam%2F%2A", null), "outside")
                        .then("'RestrictionMode':'BLOCK'", "'RestrictionMode':'ALLOW'",
                                "codeartifact:UpdatePackageGroupOriginConfiguration"),
                kept("AWS::KinesisFirehose::DeliveryStream", """
                        'DeliveryStreamName':'{name}','DeliveryStreamType':'DirectPut',
                        'DeliveryStreamEncryptionConfigurationInput':{'KeyType':'AWS_OWNED_CMK'},
                        'S3DestinationConfiguration':{'BucketARN':'arn:aws:s3:::logs','RoleARN':'{role}',
                        'Prefix':'first/'}""" + LIST)
                        .tags("firehose:TagDeliveryStream")
                        .change(json("firehose", "Firehose_20150804.StopDeliveryStreamEncryption",
                                "{'DeliveryStreamName':'{name}'}"))
                        .read(json("firehose", "Firehose_20150804.DescribeDeliveryStream",
                                "{'DeliveryStreamName':'{name}'}"), "\"DISABLED\"")
                        .then("'first/'", "'second/'", "firehose:UpdateDestination"),
                kept("AWS::EMRServerless::Application", """
                        'Name':'{name}','ReleaseLabel':'emr-7.5.0','Type':'SPARK',
                        'AutoStopConfiguration':{'Enabled':true,'IdleTimeoutMinutes':15}""" + LIST)
                        .change(rest("emr-serverless", "POST",
                                "/tags/arn:aws:emr-serverless:us-east-1:{account}:%2Fapplications%2F{id}",
                                "{'tags':{'team':'outside'}}"))
                        .read(rest("emr-serverless", "GET", "/applications/{id}", null), "outside")
                        .then("'IdleTimeoutMinutes':15", "'IdleTimeoutMinutes':20",
                                "emr-serverless:UpdateApplication"),
                kept("AWS::Batch::JobQueue", """
                        'JobQueueName':'{name}','Priority':1,'State':'ENABLED',
                        'ComputeEnvironmentOrder':[{'Order':1,'ComputeEnvironment':'{name}'}]""" + MAP)
                        .before(rest("batch", "POST", "/v1/createcomputeenvironment", """
                                {'computeEnvironmentName':'{name}','type':'UNMANAGED','state':'ENABLED',
                                'serviceRole':'{role}'}"""))
                        .tags("batch:TagResource")
                        .change(rest("batch", "POST", "/v1/updatejobqueue", "{'jobQueue':'{name}','priority':77}"))
                        .read(rest("batch", "POST", "/v1/describejobqueues", "{'jobQueues':['{name}']}"), "77"));
    }

    static Stream<Kept> watchers() {
        String alarms = "{'AlarmNames':['{name}'],'AlarmTypes':['MetricAlarm','CompositeAlarm']}";
        String watch = "GraniteServiceVersion20100801.";
        String otherAlerts = "YWxlcnRtYW5hZ2VyX2NvbmZpZzogfAogIHJvdXRlOgogICAgcmVjZWl2ZXI6IGIK"
                + "ICByZWNlaXZlcnM6CiAgICAtIG5hbWU6IGIK";
        return Stream.of(
                kept("AWS::CloudWatch::Alarm", """
                        'AlarmName':'{name}','Namespace':'N','MetricName':'M','Statistic':'Sum','Period':60,
                        'EvaluationPeriods':1,'Threshold':1,'ComparisonOperator':'GreaterThanThreshold'""" + LIST)
                        .tags("cloudwatch:TagResource")
                        .change(json("monitoring", watch + "DisableAlarmActions", "{'AlarmNames':['{name}']}"))
                        .read(json("monitoring", watch + "DescribeAlarms", alarms), "\"ActionsEnabled\":false"),
                kept("AWS::CloudWatch::CompositeAlarm", "'AlarmName':'{name}','AlarmRule':'FALSE'" + LIST)
                        .tags("cloudwatch:TagResource")
                        .change(json("monitoring", watch + "DisableAlarmActions", "{'AlarmNames':['{name}']}"))
                        .read(json("monitoring", watch + "DescribeAlarms", alarms), "\"ActionsEnabled\":false"),
                kept("AWS::CloudWatch::Dashboard", """
                        'DashboardName':'{name}','DashboardBody':'{\\"widgets\\":[]}'""" + LIST)
                        .tags("cloudwatch:TagResource")
                        .change(json("monitoring", watch + "PutDashboard", """
                                {'DashboardName':'{name}',
                                'DashboardBody':'{\\"start\\":\\"-PT9H\\",\\"widgets\\":[]}'}"""))
                        .read(json("monitoring", watch + "GetDashboard", "{'DashboardName':'{name}'}"), "-PT9H"),
                kept("AWS::CloudWatch::InsightRule", """
                        'RuleName':'{name}','RuleState':'ENABLED','RuleBody':'{\\"Schema\\":{\\"Name\\":
                        \\"CloudWatchLogRule\\",\\"Version\\":1},\\"LogGroupNames\\":[\\"/g\\"],
                        \\"LogFormat\\":\\"JSON\\",
                        \\"Contribution\\":{\\"Keys\\":[\\"$.k\\"],\\"Filters\\":[]},\\"AggregateOn\\":\\"Count\\"}'"""
                        .replace("\n", "") + LIST)
                        .tags("cloudwatch:TagResource")
                        .change(json("monitoring", watch + "DisableInsightRules", "{'RuleNames':['{name}']}"))
                        .read(json("monitoring", watch + "DescribeInsightRules", "{}"), "\"DISABLED\""),
                kept("AWS::CloudWatch::MetricStream", """
                        'Name':'{name}','OutputFormat':'json','RoleArn':'{role}',
                        'FirehoseArn':'arn:aws:firehose:us-east-1:{account}:deliverystream/metrics'""" + LIST)
                        .tags("cloudwatch:TagResource")
                        .change(json("monitoring", watch + "PutMetricStream", """
                                {'Name':'{name}','OutputFormat':'opentelemetry1.0','RoleArn':'{role}',
                                'FirehoseArn':'arn:aws:firehose:us-east-1:{account}:deliverystream/metrics'}"""))
                        .read(json("monitoring", watch + "GetMetricStream", "{'Name':'{name}'}"),
                                "opentelemetry1.0"),
                kept("AWS::Logs::Destination", """
                        'DestinationName':'{name}','RoleArn':'{role}',
                        'TargetArn':'arn:aws:kinesis:us-east-1:{account}:stream/first','DestinationPolicy':
                        '{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[]}'""" + LIST)
                        .before(stream("first"), stream("second"))
                        .tags("logs:TagResource")
                        .change(json("logs", "Logs_20140328.PutDestinationPolicy", """
                                {'destinationName':'{name}','accessPolicy':'{\\"Version\\":\\"2012-10-17\\",
                                \\"Statement\\":[{\\"Sid\\":\\"outside\\",\\"Effect\\":\\"Allow\\",\\"Principal\\":
                                {\\"AWS\\":\\"111122223333\\"},\\"Action\\":\\"logs:PutSubscriptionFilter\\",
                                \\"Resource\\":\\"*\\"}]}'}""".replace("\n", "")))
                        .read(json("logs", "Logs_20140328.DescribeDestinations", "{}"), "outside")
                        .then("stream/first", "stream/second", "logs:PutDestination"),
                kept("AWS::Logs::Delivery", """
                        'DeliverySourceName':{'Ref':'Source'},'FieldDelimiter':',',
                        'DeliveryDestinationArn':{'Fn::GetAtt':['Destination','Arn']}""" + LIST)
                        .with("""
                                'Source':{'Type':'AWS::Logs::DeliverySource','Properties':{'Name':'{name}',
                                'ResourceArn':'arn:aws:events:us-east-1:{account}:event-bus/orders',
                                'LogType':'ERROR_LOGS'}},
                                'Destination':{'Type':'AWS::Logs::DeliveryDestination','Properties':{'Name':'{name}',
                                'OutputFormat':'plain','DestinationResourceArn':
                                'arn:aws:logs:us-east-1:{account}:log-group:/orders'}}""", "${Resource}")
                        .tags("logs:TagResource")
                        .change(json("logs", "Logs_20140328.UpdateDeliveryConfiguration",
                                "{'id':'{ref}','fieldDelimiter':';'}"))
                        .read(json("logs", "Logs_20140328.GetDelivery", "{'id':'{ref}'}"), "\"fieldDelimiter\":\";\""),
                kept("AWS::APS::Workspace", """
                        'Alias':'first',
                        'AlertManagerDefinition':'alertmanager_config: |\\n  route:\\n    receiver: a\\n\
                          receivers:\\n    - name: a\\n'"""
                        + LIST)
                        .tags("aps:TagResource")
                        .change(rest("aps", "PUT", "/workspaces/{id}/alertmanager/definition",
                                "{'data':'" + otherAlerts + "'}"))
                        .read(rest("aps", "GET", "/workspaces/{id}/alertmanager/definition", null),
                                otherAlerts)
                        .then("'first'", "'second'", "aps:UpdateWorkspaceAlias"),
                kept("AWS::RDS::EventSubscription", """
                        'SubscriptionName':'{name}','Enabled':true,
                        'SnsTopicArn':'arn:aws:sns:us-east-1:{account}:{name}'""" + LIST)
                        .before(query("sns", "CreateTopic", "Name", "{name}"))
                        .tags("rds:AddTagsToResource")
                        .change(query("rds", "ModifyEventSubscription", "SubscriptionName", "{name}",
                                "Enabled", "false"))
                        .read(query("rds", "DescribeEventSubscriptions", "SubscriptionName", "{name}"),
                                "<Enabled>false</Enabled>"),
                kept("AWS::Redshift::EventSubscription", """
                        'SubscriptionName':'{name}','Enabled':true,
                        'SnsTopicArn':'arn:aws:sns:us-east-1:{account}:{name}'""" + LIST)
                        .before(query("sns", "CreateTopic", "Name", "{name}"))
                        .tags("redshift:CreateTags")
                        .change(query("redshift", "ModifyEventSubscription", "SubscriptionName", "{name}",
                                "Enabled", "false"))
                        .read(query("redshift", "DescribeEventSubscriptions", "SubscriptionName", "{name}"),
                                "<Enabled>false</Enabled>"));
    }

    static Stream<Kept> devices() {
        return Stream.of(
                kept("AWS::KinesisVideo::Stream", """
                        'Name':'{name}','DeviceName':'first','MediaType':'video/h264',
                        'DataRetentionInHours':5""" + LIST)
                        .tags("kinesisvideo:TagStream")
                        .change(rest("kinesisvideo", "POST", "/updateDataRetention", """
                                {'StreamName':'{name}','CurrentVersion':'{version}','DataRetentionChangeInHours':2,
                                'Operation':'INCREASE_DATA_RETENTION'}"""))
                        .read(rest("kinesisvideo", "POST", "/describeStream", "{'StreamName':'{name}'}"),
                                "\"DataRetentionInHours\":7")
                        .then("'first'", "'second'", "kinesisvideo:UpdateStream"),
                kept("AWS::IoT::Authorizer", """
                        'AuthorizerName':'{name}','Status':'ACTIVE','SigningDisabled':true,
                        'AuthorizerFunctionArn':'arn:aws:lambda:us-east-1:{account}:function:f'""" + LIST)
                        .tags("iot:TagResource")
                        .change(rest("iot", "PUT", "/authorizer/{name}", "{'status':'INACTIVE'}"))
                        .read(rest("iot", "GET", "/authorizer/{name}", null), "INACTIVE"),
                kept("AWS::IoT::DomainConfiguration", """
                        'DomainConfigurationName':'{name}','DomainConfigurationStatus':'ENABLED'""" + LIST)
                        .tags("iot:TagResource")
                        .change(rest("iot", "PUT", "/domainConfigurations/{name}",
                                "{'domainConfigurationStatus':'DISABLED'}"))
                        .read(rest("iot", "GET", "/domainConfigurations/{name}", null), "DISABLED"),
                kept("AWS::IoT::TopicRule", """
                        'RuleName':'kept','TopicRulePayload':{'Sql':'SELECT * FROM a','RuleDisabled':false,
                        'Actions':[{'Republish':{'Topic':'b','RoleArn':'{role}'}}]}""" + LIST)
                        .tags("iot:TagResource")
                        .change(rest("iot", "POST", "/rules/kept/disable", null))
                        .read(rest("iot", "GET", "/rules/kept", null), "\"ruleDisabled\":true"),
                kept("AWS::IoT::Policy", """
                        'PolicyName':'{name}','PolicyDocument':{'Version':'2012-10-17','Statement':[
                        {'Effect':'Allow','Action':'iot:Connect','Resource':'*'}]}""" + LIST)
                        .tags("iot:TagResource")
                        .change(rest("iot", "POST", "/policies/{name}/version?setAsDefault=true", """
                                {'policyDocument':'{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[{
                                \\"Effect\\":\\"Deny\\",
                                \\"Action\\":\\"iot:Publish\\",\\"Resource\\":\\"*\\"}]}'}""".replace("\n", "")))
                        .read(rest("iot", "GET", "/policies/{name}", null), "iot:Publish"));
    }

    static Stream<Kept> networks() {
        String firewall = "NetworkFirewall_20201112.";
        return Stream.of(
                kept("AWS::NetworkFirewall::Firewall", """
                        'FirewallName':'{name}','VpcId':'vpc-1','SubnetMappings':[{'SubnetId':'subnet-1'}],
                        'FirewallPolicyArn':'arn:aws:network-firewall:us-east-1:{account}:firewall-policy/{name}',
                        'DeleteProtection':true,'Description':'first'""" + LIST)
                        .before(json("network-firewall", firewall + "CreateFirewallPolicy", """
                                {'FirewallPolicyName':'{name}','FirewallPolicy':{'StatelessDefaultActions':['aws:pass'],
                                'StatelessFragmentDefaultActions':['aws:pass']}}"""))
                        .tags("network-firewall:TagResource")
                        .change(json("network-firewall", firewall + "UpdateFirewallDeleteProtection",
                                "{'FirewallName':'{name}','DeleteProtection':false}"))
                        .read(json("network-firewall", firewall + "DescribeFirewall", "{'FirewallName':'{name}'}"),
                                "\"DeleteProtection\":false")
                        .then("'first'", "'second'", "network-firewall:UpdateFirewallDescription"),
                kept("AWS::ElasticLoadBalancing::LoadBalancer", """
                        'LoadBalancerName':'kept','AvailabilityZones':['us-east-1a'],
                        'Listeners':[{'LoadBalancerPort':'80','InstancePort':'80','Protocol':'HTTP'}],
                        'ConnectionSettings':{'IdleTimeout':30},'HealthCheck':{'Target':'TCP:80','Interval':'30',
                        'Timeout':'5','HealthyThreshold':'3','UnhealthyThreshold':'5'}""" + LIST)
                        .tags("elasticloadbalancing:AddTags")
                        .change(query("elasticloadbalancing", "ModifyLoadBalancerAttributes", "Version", "2012-06-01",
                                "LoadBalancerName", "kept",
                                "LoadBalancerAttributes.ConnectionSettings.IdleTimeout", "77"))
                        .read(query("elasticloadbalancing", "DescribeLoadBalancerAttributes", "Version", "2012-06-01",
                                "LoadBalancerName", "kept"), "<IdleTimeout>77</IdleTimeout>")
                        .then("'HealthyThreshold':'3'", "'HealthyThreshold':'4'",
                                "elasticloadbalancing:ConfigureHealthCheck"),
                kept("AWS::GlobalAccelerator::Accelerator", "'Name':'{name}','Enabled':true" + LIST)
                        .tags("globalaccelerator:TagResource")
                        .change(json("globalaccelerator", "GlobalAccelerator_V20180706.UpdateAccelerator",
                                "{'AcceleratorArn':'{ref}','Enabled':false}"))
                        .read(json("globalaccelerator", "GlobalAccelerator_V20180706.DescribeAccelerator",
                                "{'AcceleratorArn':'{ref}'}"), "\"Enabled\":false"),
                kept("AWS::ServiceDiscovery::HttpNamespace", "'Name':'{name}','Description':'first'" + LIST)
                        .change(json("servicediscovery", "Route53AutoNaming_v20170314.TagResource", """
                                {'ResourceARN':'arn:aws:servicediscovery:us-east-1:{account}:namespace/{ref}',
                                'Tags':[{'Key':'team','Value':'outside'}]}"""))
                        .read(json("servicediscovery", "Route53AutoNaming_v20170314.ListTagsForResource",
                                "{'ResourceARN':'arn:aws:servicediscovery:us-east-1:{account}:namespace/{ref}'}"),
                                "outside")
                        .then("'first'", "'second'", "servicediscovery:UpdateHttpNamespace"),
                kept("AWS::ServiceDiscovery::Service", """
                        'Name':'kept','NamespaceId':{'Ref':'Namespace'},'Type':'HTTP','Description':'first',
                        'ServiceAttributes':{'mode':'template'}""" + LIST)
                        .with("""
                                'Namespace':{'Type':'AWS::ServiceDiscovery::HttpNamespace',
                                'Properties':{'Name':'{name}'}}""", "${Resource}")
                        .tags("servicediscovery:TagResource")
                        .change(json("servicediscovery", "Route53AutoNaming_v20170314.UpdateServiceAttributes",
                                "{'ServiceId':'{ref}','Attributes':{'mode':'outside'}}"))
                        .read(json("servicediscovery", "Route53AutoNaming_v20170314.GetServiceAttributes",
                                "{'ServiceId':'{ref}'}"), "outside")
                        .then("'first'", "'second'", "servicediscovery:UpdateService"),
                kept("AWS::Route53Resolver::ResolverRule", """
                        'Name':'template','RuleType':'SYSTEM','DomainName':'inside.example.com'""" + LIST)
                        .tags("route53resolver:TagResource")
                        .change(json("route53resolver", "Route53Resolver.UpdateResolverRule",
                                "{'ResolverRuleId':'{ref}','Config':{'Name':'outside'}}"))
                        .read(json("route53resolver", "Route53Resolver.GetResolverRule",
                                "{'ResolverRuleId':'{ref}'}"), "outside"),
                kept("AWS::Route53Resolver::ResolverEndpoint", """
                        'Name':'template','Direction':'OUTBOUND','SecurityGroupIds':[{'Ref':'Group'}],'IpAddresses':[
                        {'SubnetId':{'Ref':'First'},'Ip':'10.93.1.10'},
                        {'SubnetId':{'Ref':'Second'},'Ip':'10.93.2.10'}]""" + LIST)
                        .with("""
                                'Vpc':{'Type':'AWS::EC2::VPC','Properties':{'CidrBlock':'10.93.0.0/16'}},
                                'First':{'Type':'AWS::EC2::Subnet','Properties':{'VpcId':{'Ref':'Vpc'},
                                'CidrBlock':'10.93.1.0/24'}},
                                'Second':{'Type':'AWS::EC2::Subnet','Properties':{'VpcId':{'Ref':'Vpc'},
                                'CidrBlock':'10.93.2.0/24'}},
                                'Group':{'Type':'AWS::EC2::SecurityGroup','Properties':{'VpcId':{'Ref':'Vpc'},
                                'GroupDescription':'resolver'}}""", "${Resource}")
                        .tags("route53resolver:TagResource")
                        .change(json("route53resolver", "Route53Resolver.UpdateResolverEndpoint",
                                "{'ResolverEndpointId':'{ref}','Name':'outside'}"))
                        .read(json("route53resolver", "Route53Resolver.GetResolverEndpoint",
                                "{'ResolverEndpointId':'{ref}'}"), "outside")
                        .then("'Ip':'10.93.2.10'", "'Ip':'10.93.2.20'",
                                "route53resolver:*ResolverEndpointIpAddress"),
                kept("AWS::Transfer::User", """
                        'ServerId':{'Fn::GetAtt':['Server','ServerId']},'UserName':'kept','Role':'{role}',
                        'HomeDirectory':'/template','SshPublicKeys':[]""" + LIST)
                        .with("""
                                'Server':{'Type':'AWS::Transfer::Server','Properties':{'Protocols':['SFTP'],
                                'IdentityProviderType':'SERVICE_MANAGED','EndpointType':'PUBLIC'}}""",
                                "${Server.ServerId}")
                        .tags("transfer:TagResource")
                        .change(json("transfer", "TransferService.UpdateUser",
                                "{'ServerId':'{ref}','UserName':'kept','HomeDirectory':'/outside'}"))
                        .read(json("transfer", "TransferService.DescribeUser",
                                "{'ServerId':'{ref}','UserName':'kept'}"),
                                "/outside")
                        .then("'SshPublicKeys':[]", "'SshPublicKeys':['ssh-ed25519 "
                                + "AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl']",
                                "transfer:ImportSshPublicKey"),
                kept("AWS::MSK::Cluster", """
                        'ClusterName':'{name}','KafkaVersion':'3.6.0','NumberOfBrokerNodes':2,
                        'EnhancedMonitoring':'DEFAULT','BrokerNodeGroupInfo':{'InstanceType':'kafka.m5.large',
                        'ClientSubnets':['subnet-aaa','subnet-bbb'],
                        'StorageInfo':{'EBSStorageInfo':{'VolumeSize':100}}}""" + MAP)
                        .change(rest("kafka", "POST", "/v1/tags/{encoded}", "{'tags':{'team':'outside'}}"))
                        .read(rest("kafka", "GET", "/v1/tags/{encoded}", null), "outside")
                        .then("'VolumeSize':100", "'VolumeSize':200", "kafka:UpdateBrokerStorage"),
                kept("AWS::Route53::HostedZone", """
                        'Name':'{name}.example.com','HostedZoneConfig':{'Comment':'first'},
                        'HostedZoneTags':[{'Key':'team','Value':'red'}]""")
                        .change(rest("route53", "POST", "/2013-04-01/tags/hostedzone/{ref}", """
                                <ChangeTagsForResourceRequest xmlns="https://route53.amazonaws.com/doc/2013-04-01/">
                                <AddTags><Tag><Key>team</Key><Value>outside</Value></Tag></AddTags>
                                </ChangeTagsForResourceRequest>"""))
                        .read(rest("route53", "GET", "/2013-04-01/tags/hostedzone/{ref}", null), "outside")
                        .then("'first'", "'second'", "route53:UpdateHostedZoneComment"),
                kept("AWS::Transfer::Server", """
                        'Protocols':['SFTP'],'IdentityProviderType':'SERVICE_MANAGED','EndpointType':'PUBLIC',
                        'SecurityPolicyName':'TransferSecurityPolicy-2024-01'""" + LIST)
                        .tags("transfer:TagResource")
                        .change(json("transfer", "TransferService.UpdateServer",
                                "{'ServerId':'{id}','SecurityPolicyName':'TransferSecurityPolicy-2020-06'}"))
                        .read(json("transfer", "TransferService.DescribeServer", "{'ServerId':'{id}'}"),
                                "TransferSecurityPolicy-2020-06"));
    }

    static Stream<Kept> deployments() {
        String containers = "AmazonEC2ContainerServiceV20141113.";
        String deploy = "CodeDeploy_20141006.";
        String application = "'App':{'Type':'AWS::AppConfig::Application','Properties':{'Name':'{name}'}}";
        return Stream.of(
                kept("AWS::StepFunctions::StateMachine", """
                        'StateMachineName':'{name}','RoleArn':'{role}',
                        'Definition':{'StartAt':'Done','States':{'Done':{'Type':'Succeed'}}}""" + LIST)
                        .tags("states:TagResource")
                        .change(json("states", "AWSStepFunctions.UpdateStateMachine", """
                                {'stateMachineArn':'{ref}','definition':'{\\"Comment\\":\\"outside\\",
                                \\"StartAt\\":\\"Done\\",
                                \\"States\\":{\\"Done\\":{\\"Type\\":\\"Succeed\\"}}}'}""".replace("\n", "")))
                        .read(json("states", "AWSStepFunctions.DescribeStateMachine", "{'stateMachineArn':'{ref}'}"),
                                "outside"),
                kept("AWS::ECS::Cluster", """
                        'ClusterName':'{name}','CapacityProviders':['FARGATE'],
                        'ClusterSettings':[{'Name':'containerInsights','Value':'enabled'}]""" + LIST)
                        .tags("ecs:TagResource")
                        .change(json("ecs", containers + "UpdateClusterSettings",
                                "{'cluster':'{name}','settings':[{'name':'containerInsights','value':'disabled'}]}"))
                        .read(json("ecs", containers + "DescribeClusters",
                                "{'clusters':['{name}'],'include':['SETTINGS']}"), "\"disabled\"")
                        .then("['FARGATE']", "['FARGATE','FARGATE_SPOT']", "ecs:PutClusterCapacityProviders"),
                kept("AWS::ECS::CapacityProvider", """
                        'Name':'{name}','AutoScalingGroupProvider':{'AutoScalingGroupArn':
                        'arn:aws:autoscaling:us-east-1:{account}:autoScalingGroup:x:autoScalingGroupName/asg-x',
                        'ManagedScaling':{'Status':'ENABLED','TargetCapacity':80}}""" + LIST)
                        .tags("ecs:TagResource")
                        .change(json("ecs", containers + "UpdateCapacityProvider", """
                                {'name':'{name}','autoScalingGroupProvider':
                                {'managedScaling':{'targetCapacity':55}}}"""))
                        .read(json("ecs", containers + "DescribeCapacityProviders",
                                "{'capacityProviders':['{name}']}"), "\"targetCapacity\":55"),
                kept("AWS::CodeDeploy::DeploymentGroup", """
                        'ApplicationName':'{name}','DeploymentGroupName':'group','ServiceRoleArn':'{role}',
                        'DeploymentConfigName':'CodeDeployDefault.AllAtOnce'""" + LIST)
                        .before(json("codedeploy", deploy + "CreateApplication", "{'applicationName':'{name}'}"))
                        .tags("codedeploy:TagResource")
                        .change(json("codedeploy", deploy + "UpdateDeploymentGroup", """
                                {'applicationName':'{name}','currentDeploymentGroupName':'group',
                                'deploymentConfigName':'CodeDeployDefault.OneAtATime'}"""))
                        .read(json("codedeploy", deploy + "GetDeploymentGroup",
                                "{'applicationName':'{name}','deploymentGroupName':'group'}"), "OneAtATime"),
                kept("AWS::CodePipeline::Pipeline", """
                        'Name':'{name}','RoleArn':'{role}','ArtifactStore':{'Type':'S3','Location':'first'},'Stages':[
                        {'Name':'Gate','Actions':[{'Name':'Gate','ActionTypeId':{'Category':'Approval','Owner':'AWS',
                        'Provider':'Manual','Version':'1'}}]},
                        {'Name':'Release','Actions':[{'Name':'Release','ActionTypeId':{'Category':'Approval',
                        'Owner':'AWS','Provider':'Manual','Version':'1'}}]}],
                        'DisableInboundStageTransitions':[{'StageName':'Release','Reason':'template'}]""" + LIST)
                        .change(json("codepipeline", "CodePipeline_20150709.DisableStageTransition", """
                                {'pipelineName':'{name}','stageName':'Release','transitionType':'Inbound',
                                'reason':'outside'}"""))
                        .read(json("codepipeline", "CodePipeline_20150709.GetPipelineState", "{'name':'{name}'}"),
                                "outside")
                        .then("'first'", "'second'", "codepipeline:UpdatePipeline"),
                kept("AWS::Lambda::EventSourceMapping", """
                        'FunctionName':{'Ref':'Function'},'EventSourceArn':'arn:aws:sqs:us-east-1:{account}:{name}',
                        'BatchSize':5""" + LIST)
                        .with("""
                                'Function':{'Type':'AWS::Lambda::Function','Properties':{'Role':'{role}',
                                'Runtime':'nodejs22.x','Handler':'index.handler',
                                'Code':{'ZipFile':'exports.handler = async () => 1;'}}}""", "${Resource}")
                        .before(query("sqs", "CreateQueue", "QueueName", "{name}"))
                        .tags("lambda:TagResource")
                        .change(rest("lambda", "PUT", "/2015-03-31/event-source-mappings/{ref}", "{'BatchSize':7}"))
                        .read(rest("lambda", "GET", "/2015-03-31/event-source-mappings/{ref}", null),
                                "\"BatchSize\":7"),
                kept("AWS::ElasticBeanstalk::Application", """
                        'ApplicationName':'{name}','Description':'template','ResourceLifecycleConfig':{
                        'ServiceRole':'{role}',
                        'VersionLifecycleConfig':{'MaxCountRule':{'Enabled':true,'MaxCount':5}}}""")
                        .change(query("elasticbeanstalk", "UpdateApplication", "ApplicationName", "{name}",
                                "Description", "outside"))
                        .read(query("elasticbeanstalk", "DescribeApplications", "ApplicationNames.member.1", "{name}"),
                                "outside")
                        .then("'MaxCount':5", "'MaxCount':6",
                                "elasticbeanstalk:UpdateApplicationResourceLifecycle"),
                kept("AWS::ElasticBeanstalk::Environment", """
                        'ApplicationName':'{name}','EnvironmentName':'kept','Description':'template'""" + LIST)
                        .before(query("elasticbeanstalk", "CreateApplication", "ApplicationName", "{name}"))
                        .tags("elasticbeanstalk:AddTags")
                        .change(query("elasticbeanstalk", "UpdateEnvironment", "EnvironmentName", "kept",
                                "Description", "outside"))
                        .read(query("elasticbeanstalk", "DescribeEnvironments", "EnvironmentNames.member.1", "kept"),
                                "outside"),
                kept("AWS::Lambda::CodeSigningConfig", """
                        'Description':'template','AllowedPublishers':{'SigningProfileVersionArns':[
                        'arn:aws:signer:us-east-1:{account}:/signing-profiles/p/abcdefghij']}""" + LIST)
                        .tags("lambda:TagResource")
                        .change(rest("lambda", "PUT", "/2020-04-22/code-signing-configs/{ref}",
                                "{'CodeSigningPolicies':{'UntrustedArtifactOnDeployment':'Enforce'}}"))
                        .read(rest("lambda", "GET", "/2020-04-22/code-signing-configs/{ref}", null), "Enforce"),
                kept("AWS::AppConfig::Application", "'Name':'{name}','Description':'template'" + LIST)
                        .tags("appconfig:TagResource")
                        .change(rest("appconfig", "PATCH", "/applications/{ref}", "{'Description':'outside'}"))
                        .read(rest("appconfig", "GET", "/applications/{ref}", null), "outside"),
                kept("AWS::AppConfig::Environment",
                        "'ApplicationId':{'Ref':'App'},'Name':'kept','Description':'template'" + LIST)
                        .with(application, "${App}/environments/${Resource}")
                        .tags("appconfig:TagResource")
                        .change(rest("appconfig", "PATCH", "/applications/{ref}", "{'Description':'outside'}"))
                        .read(rest("appconfig", "GET", "/applications/{ref}", null), "outside"),
                kept("AWS::AppConfig::ConfigurationProfile", """
                        'ApplicationId':{'Ref':'App'},'Name':'kept','LocationUri':'hosted',
                        'Description':'template'""" + LIST)
                        .with(application, "${App}/configurationprofiles/${Resource}")
                        .tags("appconfig:TagResource")
                        .change(rest("appconfig", "PATCH", "/applications/{ref}", "{'Description':'outside'}"))
                        .read(rest("appconfig", "GET", "/applications/{ref}", null), "outside"),
                kept("AWS::AppConfig::DeploymentStrategy", """
                        'Name':'{name}','Description':'template','DeploymentDurationInMinutes':0,'GrowthFactor':100,
                        'ReplicateTo':'NONE'""" + LIST)
                        .tags("appconfig:TagResource")
                        .change(rest("appconfig", "PATCH", "/deploymentstrategies/{ref}", "{'Description':'outside'}"))
                        .read(rest("appconfig", "GET", "/deploymentstrategies/{ref}", null), "outside"),
                kept("AWS::ApplicationAutoScaling::ScalableTarget", """
                        'ServiceNamespace':'ecs','ResourceId':'service/kept/kept',
                        'ScalableDimension':'ecs:service:DesiredCount','MinCapacity':1,'MaxCapacity':9""" + MAP)
                        .tags("application-autoscaling:TagResource")
                        .change(json("application-autoscaling", "AnyScaleFrontendService.RegisterScalableTarget", """
                                {'ServiceNamespace':'ecs','ResourceId':'service/kept/kept',
                                'ScalableDimension':'ecs:service:DesiredCount','MinCapacity':7}"""))
                        .read(json("application-autoscaling", "AnyScaleFrontendService.DescribeScalableTargets",
                                "{'ServiceNamespace':'ecs'}"), "\"MinCapacity\":7"));
    }

    static Stream<Kept> gateways() {
        String domain = "'arn:aws:acm:us-east-1:{account}:certificate/test'";
        return Stream.of(
                kept("AWS::ApiGateway::ApiKey", "'Name':'{name}','Enabled':true" + LIST)
                        .tags("apigateway:PUT")
                        .change(rest("apigateway", "PATCH", "/apikeys/{ref}", patch("/enabled", "false")))
                        .read(rest("apigateway", "GET", "/apikeys/{ref}", null), "\"enabled\":false"),
                kept("AWS::ApiGateway::UsagePlan", """
                        'UsagePlanName':'{name}','Throttle':{'RateLimit':5,'BurstLimit':5}""" + LIST)
                        .tags("apigateway:PUT")
                        .change(rest("apigateway", "PATCH", "/usageplans/{ref}", patch("/throttle/burstLimit", "77")))
                        .read(rest("apigateway", "GET", "/usageplans/{ref}", null), "\"burstLimit\":77"),
                kept("AWS::ApiGateway::DomainName",
                        "'DomainName':'{name}.example.com','RegionalCertificateArn':" + domain
                        + ",'EndpointConfiguration':{'Types':['REGIONAL']},'SecurityPolicy':'TLS_1_2'" + LIST)
                        .tags("apigateway:PUT")
                        .change(rest("apigateway", "PATCH", "/domainnames/{ref}", patch("/securityPolicy", "TLS_1_0")))
                        .read(rest("apigateway", "GET", "/domainnames/{ref}", null), "TLS_1_0"),
                kept("AWS::ApiGateway::RestApi", """
                        'Name':'{name}','Description':'first',
                        'Body':{'swagger':'2.0','info':{'title':'t','version':'1'},
                        'paths':{}}""" + LIST)
                        .tags("apigateway:PUT")
                        .change(rest("apigateway", "PUT", "/restapis/{ref}?mode=merge", """
                                {'swagger':'2.0','info':{'title':'t','version':'1'},'paths':{'/outside':{'get':{
                                'responses':{'200':{'description':'ok'}}}}}}"""))
                        .read(rest("apigateway", "GET", "/restapis/{ref}/resources", null), "/outside")
                        .then("'first'", "'second'", "apigateway:PATCH"),
                kept("AWS::ApiGateway::Stage", """
                        'RestApiId':{'Ref':'Api'},'DeploymentId':{'Ref':'Deployment'},'StageName':'live',
                        'Variables':{'mode':'template'}""" + LIST)
                        .with("""
                                'Api':{'Type':'AWS::ApiGateway::RestApi','Properties':{'Name':'{name}'}},
                                'Method':{'Type':'AWS::ApiGateway::Method','Properties':{'RestApiId':{'Ref':'Api'},
                                'ResourceId':{'Fn::GetAtt':['Api','RootResourceId']},'HttpMethod':'GET',
                                'AuthorizationType':'NONE','Integration':{'Type':'MOCK'}}},
                                'Deployment':{'Type':'AWS::ApiGateway::Deployment','DependsOn':'Method',
                                'Properties':{'RestApiId':{'Ref':'Api'}}}""", "${Api}/stages/${Resource}")
                        .tags("apigateway:PUT")
                        .change(rest("apigateway", "PATCH", "/restapis/{ref}", patch("/variables/mode", "outside")))
                        .read(rest("apigateway", "GET", "/restapis/{ref}", null), "outside"),
                kept("AWS::ApiGatewayV2::Stage", """
                        'ApiId':{'Ref':'Api'},'StageName':'live','StageVariables':{'mode':'template'}""" + MAP)
                        .with("""
                                'Api':{'Type':'AWS::ApiGatewayV2::Api','Properties':{'Name':'{name}',
                                'ProtocolType':'HTTP'}}""", "${Api}/stages/${Resource}")
                        .tags("apigateway:POST")
                        .change(rest("apigateway", "PATCH", "/v2/apis/{ref}", "{'stageVariables':{'mode':'outside'}}"))
                        .read(rest("apigateway", "GET", "/v2/apis/{ref}", null), "outside"),
                kept("AWS::ApiGatewayV2::Api", "'Name':'{name}','ProtocolType':'HTTP','DisableExecuteApiEndpoint':true"
                        + MAP)
                        .tags("apigateway:P*")
                        .change(rest("apigateway", "PATCH", "/v2/apis/{ref}", "{'disableExecuteApiEndpoint':false}"))
                        .read(rest("apigateway", "GET", "/v2/apis/{ref}", null), "\"disableExecuteApiEndpoint\":false"),
                kept("AWS::ApiGatewayV2::Api", """
                        'Body':{'openapi':'3.0.1','info':{'title':'{name}','version':'1'},'paths':{}}""" + MAP)
                        .tags("apigateway:P*")
                        .change(rest("apigateway", "PATCH", "/v2/apis/{ref}", "{'name':'outside'}"))
                        .read(rest("apigateway", "GET", "/v2/apis/{ref}", null), "outside"),
                kept("AWS::ApiGatewayV2::VpcLink", "'Name':'{name}','SubnetIds':['subnet-1']" + MAP)
                        .tags("apigateway:P*")
                        .change(rest("apigateway", "PATCH", "/v2/vpclinks/{ref}", "{'name':'outside'}"))
                        .read(rest("apigateway", "GET", "/v2/vpclinks/{ref}", null), "outside"),
                kept("AWS::ApiGatewayV2::DomainName", "'DomainName':'{name}.example.com','DomainNameConfigurations':["
                        + "{'EndpointType':'REGIONAL','IpAddressType':'ipv4','CertificateArn':" + domain + "}]" + MAP)
                        .tags("apigateway:P*")
                        .change(rest("apigateway", "PATCH", "/v2/domainnames/{ref}", "{'domainNameConfigurations':["
                                + "{'endpointType':'REGIONAL','ipAddressType':'ipv4','certificateArn':"
                                + domain.replace("test", "outside") + "}]}"))
                        .read(rest("apigateway", "GET", "/v2/domainnames/{ref}", null), "certificate/outside"),
                kept("AWS::AppSync::GraphQLApi", """
                        'Name':'{name}','AuthenticationType':'API_KEY','XrayEnabled':true""" + LIST)
                        .tags("appsync:TagResource")
                        .change(rest("appsync", "POST", "/v1/apis/{id}",
                                "{'name':'{name}','authenticationType':'API_KEY','xrayEnabled':false}"))
                        .read(rest("appsync", "GET", "/v1/apis/{id}", null), "\"xrayEnabled\":false"),
                kept("AWS::AppSync::DomainName", "'DomainName':'{name}.example.com','Description':'template',"
                        + "'CertificateArn':" + domain + LIST)
                        .tags("appsync:TagResource")
                        .change(rest("appsync", "POST", "/v1/domainnames/{name}.example.com",
                                "{'description':'outside'}"))
                        .read(rest("appsync", "GET", "/v1/domainnames/{name}.example.com", null), "outside"));
    }

    static Stream<Kept> others() {
        String keys = "PaymentCryptographyControlPlane.";
        String image = "{account}.dkr.ecr.us-east-1.amazonaws.com/kept:latest";
        String agent = "'RoleArn':'{role}','NetworkConfiguration':{'NetworkMode':'PUBLIC'},'AgentRuntimeArtifact':{"
                + "'ContainerConfiguration':{'ContainerUri':'" + image + "'}}";
        return Stream.of(
                kept("AWS::SES::EmailIdentity", """
                        'EmailIdentity':'{name}.example.com','DkimAttributes':{'SigningEnabled':true},
                        'FeedbackAttributes':{'EmailForwardingEnabled':true}""" + LIST)
                        .tags("ses:TagResource")
                        .change(rest("ses", "PUT", "/v2/email/identities/{name}.example.com/dkim",
                                "{'SigningEnabled':false}"))
                        .read(rest("ses", "GET", "/v2/email/identities/{name}.example.com", null),
                                "\"SigningEnabled\":false")
                        .then("'EmailForwardingEnabled':true", "'EmailForwardingEnabled':false",
                                "ses:PutEmailIdentityFeedbackAttributes"),
                kept("AWS::SES::ConfigurationSet", """
                        'Name':'{name}','SendingOptions':{'SendingEnabled':true},
                        'ReputationOptions':{'ReputationMetricsEnabled':false}""" + LIST)
                        .tags("ses:TagResource")
                        .change(rest("ses", "PUT", "/v2/email/configuration-sets/{name}/sending",
                                "{'SendingEnabled':false}"))
                        .read(rest("ses", "GET", "/v2/email/configuration-sets/{name}", null),
                                "\"SendingEnabled\":false")
                        .then("'ReputationMetricsEnabled':false", "'ReputationMetricsEnabled':true",
                                "ses:PutConfigurationSetReputationOptions"),
                kept("AWS::PaymentCryptography::Key", """
                        'Enabled':true,'Exportable':true,'KeyAttributes':{
                        'KeyUsage':'TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY',
                        'KeyClass':'SYMMETRIC_KEY','KeyAlgorithm':'AES_128','KeyModesOfUse':{'Encrypt':true,
                        'Decrypt':true}}""" + LIST)
                        .tags("payment-cryptography:TagResource")
                        .change(json("payment-cryptography", keys + "StopKeyUsage", "{'KeyIdentifier':'{ref}'}"))
                        .read(json("payment-cryptography", keys + "GetKey", "{'KeyIdentifier':'{ref}'}"),
                                "\"Enabled\":false"),
                kept("AWS::ACMPCA::CertificateAuthority", """
                        'Type':'ROOT','KeyAlgorithm':'RSA_2048','SigningAlgorithm':'SHA256WITHRSA',
                        'Subject':{'CommonName':'kept'},
                        'RevocationConfiguration':{'OcspConfiguration':{'Enabled':false}}""" + LIST)
                        .change(json("acm-pca", "ACMPrivateCA.TagCertificateAuthority",
                                "{'CertificateAuthorityArn':'{ref}','Tags':[{'Key':'team','Value':'outside'}]}"))
                        .read(json("acm-pca", "ACMPrivateCA.ListTags", "{'CertificateAuthorityArn':'{ref}'}"),
                                "outside")
                        .then("'OcspConfiguration'", "'CrlConfiguration'", "acm-pca:UpdateCertificateAuthority"),
                kept("AWS::Backup::LogicallyAirGappedBackupVault", """
                        'BackupVaultName':'{name}','MinRetentionDays':7,'MaxRetentionDays':30,
                        'BackupVaultTags':{'team':'red'},'AccessPolicy':{'Version':'2012-10-17','Statement':[
                        {'Sid':'template','Effect':'Deny','Principal':'*','Action':'backup:CopyIntoBackupVault',
                        'Resource':'*'}]}""")
                        .tags("backup:TagResource")
                        .change(rest("backup", "PUT", "/backup-vaults/{name}/access-policy", """
                                {'Policy':'{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[{\\"Sid\\":\\"outside\\",
                                \\"Effect\\":\\"Deny\\",\\"Principal\\":\\"*\\",
                                \\"Action\\":\\"backup:CopyIntoBackupVault\\",
                                \\"Resource\\":\\"*\\"}]}'}""".replace("\n", "")))
                        .read(rest("backup", "GET", "/backup-vaults/{name}/access-policy", null), "outside"),
                kept("AWS::SSO::Instance", "'Name':'template'" + LIST)
                        .tags("sso:TagResource")
                        .change(json("sso", "SWBExternalService.UpdateInstance",
                                "{'InstanceArn':'{ref}','Name':'outside'}"))
                        .read(json("sso", "SWBExternalService.DescribeInstance", "{'InstanceArn':'{ref}'}"), "outside"),
                kept("AWS::BedrockAgentCore::Memory", """
                        'Name':'kept','EventExpiryDuration':30,'Description':'template'""" + MAP)
                        .tags("bedrock-agentcore:TagResource")
                        .change(rest("bedrock-agentcore", "PUT", "/memories/{id}/update",
                                "{'clientToken':'0123456789012345678901234567890123','description':'outside'}"))
                        .read(rest("bedrock-agentcore", "GET", "/memories/{id}/details", null), "outside"),
                kept("AWS::BedrockAgentCore::Runtime",
                        "'AgentRuntimeName':'kept','Description':'template'," + agent + MAP)
                        .tags("bedrock-agentcore:TagResource")
                        .change(rest("bedrock-agentcore", "PUT", "/runtimes/{id}/", """
                                {'agentRuntimeArtifact':{'containerConfiguration':{'containerUri':'"""
                                + image + """
                                '}},'roleArn':'{role}','networkConfiguration':{'networkMode':'PUBLIC'},
                                'description':'outside'}"""))
                        .read(rest("bedrock-agentcore", "GET", "/runtimes/{id}/", null), "outside"),
                kept("AWS::BedrockAgentCore::RuntimeEndpoint", """
                        'AgentRuntimeId':{'Fn::GetAtt':['Runtime','AgentRuntimeId']},'Name':'kept',
                        'Description':'template'""" + MAP)
                        .with("'Runtime':{'Type':'AWS::BedrockAgentCore::Runtime','Properties':{"
                                + "'AgentRuntimeName':'kept'," + agent + "}}",
                                "${Runtime.AgentRuntimeId}/runtime-endpoints/kept")
                        .tags("bedrock-agentcore:TagResource")
                        .change(rest("bedrock-agentcore", "PUT", "/runtimes/{ref}/", "{'description':'outside'}"))
                        .read(rest("bedrock-agentcore", "GET", "/runtimes/{ref}/", null), "outside"),
                kept("AWS::GuardDuty::MalwareProtectionPlan", """
                        'Role':'{role}','ProtectedResource':{'S3Bucket':{'BucketName':'{name}'}},
                        'Actions':{'Tagging':{'Status':'ENABLED'}}""" + LIST)
                        .before(rest("s3", "PUT", "/{name}", null))
                        .tags("guardduty:TagResource")
                        .change(rest("guardduty", "PATCH", "/malware-protection-plan/{ref}",
                                "{'actions':{'tagging':{'status':'DISABLED'}}}"))
                        .read(rest("guardduty", "GET", "/malware-protection-plan/{ref}", null), "DISABLED"),
                kept("AWS::Pipes::Pipe", """
                        'Name':'{name}','RoleArn':'{role}','DesiredState':'STOPPED','Description':'template',
                        'Source':'arn:aws:sqs:us-east-1:{account}:{name}',
                        'Target':'arn:aws:sqs:us-east-1:{account}:{name}'"""
                        + MAP)
                        .before(query("sqs", "CreateQueue", "QueueName", "{name}"))
                        .tags("pipes:TagResource")
                        .change(rest("pipes", "PUT", "/v1/pipes/{name}",
                                "{'RoleArn':'{role}','DesiredState':'STOPPED','Description':'outside'}"))
                        .read(rest("pipes", "GET", "/v1/pipes/{name}", null), "outside"));
    }

    private static Kept kept(String type, String properties) {
        return new Kept(type, properties);
    }

    private static Call json(String service, String target, String body) {
        return new Call(service, "POST", "/", target, body);
    }

    private static Call rest(String service, String method, String path, String body) {
        return new Call(service, method, path, null, body);
    }

    private static Call query(String service, String action, String... parameters) {
        StringBuilder form = new StringBuilder("Action=" + action);
        for (int i = 0; i < parameters.length; i += 2) {
            form.append('&').append(parameters[i]).append('=').append(parameters[i + 1]);
        }
        return new Call(service, "FORM", "/", null, form.toString());
    }

    private static Call stream(String name) {
        return json("kinesis", "Kinesis_20131202.CreateStream", "{'StreamName':'" + name + "','ShardCount':1}");
    }

    private static String patch(String path, String value) {
        return "{'patchOperations':[{'op':'replace','path':'" + path + "','value':'" + value + "'}]}";
    }

    /** The answer to {@code call} by the account itself. */
    private String send(Call call, Names names) {
        RequestSpecification request = given().urlEncodingEnabled(false)
                .header("Authorization", auth(account, call.service));
        String body = call.body == null ? null : names.in(call.body);
        String method = call.method;
        if ("FORM".equals(method)) {
            request.contentType("application/x-www-form-urlencoded; charset=UTF-8")
                    .body(encoded(names.fill(call.body)));
            method = "POST";
        } else if (body != null) {
            request.contentType(body.startsWith("<") ? "application/xml"
                    : call.target == null ? "application/json"
                    : JSON_1_0.contains(call.service) ? "application/x-amz-json-1.0" : "application/x-amz-json-1.1")
                    .body(body);
        }
        if (call.target != null) {
            request.header("X-Amz-Target", call.target);
        }
        Response response = request.request(method, names.fill(call.path));
        String answer = response.asString();
        assertTrue(response.statusCode() < 300, () -> call + " answered " + response.statusCode() + " " + answer);
        return answer;
    }

    private static String encoded(String form) {
        return Stream.of(form.split("&")).map(pair -> pair.split("=", 2)).map(pair -> pair[0] + "="
                + URLEncoder.encode(pair[1], StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
    }

    /** One request; {@code target} is the operation of a JSON service, and null for a path or a form. */
    private record Call(String service, String method, String path, String target, String body) {

        Call at(String version) {
            return body == null ? this : new Call(service, method, path, target, body.replace("{version}", version));
        }
    }

    /** What the braces in the requests and properties stand for. */
    private record Names(String name, String account, String role, String ref) {

        String fill(String text) {
            return text.replace("{name}", name).replace("{account}", account).replace("{role}", role)
                    .replace("{ref}", ref).replace("{encoded}", URLEncoder.encode(ref, StandardCharsets.UTF_8))
                    .replace("{id}", ref.substring(ref.lastIndexOf('/') + 1));
        }

        /** As JSON, which is written with single quotes here. */
        String in(String text) {
            return fill(text).replace('\'', '"');
        }

        String template(Kept kept) {
            return "{\"Resources\":{\"Resource\":{\"Type\":\"" + kept.type + "\",\"Properties\":{" + in(kept.properties)
                    + "}}" + in(kept.with) + "},\"Outputs\":{\"Id\":{\"Value\":" + kept.id + "}}}";
        }
    }

    /** A type with a setting that somebody changes outside the stack, and how it reads then. */
    static final class Kept {

        private final String type;
        private final String properties;
        private String with = "";
        private String id = "{\"Ref\":\"Resource\"}";
        private List<Call> before = List.of();
        private String tagAction;
        private String takes;
        private Call change;
        private Call read;
        private String outside;
        private String given;
        private String changed;
        private String action;

        private Kept(String type, String properties) {
            this.type = type;
            this.properties = properties;
        }

        /** What the resource needs to be there. */
        private Kept before(Call... calls) {
            before = List.of(calls);
            return this;
        }

        /** Other resources of the template, and what {@code {ref}} stands for. */
        private Kept with(String resources, String identifier) {
            with = "," + resources;
            id = "{\"Fn::Sub\":\"" + identifier + "\"}";
            return this;
        }

        /** The action that an update of the tags alone asks for. */
        private Kept tags(String tagging) {
            tagAction = tagging;
            return this;
        }

        private Kept change(Call call) {
            change = call;
            return this;
        }

        private Kept read(Call call, String expected) {
            read = call;
            outside = expected;
            return this;
        }

        /** Another setting of the type, and the action that changing it asks for. */
        private Kept then(String before, String after, String asked) {
            given = before;
            changed = after;
            action = asked;
            return this;
        }

        /** The action that deletes one that an update made again. */
        private Kept takes(String deletes) {
            takes = deletes;
            return this;
        }

        @Override
        public String toString() {
            return type;
        }
    }
}

package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * A request member whose documentation says that its caller needs a permission beside the operation's own ("If you
 * specify an overrideAlarmConfiguration, you need the UpdateDeploymentGroup IAM permission when calling
 * CreateDeployment.") is refused without it, and the same request without the member needs the operation's own alone.
 * An operation whose documentation says so of every request is refused without it whatever the request gives.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RequestMemberPermissionsIamIntegrationTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String JSON = "application/x-amz-json-1.1";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            CodeDeploy_20141006.CreateDeployment | codedeploy:UpdateDeploymentGroup | deploymentgroup:app/group \
            | {"applicationName":"app","deploymentGroupName":"group"} \
            | {"applicationName":"app","deploymentGroupName":"group","overrideAlarmConfiguration":{"enabled":false}}
            CodeDeploy_20141006.CreateDeployment | codedeploy:UpdateDeploymentGroup | deploymentgroup:app/group \
            | {"applicationName":"app","deploymentGroupName":"group"} \
            | {"applicationName":"app","deploymentGroupName":"group","overrideAlarmConfiguration":\
            {"alarms":[{"name":"one"}]}}
            CodeDeploy_20141006.CreateDeployment | codedeploy:UpdateDeploymentGroup | deploymentgroup:app/group \
            | {"applicationName":"app","deploymentGroupName":"group"} \
            | {"applicationName":"app","deploymentGroupName":"group","overrideAlarmConfiguration":{}}
            CodeDeploy_20141006.CreateDeployment | codedeploy:StopDeployment | deploymentgroup:app/group \
            | {"applicationName":"app","deploymentGroupName":"group","priority":"NORMAL"} \
            | {"applicationName":"app","deploymentGroupName":"group","priority":"EXPEDITED"}
            GraniteServiceVersion20100801.PutMetricAlarm | cloudwatch:ListTagsForResource | alarm:tagged \
            | {"AlarmName":"tagged","ActionConfiguration":{"AlarmTagsPropagation":{"Enabled":false}}} \
            | {"AlarmName":"tagged","ActionConfiguration":{"AlarmTagsPropagation":{"Enabled":true}}}
            GraniteServiceVersion20100801.PutCompositeAlarm | cloudwatch:ListTagsForResource | alarm:tagged \
            | {"AlarmName":"tagged"} \
            | {"AlarmName":"tagged","ActionConfiguration":{"AlarmTagsPropagation":{"Enabled":true}}}
            ACMPrivateCA.IssueCertificate | acm-pca:GetCertificate | certificate-authority/one \
            | {"CertificateAuthorityArn":"arn:aws:acm-pca:us-east-1:111111111111:certificate-authority/one"} \
            | {"CertificateAuthorityArn":"arn:aws:acm-pca:us-east-1:111111111111:certificate-authority/one",\
            "ReturnValues":"CERTIFICATE"}
            """)
    void aMemberThatNeedsAPermissionIsRefusedWithoutIt(String target, String permission, String resource,
                                                       String without, String with) {
        String service = permission.substring(0, permission.indexOf(':'));
        String own = service + ":" + target.substring(target.indexOf('.') + 1);
        String arn = "arn:aws:" + service + ":" + REGION + ":" + ACCOUNT + ":" + resource;

        // A deployment needs a permission for its application's revisions whatever the request gives.
        String needed = EnforcementFixtures.statement("Allow", own, "*") + (!"codedeploy".equals(service) ? ""
                : "," + EnforcementFixtures.statement("Allow", "codedeploy:GetApplicationRevision", "*"));

        String lacking = user(needed);
        json(lacking, service, target, without).when().post("/").then().body(not(containsString("not authorized")));
        json(lacking, service, target, with).when().post("/").then().statusCode(400)
                .body(containsString("is not authorized to perform: " + permission + " on resource: " + arn));

        String having = user(needed + "," + EnforcementFixtures.statement("Allow", permission, arn));
        json(having, service, target, with).when().post("/").then().body(not(containsString("not authorized")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"true\"", "\"TRUE\"", "\" true \"", "1"})
    void aFlagNeedsThePermissionHoweverTheRequestWritesIt(String enabled) {
        String own = EnforcementFixtures.statement("Allow", "cloudwatch:PutMetricAlarm", "*");
        json(user(own), "cloudwatch", "GraniteServiceVersion20100801.PutMetricAlarm", """
                {"AlarmName":"tagged","ActionConfiguration":{"AlarmTagsPropagation":{"Enabled":%s}}}"""
                .formatted(enabled)).when().post("/").then().statusCode(400)
                .body(containsString("is not authorized to perform: cloudwatch:ListTagsForResource"));
    }

    @ParameterizedTest
    @CsvSource({
            "sts, 2011-06-15, GetWebIdentityToken, Scope, read, sts:SetWebIdentityTokenScope",
            "monitoring, 2010-08-01, PutMetricAlarm, ActionConfiguration.AlarmTagsPropagation.Enabled, true, "
                    + "cloudwatch:ListTagsForResource",
            "monitoring, 2010-08-01, PutMetricAlarm, ActionConfiguration.AlarmTagsPropagation.Enabled, TRUE, "
                    + "cloudwatch:ListTagsForResource"})
    void soIsOneOfAQueryRequest(String service, String version, String action, String member, String value,
                                String permission) {
        String own = permission.substring(0, permission.indexOf(':') + 1) + action;
        String lacking = user(EnforcementFixtures.statement("Allow", own, "*"));
        query(lacking, service, version, action).when().post("/").then()
                .body(not(containsString("not authorized")));
        query(lacking, service, version, action).formParam(member, value).when().post("/").then().statusCode(403)
                .body(containsString("is not authorized to perform: " + permission));

        String having = user(EnforcementFixtures.statement("Allow", own, "*") + ","
                + EnforcementFixtures.statement("Allow", permission, "*"));
        query(having, service, version, action).formParam(member, value).when().post("/").then()
                .body(not(containsString("not authorized")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            GetColumnStatisticsForTable | glue:GetTable \
            | {"DatabaseName":"db","TableName":"rows","ColumnNames":["id"]}
            UpdateColumnStatisticsForTable | glue:UpdateTable \
            | {"DatabaseName":"db","TableName":"rows","ColumnStatisticsList":[]}
            GetColumnStatisticsForPartition | glue:GetPartition \
            | {"DatabaseName":"db","TableName":"rows","PartitionValues":["one"],"ColumnNames":["id"]}
            UpdateColumnStatisticsForPartition | glue:UpdatePartition \
            | {"DatabaseName":"db","TableName":"rows","PartitionValues":["one"],"ColumnStatisticsList":[]}
            DeleteColumnStatisticsForTable | glue:UpdateTable \
            | {"DatabaseName":"db","TableName":"rows","ColumnName":"id"}
            DeleteColumnStatisticsForPartition | glue:UpdatePartition \
            | {"DatabaseName":"db","TableName":"rows","PartitionValues":["one"],"ColumnName":"id"}
            """)
    void anOperationThatNeedsAPermissionOfAnotherNameIsRefusedWithoutIt(String operation, String permission,
                                                                        String body) {
        // Deleting the table or partition is no substitute, though the API reference of the last two names that.
        String own = EnforcementFixtures.statement("Allow", "glue:" + operation, "*") + ","
                + EnforcementFixtures.statement("Allow", "glue:Delete*", "*");
        json(user(own), "glue", "AWSGlue." + operation, body).when().post("/").then().statusCode(400)
                .body(containsString("is not authorized to perform: " + permission));
        json(user(own + "," + EnforcementFixtures.statement("Allow", permission, "*")), "glue",
                "AWSGlue." + operation, body).when().post("/").then().body(not(containsString("not authorized")));
    }

    @Test
    void aStreamedInvocationNeedsThePermissionOfOneThatIsNot() {
        String own = EnforcementFixtures.statement("Allow", "sagemaker:InvokeEndpointWithResponseStream", "*");
        String path = "/endpoints/one/invocations-response-stream";
        given().contentType("application/json").header("Authorization", auth(user(own), "sagemaker")).body("{}")
                .when().post(path).then().statusCode(403)
                .body(containsString("is not authorized to perform: sagemaker:InvokeEndpoint on resource: "));
        String having = user(own + "," + EnforcementFixtures.statement("Allow", "sagemaker:InvokeEndpoint",
                "arn:aws:sagemaker:" + REGION + ":" + ACCOUNT + ":endpoint/one"));
        given().contentType("application/json").header("Authorization", auth(having, "sagemaker")).body("{}")
                .when().post(path).then().body(not(containsString("not authorized")));
    }

    private String user(String statements) {
        String name = EnforcementFixtures.uniqueName("member-");
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), name, "grant",
                EnforcementFixtures.policyOf(statements));
        return key;
    }

    private static RequestSpecification json(String key, String service, String target, String body) {
        return given().contentType(JSON).header("X-Amz-Target", target)
                .header("Authorization", auth(key, "cloudwatch".equals(service) ? "monitoring" : service)).body(body);
    }

    private static RequestSpecification query(String key, String service, String version, String action) {
        return given().contentType("application/x-www-form-urlencoded").header("Authorization", auth(key, service))
                .formParam("Action", action).formParam("Version", version).formParam("AlarmName", "tagged")
                .formParam("Audience.member.1", "https://example.com").formParam("SigningAlgorithm", "RS256");
    }
}

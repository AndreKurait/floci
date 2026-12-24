package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.ClientCertificates;
import io.floci.aws.testing.ClientCertificates.Identity;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Who may have Elastic Load Balancing read a trust store's files, directly and through a stack, and what a stack does
 * to a listener's check of client certificates.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationTrustStoreAccessIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String STORE = "AWS::ElasticLoadBalancingV2::TrustStore";

    private final String bucket = "trust-files-" + suffix;

    @BeforeEach
    void files() throws Exception {
        s3().put("/" + bucket).then().statusCode(200);
        Identity one = ClientCertificates.root("One");
        put("one.pem", one.pem());
        put("two.pem", ClientCertificates.bundle(one, ClientCertificates.root("Two")));
        put("list.pem", ClientCertificates.revocationList(one, one, one.certificate()));
        cleanup.register(() -> {
            List.of("one.pem", "two.pem", "list.pem").forEach(key -> s3().delete("/" + bucket + "/" + key));
            s3().delete("/" + bucket);
        });
    }

    private RequestSpecification s3() {
        return given().header("Authorization", auth(account, "s3"));
    }

    private void put(String key, String content) {
        s3().contentType("application/x-pem-file").body(content.getBytes()).put("/" + bucket + "/" + key)
                .then().statusCode(200);
    }

    private String object(String key) {
        return "arn:aws:s3:::" + bucket + "/" + key;
    }

    private static ValidatableResponse elb(Map<String, String> caller, String action, String... parameters) {
        RequestSpecification request = given().header("Authorization",
                caller.get("Authorization").replace("/cloudformation/", "/elasticloadbalancing/"))
                .formParam("Action", action).formParam("Version", "2015-12-01");
        for (int i = 0; i < parameters.length; i += 2) {
            request.formParam(parameters[i], parameters[i + 1]);
        }
        return request.when().post("/").then();
    }

    private ValidatableResponse create(Map<String, String> caller, String name, String key) {
        return elb(caller, "CreateTrustStore", "Name", name, "CaCertificatesBundleS3Bucket", bucket,
                "CaCertificatesBundleS3Key", key);
    }

    @Test
    void aTrustStoreIsMadeOnlyOfFilesItsCallerMayRead() {
        String stores = "arn:aws:elasticloadbalancing:us-east-1:" + account + ":truststore/mine/*";
        Map<String, String> caller = caller(statement("Allow", "elasticloadbalancing:*", stores),
                statement("Allow", "s3:GetObject", object("one.pem")), """
                {"Effect":"Deny","Action":"elasticloadbalancing:DeleteTrustStore","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/keep":"yes"}}}""");

        create(caller, "mine", "two.pem").statusCode(403).body(containsString("s3:GetObject"));
        create(caller, "other", "one.pem").statusCode(403)
                .body(containsString("elasticloadbalancing:CreateTrustStore"));
        String arn = create(caller, "mine", "one.pem").statusCode(200).extract()
                .path("CreateTrustStoreResponse.CreateTrustStoreResult.TrustStores.member.TrustStoreArn");
        elb(caller, "ModifyTrustStore", "TrustStoreArn", arn, "CaCertificatesBundleS3Bucket", bucket,
                "CaCertificatesBundleS3Key", "two.pem").statusCode(403).body(containsString("s3:GetObject"));
        elb(caller, "AddTrustStoreRevocations", "TrustStoreArn", arn, "RevocationContents.member.3.S3Bucket", bucket,
                "RevocationContents.member.3.S3Key", "list.pem").statusCode(403).body(containsString("s3:GetObject"));
        elb(root, "DescribeTrustStores", "TrustStoreArns.member.1", arn).statusCode(200)
                .body(containsString("<NumberOfCaCertificates>1</NumberOfCaCertificates>"));
        elb(root, "AddTags", "ResourceArns.member.1", arn, "Tags.member.1.Key", "keep", "Tags.member.1.Value", "yes")
                .statusCode(200);
        elb(caller, "DeleteTrustStore", "TrustStoreArn", arn).statusCode(403);
        elb(root, "RemoveTags", "ResourceArns.member.1", arn, "TagKeys.member.1", "keep").statusCode(200);
        elb(caller, "DeleteTrustStore", "TrustStoreArn", arn).statusCode(200);
        elb(root, "DescribeTrustStores", "TrustStoreArns.member.1", arn).statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("TrustStoreNotFound"));
    }

    @Test
    void aStackReadsTheBundleWithTheRightsOfItsCaller() {
        String template = resource(STORE, "\"CaCertificatesBundleS3Bucket\":\"" + bucket
                + "\",\"CaCertificatesBundleS3Key\":\"one.pem\"");
        assertCreateRefused(caller(STACKS_ONLY, allow("elasticloadbalancing:*")), template, "s3:GetObject",
                object("one.pem"));
        assertEquals(List.of(), stores());
    }

    @Test
    void aStackKeepsTheCheckOfClientCertificatesUntilItsModeIsOff() {
        Map<String, String> caller = caller(STACKS_ONLY, allow("elasticloadbalancing:*", "acm:*", "ec2:*",
                "iam:CreateServiceLinkedRole", "s3:GetObject"));
        String verify = "\"MutualAuthentication\":{\"Mode\":\"verify\",\"TrustStoreArn\":{\"Ref\":\"Store\"}},";
        deploy("CreateStack", caller, template("one.pem", verify, ""), "CREATE_COMPLETE");
        assertServes("verify", 1);
        String store = stores().getFirst();
        cfn("DescribeStacks", root).when().post("/").then().statusCode(200)
                .body(containsString("<OutputValue>list of " + store + "</OutputValue>"));

        // The topic is refused once the listener and the trust store are changed, and both go back.
        deploy("UpdateStack", caller, template("two.pem", "\"MutualAuthentication\":{\"Mode\":\"off\"},",
                ",\"Refused\":{\"Type\":\"AWS::SNS::Topic\",\"DependsOn\":\"Listener\"}"), "UPDATE_ROLLBACK_COMPLETE");
        assertServes("verify", 1);

        deploy("UpdateStack", caller, template("two.pem", "", ""), "UPDATE_COMPLETE");
        assertServes("verify", 2);
        assertEquals(List.of(store), stores());

        deploy("UpdateStack", caller, template("two.pem", "\"MutualAuthentication\":{\"Mode\":\"off\"},", ""),
                "UPDATE_COMPLETE");
        assertServes("off", 2);
        deleteStack(caller);
        assertEquals(List.of(), stores());
    }

    private String template(String key, String mutual, String more) {
        return """
                {"Resources":{
                  "Store":{"Type":"AWS::ElasticLoadBalancingV2::TrustStore","Properties":{
                    "CaCertificatesBundleS3Bucket":"%s","CaCertificatesBundleS3Key":"%s",
                    "Tags":[{"Key":"file","Value":"%s"}]}},
                  "List":{"Type":"AWS::ElasticLoadBalancingV2::TrustStoreRevocation","Properties":{
                    "TrustStoreArn":{"Ref":"Store"},"RevocationContents":[{"S3Bucket":"%s","S3Key":"list.pem"}]}},
                  "Certificate":{"Type":"AWS::CertificateManager::Certificate","Properties":{
                    "DomainName":"mutual.example.test","ValidationMethod":"DNS"}},
                  "Balancer":{"Type":"AWS::ElasticLoadBalancingV2::LoadBalancer","Properties":{
                    "Subnets":["%s","%s"]}},
                  "Listener":{"Type":"AWS::ElasticLoadBalancingV2::Listener","DependsOn":"Store","Properties":{
                    "LoadBalancerArn":{"Ref":"Balancer"},"Port":7444,"Protocol":"HTTPS",%s
                    "Certificates":[{"CertificateArn":{"Ref":"Certificate"}}],
                    "DefaultActions":[{"Type":"fixed-response","FixedResponseConfig":{"StatusCode":"200"}}]}}%s},
                 "Outputs":{"List":{"Value":{"Fn::Sub":"list of ${List}"}}}}
                """.formatted(bucket, key, key, bucket, Ec2Service.defaultSubnetId("us-east-1", "a", account),
                Ec2Service.defaultSubnetId("us-east-1", "b", account), mutual, more);
    }

    private List<String> stores() {
        return describe("DescribeTrustStores").getList(
                "DescribeTrustStoresResponse.DescribeTrustStoresResult.TrustStores.member.TrustStoreArn");
    }

    private XmlPath describe(String action, String... parameters) {
        return elb(root, action, parameters).statusCode(200).extract().xmlPath();
    }

    private void assertServes(String mode, int certificates) {
        assertEquals(String.valueOf(certificates), describe("DescribeTrustStores").getString(
                "DescribeTrustStoresResponse.DescribeTrustStoresResult.TrustStores.member.NumberOfCaCertificates"));
        assertEquals("1", describe("DescribeTrustStores").getString(
                "DescribeTrustStoresResponse.DescribeTrustStoresResult.TrustStores.member.TotalRevokedEntries"));
        String balancer = describe("DescribeLoadBalancers").getString(
                "DescribeLoadBalancersResponse.DescribeLoadBalancersResult.LoadBalancers.member.LoadBalancerArn");
        String listener = elb(root, "DescribeListeners", "LoadBalancerArn", balancer).statusCode(200).extract()
                .asString();
        assertTrue(listener.contains("<Mode>" + mode + "</Mode>"), listener);
        assertEquals("verify".equals(mode), listener.contains("<TrustStoreArn>" + stores().getFirst()), listener);
    }
}

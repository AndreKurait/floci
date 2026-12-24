package io.floci.aws.services.s3;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.GatewayEndpointFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.GatewayEndpointFixtures.routeThroughNoEndpoint;
import static io.floci.aws.testing.GatewayEndpointFixtures.routeThroughTheEndpoint;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * S3's own check, under {@code enforce-auth} without IAM enforcement, decides a request made through an access point by
 * the access point's policy as well as the bucket's: "both the access point and the underlying bucket" must permit
 * the request (https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-policies.html).
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class S3AccessPointPolicyAuthIntegrationTest {

    private static final String OWNER_ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "444455558888";
    private static final S3RequestSigner OWNER = S3RequestSigner.signedAs("test", "test");
    private static final String KEY = "docs/report.txt";
    private static final String XMLNS = "xmlns=\"http://awss3control.amazonaws.com/doc/2018-08-20/\"";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String bucket = "ap-auth-" + suffix;
    private final String name = "ap-" + suffix;
    private String alias;

    @BeforeEach
    void createBucketAndAccessPoint() {
        given().filter(OWNER).put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), OWNER, bucket));
        given().filter(OWNER).body("report").put("/" + bucket + "/" + KEY).then().statusCode(200);
        alias = createAccessPoint(name, null);
    }

    /** Runs before {@link #cleanup}, which then deletes as a client in no VPC. */
    @AfterEach
    void cleanUpThroughNoEndpoint() {
        routeThroughNoEndpoint();
        given().filter(OWNER).delete("/" + bucket + "?policy");
    }

    @Test
    void anotherAccountNeedsBothPolicies() throws Exception {
        EnforcementFixtures.UserCredentials keys = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                auth(OTHER_ACCOUNT, "iam"), "ap-auth-" + suffix);
        S3RequestSigner other = S3RequestSigner.signedAs(keys.accessKeyId(), keys.secretAccessKey());
        String bucketGrant = grant(OTHER_ACCOUNT, "arn:aws:s3:::" + bucket + "/*");
        String accessPointGrant = grant(OTHER_ACCOUNT, arn(name) + "/object/*");
        readEachWay(other, 403);

        putBucketPolicy(bucketGrant);
        readEachWay(other, 403);

        putAccessPointPolicy(name, accessPointGrant);
        readEachWay(other, 200);

        given().filter(OWNER).delete("/" + bucket + "?policy").then().statusCode(204);
        readEachWay(other, 403);

        putBucketPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"*",
                 "Resource":["arn:aws:s3:::%1$s","arn:aws:s3:::%1$s/*"],
                 "Condition":{"StringEquals":{"s3:DataAccessPointAccount":"%2$s"}}}]}"""
                .formatted(bucket, OWNER_ACCOUNT));
        readEachWay(other, 200);
    }

    @Test
    void theOwnersAccountIsRefusedByADenyAlone() throws Exception {
        readEachWay(OWNER, 200);

        putAccessPointPolicy(name, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
                 "Resource":"%s/object/*"}]}""".formatted(arn(name)));
        readEachWay(OWNER, 403);
        given().filter(OWNER).get("/" + bucket + "/" + KEY).then().statusCode(200);
        send(OWNER, "GET", host(name), "/?list-type=2", "").statusCode(200);
    }

    @Test
    void aDenyOfWhatIsNotMadeThroughTheAccessPointRefusesTheBucketAlone() throws Exception {
        putBucketPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
                 "Resource":"arn:aws:s3:::%s/*","Condition":{"StringNotEquals":{"s3:DataAccessPointArn":"%s"}}}]}"""
                .formatted(bucket, arn(name)));

        given().filter(OWNER).get("/" + bucket + "/" + KEY).then().statusCode(403);
        readEachWay(OWNER, 200);
    }

    @Test
    void writesAndDeletesAreDecidedOnBothToo() throws Exception {
        putAccessPointPolicy(name, """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Deny","Principal":"*","Action":["s3:PutObject","s3:DeleteObject"],
                  "Resource":"%1$s/object/locked/*"},
                 {"Effect":"Deny","Principal":"*","Action":"s3:ListBucket","Resource":"%1$s"}]}"""
                .formatted(arn(name)));
        given().filter(OWNER).body("kept").put("/" + bucket + "/locked/a.txt").then().statusCode(200);

        send(OWNER, "PUT", host(name), "/locked/a.txt", "changed").statusCode(403);
        send(OWNER, "DELETE", host(name), "/locked/a.txt", "").statusCode(403);
        send(OWNER, "GET", host(name), "/?list-type=2", "").statusCode(403);
        send(OWNER, "POST", host(name), "/?delete=", "<Delete><Object><Key>locked/a.txt</Key></Object></Delete>")
                .statusCode(200)
                .body(containsString("<Key>locked/a.txt</Key><Code>AccessDenied</Code>"));
        send(OWNER, "PUT", host(name), "/open/a.txt", "open").statusCode(200);
        send(OWNER, "DELETE", host(name), "/open/a.txt", "").statusCode(204);
        given().filter(OWNER).get("/" + bucket + "/locked/a.txt").then().statusCode(200).body(equalTo("kept"));
    }

    @Test
    void anUnsignedRequestIsRefusedThroughAnAccessPoint() {
        given().filter(OWNER).delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        putBucketPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*",
                 "Action":["s3:GetObject","s3:PutObject"],"Resource":"arn:aws:s3:::%s/*"}]}""".formatted(bucket));

        given().get("/" + bucket + "/" + KEY).then().statusCode(200);
        given().header("Host", host(name)).get("/" + KEY).then().statusCode(403);
        given().header("Host", host(name)).body("new").put("/new.txt").then().statusCode(403);
        given().get("/" + arn(name) + "/" + KEY).then().statusCode(403);
    }

    @Test
    void anAccessPointWithAVpcOriginServesItsVpcAlone() throws Exception {
        String inVpc = "vpc-" + suffix;
        String inOtherVpc = "other-vpc-" + suffix;
        createAccessPoint(inVpc, GatewayEndpointFixtures.VPC);
        createAccessPoint(inOtherVpc, "vpc-0ffffffffffffffff");

        send(OWNER, "GET", host(inVpc), "/" + KEY, "").statusCode(403);

        routeThroughTheEndpoint(null);
        send(OWNER, "GET", host(inVpc), "/" + KEY, "").statusCode(200);
        send(OWNER, "GET", host(inOtherVpc), "/" + KEY, "").statusCode(403);
    }

    @Test
    void aSignatureMadeForTheBucketDoesNotSignTheAccessPoint() {
        given().filter(OWNER).header("Host", host(name)).get("/" + KEY).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    /** Reads the object as {@code signer} by each way a request names the access point. */
    private void readEachWay(S3RequestSigner signer, int status) throws Exception {
        String local = endpoint.getAuthority();
        assertRead(send(signer, "GET", host(name), "/" + KEY, ""), status);
        assertRead(send(signer, "GET", alias + ".s3.us-east-1.localhost", "/" + KEY, ""), status);
        assertRead(send(signer, "GET", local, "/" + arn(name) + "/" + KEY, ""), status);
        assertRead(send(signer, "GET", local, "/" + alias + "/" + KEY, ""), status);
    }

    private static void assertRead(ValidatableResponse response, int status) {
        response.statusCode(status).body(status == 200 ? equalTo("report")
                : containsString("<Code>AccessDenied</Code>"));
    }

    /** Sends the request to the host {@code host} names, signed for it. */
    private static ValidatableResponse send(S3RequestSigner signer, String method, String host, String path,
                                            String body) throws Exception {
        RequestSpecification request = given().urlEncodingEnabled(false).header("Host", host)
                .headers(signer.headersFor(method, URI.create("http://" + host + path),
                        body.getBytes(StandardCharsets.UTF_8)));
        return (body.isEmpty() ? request : request.contentType("application/xml").body(body))
                .request(method, path).then();
    }

    private static String host(String accessPoint) {
        return accessPoint + "-" + OWNER_ACCOUNT + ".s3-accesspoint.us-east-1.localhost";
    }

    private static String arn(String accessPoint) {
        return "arn:aws:s3:us-east-1:" + OWNER_ACCOUNT + ":accesspoint/" + accessPoint;
    }

    private static String grant(String account, String resource) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                 "Action":"s3:GetObject","Resource":"%s"}]}""".formatted(account, resource);
    }

    /** Creates the access point and gives its alias. */
    private String createAccessPoint(String accessPoint, String vpcId) {
        String response = control().body("<CreateAccessPointRequest " + XMLNS + "><Bucket>" + bucket + "</Bucket>"
                        + (vpcId == null ? "" : "<VpcConfiguration><VpcId>" + vpcId + "</VpcId></VpcConfiguration>")
                        + "</CreateAccessPointRequest>")
                .put("/v20180820/accesspoint/" + accessPoint).then().statusCode(200).extract().asString();
        cleanup.register(() -> control().delete("/v20180820/accesspoint/" + accessPoint));
        return XmlParser.extractFirst(response, "Alias", null);
    }

    private static void putAccessPointPolicy(String accessPoint, String policy) {
        control().body("<PutAccessPointPolicyRequest " + XMLNS + "><Policy><![CDATA[" + policy
                        + "]]></Policy></PutAccessPointPolicyRequest>")
                .put("/v20180820/accesspoint/" + accessPoint + "/policy").then().statusCode(200);
    }

    private static RequestSpecification control() {
        return given().filter(OWNER).header("x-amz-account-id", OWNER_ACCOUNT).contentType("application/xml");
    }

    private void putBucketPolicy(String policy) {
        given().filter(OWNER).contentType("application/json").body(policy).put("/" + bucket + "?policy")
                .then().statusCode(200);
    }
}

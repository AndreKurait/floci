package io.floci.aws.services.s3;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.GatewayEndpointFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.GatewayEndpointFixtures.routeThroughNoEndpoint;
import static io.floci.aws.testing.GatewayEndpointFixtures.routeThroughTheEndpoint;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * Under IAM enforcement, a request made through an S3 access point, however it names it, is decided on the bucket and
 * on the access point, each with its own policy: "both the access point and the underlying bucket" must permit
 * the request (https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-policies.html). The combinations
 * and the resource each refusal names are those AWS answered in
 * https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/s3control/check_access_point_and_bucket_policy_allow_combinations_for_a_role_session.py
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class S3AccessPointPolicyIamIntegrationTest {

    private static final String OWNER = "333344446666";
    private static final String OTHER = "444455557777";
    private static final String KEY = "docs/report.txt";
    private static final String XMLNS = "xmlns=\"http://awss3control.amazonaws.com/doc/2018-08-20/\"";
    private static final String OBJECT_ACTIONS = "[\"s3:GetObject\",\"s3:PutObject\",\"s3:DeleteObject\"]";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String bucket = "ap-iam-" + suffix;
    private final AccessPoint accessPoint = new AccessPoint("ap-" + suffix, OWNER);

    private record AccessPoint(String name, String account) {
        private String arn() {
            return "arn:aws:s3:us-east-1:" + account + ":accesspoint/" + name;
        }

        private String host() {
            return name + "-" + account + ".s3-accesspoint.us-east-1.localhost";
        }
    }

    private record User(String arn, String accessKeyId) {
    }

    /** The ways a request names an access point. */
    private enum Address {
        HOST, ALIAS_HOST, ARN_PATH, ALIAS_PATH;

        private RequestSpecification request(String accessKeyId, AccessPoint accessPoint, String alias) {
            RequestSpecification request = given().header("Authorization", auth(accessKeyId, "s3"));
            return switch (this) {
                case HOST -> request.header("Host", accessPoint.host());
                case ALIAS_HOST -> request.header("Host", alias + ".s3.us-east-1.localhost");
                case ARN_PATH, ALIAS_PATH -> request;
            };
        }

        private String path(AccessPoint accessPoint, String alias, String key) {
            return switch (this) {
                case HOST, ALIAS_HOST -> "/" + key;
                case ARN_PATH -> "/" + accessPoint.arn() + "/" + key;
                case ALIAS_PATH -> "/" + alias + "/" + key;
            };
        }
    }

    /** Runs before {@link #cleanup}, which then deletes as a client in no VPC. */
    @AfterEach
    void cleanUpThroughNoEndpoint() {
        routeThroughNoEndpoint();
    }

    @ParameterizedTest
    @EnumSource(Address.class)
    void aCallerWithNoPolicyOfItsOwnNeedsBothPolicies(Address address) {
        String alias = createBucketWithAccessPoint();
        User user = createUser(OWNER, "none");
        String bucketObject = "arn:aws:s3:::" + bucket + "/" + KEY;
        String accessPointObject = accessPoint.arn() + "/object/" + KEY;

        read(address, user, alias).statusCode(403).body(denied(user, bucketObject));

        putAccessPointPolicy(accessPoint, allow(user.arn(), OBJECT_ACTIONS, accessPoint.arn() + "/object/*"));
        read(address, user, alias).statusCode(403).body(denied(user, bucketObject));

        putBucketPolicy(allow(user.arn(), OBJECT_ACTIONS, "arn:aws:s3:::" + bucket + "/*"));
        read(address, user, alias).statusCode(200).body(equalTo("report"));

        deleteAccessPointPolicy(accessPoint);
        read(address, user, alias).statusCode(403).body(denied(user, accessPointObject))
                .body(containsString("<Resource>/" + bucket + "/" + KEY + "</Resource>"));
        readDirectly(user).statusCode(200);
    }

    /** "Delegating access control to access points": the bucket allows what any access point of the account does. */
    @Test
    void aBucketPolicyDelegatesToTheAccessPointsOfAnAccount() {
        String alias = createBucketWithAccessPoint();
        User user = createUser(OWNER, "delegated");
        putBucketPolicy(delegation(OWNER));

        read(Address.HOST, user, alias).statusCode(403).body(denied(user, accessPoint.arn() + "/object/" + KEY));
        putAccessPointPolicy(accessPoint, allow(user.arn(), OBJECT_ACTIONS, accessPoint.arn() + "/object/*"));

        read(Address.HOST, user, alias).statusCode(200);
        readDirectly(user).statusCode(403);

        putBucketPolicy(delegation(OTHER));
        read(Address.HOST, user, alias).statusCode(403).body(denied(user, "arn:aws:s3:::" + bucket + "/" + KEY));
    }

    /** An identity policy permits the request at the bucket or at the access point where it names its ARN. */
    @Test
    void anIdentityPolicyNamesTheBucketAndTheAccessPoint() {
        String alias = createBucketWithAccessPoint();
        User user = createUser(OWNER, "identity");
        String bucketObjects = "arn:aws:s3:::" + bucket + "/*";
        String accessPointObjects = accessPoint.arn() + "/object/*";

        putUserPolicy(user, OWNER, statement("Allow", "s3:GetObject", bucketObjects));
        readDirectly(user).statusCode(200);
        read(Address.ALIAS_HOST, user, alias).statusCode(403)
                .body(denied(user, accessPoint.arn() + "/object/" + KEY));

        putUserPolicy(user, OWNER, statement("Allow", "s3:GetObject", accessPointObjects));
        read(Address.ALIAS_HOST, user, alias).statusCode(403)
                .body(denied(user, "arn:aws:s3:::" + bucket + "/" + KEY));

        putUserPolicy(user, OWNER, statement("Allow", "s3:GetObject", bucketObjects) + ","
                + statement("Allow", "s3:GetObject", accessPointObjects));
        read(Address.ALIAS_HOST, user, alias).statusCode(200);

        putUserPolicy(user, OWNER, statement("Allow", "s3:*", "*") + ","
                + statement("Deny", "s3:GetObject", accessPointObjects));
        read(Address.ALIAS_HOST, user, alias).statusCode(403)
                .body(containsString("with an explicit deny in an identity-based policy"));
        readDirectly(user).statusCode(200);
    }

    @Test
    void aDenyInTheAccessPointPolicyRefusesWhatIsMadeThroughItAlone() {
        String alias = createBucketWithAccessPoint();
        User user = createUser(OWNER, "denied");
        putUserPolicy(user, OWNER, statement("Allow", "s3:*", "*"));
        read(Address.HOST, user, alias).statusCode(200);

        putAccessPointPolicy(accessPoint, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
                 "Resource":"%s/object/docs/*","Condition":{"ArnEquals":{"aws:PrincipalArn":"%s"}}}]}"""
                .formatted(accessPoint.arn(), user.arn()));

        read(Address.HOST, user, alias).statusCode(403)
                .body(containsString("on resource: &quot;" + accessPoint.arn() + "/object/" + KEY
                        + "&quot; with an explicit deny in a resource-based policy"));
        readDirectly(user).statusCode(200);
        given().header("Authorization", auth(OWNER, "s3")).header("Host", accessPoint.host())
                .get("/" + KEY).then().statusCode(200);
    }

    /** A bucket policy that refuses every request made to the bucket itself lets those through an access point pass. */
    @Test
    void aBucketPolicyAdmitsOnlyRequestsMadeThroughAnAccessPoint() {
        String alias = createBucketWithAccessPoint();
        User user = createUser(OWNER, "through");
        putUserPolicy(user, OWNER, statement("Allow", "s3:*", "*"));
        putBucketPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":{"AWS":"%1$s"},"Action":"s3:*Object",
                 "Resource":"arn:aws:s3:::%2$s/*","Condition":{"StringNotEquals":{"s3:DataAccessPointArn":"%3$s"}}}]}"""
                .formatted(user.arn(), bucket, accessPoint.arn()));

        readDirectly(user).statusCode(403)
                .body(containsString("with an explicit deny in a resource-based policy"));
        read(Address.HOST, user, alias).statusCode(200);

        AccessPoint second = new AccessPoint("second-" + suffix, OWNER);
        createAccessPoint(second, OWNER, null);
        given().header("Authorization", auth(user.accessKeyId(), "s3")).header("Host", second.host())
                .get("/" + KEY).then().statusCode(403);
    }

    @Test
    void aListingIsDecidedOnTheAccessPointItself() {
        String alias = createBucketWithAccessPoint();
        User user = createUser(OWNER, "lister");
        putUserPolicy(user, OWNER, statement("Allow", "s3:ListBucket", "arn:aws:s3:::" + bucket));

        list(user, alias).statusCode(403).body(containsString("s3:ListBucket on resource: &quot;" + accessPoint.arn()
                + "&quot; because no identity-based policy allows the s3:ListBucket action"));

        putAccessPointPolicy(accessPoint, allow(user.arn(), "\"s3:ListBucket\"", accessPoint.arn()));
        list(user, alias).statusCode(200).body(containsString("<Key>" + KEY + "</Key>"));
    }

    /** A read of a missing key tells that it is missing only where the bucket may be listed through the access point. */
    @Test
    void aMissingKeyIsToldOnlyToACallerThatMayListThroughTheAccessPoint() {
        createBucketWithAccessPoint();
        User user = createUser(OWNER, "missing");
        String read = statement("Allow", "s3:GetObject", "*") + ","
                + statement("Allow", "s3:ListBucket", "arn:aws:s3:::" + bucket);
        putUserPolicy(user, OWNER, read);

        given().header("Authorization", auth(user.accessKeyId(), "s3")).get("/" + bucket + "/none.txt")
                .then().statusCode(404);
        given().header("Authorization", auth(user.accessKeyId(), "s3")).header("Host", accessPoint.host())
                .get("/none.txt").then().statusCode(403);

        putUserPolicy(user, OWNER, read + "," + statement("Allow", "s3:ListBucket", accessPoint.arn()));
        given().header("Authorization", auth(user.accessKeyId(), "s3")).header("Host", accessPoint.host())
                .get("/none.txt").then().statusCode(404);
    }

    @Test
    void eachKeyOfABatchDeleteIsDecidedOnBoth() {
        createBucketWithAccessPoint();
        User user = createUser(OWNER, "batch");
        putObject("docs/kept.txt");
        putObject("docs/gone.txt");
        putUserPolicy(user, OWNER, statement("Allow", "s3:DeleteObject", "*"));
        putAccessPointPolicy(accessPoint, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":{"AWS":"%s"},
                 "Action":"s3:DeleteObject","Resource":"%s/object/docs/kept.txt"}]}"""
                .formatted(user.arn(), accessPoint.arn()));

        given().header("Authorization", auth(user.accessKeyId(), "s3")).header("Host", accessPoint.host())
                .contentType("application/xml")
                .body("<Delete><Object><Key>docs/kept.txt</Key></Object><Object><Key>docs/gone.txt</Key></Object>"
                        + "</Delete>")
                .post("/?delete").then().statusCode(200)
                .body(containsString("<Deleted><Key>docs/gone.txt</Key>"))
                .body(containsString("<Key>docs/kept.txt</Key><Code>AccessDenied</Code>"));
        given().header("Authorization", auth(OWNER, "s3")).get("/" + bucket + "/docs/kept.txt")
                .then().statusCode(200);
    }

    /** A copy reads its source the way the source names it, whatever its own request is made through. */
    @Test
    void aCopySourceIsDecidedByTheWayItIsNamed() {
        String alias = createBucketWithAccessPoint();
        User user = createUser(OWNER, "copier");
        putUserPolicy(user, OWNER, statement("Allow", "s3:*", "*"));
        cleanup.register(() -> deleteObject("copied.txt"));
        String denyRead = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":{"AWS":"%s"},
                 "Action":"s3:GetObject","Resource":"%s"%s}]}""";
        putAccessPointPolicy(accessPoint, denyRead.formatted(user.arn(), accessPoint.arn() + "/object/*", ""));

        copy(user, accessPoint.arn() + "/object/" + KEY, null).statusCode(403);
        copy(user, alias + "/" + KEY, null).statusCode(403);
        copy(user, bucket + "/" + KEY, null).statusCode(200);
        copy(user, bucket + "/" + KEY, accessPoint.host()).statusCode(200);

        deleteAccessPointPolicy(accessPoint);
        putBucketPolicy(denyRead.formatted(user.arn(), "arn:aws:s3:::" + bucket + "/*",
                ",\"Condition\":{\"Null\":{\"s3:DataAccessPointArn\":\"true\"}}"));

        copy(user, bucket + "/" + KEY, null).statusCode(403);
        copy(user, bucket + "/" + KEY, accessPoint.host()).statusCode(403);
        copy(user, accessPoint.arn() + "/object/" + KEY, null).statusCode(200);
        copy(user, alias + "/" + KEY, accessPoint.host()).statusCode(200);
    }

    @Test
    void aPresignedReadIsDecidedOnBoth() {
        createBucketWithAccessPoint();
        User user = createUser(OWNER, "presigned");
        putUserPolicy(user, OWNER, statement("Allow", "s3:GetObject", "arn:aws:s3:::" + bucket + "/*"));
        String query = EnforcementFixtures.presignedQuery(user.accessKeyId(), "s3");

        given().urlEncodingEnabled(false).header("Host", accessPoint.host()).get("/" + KEY + "?" + query)
                .then().statusCode(403);
        putAccessPointPolicy(accessPoint, allow(user.arn(), "\"s3:GetObject\"", accessPoint.arn() + "/object/*"));
        given().urlEncodingEnabled(false).header("Host", accessPoint.host()).get("/" + KEY + "?" + query)
                .then().statusCode(200).body(equalTo("report"));
    }

    /**
     * A caller of another account needs its own identity policy, the bucket's and the access point's: whichever is
     * missing refuses it, and its own account's root needs the two resource policies all the same.
     */
    @Test
    void aCallerOfAnotherAccountNeedsBothPolicies() {
        String alias = createBucketWithAccessPoint();
        User user = createUser(OTHER, "cross");
        User root = new User("arn:aws:iam::" + OTHER + ":root", OTHER);
        putUserPolicy(user, OTHER, statement("Allow", "s3:GetObject", "*"));
        String accessPointPolicy = allow(root.arn(), "\"s3:GetObject\"", accessPoint.arn() + "/object/*");

        putBucketPolicy(allow(root.arn(), "\"s3:GetObject\"", "arn:aws:s3:::" + bucket + "/*"));
        readDirectly(user).statusCode(200);
        read(Address.HOST, user, alias).statusCode(403);
        read(Address.HOST, root, alias).statusCode(403);

        putAccessPointPolicy(accessPoint, accessPointPolicy);
        read(Address.HOST, user, alias).statusCode(200);
        read(Address.HOST, root, alias).statusCode(200);

        putBucketPolicy(delegation(OWNER));
        read(Address.HOST, user, alias).statusCode(200);
        readDirectly(user).statusCode(403);

        deleteBucketPolicy();
        read(Address.HOST, user, alias).statusCode(403);
        read(Address.HOST, root, alias).statusCode(403);
    }

    /** "Access points don't support anonymous access", whatever both policies and the bucket's own settings allow. */
    @Test
    void anUnsignedRequestIsRefusedThroughAnAccessPoint() {
        createBucketWithAccessPoint("<BlockPublicPolicy>false</BlockPublicPolicy>"
                + "<RestrictPublicBuckets>false</RestrictPublicBuckets>");
        given().header("Authorization", auth(OWNER, "s3")).delete("/" + bucket + "?publicAccessBlock")
                .then().statusCode(204);
        putBucketPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                 "Resource":"arn:aws:s3:::%s/*"}]}""".formatted(bucket));
        putAccessPointPolicy(accessPoint, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                 "Resource":"%s/object/*"}]}""".formatted(accessPoint.arn()));

        given().get("/" + bucket + "/" + KEY).then().statusCode(200);
        given().header("Host", accessPoint.host()).get("/" + KEY).then().statusCode(403)
                .body(containsString("<Code>AccessDenied</Code>"));
    }

    /**
     * An access point with a VPC origin refuses a request from outside its VPC explicitly, its own account's root
     * included, and one from another VPC, whatever its policy allows.
     */
    @Test
    void anAccessPointWithAVpcOriginServesItsVpcAlone() {
        createBucketWithAccessPoint();
        AccessPoint inVpc = new AccessPoint("vpc-" + suffix, OWNER);
        AccessPoint inOtherVpc = new AccessPoint("other-vpc-" + suffix, OWNER);
        createAccessPoint(inVpc, OWNER, GatewayEndpointFixtures.VPC);
        createAccessPoint(inOtherVpc, OWNER, "vpc-0ffffffffffffffff");
        User user = createUser(OWNER, "vpc");
        putUserPolicy(user, OWNER, statement("Allow", "s3:*", "*"));
        putAccessPointPolicy(inVpc, allow(user.arn(), "\"s3:*\"", inVpc.arn() + "/object/*"));

        for (String caller : new String[] {user.accessKeyId(), OWNER}) {
            given().header("Authorization", auth(caller, "s3")).header("Host", inVpc.host()).get("/" + KEY)
                    .then().statusCode(403)
                    .body(containsString("<Code>AccessDenied</Code>"));
        }
        given().header("Authorization", auth(user.accessKeyId(), "s3")).header("Host", accessPoint.host())
                .get("/" + KEY).then().statusCode(200);

        routeThroughTheEndpoint(null);
        given().header("Authorization", auth(user.accessKeyId(), "s3")).header("Host", inVpc.host()).get("/" + KEY)
                .then().statusCode(200);
        given().header("Authorization", auth(user.accessKeyId(), "s3")).header("Host", inOtherVpc.host())
                .get("/" + KEY).then().statusCode(403);
    }

    /** {@code s3:AccessPointNetworkOrigin}, which the guide has a policy limit access points to a VPC origin with. */
    @Test
    void aPolicyLimitsTheNetworkOriginOfTheAccessPointsMade() {
        createBucketWithAccessPoint();
        User user = createUser(OWNER, "maker");
        putUserPolicy(user, OWNER, """
                {"Effect":"Allow","Action":"s3:CreateAccessPoint","Resource":"*",
                 "Condition":{"StringEquals":{"s3:AccessPointNetworkOrigin":"VPC"}}}""");
        AccessPoint made = new AccessPoint("made-" + suffix, OWNER);

        createAccessPointAs(user.accessKeyId(), made, null).statusCode(403);
        createAccessPointAs(user.accessKeyId(), made, "vpc-0a1b2c3d").statusCode(200);
        cleanup.register(() -> deleteAccessPoint(made));
    }

    /** An operation on an access point is decided on its ARN, by identity policies alone. */
    @Test
    void anOperationOnAnAccessPointIsDecidedOnItsArnByIdentityPoliciesAlone() {
        createBucketWithAccessPoint();
        AccessPoint second = new AccessPoint("second-" + suffix, OWNER);
        createAccessPoint(second, OWNER, null);
        User user = createUser(OWNER, "manager");
        putUserPolicy(user, OWNER, statement("Allow", "s3:GetAccessPoint", accessPoint.arn()));
        putAccessPointPolicy(second, allow(user.arn(), "\"s3:GetAccessPoint\"", second.arn()));

        control(user.accessKeyId(), OWNER).get("/v20180820/accesspoint/" + accessPoint.name())
                .then().statusCode(200).body(containsString("<Bucket>" + bucket + "</Bucket>"));
        control(user.accessKeyId(), OWNER).get("/v20180820/accesspoint/" + second.name())
                .then().statusCode(403).body(containsString("s3:GetAccessPoint on resource: " + second.arn()));
        control(user.accessKeyId(), OWNER).delete("/v20180820/accesspoint/" + accessPoint.name())
                .then().statusCode(403);
    }

    /**
     * {@code RestrictPublicBuckets} on an access point whose policy is public restricts it to its owner's account and
     * the bucket owner's, the account the policy delegates to besides being refused as well.
     */
    @Test
    void restrictPublicBucketsOnAnAccessPointRefusesOtherAccounts() {
        String alias = createBucketWithAccessPoint("<BlockPublicPolicy>false</BlockPublicPolicy>"
                + "<RestrictPublicBuckets>false</RestrictPublicBuckets>");
        given().header("Authorization", auth(OWNER, "s3")).delete("/" + bucket + "?publicAccessBlock")
                .then().statusCode(204);
        AccessPoint restricted = new AccessPoint("restricted-" + suffix, OWNER);
        createAccessPoint(restricted, OWNER, null, "<BlockPublicPolicy>false</BlockPublicPolicy>"
                + "<RestrictPublicBuckets>true</RestrictPublicBuckets>");
        User other = new User("arn:aws:iam::" + OTHER + ":root", OTHER);
        putBucketPolicy(delegation(OWNER));
        String publicPolicy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                 "Resource":"%s/object/*"}]}""";
        putAccessPointPolicy(accessPoint, publicPolicy.formatted(accessPoint.arn()));
        putAccessPointPolicy(restricted, publicPolicy.formatted(restricted.arn()));

        read(Address.HOST, other, alias).statusCode(200);
        given().header("Authorization", auth(OTHER, "s3")).header("Host", restricted.host()).get("/" + KEY)
                .then().statusCode(403);
        given().header("Authorization", auth(OWNER, "s3")).header("Host", restricted.host()).get("/" + KEY)
                .then().statusCode(200);

        putAccessPointPolicy(restricted, allow(other.arn(), "\"s3:GetObject\"", restricted.arn() + "/object/*"));
        given().header("Authorization", auth(OTHER, "s3")).header("Host", restricted.host()).get("/" + KEY)
                .then().statusCode(200);
    }

    private ValidatableResponse read(Address address, User user, String alias) {
        return address.request(user.accessKeyId(), accessPoint, alias)
                .get(address.path(accessPoint, alias, KEY)).then();
    }

    private ValidatableResponse readDirectly(User user) {
        return given().header("Authorization", auth(user.accessKeyId(), "s3")).get("/" + bucket + "/" + KEY).then();
    }

    private ValidatableResponse list(User user, String alias) {
        return given().header("Authorization", auth(user.accessKeyId(), "s3")).get("/" + alias + "?list-type=2").then();
    }

    /** Copies {@code source} to {@code copied.txt}, through the access point {@code host} names or to the bucket. */
    private ValidatableResponse copy(User user, String source, String host) {
        RequestSpecification request = given().header("Authorization", auth(user.accessKeyId(), "s3"))
                .header("x-amz-copy-source", source);
        return host == null ? request.put("/" + bucket + "/copied.txt").then()
                : request.header("Host", host).put("/copied.txt").then();
    }

    private static Matcher<String> denied(User user, String resource) {
        return allOf(containsString("<Code>AccessDenied</Code>"), containsString("User: " + user.arn()
                + " is not authorized to perform: s3:GetObject on resource: &quot;" + resource
                + "&quot; because no identity-based policy allows the s3:GetObject action"),
                not(containsString("report</")));
    }

    private static String allow(String principal, String actions, String resource) {
        return policyOf("""
                {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":%s,"Resource":"%s"}"""
                .formatted(principal, actions, resource));
    }

    /** The guide's bucket policy delegating access control to the access points of {@code account}. */
    private String delegation(String account) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"*"},"Action":"*",
                 "Resource":["arn:aws:s3:::%1$s","arn:aws:s3:::%1$s/*"],
                 "Condition":{"StringEquals":{"s3:DataAccessPointAccount":"%2$s"}}}]}""".formatted(bucket, account);
    }

    private User createUser(String account, String role) {
        String name = "ap-" + role + "-" + suffix;
        return new User("arn:aws:iam::" + account + ":user/" + name, EnforcementFixtures.createUser(cleanup,
                endpoint.getPort(), auth(account, "iam"), name).accessKeyId());
    }

    private void putUserPolicy(User user, String account, String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(account, "iam"),
                user.arn().substring(user.arn().lastIndexOf('/') + 1), "Access", policyOf(statements));
    }

    private String createBucketWithAccessPoint() {
        return createBucketWithAccessPoint(null);
    }

    /** Creates the bucket with one object and the access point to it, and gives the access point's alias. */
    private String createBucketWithAccessPoint(String publicAccessBlock) {
        EnforcementFixtures.createBucket(cleanup, endpoint.getPort(), auth(OWNER, "s3"), bucket);
        given().header("Authorization", auth(OWNER, "s3")).body("report").put("/" + bucket + "/" + KEY)
                .then().statusCode(200);
        cleanup.register(this::deleteBucketPolicy);
        return createAccessPoint(accessPoint, OWNER, null, publicAccessBlock);
    }

    private String createAccessPoint(AccessPoint made, String caller, String vpcId) {
        return createAccessPoint(made, caller, vpcId, null);
    }

    private String createAccessPoint(AccessPoint made, String caller, String vpcId, String publicAccessBlock) {
        String response = createAccessPointAs(caller, made, vpcId, publicAccessBlock).statusCode(200)
                .extract().asString();
        cleanup.register(() -> deleteAccessPoint(made));
        return XmlParser.extractFirst(response, "Alias", null);
    }

    private ValidatableResponse createAccessPointAs(String caller, AccessPoint made, String vpcId) {
        return createAccessPointAs(caller, made, vpcId, null);
    }

    private ValidatableResponse createAccessPointAs(String caller, AccessPoint made, String vpcId,
                                                    String publicAccessBlock) {
        return control(caller, made.account()).contentType("application/xml")
                .body("<CreateAccessPointRequest " + XMLNS + "><Bucket>" + bucket + "</Bucket>"
                        + (vpcId == null ? "" : "<VpcConfiguration><VpcId>" + vpcId + "</VpcId></VpcConfiguration>")
                        + (publicAccessBlock == null ? "" : "<PublicAccessBlockConfiguration>" + publicAccessBlock
                                + "</PublicAccessBlockConfiguration>")
                        + "</CreateAccessPointRequest>")
                .put("/v20180820/accesspoint/" + made.name()).then();
    }

    private static void deleteAccessPoint(AccessPoint made) {
        control(made.account(), made.account()).delete("/v20180820/accesspoint/" + made.name());
    }

    private static void putAccessPointPolicy(AccessPoint made, String policy) {
        control(made.account(), made.account()).contentType("application/xml")
                .body("<PutAccessPointPolicyRequest " + XMLNS + "><Policy><![CDATA[" + policy
                        + "]]></Policy></PutAccessPointPolicyRequest>")
                .put("/v20180820/accesspoint/" + made.name() + "/policy").then().statusCode(200);
    }

    private static void deleteAccessPointPolicy(AccessPoint made) {
        control(made.account(), made.account()).delete("/v20180820/accesspoint/" + made.name() + "/policy")
                .then().statusCode(200);
    }

    private static RequestSpecification control(String caller, String account) {
        return given().header("Authorization", auth(caller, "s3")).header("x-amz-account-id", account);
    }

    private void putObject(String key) {
        given().header("Authorization", auth(OWNER, "s3")).body(key).put("/" + bucket + "/" + key)
                .then().statusCode(200);
    }

    private void deleteObject(String key) {
        given().header("Authorization", auth(OWNER, "s3")).delete("/" + bucket + "/" + key);
    }

    private void putBucketPolicy(String policy) {
        given().header("Authorization", auth(OWNER, "s3")).contentType("application/json").body(policy)
                .put("/" + bucket + "?policy").then().statusCode(200);
    }

    private void deleteBucketPolicy() {
        given().header("Authorization", auth(OWNER, "s3")).delete("/" + bucket + "?policy");
    }
}

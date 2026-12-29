package io.floci.aws.services.s3tables;

import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;
import io.floci.aws.services.redshift.proxy.S3CopySimulator;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.Tag;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.GetTableResponse;
import software.amazon.awssdk.services.s3tables.model.OpenTableFormat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.trustPolicy;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.GatewayEndpointFixtures.routeThroughNoEndpoint;
import static io.floci.aws.testing.GatewayEndpointFixtures.routeThroughTheEndpoint;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Who may read and write a table's data and metadata files with S3's own operations, with IAM enforcement on: the user
 * guide gives {@code s3tables:GetTableData} and {@code s3tables:PutTableData} the operations they permit
 * (https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-setting-up.html).
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class S3TablesDataIamIntegrationTest {

    private static final String FILE = "data/part-0.parquet";
    private static final String READ = "s3tables:GetTableData";
    private static final String WRITE = "s3tables:PutTableData";
    /** The Region of a call a service makes on an object, whose ARN names none. */
    private static final Map<String, List<String>> CALLED_IN = Map.of("aws:RequestedRegion", List.of("us-east-1"));

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    RoleResourceAccessAuthorizer roles;

    @Inject
    ServiceRoleCallAuthorizer sessions;

    @Inject
    CallerCallAuthorizer callers;

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    private final String account = newAccount();
    private final String user = uniqueName("reader-");
    private final S3TablesClient tables = AwsTestClients.create(S3TablesClient.builder(), account, Region.US_EAST_1);
    private final S3Client root = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account,
            Region.US_EAST_1);
    private UserCredentials credentials;
    private S3Client caller;
    private String tableBucket;
    private String table;
    private String warehouse;

    @BeforeEach
    void createTableAndUser() {
        tableBucket = tables.createTableBucket(create -> create.name(uniqueName("tables-"))).arn();
        tables.createNamespace(create -> create.tableBucketARN(tableBucket).namespace("sales"));
        GetTableResponse made = table("orders");
        table = made.tableARN();
        warehouse = made.warehouseLocation().substring("s3://".length());
        root.putObject(put -> put.bucket(warehouse).key(FILE), RequestBody.fromString("rows"));
        credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user);
        caller = client(credentials);
    }

    // Catches: a table's files open to whoever signs nothing, by the policy or the ACL of the bucket that holds
    // them or by the policy of the table, or a public bucket that no longer is.
    @Test
    void anUnsignedRequestGetsNoFileOfATable() {
        String open = bucket();
        root.putObject(put -> put.bucket(open).key(FILE), RequestBody.fromString("rows"));
        for (String bucket : List.of(warehouse, open)) {
            root.deletePublicAccessBlock(delete -> delete.bucket(bucket));
            root.putBucketPolicy(put -> put.bucket(bucket).policy(policyOf(
                    principal("Allow", "*", "s3:*", "arn:aws:s3:::" + bucket + "/*") + ","
                            + principal("Allow", "*", "s3:ListBucket", "arn:aws:s3:::" + bucket))));
        }
        tables.putTablePolicy(put -> put.tableBucketARN(tableBucket).namespace("sales").name("orders")
                .resourcePolicy(policyOf(principal("Allow", "*", "s3tables:*", table))));
        unsigned(open, FILE).get().then().statusCode(200).body(equalTo("rows"));
        unsigned(open, "missing").get().then().statusCode(404);
        unsigned(open, "new").body("mine").put().then().statusCode(200);
        for (String file : List.of(FILE, "missing")) {
            unsigned(warehouse, file).get().then().statusCode(403).body(containsString("<Code>AccessDenied</Code>"));
            unsigned(warehouse, file).head().then().statusCode(403);
        }
        unsigned(warehouse, "new").body("mine").put().then().statusCode(403)
                .body(containsString("<Code>AccessDenied</Code>"));

        root.deleteBucketPolicy(delete -> delete.bucket(warehouse));
        root.putBucketOwnershipControls(put -> put.bucket(warehouse).ownershipControls(with -> with
                .rules(rule -> rule.objectOwnership("BucketOwnerPreferred"))));
        root.putBucketAcl(put -> put.bucket(warehouse).acl("public-read-write"));
        unsigned(warehouse, "new").body("mine").put().then().statusCode(403)
                .body(containsString("<Code>AccessDenied</Code>"));
        assertEquals("rows", read(root));
    }

    /** A request on {@code file} of {@code bucket} that nobody signs. */
    private static RequestSpecification unsigned(String bucket, String file) {
        return given().basePath("/" + bucket + "/" + file);
    }

    // Catches: a table's files open to whoever may read or write the objects of any bucket.
    @Test
    void noActionOfS3PermitsAnythingOnATablesFiles() {
        userMay(statement("Allow", "s3:*", "*"));
        assertRefused(READ, () -> read(caller));
        assertRefused(WRITE, () -> write(caller));
        assertRefused(WRITE, () -> caller.createMultipartUpload(create -> create.bucket(warehouse).key(FILE)));
        String upload = root.createMultipartUpload(create -> create.bucket(warehouse).key(FILE)).uploadId();
        assertRefused(READ, () -> caller.listParts(list -> list.bucket(warehouse).key(FILE).uploadId(upload)));
        assertRefused(WRITE, () -> caller.uploadPart(part -> part.bucket(warehouse).key(FILE).uploadId(upload)
                .partNumber(1), RequestBody.fromString("part")));
        assertRefused(WRITE, () -> caller.abortMultipartUpload(abort -> abort.bucket(warehouse).key(FILE)
                .uploadId(upload)));
        assertEquals(403, assertThrows(S3Exception.class, () -> caller.headObject(head -> head.bucket(warehouse)
                .key(FILE))).statusCode());

        String own = bucket();
        caller.putObject(put -> put.bucket(own).key(FILE), RequestBody.fromString("own"));
        assertRefused(READ, () -> caller.copyObject(copy -> copy.sourceBucket(warehouse).sourceKey(FILE)
                .destinationBucket(own).destinationKey("copied")));
        assertRefused(WRITE, () -> caller.copyObject(copy -> copy.sourceBucket(own).sourceKey(FILE)
                .destinationBucket(warehouse).destinationKey("copied")));
        assertRefusedThroughAnAccessPoint();
        assertEquals("rows", read(root));
    }

    // Catches: one of the two actions that permits what the guide gives the other, or not all the guide gives it.
    @Test
    void eachActionPermitsTheOperationsTheGuideGivesIt() {
        userMay(statement("Allow", READ, table));
        assertEquals("rows", read(caller));
        assertEquals(4, caller.headObject(head -> head.bucket(warehouse).key(FILE)).contentLength());
        assertRefused(WRITE, () -> write(caller));

        userMay(statement("Allow", WRITE, table));
        write(caller);
        assertRefused(READ, () -> read(caller));
        String upload = caller.createMultipartUpload(create -> create.bucket(warehouse).key(FILE)).uploadId();
        String etag = caller.uploadPart(part -> part.bucket(warehouse).key(FILE).uploadId(upload).partNumber(1),
                RequestBody.fromString("part")).eTag();
        assertRefused(READ, () -> caller.listParts(list -> list.bucket(warehouse).key(FILE).uploadId(upload)));
        caller.completeMultipartUpload(complete -> complete.bucket(warehouse).key(FILE).uploadId(upload)
                .multipartUpload(with -> with.parts(CompletedPart.builder().partNumber(1).eTag(etag).build())));
        String unwanted = caller.createMultipartUpload(create -> create.bucket(warehouse).key(FILE)).uploadId();
        caller.abortMultipartUpload(abort -> abort.bucket(warehouse).key(FILE).uploadId(unwanted));
        assertEquals("part", read(root));
    }

    // Catches: an operation the guide gives no action of S3 Tables let through for a caller who may do everything, or
    // for the account's root.
    @Test
    void anOperationTheGuideGivesNoActionIsPermittedToNobody() {
        userMay(statement("Allow", "*", "*"));
        assertEquals("rows", read(caller));
        assertAccessDeniedAlone(() -> caller.deleteObject(delete -> delete.bucket(warehouse).key(FILE)));
        assertAccessDeniedAlone(() -> root.deleteObject(delete -> delete.bucket(warehouse).key(FILE)));
        assertAccessDeniedAlone(() -> caller.putObjectTagging(put -> put.bucket(warehouse).key(FILE)
                .tagging(with -> with.tagSet(Tag.builder().key("a").value("b").build()))));
        assertEquals("rows", read(root));
    }

    // Catches: s3:PutObjectAcl, which nobody has on a table's file, asked of a request naming the ACL S3's API
    // reference gives every such file; or an ACL it does not have, set with the right to write the file.
    @Test
    void onlyTheAclEveryFileOfATableHasMayBeNamed() {
        userMay(statement("Allow", "*", "*"));
        caller.putObject(put -> put.bucket(warehouse).key("copied").acl("bucket-owner-full-control"),
                RequestBody.fromString("rows"));
        userMay(statement("Allow", WRITE, table), statement("Allow", "s3:*", "arn:aws:s3:::own-*"));
        caller.putObject(put -> put.bucket(warehouse).key(FILE).acl("bucket-owner-full-control"),
                RequestBody.fromString("owned"));
        caller.createMultipartUpload(create -> create.bucket(warehouse).key(FILE).acl("bucket-owner-full-control"));
        String own = bucket();
        caller.putObject(put -> put.bucket(own).key(FILE), RequestBody.fromString("own"));
        caller.copyObject(copy -> copy.sourceBucket(own).sourceKey(FILE).destinationBucket(warehouse)
                .destinationKey("copied").acl("bucket-owner-full-control"));
        assertEquals("owned", read(root));

        assertAccessDeniedAlone(() -> caller.putObject(put -> put.bucket(warehouse).key(FILE).acl("public-read"),
                RequestBody.fromString("open")));
        assertAccessDeniedAlone(() -> caller.putObject(put -> put.bucket(warehouse).key(FILE)
                .acl("bucket-owner-full-control").grantRead("id=" + "0".repeat(64)), RequestBody.fromString("open")));
        assertAccessDeniedAlone(() -> caller.createMultipartUpload(create -> create.bucket(warehouse).key(FILE)
                .acl("public-read")));
        assertAccessDeniedAlone(() -> caller.putObjectAcl(put -> put.bucket(warehouse).key(FILE)
                .acl("bucket-owner-full-control")));
        assertEquals("owned", read(root));

        userMay(statement("Allow", READ, table), statement("Allow", "s3:PutObject", "arn:aws:s3:::own-*"));
        assertRefused("s3:PutObjectAcl", () -> caller.copyObject(copy -> copy.sourceBucket(warehouse).sourceKey(FILE)
                .destinationBucket(own).destinationKey("copied").acl("bucket-owner-full-control")));
    }

    // Catches: the bucket policy of a warehouse in the place of the policies of its table and its table bucket.
    @Test
    void thePoliciesOfTheTableAndItsTableBucketDecide() {
        userMay(statement("Allow", "*", "*"));
        tables.putTablePolicy(put -> put.tableBucketARN(tableBucket).namespace("sales").name("orders")
                .resourcePolicy(policyOf(principal("Deny", userArn(), READ, table))));
        assertRefused(READ, () -> read(caller));
        write(caller);
        tables.deleteTablePolicy(delete -> delete.tableBucketARN(tableBucket).namespace("sales").name("orders"));

        String other = newAccount();
        String name = uniqueName("other-");
        S3Client outside = client(EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(other, "iam"), name));
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(other, "iam"), name, "tables",
                policyOf(statement("Allow", "*", "*")));
        String outsider = "arn:aws:iam::" + other + ":user/" + name;
        root.putBucketPolicy(put -> put.bucket(warehouse).policy(policyOf(principal("Allow", outsider, "s3:*",
                "arn:aws:s3:::" + warehouse + "/*"))));
        assertEquals("AccessDenied", errorCode(() -> read(outside)));
        tables.putTableBucketPolicy(put -> put.tableBucketARN(tableBucket)
                .resourcePolicy(policyOf(principal("Allow", outsider, READ, tableBucket + "/table/*"))));
        assertEquals("rows", read(outside));
        assertEquals("AccessDenied", errorCode(() -> write(outside)));
    }

    // Catches: a condition on the table read from the object's bucket, or not at all.
    @Test
    void aConditionReadsTheTable() {
        userMay(on("StringEquals", "s3tables:namespace", "purchases"), on("StringLike", "s3tables:tableName", "ord"));
        assertRefused(READ, () -> read(caller));
        userMay(on("StringEquals", "s3tables:namespace", "sales"));
        assertEquals("rows", read(caller));
        userMay(on("StringLike", "s3tables:tableName", "ord*"));
        assertEquals("rows", read(caller));

        userMay(on("StringEquals", "aws:ResourceTag/open", "yes"));
        root.putBucketTagging(put -> put.bucket(warehouse).tagging(with -> with.tagSet(
                Tag.builder().key("open").value("yes").build())));
        assertRefused(READ, () -> read(caller));
        tables.tagResource(tag -> tag.resourceArn(table).tags(Map.of("open", "yes")));
        assertEquals("rows", read(caller));
    }

    // Catches: another table's data read with the right to one.
    @Test
    void theRightToOneTableIsNoneToAnother() {
        userMay(statement("Allow", READ, table));
        String other = table("returns").warehouseLocation().substring("s3://".length());
        root.putObject(put -> put.bucket(other).key(FILE), RequestBody.fromString("others"));
        assertRefused(READ, () -> caller.getObjectAsBytes(get -> get.bucket(other).key(FILE)));
    }

    // Catches: a role a service acts as that reads or writes a table's files with an action of S3.
    @Test
    void aRoleAServiceActsAsNeedsTheTablesActionsToo() {
        String anyBucket = role("s3", statement("Allow", "s3:*", "*"));
        assertThat(refusal(anyBucket, "s3:GetObject"),
                containsString("to perform: " + READ + " on resource: " + table));
        assertThat(refusal(anyBucket, "s3:PutObject"),
                containsString("to perform: " + WRITE + " on resource: " + table));
        String reader = role("reader", statement("Allow", READ, table));
        assertEquals("", refusal(reader, "s3:GetObject"));
        assertThat(refusal(reader, "s3:PutObject"), containsString("to perform: " + WRITE));
        String anything = role("all", statement("Allow", "*", "*"));
        assertThat(refusal(anything, "s3:DeleteObject"),
                containsString("to perform: s3:DeleteObject on resource: " + file()));

        assertEquals(Decision.DENY, inSession(anyBucket, "s3:GetObject"));
        assertEquals(Decision.ALLOW, inSession(reader, "s3:GetObject"));
        assertEquals(Decision.DENY, inSession(reader, "s3:PutObject"));
        assertEquals(Decision.DENY, inSession(anything, "s3:DeleteObject"));
    }

    // Catches: a call a service makes as its caller let through by an action of S3.
    @Test
    void aCallMadeAsItsCallerNeedsTheTablesActionsToo() {
        userMay(statement("Allow", "s3:*", "*"));
        assertEquals(Decision.DENY, asCaller("s3:GetObject"));
        userMay(statement("Allow", READ, table));
        assertEquals(Decision.ALLOW, asCaller("s3:GetObject"));
        assertEquals(Decision.DENY, asCaller("s3:PutObject"));
        userMay(statement("Allow", "*", "*"));
        assertEquals(Decision.DENY, asCaller("s3:DeleteObject"));
    }

    // Catches: a COPY or an UNLOAD of Redshift that reads or writes a table's files with an action of S3, or past the
    // policy of the table.
    @Test
    void aRoleRedshiftActsAsNeedsTheTablesActionsToo() {
        assertRedshiftRefused(role("s3", statement("Allow", "s3:*", "*")), "s3:GetObject");
        String reader = role("reader", statement("Allow", READ, table));
        assertDoesNotThrow(() -> asRedshift(reader, "s3:GetObject"));
        assertRedshiftRefused(reader, "s3:PutObject");
        assertRedshiftRefused(role("all", statement("Allow", "*", "*")), "s3:DeleteObject");

        tables.putTablePolicy(put -> put.tableBucketARN(tableBucket).namespace("sales").name("orders")
                .resourcePolicy(policyOf(principal("Deny", reader, READ, table))));
        assertRedshiftRefused(reader, "s3:GetObject");
        String granted = role("granted", statement("Allow", "s3:*", "*"));
        tables.putTablePolicy(put -> put.tableBucketARN(tableBucket).namespace("sales").name("orders")
                .resourcePolicy(policyOf(principal("Allow", granted, READ, table))));
        assertDoesNotThrow(() -> asRedshift(granted, "s3:GetObject"));
    }

    // Catches: the policy of the S3 endpoint a request on a table's files is made through not asked, or asked for an
    // action of S3: the guide's example for a gateway endpoint of S3 allows S3 Tables' own.
    @Test
    void theS3EndpointsPolicyDecidesWithTheTablesActions() {
        userMay(statement("Allow", READ, table));
        try {
            routeThroughTheEndpoint(policyOf(principal("Allow", "*", "s3:*", "*")));
            assertThat(assertRefused(READ, () -> read(caller)), containsString("VPC endpoint policy"));
            routeThroughTheEndpoint(policyOf(principal("Allow", "*", READ, table)));
            assertEquals("rows", read(caller));
        } finally {
            routeThroughNoEndpoint();
        }
    }

    private void assertRefusedThroughAnAccessPoint() {
        String name = uniqueName("files-");
        given().header("Authorization", auth(account, "s3")).header("x-amz-account-id", account)
                .contentType("application/xml")
                .body("<CreateAccessPointRequest xmlns=\"http://awss3control.amazonaws.com/doc/2018-08-20/\"><Bucket>"
                        + warehouse + "</Bucket></CreateAccessPointRequest>")
                .put("/v20180820/accesspoint/" + name).then().statusCode(200);
        cleanup.register(() -> given().header("Authorization", auth(account, "s3"))
                .header("x-amz-account-id", account).delete("/v20180820/accesspoint/" + name));
        given().header("Authorization", auth(credentials.accessKeyId(), "s3"))
                .header("Host", name + "-" + account + ".s3-accesspoint.us-east-1.localhost")
                .get("/" + FILE).then().statusCode(403).body(containsString("to perform: " + READ));
    }

    /** The message {@code request} is refused with, for want of {@code action} on the table or on the file. */
    private String assertRefused(String action, Executable request) {
        S3Exception refused = assertThrows(S3Exception.class, request);
        assertEquals("AccessDenied", refused.awsErrorDetails().errorCode());
        String message = refused.awsErrorDetails().errorMessage();
        assertThat(message, startsWith("User: " + userArn() + " is not authorized to perform: " + action + " on "));
        return message;
    }

    /** The answer AWS's evaluation suite records for a delete of a table's file by a caller who may do everything. */
    private static void assertAccessDeniedAlone(Executable request) {
        S3Exception refused = assertThrows(S3Exception.class, request);
        assertEquals("AccessDenied", refused.awsErrorDetails().errorCode());
        assertEquals("Access Denied", refused.awsErrorDetails().errorMessage());
    }

    private static String errorCode(Executable request) {
        return assertThrows(S3Exception.class, request).awsErrorDetails().errorCode();
    }

    private String refusal(String role, String action) {
        Optional<String> refused = roles.refusal(role, action, file(), "us-east-1", Map.of());
        return refused.orElse("");
    }

    private Decision inSession(String role, String action) {
        return sessions.authorizeWithoutSourceContext("apigateway", role, action, file(), account, "aws", CALLED_IN);
    }

    private Decision asCaller(String action) {
        return callers.authorize(credentials.accessKeyId(), account, userArn(), action, file(), "aws", CALLED_IN);
    }

    private void asRedshift(String role, String action) {
        RequestScopes.runAs(account, () -> RedshiftRoleAccess.authorizeRoleAction(s3, iam, role, action, file()));
    }

    private void assertRedshiftRefused(String role, String action) {
        assertEquals("42501", assertThrows(S3CopySimulator.S3TransferException.class,
                () -> asRedshift(role, action)).sqlState());
    }

    private String file() {
        return "arn:aws:s3:::" + warehouse + "/" + FILE;
    }

    private String role(String name, String statement) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, account, "/", uniqueName(name + "-"),
                trustPolicy("{\"Service\": [\"apigateway.amazonaws.com\", \"redshift.amazonaws.com\"]}"),
                policyOf(statement));
    }

    private GetTableResponse table(String name) {
        tables.createTable(create -> create.tableBucketARN(tableBucket).namespace("sales").name(name)
                .format(OpenTableFormat.ICEBERG));
        return tables.getTable(get -> get.tableBucketARN(tableBucket).namespace("sales").name(name));
    }

    /** A bucket of the user's own account, which S3's actions decide. */
    private String bucket() {
        String name = uniqueName("own-");
        EnforcementFixtures.createBucket(cleanup, RestAssured.port, auth(account, "s3"), name);
        return name;
    }

    private String read(S3Client client) {
        return client.getObjectAsBytes(get -> get.bucket(warehouse).key(FILE)).asUtf8String();
    }

    private void write(S3Client client) {
        client.putObject(put -> put.bucket(warehouse).key(FILE), RequestBody.fromString("rows"));
    }

    private void userMay(String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "tables",
                policyOf(String.join(",", statements)));
    }

    private String userArn() {
        return "arn:aws:iam::" + account + ":user/" + user;
    }

    /** The right to read any table's data where {@code key} holds {@code value}. */
    private static String on(String operator, String key, String value) {
        return "{\"Effect\": \"Allow\", \"Action\": \"" + READ + "\", \"Resource\": \"*\", \"Condition\": {\""
                + operator + "\": {\"" + key + "\": \"" + value + "\"}}}";
    }

    private static String principal(String effect, String principal, String action, String resource) {
        return "{\"Effect\": \"" + effect + "\", \"Principal\": " + ("*".equals(principal) ? "\"*\""
                : "{\"AWS\": \"" + principal + "\"}") + ", \"Action\": \"" + action + "\", \"Resource\": \"" + resource
                + "\"}";
    }

    private static S3Client client(UserCredentials credentials) {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    private static String newAccount() {
        return Long.toString(ThreadLocalRandom.current().nextLong(720000000000L, 729999999999L));
    }
}

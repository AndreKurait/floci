package io.floci.aws.services.opensearch;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/** Under IAM enforcement a package's file is read as the signer of the request, in both APIs. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class OpenSearchPackageFileIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String PACKAGES = "/2021-01-01/packages";
    private static final String PACKAGES_ALLOWED = statement("Allow", "es:*", "*");
    private static final String REFUSED = "Package file not accessible. Please validate that you have access to the S3"
            + " object and S3 bucket is present in the same region.";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String user = uniqueName("package-reader");
    private final String bucket = uniqueName("package-files");
    private final String object = "arn:aws:s3:::" + bucket + "/synonyms.txt";
    private final String iam = auth(ACCOUNT, REGION, "iam");
    private final String s3 = auth(ACCOUNT, REGION, "s3");
    private String signer;

    @BeforeEach
    void setUp() {
        EnforcementFixtures.createBucket(cleanup, endpoint.getPort(), s3, bucket);
        given().port(endpoint.getPort()).header("Authorization", s3).body("sofa, couch\n")
                .when().put("/" + bucket + "/synonyms.txt").then().statusCode(200);
        signer = auth(EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, user).accessKeyId(), REGION,
                "es");
    }

    // Catches: a caller without rights to an object who has OpenSearch Service read it.
    @Test
    void whoMakesOrUpdatesAPackageHasToBeAllowedToReadItsFile() {
        allow(PACKAGES_ALLOWED);
        for (String key : new String[] {"synonyms.txt", "none.txt"}) {
            create(PACKAGES, key).statusCode(400).body("__type", containsString("ValidationException"))
                    .body("message", equalTo(REFUSED));
            create("/2015-01-01/packages", key).statusCode(400).body("message", equalTo(REFUSED));
        }
        described().body("PackageDetailsList", empty());

        allow(PACKAGES_ALLOWED, statement("Allow", "s3:GetObject", object));
        create(PACKAGES, "none.txt").statusCode(400).body("message", equalTo(REFUSED));
        String id = create(PACKAGES, "synonyms.txt").statusCode(200).extract().path("PackageDetails.PackageID");
        String root = auth(ACCOUNT, REGION, "es");
        cleanup.register(() -> given().port(endpoint.getPort()).header("Authorization", root)
                .when().delete(PACKAGES + "/" + id).then().statusCode(200));
        update(id).statusCode(200);

        allow(PACKAGES_ALLOWED);
        update(id).statusCode(400).body("message", equalTo(REFUSED));
        described().body("PackageDetailsList", hasSize(1))
                .body("PackageDetailsList[0].AvailablePackageVersion", equalTo("v2"));
    }

    @Test
    void theBucketsPolicyDecidesToo() {
        allow(PACKAGES_ALLOWED, statement("Allow", "s3:GetObject", object));
        given().port(endpoint.getPort()).header("Authorization", s3).body("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
                 "Resource":"%s"}]}""".formatted(object)).when().put("/" + bucket + "?policy").then().statusCode(200);

        create(PACKAGES, "synonyms.txt").statusCode(400).body("message", equalTo(REFUSED));
    }

    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, user, "p", policyOf(String.join(",", statements)));
    }

    private ValidatableResponse create(String path, String key) {
        return post(path, """
                {"PackageName":"%s","PackageType":"TXT-DICTIONARY",
                 "PackageSource":{"S3BucketName":"%s","S3Key":"%s"}}""".formatted(user, bucket, key));
    }

    private ValidatableResponse update(String id) {
        return post(PACKAGES + "/update", """
                {"PackageID":"%s","PackageSource":{"S3BucketName":"%s","S3Key":"synonyms.txt"}}"""
                .formatted(id, bucket));
    }

    private ValidatableResponse described() {
        return post(PACKAGES + "/describe", "{\"Filters\":[{\"Name\":\"PackageName\",\"Value\":[\"" + user + "\"]}]}")
                .statusCode(200);
    }

    private ValidatableResponse post(String path, String body) {
        return given().port(endpoint.getPort()).contentType("application/json").header("Authorization", signer)
                .body(body).when().post(path).then();
    }
}

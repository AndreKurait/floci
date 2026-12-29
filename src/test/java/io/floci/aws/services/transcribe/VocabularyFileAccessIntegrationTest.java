package io.floci.aws.services.transcribe;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * Under IAM enforcement the file of a vocabulary or vocabulary filter is read as the signer of the request, or as the
 * role its {@code DataAccessRoleArn} names.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class VocabularyFileAccessIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String TRANSCRIBE = statement("Allow", "transcribe:*", "*");
    private static final String REFUSED = "The URI that you provided can't be accessed.";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String user = uniqueName("vocabulary-reader");
    private final String bucket = uniqueName("vocabulary-files");
    private final String object = "arn:aws:s3:::" + bucket + "/terms.txt";
    private final String iam = auth(ACCOUNT, REGION, "iam");
    private String signer;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() {
        String s3 = auth(ACCOUNT, REGION, "s3");
        EnforcementFixtures.createBucket(cleanup, endpoint.getPort(), s3, bucket);
        given().port(endpoint.getPort()).header("Authorization", s3).body("Los-Angeles\n")
                .when().put("/" + bucket + "/terms.txt").then().statusCode(200);
        signer = auth(EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, user).accessKeyId(), REGION,
                "transcribe");
    }

    @Test
    void theSignerHasToBeAllowedToReadTheFile() {
        allow(TRANSCRIBE);
        create("CreateVocabulary", "Vocabulary", "terms.txt", null).statusCode(400)
                .body("__type", containsString("BadRequestException")).body("message", containsString(REFUSED));
        // Whether there is such an object is not told to who may not read it.
        create("CreateVocabulary", "Vocabulary", "none.txt", null).statusCode(400)
                .body("message", containsString(REFUSED));
        create("CreateVocabularyFilter", "VocabularyFilter", "terms.txt", null).statusCode(400)
                .body("message", containsString(REFUSED));
        get("Vocabulary").statusCode(400);

        allow(TRANSCRIBE, statement("Allow", "s3:GetObject", object));
        create("CreateVocabulary", "Vocabulary", "terms.txt", null).statusCode(200);
        get("Vocabulary").statusCode(200).body("VocabularyState", equalTo("READY"));
        create("CreateVocabularyFilter", "VocabularyFilter", "terms.txt", null).statusCode(200);
    }

    @Test
    void anUpdateReadsTheFileAsItsOwnSigner() {
        allow(TRANSCRIBE);
        transcribe("CreateVocabulary", "{\"VocabularyName\":\"" + bucket
                + "\",\"LanguageCode\":\"en-US\",\"Phrases\":[\"one\"]}").statusCode(200);
        create("UpdateVocabulary", "Vocabulary", "terms.txt", null).statusCode(400)
                .body("message", containsString(REFUSED));
    }

    @Test
    void theRoleOfTheRequestReadsTheFileInstead() {
        String reader = role("reader", serviceTrust("transcribe.amazonaws.com"), object);
        String other = role("other", serviceTrust("transcribe.amazonaws.com"), object + ".other");
        String untrusting = role("untrusting", serviceTrust("lambda.amazonaws.com"), object);
        allow(TRANSCRIBE, statement("Allow", "iam:PassRole", "*"));
        create("CreateVocabulary", "Vocabulary", "terms.txt", reader).statusCode(200);
        get("Vocabulary").statusCode(200).body("VocabularyState", equalTo("READY"))
                .body("DataAccessRoleArn", equalTo(reader));

        allow(TRANSCRIBE, statement("Allow", "iam:PassRole", "*"), statement("Allow", "s3:GetObject", object));
        create("CreateVocabularyFilter", "VocabularyFilter", "terms.txt", other).statusCode(400)
                .body("message", containsString(REFUSED));
        create("CreateVocabularyFilter", "VocabularyFilter", "terms.txt", untrusting).statusCode(400);
        create("CreateVocabularyFilter", "VocabularyFilter", "terms.txt", reader).statusCode(200);
    }

    private String role(String name, String trust, String readable) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", user + "-" + name, trust,
                policyOf(statement("Allow", "s3:GetObject", readable)));
    }

    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, user, "p", policyOf(String.join(",", statements)));
    }

    /** The request for the {@code type} named as the bucket, with the terms in the file {@code key}. */
    private ValidatableResponse create(String action, String type, String key, String roleArn) {
        ValidatableResponse response = transcribe(action, """
                {"%sName":"%s","LanguageCode":"en-US","%sFileUri":"s3://%s/%s"%s}""".formatted(type, bucket, type,
                bucket, key, roleArn == null ? "" : ",\"DataAccessRoleArn\":\"" + roleArn + "\""));
        String root = auth(ACCOUNT, REGION, "transcribe");
        cleanup.register(() -> transcribe("Delete" + type, "{\"" + type + "Name\":\"" + bucket + "\"}", root));
        return response;
    }

    private ValidatableResponse get(String type) {
        return transcribe("Get" + type, "{\"" + type + "Name\":\"" + bucket + "\"}");
    }

    private ValidatableResponse transcribe(String action, String body) {
        return transcribe(action, body, signer);
    }

    private ValidatableResponse transcribe(String action, String body, String authorization) {
        return given().port(endpoint.getPort()).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "Transcribe." + action)
                .header("Authorization", authorization)
                .body(body).when().post("/").then();
    }
}

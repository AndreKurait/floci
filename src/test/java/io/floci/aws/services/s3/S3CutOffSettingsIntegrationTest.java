package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A settings request replaces what is set, so one whose document ends early is refused as S3 was recorded refusing it
 * (aws-emulator-evaluation-suite, xml-well-formedness-refusals-leave-stored-state), and the setting in place stays.
 */
@QuarkusTest
class S3CutOffSettingsIntegrationTest {

    private static final String BUCKET = "cut-off-settings";
    private static final String ACL = "<AccessControlPolicy><Owner><ID>owner</ID></Owner><AccessControlList><Grant>"
            + "<Grantee xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:type=\"CanonicalUser\">"
            + "<ID>%s</ID></Grantee><Permission>FULL_CONTROL</Permission></Grant></AccessControlList>"
            + "</AccessControlPolicy>";

    enum Setting {
        LOGGING("?logging", "<BucketLoggingStatus><LoggingEnabled><TargetBucket>" + BUCKET + "</TargetBucket>"
                + "<TargetPrefix>%s/</TargetPrefix></LoggingEnabled></BucketLoggingStatus>", "one", "two"),
        TAGGING("?tagging", "<Tagging><TagSet><Tag><Key>team</Key><Value>%s</Value></Tag></TagSet></Tagging>",
                "red", "blue"),
        CORS("?cors", "<CORSConfiguration><CORSRule><AllowedOrigin>https://%s.example</AllowedOrigin>"
                + "<AllowedMethod>GET</AllowedMethod></CORSRule></CORSConfiguration>", "one", "two"),
        LIFECYCLE("?lifecycle", "<LifecycleConfiguration><Rule><ID>%s</ID><Status>Enabled</Status><Filter><Prefix>a/"
                + "</Prefix></Filter><Expiration><Days>9</Days></Expiration></Rule></LifecycleConfiguration>",
                "one", "two"),
        WEBSITE("?website", "<WebsiteConfiguration><IndexDocument><Suffix>%s.html</Suffix></IndexDocument>"
                + "</WebsiteConfiguration>", "one", "two"),
        REQUEST_PAYMENT("?requestPayment", "<RequestPaymentConfiguration><Payer>%s</Payer>"
                + "</RequestPaymentConfiguration>", "Requester", "BucketOwner"),
        DEFAULT_STORAGE_CLASS("?default-storage-class", "<DefaultStorageClassConfiguration><DefaultStorageClass>%s"
                + "</DefaultStorageClass></DefaultStorageClassConfiguration>", "INTELLIGENT_TIERING", "STANDARD"),
        BUCKET_ACL("?acl", ACL, "one", "two"),
        OBJECT_ACL("/object.txt?acl", ACL, "one", "two"),
        RETENTION("/object.txt?retention", "<Retention><Mode>GOVERNANCE</Mode><RetainUntilDate>%s-01-01T00:00:00Z"
                + "</RetainUntilDate></Retention>", "2098", "2099");

        private final String path;
        private final String kept;
        private final String sent;

        Setting(String path, String document, String kept, String sent) {
            this.path = "/" + BUCKET + path;
            this.kept = document.formatted(kept);
            this.sent = document.formatted(sent);
        }

        private boolean isAcl() {
            return this == BUCKET_ACL || this == OBJECT_ACL;
        }

        /** The request model marks the document of a lifecycle configuration and of a retention optional. */
        private boolean needsABody() {
            return this != LIFECYCLE && this != RETENTION;
        }

        private Response put(String body) {
            return given().header("x-amz-bypass-governance-retention", "true").contentType(ContentType.XML)
                    .body(body).when().put(path);
        }

        private String get() {
            return given().when().get(path).then().statusCode(200).extract().asString();
        }
    }

    @BeforeEach
    void createBucket() {
        if (given().when().head("/" + BUCKET).statusCode() == 200) {
            return;
        }
        given().header("x-amz-bucket-object-lock-enabled", "true").header("x-amz-object-ownership", "ObjectWriter")
                .when().put("/" + BUCKET).then().statusCode(200);
        given().body("x").when().put("/" + BUCKET + "/object.txt").then().statusCode(200);
    }

    @ParameterizedTest
    @EnumSource(Setting.class)
    void aDocumentThatIsNotWholeKeepsTheSetting(Setting setting) {
        assertEquals(2, setting.put(setting.kept).statusCode() / 100);
        String before = setting.get();
        String code = setting.isAcl() ? "MalformedACLError" : "MalformedXML";

        for (int end = setting.sent.indexOf('>'); end < setting.sent.length() - 1;
                end = setting.sent.indexOf('>', end + 1)) {
            assertRefused(setting.put(setting.sent.substring(0, end + 1)), code);
        }
        assertRefused(setting.put(setting.sent + "x"), code);
        assertRefused(setting.put("not xml"), code);
        if (!setting.isAcl()) {
            assertRefused(setting.put(""), setting.needsABody() ? "MissingRequestBodyError" : code);
        }

        assertEquals(before, setting.get());
        assertEquals(2, setting.put(setting.sent).statusCode() / 100);
    }

    /** An element the schema does not have would read as no logging, no tags and no retention at all. */
    @Test
    void aMisspelledElementKeepsTheSetting() {
        for (Setting setting : new Setting[] {Setting.LOGGING, Setting.TAGGING, Setting.RETENTION}) {
            assertEquals(2, setting.put(setting.kept).statusCode() / 100);
            String before = setting.get();
            assertRefused(setting.put(setting.sent.replaceAll("(LoggingEnabled|TagSet|Mode|RetainUntilDate)>", "$1s>")),
                    "MalformedXML");
            assertEquals(before, setting.get());
        }
    }

    /** S3 was recorded taking this root element beside the one its model names. */
    @Test
    void aDefaultStorageClassIsTakenUnderAnotherRootElement() {
        Setting setting = Setting.DEFAULT_STORAGE_CLASS;
        setting.put(setting.kept.replace("DefaultStorageClassConfiguration", "StorageClassConfiguration"))
                .then().statusCode(200);
    }

    private static void assertRefused(Response response, String code) {
        response.then().statusCode(400).body("Error.Code", equalTo(code));
    }
}

package io.floci.aws.services.transcribe;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** What IAM checks for a vocabulary or a vocabulary filter: the ARN with its name, and the tags Transcribe keeps. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class VocabularyResourceTagIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    VocabularyService vocabularies;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aVocabularyFilterIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "transcribe");
        String blue = filter(admin, "blue");
        String red = filter(admin, "red");
        String name = "tags-" + UUID.randomUUID();
        String iam = auth(ACCOUNT, REGION, "iam");
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "blue", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"transcribe:GetVocabularyFilter",
                "Resource":"arn:aws:transcribe:*:*:vocabulary-filter/*",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}""");
        String signed = auth(caller.accessKeyId(), REGION, "transcribe");

        transcribe("GetVocabularyFilter", "{\"VocabularyFilterName\":\"" + red + "\"}", signed).statusCode(400)
                .body(containsString("AccessDenied"))
                .body(containsString("not authorized to perform: transcribe:GetVocabularyFilter"));
        transcribe("GetVocabularyFilter", "{\"VocabularyFilterName\":\"" + blue + "\"}", signed).statusCode(200);
    }

    /**
     * A name an older Floci stored and AWS refuses, stored here by the service itself, as no request can. The caller
     * needs a permission for the ARN with that very name.
     */
    @ParameterizedTest
    @ValueSource(strings = {"old name", "eu-west-1/terms"})
    void aStoredNameAwsRefusesIsReadAndDeletedOnlyByWhoMay(String label) {
        String suffix = UUID.randomUUID().toString();
        String name = label + suffix;
        vocabularies.create(VocabularyKind.VOCABULARY, name, "en-US",
                new VocabularyService.Terms(List.of("Los-Angeles"), null, null, null), Map.of());
        cleanup.register(() -> vocabularies.delete(VocabularyKind.VOCABULARY, name));
        String user = "names-" + suffix;
        String iam = auth(ACCOUNT, REGION, "iam");
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, user);
        String signed = auth(caller.accessKeyId(), REGION, "transcribe");
        String body = JacksonConfig.jsonMapper().writeValueAsString(Map.of("VocabularyName", name));
        String arn = "arn:aws:transcribe:us-east-1:" + ACCOUNT + ":vocabulary/";

        allow(iam, user, arn + "terms" + suffix);
        for (String action : List.of("GetVocabulary", "DeleteVocabulary")) {
            transcribe(action, body, signed).statusCode(400).body("__type", containsString("AccessDenied"))
                    .body("Message", containsString("transcribe:" + action + " on resource: " + arn + name + " "));
        }
        allow(iam, user, arn + name);
        transcribe("GetVocabulary", body, signed).statusCode(200).body("VocabularyName", equalTo(name));
        transcribe("DeleteVocabulary", body, signed).statusCode(200);
        transcribe("GetVocabulary", body, signed).statusCode(400)
                .body("Message", containsString("failed to satisfy constraint"));
    }

    private void allow(String iam, String user, String resource) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, user, "named", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"transcribe:*Vocabulary",
                "Resource":"%s"}]}""".formatted(resource));
    }

    private String filter(String authorization, String team) {
        String name = team + "-" + UUID.randomUUID();
        transcribe("CreateVocabularyFilter", """
                {"VocabularyFilterName":"%s","LanguageCode":"en-US","Words":["a"],
                 "Tags":[{"Key":"team","Value":"%s"}]}""".formatted(name, team), authorization).statusCode(200);
        cleanup.register(() -> transcribe("DeleteVocabularyFilter",
                "{\"VocabularyFilterName\":\"" + name + "\"}", authorization));
        return name;
    }

    private ValidatableResponse transcribe(String action, String body, String authorization) {
        return given().port(endpoint.getPort()).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "Transcribe." + action)
                .header("Authorization", authorization)
                .body(body).when().post("/").then();
    }
}

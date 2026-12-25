package io.floci.aws.services.ecr;

import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * An operation on a repository needs its {@code repositoryName}, as ECR's model requires it: a request without one is
 * refused, and never acts on the repository that is called {@code null}.
 */
@QuarkusTest
class EcrRepositoryNameRequiredIntegrationTest {

    private static final String REGION = "ap-northeast-3";
    private static final String NAMED = "\"repositoryName\":\"null\"";

    @InjectMock
    EcrRegistryManager registryManager;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void create() {
        when(registryManager.internalRepoName(anyString(), anyString(), anyString()))
                .thenAnswer(call -> String.join("/", call.getArgument(0), call.getArgument(1), call.getArgument(2)));
        call("CreateRepository", "{" + NAMED + "}").statusCode(200);
        call("SetRepositoryPolicy", "{" + NAMED + ",\"policyText\":\"{\\\"Version\\\":\\\"2012-10-17\\\","
                + "\\\"Statement\\\":[{\\\"Effect\\\":\\\"Allow\\\",\\\"Principal\\\":\\\"*\\\","
                + "\\\"Action\\\":\\\"ecr:BatchGetImage\\\"}]}\"}").statusCode(200);
    }

    @AfterEach
    void delete() {
        call("DeleteRepository", "{" + NAMED + "}").statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DeleteRepository", "GetRepositoryPolicy", "DeleteRepositoryPolicy", "GetLifecyclePolicy",
            "DeleteLifecyclePolicy", "InitiateLayerUpload"})
    void aRequestWithoutARepositoryNameIsRefused(String action) {
        for (String body : new String[]{"{}", "{\"repositoryName\":null}"}) {
            call(action, body).statusCode(400).body("__type", equalTo("InvalidParameterException"))
                    .body("message", equalTo("Invalid parameter at 'repositoryName' failed to satisfy constraint: "
                            + "'Member must not be null'"));
        }
        call("GetRepositoryPolicy", "{" + NAMED + "}").statusCode(200).body("repositoryName", equalTo("null"));
    }

    private static ValidatableResponse call(String action, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AmazonEC2ContainerRegistry_V20150921." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=000000000000/20260101/" + REGION
                        + "/ecr/aws4_request, SignedHeaders=host, Signature=fake")
                .body(body).post("/").then();
    }
}

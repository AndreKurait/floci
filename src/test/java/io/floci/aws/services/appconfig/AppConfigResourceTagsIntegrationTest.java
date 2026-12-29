package io.floci.aws.services.appconfig;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.AppConfigException;
import software.amazon.awssdk.services.appconfig.model.ResourceNotFoundException;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AppConfigResourceTagsIntegrationTest {
    private static final Map<String, String> INITIAL = Map.of("team", "payments", "remove", "yes");
    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount other = new TestAccount();

    private final AppConfigClient client = account.client(AppConfigClient.builder());

    @ParameterizedTest
    @ValueSource(strings = {"application", "environment", "configurationprofile", "deploymentstrategy"})
    void sdkCreateMergeOverwriteRemoveAndDeleteTags(String type) {
        Resource resource = create(type);
        assertEquals(INITIAL, tags(resource));
        client.tagResource(request -> request.resourceArn(resource.arn()).tags(Map.of("team", "billing", "empty", "")));
        assertEquals(Map.of("team", "billing", "remove", "yes", "empty", ""), tags(resource));
        client.untagResource(request -> request.resourceArn(resource.arn()).tagKeys("remove", "absent"));
        assertEquals(Map.of("team", "billing", "empty", ""), tags(resource));
        client.untagResource(request -> request.resourceArn(resource.arn()).tagKeys(List.of()));
        assertEquals(Map.of("team", "billing", "empty", ""), tags(resource));
        // Another account's resource is refused, no resource policy allowing it; another Region's is not found.
        assertTagCallsFail(403, client, resource.arn().replace(account.id(), other.id()));
        assertTagCallsFail(404, client, resource.arn().replace("us-east-1", "us-west-2"));
        AppConfigClient otherAccount = other.client(AppConfigClient.builder());
        AppConfigClient otherRegion = account.client(AppConfigClient.builder(), Region.US_WEST_2);
        assertTagCallsFail(403, otherAccount, resource.arn());
        assertTagCallsFail(404, otherRegion, resource.arn());
        assertEquals(Map.of("team", "billing", "empty", ""), tags(resource));
        client.untagResource(request -> request.resourceArn(resource.arn()).tagKeys("team", "empty"));
        assertTrue(tags(resource).isEmpty());
        remove(resource);
        assertThrows(ResourceNotFoundException.class,
                () -> client.listTagsForResource(request -> request.resourceArn(resource.arn())));
        assertThrows(ResourceNotFoundException.class,
                () -> client.tagResource(request -> request.resourceArn(resource.arn()).tags(Map.of("bad", "yes"))));
    }

    private static void assertTagCallsFail(int status, AppConfigClient client, String arn) {
        for (Executable call : List.<Executable>of(
                () -> client.listTagsForResource(request -> request.resourceArn(arn)),
                () -> client.tagResource(request -> request.resourceArn(arn).tags(Map.of("bad", "yes"))),
                () -> client.untagResource(request -> request.resourceArn(arn).tagKeys("team")))) {
            assertEquals(status, assertThrows(AppConfigException.class, call).statusCode());
        }
    }

    private static void denied(Executable call) {
        assertEquals(403, assertThrows(AppConfigException.class, call).statusCode());
    }

    private Map<String, String> tags(Resource resource) {
        return client.listTagsForResource(request -> request.resourceArn(resource.arn())).tags();
    }

    @ParameterizedTest
    @ValueSource(strings = {"application", "environment", "configurationprofile", "deploymentstrategy"})
    void resourceScopedIamAllowsOnlyItsGrantedTagActions(String type) {
        Resource allowed = create(type);
        Resource sibling = create(type);
        AppConfigClient scoped = account.userClient(AppConfigClient.builder(), IamTestPolicies.allow(
                "[\"appconfig:TagResource\",\"appconfig:ListTagsForResource\"]", allowed.arn()));
        scoped.tagResource(request -> request.resourceArn(allowed.arn()).tags(Map.of("allowed", "yes")));
        assertEquals("yes", scoped.listTagsForResource(request -> request.resourceArn(allowed.arn())).tags()
                .get("allowed"));
        denied(() -> scoped.untagResource(request -> request.resourceArn(allowed.arn()).tagKeys("team")));
        denied(() -> scoped.listTagsForResource(request -> request.resourceArn(sibling.arn())));
        denied(() -> scoped.tagResource(request -> request.resourceArn(sibling.arn()).tags(Map.of("bad", "yes"))));
        assertEquals(INITIAL, tags(sibling));
    }

    @Test
    void resourceResponsesDoNotExposeInternalTagsAndInvalidCreateTagsFailBeforeStorage() {
        String authorization = auth(account.id(), "appconfig");
        for (String type : List.of("application", "environment", "configurationprofile", "deploymentstrategy")) {
            Resource resource = create(type);
            given().header("Authorization", authorization).get(resource.path()).then().statusCode(200)
                    .body("$", not(hasKey("tags")), "$", not(hasKey("Tags")));
            given().header("Authorization", authorization).contentType("application/json")
                    .body("{\"Description\":\"wire-updated\"}").patch(resource.path()).then().statusCode(200)
                    .body("$", not(hasKey("tags")), "$", not(hasKey("Tags")));
            assertEquals(INITIAL, tags(resource));
            String listPath = resource.path().substring(0, resource.path().lastIndexOf('/'));
            given().header("Authorization", authorization).get(listPath).then().statusCode(200)
                    .body("Items.find { it.Id == '" + resource.id() + "' }", not(hasKey("tags")))
                    .body("Items.find { it.Id == '" + resource.id() + "' }", not(hasKey("Tags")));
        }
        for (String invalid : List.of("[]", "{\"key\":null}", "{\"key\":1}", "{\"\":\"value\"}")) {
            given().header("Authorization", authorization).contentType("application/json")
                    .body("{\"Name\":\"invalid-create-tags\",\"Tags\":" + invalid + "}")
                    .post("/applications").then().statusCode(400);
        }
        assertTrue(client.listApplications(request -> { }).items().stream()
                .noneMatch(item -> "invalid-create-tags".equals(item.name())));
        given().header("Authorization", authorization).contentType("application/json")
                .body("{\"Name\":\"wire-create-tags\",\"Tags\":{\"keep\":\"yes\"}}")
                .post("/applications").then().statusCode(201)
                .body("$", not(hasKey("tags")), "$", not(hasKey("Tags")));
        // A null member is one left out, so the application has no tags.
        String untagged = given().header("Authorization", authorization).contentType("application/json")
                .body("{\"Name\":\"wire-null-tags\",\"Tags\":null}")
                .post("/applications").then().statusCode(201).extract().path("Id");
        assertEquals(Map.of(), client.listTagsForResource(request -> request.resourceArn(
                "arn:aws:appconfig:us-east-1:" + account.id() + ":application/" + untagged)).tags());
    }

    private Resource create(String type) {
        String parent = client.createApplication(request -> request.name("tag-parent")).id();
        String id = switch (type) {
            case "application" -> client.createApplication(request -> request.name("tag-application")
                    .tags(INITIAL)).id();
            case "environment" -> client.createEnvironment(request -> request.applicationId(parent)
                    .name("tag-environment").tags(INITIAL)).id();
            case "configurationprofile" -> client.createConfigurationProfile(request -> request.applicationId(parent)
                    .name("tag-profile").locationUri("hosted").tags(INITIAL)).id();
            case "deploymentstrategy" -> client.createDeploymentStrategy(request -> request.name("tag-strategy")
                    .deploymentDurationInMinutes(0).growthFactor(100f).replicateTo("NONE").tags(INITIAL)).id();
            default -> throw new IllegalArgumentException(type);
        };
        String arnResource = (type.equals("environment") || type.equals("configurationprofile"))
                ? "application/" + parent + "/" + type + "/" + id : type + "/" + id;
        String path = switch (type) {
            case "application" -> "/applications/" + id;
            case "environment" -> "/applications/" + parent + "/environments/" + id;
            case "configurationprofile" -> "/applications/" + parent + "/configurationprofiles/" + id;
            case "deploymentstrategy" -> "/deploymentstrategies/" + id;
            default -> throw new IllegalArgumentException(type);
        };
        return new Resource(type, parent, id, "arn:aws:appconfig:us-east-1:" + account.id() + ":" + arnResource, path);
    }

    private void remove(Resource resource) {
        switch (resource.type()) {
            case "application" -> client.deleteApplication(request -> request.applicationId(resource.id()));
            case "environment" -> client.deleteEnvironment(request -> request.applicationId(resource.parent())
                    .environmentId(resource.id()));
            case "configurationprofile" -> client.deleteConfigurationProfile(request -> request
                    .applicationId(resource.parent()).configurationProfileId(resource.id()));
            case "deploymentstrategy" -> client.deleteDeploymentStrategy(request -> request
                    .deploymentStrategyId(resource.id()));
            default -> throw new IllegalArgumentException(resource.type());
        }
    }

    private record Resource(String type, String parent, String id, String arn, String path) {}
}

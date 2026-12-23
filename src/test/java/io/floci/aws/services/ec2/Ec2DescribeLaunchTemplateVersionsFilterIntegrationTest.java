package io.floci.aws.services.ec2;

import io.floci.aws.testing.Ec2Requests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * DescribeLaunchTemplateVersions over the wire: a filter name the API reference does not list is refused with
 * InvalidParameterValue, the documented names narrow the versions by what each stores, and a documented name Floci does
 * not store, or a filter without values, returns no version instead of every one.
 */
@QuarkusTest
class Ec2DescribeLaunchTemplateVersionsFilterIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "726900000001";
    private static final String VERSIONS =
            "DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.versionNumber";
    private static final String FIRST_IMAGE = "ami-0abcdef1234567891";
    private static final String SECOND_IMAGE = "ami-0abcdef1234567890";

    private static String createTemplate() {
        return Ec2Requests.ec2("CreateLaunchTemplate", ACCOUNT, REGION)
                .formParam("LaunchTemplateName", "version-filter-" + Long.toString(System.nanoTime(), 36))
                .formParam("LaunchTemplateData.ImageId", FIRST_IMAGE)
                .formParam("LaunchTemplateData.InstanceType", "t3.micro")
                .when().post("/").then().statusCode(200).extract().xmlPath()
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
    }

    private static void addSecondVersion(String templateId) {
        Ec2Requests.ec2("CreateLaunchTemplateVersion", ACCOUNT, REGION)
                .formParam("LaunchTemplateId", templateId)
                .formParam("LaunchTemplateData.ImageId", SECOND_IMAGE)
                .formParam("LaunchTemplateData.InstanceType", "m5.large")
                .when().post("/").then().statusCode(200);
    }

    private static void deleteTemplate(String templateId) {
        Ec2Requests.ec2("DeleteLaunchTemplate", ACCOUNT, REGION).formParam("LaunchTemplateId", templateId)
                .when().post("/").then().statusCode(200);
    }

    private static List<String> versions(String templateId, String name, String... values) {
        RequestSpecification request = Ec2Requests.ec2("DescribeLaunchTemplateVersions", ACCOUNT, REGION)
                .formParam("LaunchTemplateId", templateId).formParam("Filter.1.Name", name);
        for (int i = 0; i < values.length; i++) {
            request.formParam("Filter.1.Value." + (i + 1), values[i]);
        }
        return request.when().post("/").then().statusCode(200).extract().xmlPath().getList(VERSIONS);
    }

    @Test
    void aVersionFilterNameTheApiDoesNotListIsRefused() {
        String templateId = createTemplate();
        try {
            for (String name : List.of("launch-template-id", "tag:env", "no-such-filter")) {
                Ec2Requests.ec2("DescribeLaunchTemplateVersions", ACCOUNT, REGION)
                        .formParam("LaunchTemplateId", templateId)
                        .formParam("Filter.1.Name", name).formParam("Filter.1.Value.1", "x")
                        .when().post("/").then().statusCode(400)
                        .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                        .body("Response.Errors.Error.Message", containsString(name));
            }
        } finally {
            deleteTemplate(templateId);
        }
    }

    @Test
    void theDocumentedVersionNamesNarrowTheVersionsByWhatEachStores() {
        String templateId = createTemplate();
        try {
            addSecondVersion(templateId);
            assertEquals(List.of("1"), versions(templateId, "image-id", FIRST_IMAGE));
            assertEquals(List.of("2"), versions(templateId, "image-id", SECOND_IMAGE));
            assertEquals(List.of("2"), versions(templateId, "instance-type", "m5.*"));
            assertEquals(List.of("1"), versions(templateId, "is-default-version", "true"));
            assertEquals(List.of("2"), versions(templateId, "is-default-version", "false"));
            assertEquals(List.of("1", "2"), versions(templateId, "image-id", FIRST_IMAGE, SECOND_IMAGE));
        } finally {
            deleteTemplate(templateId);
        }
    }

    @Test
    void anUnstoredNameAndAFilterWithoutValuesMatchNoVersion() {
        String templateId = createTemplate();
        try {
            assertEquals(List.of(), versions(templateId, "http-protocol-ipv4", "enabled"));
            assertEquals(List.of(), versions(templateId, "license-configuration-arn", "*"));
            assertEquals(List.of(), versions(templateId, "kernel-id", "aki-0123456789abcdef0"));
            assertEquals(List.of(), versions(templateId, "image-id"));
        } finally {
            deleteTemplate(templateId);
        }
    }
}

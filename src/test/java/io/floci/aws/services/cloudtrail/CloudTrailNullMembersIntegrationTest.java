package io.floci.aws.services.cloudtrail;

import io.floci.aws.testing.CloudTrailRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A member of a CloudTrail request that is sent as null is one left out. */
@QuarkusTest
class CloudTrailNullMembersIntegrationTest {

    private static final String AUTH = auth("318273645503", "us-east-1", "cloudtrail");
    private static final String TRAIL_ARN = "arn:aws:cloudtrail:us-east-1:318273645503:trail/nulls";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void createTrail() {
        cloudTrail("CreateTrail", """
                {"Name": "nulls", "S3BucketName": "nulls-logs", "IncludeGlobalServiceEvents": true,
                 "IsMultiRegionTrail": true, "EnableLogFileValidation": true,
                 "TagsList": [{"Key": "null", "Value": "kept"}]}""");
        cleanup.register(() -> cloudTrail("DeleteTrail", "{\"Name\": \"nulls\"}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"IncludeGlobalServiceEvents", "IsMultiRegionTrail", "EnableLogFileValidation"})
    void anUpdateKeepsTheSettingItGivesAsNull(String member) {
        Map<String, Object> before = trail();

        cloudTrail("UpdateTrail", "{\"Name\": \"nulls\", \"" + member + "\": null}");

        assertEquals(before, trail());
    }

    @Test
    void anUpdateStillTurnsASettingOff() {
        cloudTrail("UpdateTrail", """
                {"Name": "nulls", "IsMultiRegionTrail": false, "EnableLogFileValidation": null}""")
                .body("IsMultiRegionTrail", equalTo(false)).body("LogFileValidationEnabled", equalTo(true));
    }

    @Test
    void anEventSelectorWithNullsIsTheOneWithoutThem() {
        List<Map<String, Object>> plain = selected("{}");

        assertEquals(plain, selected("""
                {"ReadWriteType": null, "IncludeManagementEvents": null, "DataResources": null,
                 "ExcludeManagementEventSources": null}"""));
    }

    @Test
    void aTagWithANullKeyDoesNotNameTheTagCalledNull() {
        CloudTrailRequests.invokeCloudTrail(AUTH, "RemoveTags",
                "{\"ResourceId\": \"" + TRAIL_ARN + "\", \"TagsList\": [{\"Key\": null}]}");

        cloudTrail("ListTags", "{\"ResourceIdList\": [\"" + TRAIL_ARN + "\"]}")
                .body("ResourceTagList[0].TagsList", equalTo(List.of(Map.of("Key", "null", "Value", "kept"))));
    }

    private static Map<String, Object> trail() {
        return cloudTrail("GetTrail", "{\"Name\": \"nulls\"}").extract().path("Trail");
    }

    /** The trail's event selectors after {@code selector} is put as its one event selector. */
    private static List<Map<String, Object>> selected(String selector) {
        cloudTrail("PutEventSelectors", "{\"TrailName\": \"nulls\", \"EventSelectors\": [" + selector + "]}");
        return cloudTrail("GetEventSelectors", "{\"TrailName\": \"nulls\"}").extract().path("EventSelectors");
    }

    private static ValidatableResponse cloudTrail(String action, String body) {
        return CloudTrailRequests.invokeCloudTrail(AUTH, action, body).then().statusCode(200);
    }
}

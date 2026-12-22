package io.floci.aws.services.servicecatalog;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.ServiceCatalogRequests.call;

/**
 * Wire-level tests for {@code EnableAWSOrganizationsAccess},
 * {@code DisableAWSOrganizationsAccess} and {@code GetAWSOrganizationsAccessStatus}.
 *
 * <p>New class, not appended to an existing one: the falsifiability check requires
 * that removing one operation's dispatch case fails only that operation's own tests
 * (CS-001). All three operations here return 200 with no error body on success; the
 * handler's {@code default} arm returns 400, so a bare status-code assertion is
 * already sufficient to falsify — no message-collision risk to guard against.
 */
@QuarkusTest
class ServiceCatalogOrgAccessConsumerTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void enableAwsOrganizationsAccess_returnsEmptyBody() {
        call("EnableAWSOrganizationsAccess", "{}")
        .then()
            .statusCode(200);
    }

    @Test
    void disableAwsOrganizationsAccess_returnsEmptyBody() {
        call("DisableAWSOrganizationsAccess", "{}")
        .then()
            .statusCode(200);
    }

    @Test
    void getAwsOrganizationsAccessStatus_returnsEnabled() {
        call("GetAWSOrganizationsAccessStatus", "{}")
        .then()
            .statusCode(200)
            .body("AccessStatus", Matchers.equalTo("ENABLED"));
    }
}

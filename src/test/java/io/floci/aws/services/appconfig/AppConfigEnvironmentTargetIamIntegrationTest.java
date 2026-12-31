package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.StubbedMocks;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.AppConfigException;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AppConfigEnvironmentTargetIamIntegrationTest {
    @RegisterExtension
    final TestAccount account = new TestAccount();

    @TestHTTPResource("/")
    URI endpoint;

    @InjectSpy
    AppConfigService service;

    @ParameterizedTest
    @CsvSource({"environment,false,us-east-1", "environment,true,us-east-1",
            "application,false,us-east-1", "application,true,us-east-1",
            "environment,false,cn-north-1", "application,true,cn-north-1",
            "application-before-environment,false,us-east-1", "application-before-environment,true,us-east-1"})
    void nameReassignmentCannotChangeTheAuthorizedTarget(String rename, boolean presigned, String region)
            throws Exception {
        Fixture fixture = new Fixture(region);
        AtomicBoolean armed = new AtomicBoolean(true);
        service = StubbedMocks.installSpy(AppConfigService.class, service, spy -> {
            if ("application-before-environment".equals(rename)) {
                doAnswer(invocation -> {
                    Object selected = invocation.callRealMethod();
                    if (fixture.name.equals(invocation.getArgument(0)) && armed.compareAndSet(true, false)) {
                        service.updateApplication(fixture.app, Map.of("Name", fixture.name + "-retired"));
                        service.updateApplication(fixture.otherApp, Map.of("Name", fixture.name));
                    }
                    return selected;
                }).when(spy).resolveApplication(anyString());
                return;
            }
            doAnswer(invocation -> {
                Object selected = invocation.callRealMethod();
                if (fixture.app.equals(invocation.getArgument(0)) && armed.compareAndSet(true, false)) {
                    if ("environment".equals(rename)) {
                        service.updateEnvironment(fixture.app, fixture.environment, Map.of("Name", "retired"));
                        service.updateEnvironment(fixture.app, fixture.sibling, Map.of("Name", "production"));
                    } else {
                        service.updateApplication(fixture.app, Map.of("Name", fixture.name + "-retired"));
                        service.updateApplication(fixture.otherApp, Map.of("Name", fixture.name));
                    }
                }
                return selected;
            }).when(spy).resolveEnvironment(anyString(), anyString());
        });
        AccessKey user = account.user(fixture.readsTheEnvironment());
        URI uri = endpoint.resolve("applications/" + fixture.name + "/environments/production");
        AwsRequestSigner signer = AwsRequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey(), "appconfig")
                .inRegion(region);
        if (presigned) {
            given().urlEncodingEnabled(false).get(signer.presignedUri("GET", uri, Map.of(), new byte[0]))
                    .then().statusCode(200).body("Id", equalTo(fixture.environment))
                    .body("Description", equalTo("permitted"));
        } else {
            given().filter(signer).get(uri).then().statusCode(200)
                    .body("Id", equalTo(fixture.environment)).body("Description", equalTo("permitted"));
        }
        assertFalse(armed.get(), "The rename must run after selecting the IAM target");
    }

    @Test
    void deletedAuthorizedIdCannotBeReinterpretedAsAnotherEnvironmentsName() {
        Fixture fixture = new Fixture("us-east-1");
        AtomicBoolean armed = new AtomicBoolean(true);
        service = StubbedMocks.installSpy(AppConfigService.class, service, spy -> doAnswer(invocation -> {
            Object selected = invocation.callRealMethod();
            if (fixture.app.equals(invocation.getArgument(0)) && armed.compareAndSet(true, false)) {
                service.deleteEnvironment(fixture.app, fixture.environment, null);
                service.updateEnvironment(fixture.app, fixture.sibling, Map.of("Name", fixture.environment));
            }
            return selected;
        }).when(spy).resolveEnvironment(anyString(), anyString()));
        AppConfigClient reader = account.userClient(AppConfigClient.builder(), fixture.readsTheEnvironment());
        assertEquals(404, assertThrows(AppConfigException.class, () -> reader.getEnvironment(r ->
                r.applicationId(fixture.app).environmentId(fixture.environment))).statusCode());
        assertFalse(armed.get());
    }

    @Test
    void unchangedNamesAndIdsPreserveConditionalGrantsAndSiblingDenials() {
        Fixture fixture = new Fixture("us-east-1");
        AppConfigClient reader = account.userClient(AppConfigClient.builder(), fixture.readsTheEnvironment());
        assertEquals(fixture.environment, reader.getEnvironment(r ->
                r.applicationId(fixture.name).environmentId("production")).id());
        assertEquals(fixture.environment, reader.getEnvironment(r ->
                r.applicationId(fixture.app).environmentId(fixture.environment)).id());
        assertEquals(403, assertThrows(AppConfigException.class, () -> reader.getEnvironment(r ->
                r.applicationId(fixture.app).environmentId(fixture.sibling))).statusCode());
    }

    private final class Fixture {
        private final String region;
        private final String name = "target";
        private final String app;
        private final String otherApp;
        private final String environment;
        private final String sibling;

        private Fixture(String region) {
            this.region = region;
            AppConfigClient admin = account.client(AppConfigClient.builder(), Region.of(region));
            app = admin.createApplication(r -> r.name(name)).id();
            otherApp = admin.createApplication(r -> r.name(name + "-other")).id();
            environment = admin.createEnvironment(r -> r.applicationId(app).name("production")
                    .description("permitted")).id();
            sibling = admin.createEnvironment(r -> r.applicationId(app).name("staging").description("private")).id();
            admin.createEnvironment(r -> r.applicationId(otherApp).name("production").description("private"));
        }

        private String readsTheEnvironment() {
            String application = AwsArnUtils.Arn.of("appconfig", region, account.id(), "application/" + app).toString();
            return IamTestPolicies.allowIf(IamTestPolicies.equal("aws:RequestedRegion", region),
                    "\"appconfig:GetEnvironment\"").replace("\"Resource\":\"*\"",
                    "\"Resource\":[\"" + application + "\",\"" + application + "/environment/" + environment + "\"]");
        }
    }
}

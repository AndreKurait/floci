package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersion;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AppConfigHostedVersionMergeTest {
    private static final byte[] CONTENT = {0, 1, -1, 42};

    @Test
    void unlabeledConcurrencyOverloadKeepsAllocationAboveDeletedLabeledVersions() {
        Fixture fixture = fixture();
        AppConfigService service = fixture.service();
        service.createHostedConfigurationVersion(fixture.app(), fixture.profile(), CONTENT,
                "application/octet-stream", null, "first", 0);
        service.createHostedConfigurationVersion(fixture.app(), fixture.profile(), CONTENT,
                "application/octet-stream", null, "deleted", 1);
        service.deleteHostedConfigurationVersion(fixture.app(), fixture.profile(), 2);

        HostedConfigurationVersion created = service.createHostedConfigurationVersion(fixture.app(), fixture.profile(),
                CONTENT, "application/octet-stream", null, 1);

        assertEquals(3, created.getVersionNumber());
        assertNull(created.getVersionLabel());
        assertEquals(409, assertThrows(AwsException.class, () -> service.createHostedConfigurationVersion(
                fixture.app(), fixture.profile(), CONTENT, "application/octet-stream", null, 1)).getHttpStatus());
        assertArrayEquals(CONTENT, service.getHostedConfigurationVersion(fixture.app(), fixture.profile(), 3).getContent());
    }

    @Test
    void controllerPreservesVersionLabelAndLatestVersionHeadersWithBinaryContent() {
        Fixture fixture = fixture();
        AppConfigController controller = new AppConfigController(fixture.service(), mock(AppConfigDataService.class),
                JacksonConfig.jsonMapper());
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getHeaderString("VersionLabel")).thenReturn("first");
        when(headers.getHeaderString("Latest-Version-Number")).thenReturn("0");
        try (Response response = controller.createHostedConfigurationVersion(fixture.app(), fixture.profile(),
                "application/octet-stream", "description", headers, CONTENT)) {
            assertEquals(201, response.getStatus());
            assertEquals("first", response.getHeaderString("VersionLabel"));
            assertEquals("1", response.getHeaderString("Version-Number"));
            assertArrayEquals(CONTENT, (byte[]) response.getEntity());
        }
        when(headers.getHeaderString("VersionLabel")).thenReturn("second");
        assertEquals(409, assertThrows(AwsException.class, () -> controller.createHostedConfigurationVersion(
                fixture.app(), fixture.profile(), "application/octet-stream", null, headers, CONTENT)).getHttpStatus());
        when(headers.getHeaderString("Latest-Version-Number")).thenReturn("not-an-integer");
        assertEquals(400, assertThrows(AwsException.class, () -> controller.createHostedConfigurationVersion(
                fixture.app(), fixture.profile(), "application/octet-stream", null, headers, CONTENT)).getHttpStatus());
        when(headers.getHeaderString("Latest-Version-Number")).thenReturn("1");
        try (Response response = controller.createHostedConfigurationVersion(fixture.app(), fixture.profile(),
                "application/octet-stream", null, headers, CONTENT)) {
            assertEquals("2", response.getHeaderString("Version-Number"));
            assertEquals("second", response.getHeaderString("VersionLabel"));
        }
    }

    @Test
    void controllerConcurrencyCompatibilityEntryPointUsesTheSameVersionAllocator() {
        Fixture fixture = fixture();
        AppConfigController controller = new AppConfigController(fixture.service(), mock(AppConfigDataService.class),
                JacksonConfig.jsonMapper());
        try (Response response = controller.createHostedConfigurationVersion(fixture.app(), fixture.profile(),
                "application/octet-stream", null, "0", CONTENT)) {
            assertEquals(201, response.getStatus());
            assertEquals("1", response.getHeaderString("Version-Number"));
            assertNull(response.getHeaderString("VersionLabel"));
            assertArrayEquals(CONTENT, (byte[]) response.getEntity());
        }
    }

    private static Fixture fixture() {
        AppConfigService service = new AppConfigService(new InMemoryStorageFactory("000000000000"),
                new RegionResolver("us-east-1", "000000000000"));
        String app = service.createApplication(Map.of("Name", "example")).getId();
        String profile = service.createConfigurationProfile(app,
                Map.of("Name", "settings", "LocationUri", "hosted")).getId();
        return new Fixture(service, app, profile);
    }

    private record Fixture(AppConfigService service, String app, String profile) {
    }
}

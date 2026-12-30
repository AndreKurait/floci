package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppConfigDeleteByNameTest {

    private static final String ACCOUNT = "000000000000";

    private final AppConfigService service = new AppConfigService(new InMemoryStorageFactory(ACCOUNT),
            new RegionResolver("us-east-1", ACCOUNT));

    // Catches: a delete by a name that two applications have deleted whichever of them came first.
    @Test
    void aNameOfTwoApplicationsDeletesNone() {
        String first = application("orders");
        String second = application("orders");
        String namedAsFirst = application(first);

        assertRefused("BadRequestException", "Application name is ambiguous; use its ID.",
                () -> service.deleteApplication("orders"));
        assertTrue(service.findApplication(first).isPresent());
        assertTrue(service.findApplication(second).isPresent());

        service.deleteApplication(first);
        assertTrue(service.findApplication(first).isEmpty());
        assertTrue(service.findApplication(namedAsFirst).isPresent(), "an ID goes before a name");
        service.deleteApplication("orders");
        assertTrue(service.findApplication(second).isEmpty());
        service.deleteApplication("orders");
    }

    // Catches: the same for the configuration profiles of an application.
    @Test
    void aNameOfTwoProfilesDeletesNone() {
        String application = application("orders");
        String first = profile(application, "settings");
        String second = profile(application, "settings");
        String namedAsFirst = profile(application, first);

        assertRefused("BadRequestException", "Configuration profile name is ambiguous; use its ID.",
                () -> service.deleteConfigurationProfile(application, "settings", null));
        assertTrue(service.findConfigurationProfile(first).isPresent());
        assertTrue(service.findConfigurationProfile(second).isPresent());

        service.deleteConfigurationProfile(application, first, null);
        assertTrue(service.findConfigurationProfile(first).isEmpty());
        assertTrue(service.findConfigurationProfile(namedAsFirst).isPresent(), "an ID goes before a name");
        service.deleteConfigurationProfile(application, "settings", null);
        assertTrue(service.findConfigurationProfile(second).isEmpty());
        service.deleteConfigurationProfile(application, "settings", null);
    }

    private String application(String name) {
        return service.createApplication(Map.of("Name", name)).getId();
    }

    private String profile(String application, String name) {
        return service.createConfigurationProfile(application, Map.of("Name", name, "LocationUri", "hosted")).getId();
    }
}

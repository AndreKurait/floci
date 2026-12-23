package io.floci.aws.services.kinesisanalytics;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kinesisanalytics.container.FlinkContainerManager;
import io.floci.aws.services.kinesisanalytics.model.FlinkApplication;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Managed Service for Apache Flink applications saved before stores kept accounts apart. */
class KinesisAnalyticsLegacyOwnerTest extends LegacyOwnerContract {

    private static final String APPLICATIONS = "kinesisanalytics-applications.json";

    private KinesisAnalyticsV2Service service;

    @Override
    protected List<Saved> saved() {
        return List.of(Saved.byArn(APPLICATIONS, "clicks", "kinesisanalytics", "application/clicks",
                KinesisAnalyticsLegacyOwnerTest::application));
    }

    @Override
    protected void start(StorageFactory stores) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultRegion()).thenReturn(REGION);
        service = new KinesisAnalyticsV2Service(stores, config, regions, mock(FlinkContainerManager.class),
                mock(ScheduledExecutorService.class));
    }

    /** Saved under its name alone, as before applications were kept by Region. */
    @Test
    void theAccountOfTheArnListsTheApplicationUnderItsRegion() {
        saveFor(OWNER);
        start();

        as(OTHER, () -> assertEquals(List.of(), service.listApplications(REGION)));
        as(DEFAULT_ACCOUNT, () -> assertEquals(List.of(), service.listApplications(REGION)));
        as(OWNER, () -> assertEquals(List.of("clicks"), service.listApplications(REGION).stream()
                .map(FlinkApplication::getApplicationName).toList()));
        assertEquals(Set.of(OWNER + "/" + REGION + "/clicks"), raw(APPLICATIONS).keys());
    }

    @Test
    void anApplicationWithoutAnArnGoesToTheAccountIdItKeeps() {
        FlinkApplication application = application(null);
        application.setAccountId(OWNER);
        raw(APPLICATIONS).put("clicks", application);

        start();

        assertEquals(Set.of(OWNER + "/clicks"), raw(APPLICATIONS).keys());
    }

    private static FlinkApplication application(String arn) {
        return new FlinkApplication("clicks", arn, "FLINK-1_18", "arn:aws:iam::" + OWNER + ":role/flink",
                "STREAMING");
    }
}

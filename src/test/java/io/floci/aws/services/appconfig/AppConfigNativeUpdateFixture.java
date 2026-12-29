package io.floci.aws.services.appconfig;

/** Two environments that watch one alarm, and two strategies. Nothing is deployed. */
abstract class AppConfigNativeUpdateFixture extends AppConfigMonitorFixture {
    String sibling;
    String gradual;
    String otherGradual;

    void createPairs() {
        createMonitorRole();
        watch(alarm);
        createApplication(false);
        sibling = client.createEnvironment(request -> request.applicationId(application).name(marker + "-sibling")
                .description("sibling").monitors(monitors)).id();
        gradual = createStrategy(10, 2, "LINEAR", 20f);
        otherGradual = createStrategy(10, 2, "LINEAR", 20f);
    }
}

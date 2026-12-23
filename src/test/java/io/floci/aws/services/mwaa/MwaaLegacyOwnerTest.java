package io.floci.aws.services.mwaa;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.EnvironmentRuntime;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * Environments saved before stores kept accounts apart sit under bare keys, and the runtime records kept for them,
 * which hold the generated passwords and name no account, under bare keys of their own. An environment goes to the
 * account it records or its ARN names, and its runtime record goes with it. One that names no usable account is the
 * default account's.
 */
class MwaaLegacyOwnerTest extends LegacyOwnerContract {

    private static final String ENVIRONMENTS = "mwaa-environments.json";
    private static final String RUNTIMES = "mwaa-environment-runtime.json";
    private static final String NAME = "legacy-env";
    private static final String KEY = REGION + "/" + NAME;

    private MwaaService service;

    @Override
    protected List<Saved> saved() {
        return List.of(Saved.byArn(ENVIRONMENTS, KEY, "airflow", "environment/" + NAME,
                MwaaLegacyOwnerTest::environment));
    }

    @Override
    protected List<Follower> followers() {
        return List.of(new Follower(RUNTIMES, KEY, new EnvironmentRuntime()));
    }

    @Override
    protected void start(StorageFactory stores) {
        service = new MwaaService(stores, mock(EmulatorConfig.class), regions, null, null, null, null, null, null,
                null, null, null, Runnable::run, Clock.systemUTC());
    }

    @Test
    void theOwnerOfALegacyEnvironmentFindsItThroughTheServiceAndNoOtherAccountDoes() {
        saveFor(OWNER);

        start();

        as(OTHER, () -> assertEquals(List.of(), service.listEnvironments()));
        as(OWNER, () -> assertEquals(List.of(NAME), service.listEnvironments()));
    }

    @Test
    void anEnvironmentRecordingItsAccountGoesToThatAccountWhateverItsArnNames() {
        Environment recorded = environment(null);
        recorded.setAccountId(OWNER);
        raw(ENVIRONMENTS).put(KEY, recorded);
        raw(RUNTIMES).put(KEY, new EnvironmentRuntime());

        start();

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + KEY), raw(ENVIRONMENTS).keys()),
                () -> assertEquals(Set.of(OWNER + "/" + KEY), raw(RUNTIMES).keys()));
    }

    private static Environment environment(String arn) {
        Environment environment = new Environment();
        environment.setName(NAME);
        environment.setArn(arn);
        return environment;
    }
}

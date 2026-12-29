package io.floci.aws.services.cognito;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Dates the temporary passwords that a release before their expiry stored, once the storage is loaded. A bean of its
 * own rather than {@link CognitoService}, so the lifecycle reading its order does not create the service ahead of the
 * storage load.
 */
@ApplicationScoped
public class CognitoTemporaryPasswordDatesStartupHook implements StartupHook {

    private static final Logger LOG = Logger.getLogger(CognitoTemporaryPasswordDatesStartupHook.class);

    private final EmulatorConfig config;
    private final CognitoService cognitoService;

    @Inject
    public CognitoTemporaryPasswordDatesStartupHook(EmulatorConfig config, CognitoService cognitoService) {
        this.config = config;
        this.cognitoService = cognitoService;
    }

    @Override
    public String startupHookName() {
        return "Cognito temporary password dates";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 70;
    }

    @Override
    public void onStartup() {
        if (!config.services().cognito().enabled()) {
            return;
        }
        try {
            int dated = cognitoService.dateOlderTemporaryPasswords();
            if (dated > 0) {
                LOG.infov("{0} temporary Cognito password(s) of an earlier release expire, counted from now", dated);
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not date the temporary Cognito passwords of an earlier release, which do not expire "
                    + "without it; the next start tries again");
        }
    }
}

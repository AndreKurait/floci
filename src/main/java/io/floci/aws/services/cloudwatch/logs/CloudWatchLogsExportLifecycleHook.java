package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Recovers exports after storage load and stops their writes before the first storage flush. */
@ApplicationScoped
public class CloudWatchLogsExportLifecycleHook implements StartupHook, ShutdownHook {
    private final CloudWatchLogsExportService exports;

    @Inject
    public CloudWatchLogsExportLifecycleHook(CloudWatchLogsExportService exports) {
        this.exports = exports;
    }

    @Override
    public String startupHookName() {
        return "Logs export recovery";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 12;
    }

    @Override
    public void onStartup() {
        exports.recoverAfterRestart();
    }

    @Override
    public String shutdownHookName() {
        return "Logs export worker";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.STREAM_CONSUMERS + 40;
    }

    @Override
    public void onShutdown() {
        exports.shutdown();
    }
}

package io.floci.aws.services.stepfunctions;

import io.floci.aws.services.stepfunctions.model.MapRun;

/** A Map run in progress. Its counts live in {@code progress}, and its record is taken from there when asked for. */
record ActiveMapRun(String mapRunArn, String executionArn, double startDate, MapProgress progress) {

    static final String RUNNING = "RUNNING";
    static final String SUCCEEDED = "SUCCEEDED";
    static final String FAILED = "FAILED";
    static final String ABORTED = "ABORTED";

    MapRun running() {
        return describe(RUNNING);
    }

    /** The record of the run once it has ended as {@code status}. */
    MapRun ended(String status, double stopDate) {
        MapRun run = describe(RUNNING);
        run.end(status, stopDate);
        return run;
    }

    private MapRun describe(String status) {
        MapRun run = new MapRun();
        run.setMapRunArn(mapRunArn);
        run.setExecutionArn(executionArn);
        run.setStartDate(startDate);
        run.setStatus(status);
        progress.describe(run);
        return run;
    }
}

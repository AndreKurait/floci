package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.StackDriftRecord;
import io.floci.aws.services.cloudformation.model.StackDriftRecord.Detection;
import io.floci.aws.services.cloudformation.model.StackDriftRecord.ResourceDrift;
import io.floci.aws.services.cloudformation.model.StackResource;

import java.time.Instant;
import java.util.Comparator;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * What drift detection has found of a stack and its resources so far. The check of one resource counts for its stack
 * too, whose LastCheckTimestamp is the "Most recent time when a drift detection operation was initiated on the stack,
 * or any of its individual resources" (StackDriftInformation in the API reference).
 */
public record KnownDrift(StackDriftRecord record) {
    static final KnownDrift NONE = new KnownDrift(null);
    private static final String NOT_CHECKED = "NOT_CHECKED";
    private static final String IN_SYNC = "IN_SYNC";

    /** "A stack is considered to have drifted if one or more of its resources have drifted" (as above). */
    public String stackStatus() {
        if (lastCheck() == null) {
            return NOT_CHECKED;
        }
        return record.resources().values().stream().map(ResourceDrift::status).allMatch(IN_SYNC::equals)
                ? IN_SYNC : "DRIFTED";
    }

    /** When the last check began, null where there was none. */
    public Instant lastCheck() {
        return record == null ? null : Stream.concat(record.detections().values().stream().map(Detection::timestamp),
                record.resources().values().stream().map(ResourceDrift::timestamp))
                .filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
    }

    /** What the last check of {@code resource} found; one that has replaced the resource checked has had none. */
    public String resourceStatus(StackResource resource) {
        ResourceDrift found = record == null ? null : record.resources().get(resource.getLogicalId());
        return found == null || !Objects.equals(found.physicalId(), resource.getPhysicalId())
                ? NOT_CHECKED : found.status();
    }
}

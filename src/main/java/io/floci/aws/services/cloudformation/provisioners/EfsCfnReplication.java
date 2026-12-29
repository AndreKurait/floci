package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.efs.EfsService;
import io.floci.aws.services.efs.model.CreateReplicationConfigurationRequest;
import io.floci.aws.services.efs.model.DestinationToCreate;
import io.floci.aws.services.efs.model.ReplicationDestination;
import io.floci.aws.services.efs.model.ReplicationOverwriteProtection;
import io.floci.aws.services.efs.model.UpdateFileSystemProtectionRequest;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Objects;

/**
 * The replication an {@code AWS::EFS::FileSystem} declares. EFS has no call that changes one, so another destination
 * ends it and starts a new one.
 */
final class EfsCfnReplication {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** What the new and the previous template declare; null for none. */
    record Declared(CreateReplicationConfigurationRequest now, CreateReplicationConfigurationRequest before) {

        /** The body of CreateReplicationConfiguration, empty for none. */
        JsonNode request() {
            return now == null ? MAPPER.createObjectNode() : MAPPER.valueToTree(now);
        }

        private boolean unchanged() {
            return before != null && request().equals(MAPPER.valueToTree(before));
        }
    }

    private final EfsService efs;

    EfsCfnReplication(EfsService efs) {
        this.efs = efs;
    }

    static CreateReplicationConfigurationRequest read(JsonNode declared) {
        if (declared == null) {
            return null;
        }
        try {
            return MAPPER.treeToValue(declared, CreateReplicationConfigurationRequest.class);
        } catch (JacksonException e) {
            throw new AwsException("ValidationError",
                    "AWS::EFS::FileSystem has an invalid ReplicationConfiguration.", 400);
        }
    }

    /**
     * A replication the template never declared is left alone, and so is one that already is what it declares.
     * {@code caller} uses the key of a new destination.
     */
    void reconcile(String region, String fileSystemId, Declared declared, Caller caller) {
        ReplicationDestination current = efs.replicationDestination(region, fileSystemId).orElse(null);
        if (declared.now() == null) {
            if (current != null && declared.before() != null) {
                efs.deleteReplicationConfiguration(region, fileSystemId);
            }
            return;
        }
        if (current != null) {
            if (declared.unchanged() || isTo(current, region, declared)) {
                return;
            }
            efs.deleteReplicationConfiguration(region, fileSystemId);
            if (names(destination(declared.now()), current)) {
                setOverwritable(current.getRegion(), current.getFileSystemId());
            }
        }
        efs.createReplicationConfiguration(region, fileSystemId, declared.now(), caller);
    }

    /** The state {@link #restore} goes back to, taken before the update. */
    ObjectNode snapshot(String region, String fileSystemId, Declared declared) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        efs.replicationDestination(region, fileSystemId)
                .ifPresent(destination -> snapshot.set("destination", MAPPER.valueToTree(destination)));
        return snapshot.put("overwritesExisting", destination(declared.now()).getFileSystemId() != null);
    }

    void restore(String region, String fileSystemId, JsonNode snapshot) {
        ReplicationDestination prior = snapshot.has("destination")
                ? MAPPER.convertValue(snapshot.get("destination"), ReplicationDestination.class) : null;
        ReplicationDestination current = efs.replicationDestination(region, fileSystemId).orElse(null);
        if (current != null) {
            if (prior != null && sameFileSystem(prior, current)
                    && Objects.equals(prior.getRoleArn(), current.getRoleArn())) {
                return;
            }
            efs.deleteReplicationConfiguration(region, fileSystemId);
            if (JsonNodes.asBoolean(snapshot.path("overwritesExisting"), false)) {
                setOverwritable(current.getRegion(), current.getFileSystemId());
            }
        }
        if (prior != null) {
            setOverwritable(prior.getRegion(), prior.getFileSystemId());
            DestinationToCreate destination = new DestinationToCreate();
            destination.setRegion(prior.getRegion());
            destination.setFileSystemId(prior.getFileSystemId());
            destination.setRoleArn(prior.getRoleArn());
            CreateReplicationConfigurationRequest request = new CreateReplicationConfigurationRequest();
            request.setDestinations(List.of(destination));
            efs.createReplicationConfiguration(region, fileSystemId, request);
        }
    }

    /** Whether the replication already goes where the template says, such as to the file system EFS made for it. */
    private static boolean isTo(ReplicationDestination current, String region, Declared declared) {
        DestinationToCreate wanted = destination(declared.now());
        DestinationToCreate before = destination(declared.before());
        String wantedRegion = AwsArnUtils.regionOrDefault(wanted.getFileSystemId(),
                wanted.getRegion() != null ? wanted.getRegion() : region);
        boolean system = wanted.getFileSystemId() != null ? names(wanted, current)
                : Objects.equals(wanted.getKmsKeyId(), before.getKmsKeyId())
                        && Objects.equals(wanted.getAvailabilityZoneName(), before.getAvailabilityZoneName());
        return system && wantedRegion.equals(current.getRegion())
                && Objects.equals(wanted.getRoleArn(), current.getRoleArn());
    }

    private static boolean names(DestinationToCreate wanted, ReplicationDestination current) {
        String named = wanted.getFileSystemId();
        return named != null
                && (named.equals(current.getFileSystemId()) || named.endsWith("/" + current.getFileSystemId()));
    }

    private static boolean sameFileSystem(ReplicationDestination one, ReplicationDestination other) {
        return Objects.equals(one.getRegion(), other.getRegion())
                && Objects.equals(one.getFileSystemId(), other.getFileSystemId());
    }

    private static DestinationToCreate destination(CreateReplicationConfigurationRequest request) {
        List<DestinationToCreate> destinations = request == null ? null : request.getDestinations();
        return destinations == null || destinations.isEmpty() || destinations.getFirst() == null
                ? new DestinationToCreate() : destinations.getFirst();
    }

    /** The end of a replication turns the protection of its destination on again, and a new one needs it off. */
    private void setOverwritable(String region, String fileSystemId) {
        UpdateFileSystemProtectionRequest request = new UpdateFileSystemProtectionRequest();
        request.setReplicationOverwriteProtection(ReplicationOverwriteProtection.DISABLED);
        efs.updateFileSystemProtection(region, fileSystemId, request);
    }
}

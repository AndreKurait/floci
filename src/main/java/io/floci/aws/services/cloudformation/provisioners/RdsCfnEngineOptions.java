package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.rds.model.AdditionalStorageVolume;
import io.floci.aws.services.rds.model.DbInstanceEngineOptions;
import io.floci.aws.services.rds.model.DbInstanceEngineState;
import io.floci.aws.services.rds.model.ProcessorFeatures;
import io.floci.aws.services.rds.model.StorageVolumeChange;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** The properties of an {@code AWS::RDS::DBInstance} that only some engines take. */
final class RdsCfnEngineOptions {

    /** Set when SQL Server is installed, so another value takes another instance. */
    private static final List<String> CREATE_ONLY = List.of("CharacterSetName", "Timezone");

    private RdsCfnEngineOptions() {
    }

    /** What a new instance is asked to have of them. */
    static DbInstanceEngineOptions declared(JsonNode props, CloudFormationTemplateEngine engine) {
        List<StorageVolumeChange> volumes = volumes(props, engine).values().stream()
                .map(volume -> new StorageVolumeChange(volume, false)).toList();
        return new DbInstanceEngineOptions(text(props, "CharacterSetName", engine), text(props, "Timezone", engine),
                RdsCfnProvisioner.parseOptionalStrictBoolProp(props, "DedicatedLogVolume", engine),
                processorFeatures(props, engine),
                RdsCfnProvisioner.parseOptionalStrictBoolProp(props, "UseDefaultProcessorFeatures", engine),
                volumes.isEmpty() ? null : volumes, text(props, "MasterUserAuthenticationType", engine));
    }

    /**
     * What an update changes of them. The two properties on processor features go together, as AWS's handler sends
     * them. A volume that the previous template listed and this one leaves out of its list is deleted; a property that
     * is dropped as a whole leaves what there is.
     */
    static DbInstanceEngineOptions changed(JsonNode props, ProvisionContext ctx) {
        JsonNode prior = ctx.priorProperties();
        if (prior == null) {
            return DbInstanceEngineOptions.NONE;
        }
        DbInstanceEngineOptions now = declared(props, ctx.engine());
        DbInstanceEngineOptions before = declared(prior, ctx.priorEngine());
        boolean sameProcessor = Objects.equals(now.processorFeatures(), before.processorFeatures())
                && Objects.equals(now.useDefaultProcessorFeatures(), before.useDefaultProcessorFeatures());
        return new DbInstanceEngineOptions(null, null,
                Objects.equals(now.dedicatedLogVolume(), before.dedicatedLogVolume())
                        ? null : now.dedicatedLogVolume(),
                sameProcessor ? null : now.processorFeatures(),
                sameProcessor ? null : now.useDefaultProcessorFeatures(),
                changedVolumes(props, ctx),
                Objects.equals(now.masterUserAuthenticationType(), before.masterUserAuthenticationType())
                        ? null : now.masterUserAuthenticationType());
    }

    private static List<StorageVolumeChange> changedVolumes(JsonNode props, ProvisionContext ctx) {
        if (list(props, "AdditionalStorageVolumes", ctx.engine()) == null) {
            return null;
        }
        Map<String, AdditionalStorageVolume> now = volumes(props, ctx.engine());
        Map<String, AdditionalStorageVolume> before = volumes(ctx.priorProperties(), ctx.priorEngine());
        List<StorageVolumeChange> changes = new ArrayList<>();
        now.forEach((name, volume) -> {
            if (!volume.equals(before.get(name))) {
                changes.add(new StorageVolumeChange(volume, false));
            }
        });
        before.keySet().stream().filter(name -> !now.containsKey(name))
                .forEach(name -> changes.add(StorageVolumeChange.deletionOf(name)));
        return changes.isEmpty() ? null : changes;
    }

    /** Whether an update changes what an instance is created with, a property it drops included. */
    static boolean replaces(JsonNode props, ProvisionContext ctx) {
        JsonNode prior = ctx.priorProperties();
        return prior != null && CREATE_ONLY.stream().anyMatch(name -> !Objects.equals(text(props, name, ctx.engine()),
                text(prior, name, ctx.replacementEngine())));
    }

    /**
     * What a rolled back update leaves an instance with: {@code before} where {@code undone} has a change, else what it
     * has now. A volume does not become smaller again.
     */
    static DbInstanceEngineState afterRollback(DbInstanceEngineOptions undone, DbInstanceEngineState before,
                                               DbInstanceEngineState now, String storageType) {
        boolean logVolume = (undone.dedicatedLogVolume() != null ? before : now).dedicatedLogVolume();
        boolean processor = undone.processorFeatures() != null || undone.useDefaultProcessorFeatures() != null;
        Map<String, AdditionalStorageVolume> volumes = byName(now.additionalStorageVolumes());
        if (undone.additionalStorageVolumes() != null) {
            Map<String, AdditionalStorageVolume> volumesBefore = byName(before.additionalStorageVolumes());
            for (StorageVolumeChange change : undone.additionalStorageVolumes()) {
                String name = change.volume().volumeName();
                AdditionalStorageVolume volume = change.deletes() ? null : volumesBefore.get(name);
                AdditionalStorageVolume grown = volumes.remove(name);
                if (volume != null) {
                    volumes.put(name, grown == null ? volume : withSizeOf(volume, grown));
                }
            }
        }
        String authentication = now.masterUserAuthenticationType();
        if (undone.masterUserAuthenticationType() != null) {
            authentication = before.masterUserAuthenticationType() != null
                    ? before.masterUserAuthenticationType() : undone.masterUserAuthenticationType();
        }
        return new DbInstanceEngineState(now.characterSetName(), now.timezone(),
                logVolume && storageType != null && storageType.startsWith("io"),
                processor ? before.processorFeatures() : now.processorFeatures(),
                volumes.values().stream().sorted(Comparator.comparing(AdditionalStorageVolume::volumeName)).toList(),
                authentication);
    }

    private static AdditionalStorageVolume withSizeOf(AdditionalStorageVolume volume, AdditionalStorageVolume grown) {
        int size = Math.max(volume.allocatedStorage(), grown.allocatedStorage());
        Integer limit = volume.maxAllocatedStorage();
        return new AdditionalStorageVolume(volume.volumeName(), volume.storageType(), size, volume.iops(),
                volume.storageThroughput(), limit == null ? null : Integer.valueOf(Math.max(limit, size)));
    }

    private static Map<String, AdditionalStorageVolume> byName(List<AdditionalStorageVolume> volumes) {
        return volumes.stream().collect(Collectors.toMap(AdditionalStorageVolume::volumeName, volume -> volume,
                (first, second) -> second, HashMap::new));
    }

    /** Puts what an instance has of the properties that an update changes in place into {@code held}. */
    static void putHeld(ObjectNode held, DbInstanceEngineState state) {
        held.put("DedicatedLogVolume", state.dedicatedLogVolume())
                .put("UseDefaultProcessorFeatures", state.processorFeatures() == null)
                .put("MasterUserAuthenticationType", state.masterUserAuthenticationType());
        ArrayNode features = held.putArray("ProcessorFeatures");
        if (state.processorFeatures() != null) {
            features.addObject().put("Name", ProcessorFeatures.CORE_COUNT)
                    .put("Value", String.valueOf(state.processorFeatures().coreCount()));
            features.addObject().put("Name", ProcessorFeatures.THREADS_PER_CORE)
                    .put("Value", String.valueOf(state.processorFeatures().threadsPerCore()));
        }
        ArrayNode volumes = held.putArray("AdditionalStorageVolumes");
        for (AdditionalStorageVolume volume : state.additionalStorageVolumes()) {
            volumes.addObject().put("VolumeName", volume.volumeName()).put("StorageType", volume.storageType())
                    .put("AllocatedStorage", volume.allocatedStorage()).put("Iops", volume.iops())
                    .put("StorageThroughput", volume.storageThroughput())
                    .put("MaxAllocatedStorage", volume.maxAllocatedStorage());
        }
    }

    private static Map<String, String> processorFeatures(JsonNode props, CloudFormationTemplateEngine engine) {
        ArrayNode features = list(props, "ProcessorFeatures", engine);
        if (features == null || features.isEmpty()) {
            return null;
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (JsonNode feature : features) {
            String name = text(feature.get("Name"));
            if (name == null) {
                throw new AwsException("ValidationError", "Each ProcessorFeatures entry must be an object with a Name.",
                        400);
            }
            values.put(name, text(feature.get("Value")));
        }
        return values;
    }

    private static Map<String, AdditionalStorageVolume> volumes(JsonNode props, CloudFormationTemplateEngine engine) {
        Map<String, AdditionalStorageVolume> volumes = new LinkedHashMap<>();
        ArrayNode declared = list(props, "AdditionalStorageVolumes", engine);
        if (declared == null) {
            return volumes;
        }
        for (JsonNode entry : declared) {
            String name = text(entry.get("VolumeName"));
            if (name == null) {
                throw new AwsException("ValidationError",
                        "Each AdditionalStorageVolumes entry must be an object with a VolumeName.", 400);
            }
            String type = text(entry.get("StorageType"));
            AdditionalStorageVolume volume = new AdditionalStorageVolume(name.toLowerCase(Locale.ROOT),
                    type == null ? null : type.toLowerCase(Locale.ROOT), number(entry, "AllocatedStorage"),
                    number(entry, "Iops"), number(entry, "StorageThroughput"), number(entry, "MaxAllocatedStorage"));
            if (volumes.put(volume.volumeName(), volume) != null) {
                throw new AwsException("ValidationError", "AdditionalStorageVolumes names volume " + name
                        + " more than once.", 400);
            }
        }
        return volumes;
    }

    /** The list a template gives {@code name}, or null where it gives none. */
    private static ArrayNode list(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name)) {
            return null;
        }
        JsonNode value = engine.resolveNodeOmittingNoValue(props.get(name));
        if (value == null || value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!(value instanceof ArrayNode entries)) {
            throw new AwsException("ValidationError", name + " must be a list.", 400);
        }
        return entries;
    }

    private static Integer number(JsonNode entry, String name) {
        String value = text(entry.get(name));
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException notANumber) {
            throw new AwsException("InvalidParameterValue", name + " must be an integer.", 400);
        }
    }

    private static String text(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        return props == null || !props.has(name) ? null : text(engine.resolveNodeOmittingNoValue(props.get(name)));
    }

    private static String text(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        String text = JsonNodes.asText(value).strip();
        return text.isEmpty() ? null : text;
    }
}

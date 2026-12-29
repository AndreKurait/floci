package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.bedrockagentcorecontrol.model.Memory;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

/** CRUD for AgentCore memory resources. Metadata registry only. */
@ApplicationScoped
public class BedrockAgentCoreMemoryService {

    private static final String ARN_SERVICE = "bedrock-agentcore";
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_DELETING = "DELETING";
    private static final int MAX_PAGE = 100;

    private final StorageBackend<String, Memory> storage;
    private final RegionResolver regionResolver;
    private final BedrockAgentCoreMemoryKeys keys;
    // clientToken idempotency: tokens of completed deletes, so a replayed delete succeeds
    // instead of 404ing. In-memory only (reset on restart), and each entry expires after
    // DeletedTokenLedger.TTL, after which a replay 404s like an unknown token.
    private final DeletedTokenLedger deletedTokens;
    private final Consumer<MemoryDeleted> onDelete;
    // Shared while an event is written, exclusive while a memory is deleted: an event written
    // after its memory's events were dropped would be unreachable.
    private final ReadWriteLock eventWrites = new ReentrantReadWriteLock();
    /**
     * The monitor of every write of a stored memory's tags or settings, and of its removal from the store. A leaf:
     * nothing is locked while it is held but the store, so it cannot take part in a deadlock; a delete takes it after
     * {@link #eventWrites}, and no path takes them the other way round. A tag write holds it for its whole read,
     * change and store, so a failed store's restore never overwrites another caller's committed change, and a memory
     * a delete has removed is not put back.
     */
    private final Object memoryWrites = new Object();

    /** Fired before a memory is deleted, so the data plane can drop the memory's events. */
    public record MemoryDeleted(String memoryId) {}

    @Inject
    public BedrockAgentCoreMemoryService(StorageFactory storageFactory, RegionResolver regionResolver,
                                         BedrockAgentCoreMemoryKeys keys, Clock clock, Event<MemoryDeleted> deleted) {
        this(storageFactory.create("bedrockagentcore", "bedrock-agentcore-memories.json",
                new TypeReference<Map<String, Memory>>() {}), regionResolver, keys, clock, deleted::fire);
    }

    BedrockAgentCoreMemoryService(StorageBackend<String, Memory> storage, RegionResolver regionResolver,
                                  BedrockAgentCoreMemoryKeys keys) {
        this(storage, regionResolver, keys, Clock.systemUTC());
    }

    BedrockAgentCoreMemoryService(StorageBackend<String, Memory> storage, RegionResolver regionResolver,
                                  BedrockAgentCoreMemoryKeys keys, Clock clock) {
        this(storage, regionResolver, keys, clock, deleted -> { });
    }

    BedrockAgentCoreMemoryService(StorageBackend<String, Memory> storage, RegionResolver regionResolver,
                                  BedrockAgentCoreMemoryKeys keys, Clock clock, Consumer<MemoryDeleted> onDelete) {
        this.storage = storage;
        this.regionResolver = regionResolver;
        this.keys = keys;
        this.deletedTokens = new DeletedTokenLedger(clock);
        this.onDelete = onDelete;
    }

    /** As {@code caller}, who has to be allowed the memory's key where the request names one. */
    public Memory create(String name, Integer eventExpiryDuration, String description,
                         String encryptionKeyArn, String memoryExecutionRoleArn, MemorySettings settings,
                         Map<String, String> tags, String clientToken, String region, Caller caller) {
        if (clientToken != null) {
            Optional<Memory> replay = storage.scan(k -> k.startsWith(keyPrefix(region))).stream()
                    .filter(m -> clientToken.equals(m.getClientToken()))
                    .findFirst();
            if (replay.isPresent()) {
                return replay.get();
            }
        }
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationException", "name is required", 400);
        }
        if (eventExpiryDuration == null) {
            throw new AwsException("ValidationException", "eventExpiryDuration is required", 400);
        }
        validateExpiry(eventExpiryDuration);
        settings.validate("indexedKeys");
        Instant now = Instant.now();
        String id = sanitize(name) + "-" + BedrockAgentCoreControllerSupport.randomAlphanumeric(10);
        Memory memory = new Memory();
        memory.setMemoryId(id);
        memory.setName(name);
        memory.setStatus(STATUS_ACTIVE);
        memory.setDescription(description);
        memory.setEventExpiryDuration(eventExpiryDuration);
        memory.setEncryptionKeyArn(encryptionKeyArn);
        memory.setMemoryExecutionRoleArn(memoryExecutionRoleArn);
        memory.setIndexedKeys(settings.indexedKeys());
        memory.setNamespaceKeys(settings.namespaceKeys());
        memory.setStreamDeliveryResources(settings.streamDeliveryResources());
        memory.setCreatedAt(now);
        memory.setUpdatedAt(now);
        memory.setAccountId(regionResolver.getAccountId());
        memory.setClientToken(clientToken);
        if (tags != null) {
            memory.getTags().putAll(tags);
        }
        if (encryptionKeyArn != null) {
            keys.use(caller, encryptionKeyArn, arn(memory, region));
        }
        storage.put(key(region, id), memory);
        return memory;
    }

    public Memory get(String id, String region) {
        return storage.get(key(region, id))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Memory not found: " + id, 404));
    }

    /** UpdateMemory on the API: a null field is left as it is, as on AWS. */
    public Memory update(String id, String description, Integer eventExpiryDuration,
                         String memoryExecutionRoleArn, String region) {
        return update(id, description, eventExpiryDuration, memoryExecutionRoleArn, MemorySettings.NONE, false,
                region);
    }

    /**
     * Updates a memory. On the API a settings member the request omits is left as it is, a namespace key list or
     * stream delivery configuration replaces the stored one, and the indexed keys are added to the stored ones, which
     * the API never removes. When {@code replaceOmitted} is true the arguments are the whole declared configuration:
     * each of the three settings is stored exactly as given, an omitted one cleared, so an update can be put back.
     */
    public Memory update(String id, String description, Integer eventExpiryDuration,
                         String memoryExecutionRoleArn, MemorySettings settings, boolean replaceOmitted,
                         String region) {
        // Validate all inputs before mutating: get() returns the live stored object,
        // so a throw after the first setter would leave a partially applied update.
        if (eventExpiryDuration != null) {
            validateExpiry(eventExpiryDuration);
        }
        settings.validate(replaceOmitted ? "indexedKeys" : "addIndexedKeys");
        synchronized (memoryWrites) {
            Memory memory = get(id, region);
            if (description != null || replaceOmitted) {
                memory.setDescription(description);
            }
            if (eventExpiryDuration != null) {
                memory.setEventExpiryDuration(eventExpiryDuration);
            }
            if (memoryExecutionRoleArn != null || replaceOmitted) {
                memory.setMemoryExecutionRoleArn(memoryExecutionRoleArn);
            }
            if (replaceOmitted) {
                memory.setIndexedKeys(settings.indexedKeys());
                memory.setNamespaceKeys(settings.namespaceKeys());
                memory.setStreamDeliveryResources(settings.streamDeliveryResources());
            } else {
                memory.setIndexedKeys(MemorySettings.mergeIndexedKeys(memory.getIndexedKeys(), settings.indexedKeys()));
                if (settings.namespaceKeys() != null) {
                    memory.setNamespaceKeys(settings.namespaceKeys());
                }
                if (settings.streamDeliveryResources() != null) {
                    memory.setStreamDeliveryResources(settings.streamDeliveryResources());
                }
            }
            memory.setUpdatedAt(Instant.now());
            storage.put(key(region, id), memory);
            return memory;
        }
    }

    private static void validateExpiry(int eventExpiryDuration) {
        if (eventExpiryDuration < 3 || eventExpiryDuration > 365) {
            throw new AwsException("ValidationException", "eventExpiryDuration must be between 3 and 365", 400);
        }
    }

    /** Runs an event write for the memory, which cannot be deleted until the write is done. */
    public void writeEvent(String id, String region, Runnable write) {
        eventWrites.readLock().lock();
        try {
            get(id, region);
            write.run();
        } finally {
            eventWrites.readLock().unlock();
        }
    }

    public Memory delete(String id, String clientToken, String region) {
        eventWrites.writeLock().lock();
        try {
            return deleteExclusively(id, clientToken, region);
        } finally {
            eventWrites.writeLock().unlock();
        }
    }

    private Memory deleteExclusively(String id, String clientToken, String region) {
        Optional<Memory> found = storage.get(key(region, id));
        if (found.isEmpty()) {
            if (clientToken != null && deletedTokens.contains(region + " " + clientToken)) {
                Memory marker = new Memory();
                marker.setMemoryId(id);
                marker.setStatus(STATUS_DELETING);
                return marker;
            }
            throw new AwsException("ResourceNotFoundException", "Memory not found: " + id, 404);
        }
        Memory memory = found.get();
        // Events go first: if dropping them fails, the memory is still there to retry the delete.
        onDelete.accept(new MemoryDeleted(id));
        synchronized (memoryWrites) {
            storage.delete(key(region, id));
        }
        if (clientToken != null) {
            deletedTokens.record(region + " " + clientToken);
        }
        memory.setStatus(STATUS_DELETING);
        return memory;
    }

    public PaginatedResult<Memory> list(Integer maxResults, String nextToken, String region) {
        String prefix = keyPrefix(region);
        List<Memory> all = storage.scan(k -> k.startsWith(prefix));
        return Pagination.paginate(all, Memory::getMemoryId, maxResults, nextToken, MAX_PAGE, "ValidationException");
    }

    public String arn(Memory memory, String region) {
        return regionResolver.buildArn(ARN_SERVICE, region, BedrockAgentCoreResourceType.MEMORY.prefix() + memory.getMemoryId());
    }

    // ── Tagging ──

    public Map<String, String> getTagsByArn(String region, String arn) {
        return new HashMap<>(getByArn(region, arn).getTags());
    }

    public void tagByArn(String region, String arn, Map<String, String> tags) {
        synchronized (memoryWrites) {
            Memory memory = getByArn(region, arn);
            Map<String, String> previous = memory.getTags();
            memory.setTags(TagCommits.with(previous, tags));
            TagCommits.put(storage, key(region, memory.getMemoryId()), memory, previous, memory::setTags);
        }
    }

    public void untagByArn(String region, String arn, List<String> keys) {
        synchronized (memoryWrites) {
            Memory memory = getByArn(region, arn);
            Map<String, String> previous = memory.getTags();
            memory.setTags(TagCommits.without(previous, keys));
            TagCommits.put(storage, key(region, memory.getMemoryId()), memory, previous, memory::setTags);
        }
    }

    /** The memory a memory ARN names; ValidationException for any other ARN, ResourceNotFoundException when gone. */
    public Memory getByArn(String region, String arn) {
        String resource = BedrockAgentCoreArns.resource(arn);
        if (resource == null || !resource.startsWith(BedrockAgentCoreResourceType.MEMORY.prefix())) {
            throw new AwsException("ValidationException", "Unsupported resource ARN: " + arn, 400);
        }
        return get(resource.substring(BedrockAgentCoreResourceType.MEMORY.prefix().length()), region);
    }

    private static String sanitize(String name) {
        String s = name.replaceAll("[^a-zA-Z0-9_]", "");
        if (s.isEmpty() || !Character.isLetter(s.charAt(0))) {
            s = "m" + s;
        }
        return s.length() > 60 ? s.substring(0, 60) : s;
    }


    private static String key(String region, String id) {
        return keyPrefix(region) + id;
    }

    private static String keyPrefix(String region) {
        return "memory:" + region + ":";
    }
}

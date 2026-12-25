package io.floci.aws.services.elasticache.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A manual snapshot of a serverless cache: the record CreateServerlessCacheSnapshot and DescribeServerlessCacheSnapshots
 * answer with. Its RDB archive, as base64 text, is kept apart in a store of its own, as a cluster snapshot's is; only
 * a record saved before that still holds it, in {@link #getArchive()}, until the service moves it out.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ServerlessCacheSnapshot {

    private String serverlessCacheSnapshotName;
    private String arn;
    private String snapshotType;
    private String status;
    private String kmsKeyId;
    private Instant createTime;
    private String serverlessCacheName;
    private String engine;
    private String majorEngineVersion;
    private long bytesUsedForCache;
    /**
     * The archive of a record saved with it inside, null for every other record and then left out of what is saved: a
     * record that has one is the marker that its archive has not been moved to the store of archives yet.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String archive;
    /**
     * The backing cluster of the cache whose delete took this as its final snapshot, from then until that delete has
     * gone through; null for any other snapshot. Only that cluster may take the snapshot again.
     */
    private String pendingBackingClusterId;
    /** The container the pending snapshot was read from, which the retake needs to find unchanged. */
    private String pendingContainerId;
    private volatile Map<String, String> tags = new LinkedHashMap<>();

    public ServerlessCacheSnapshot() {
    }

    public String getServerlessCacheSnapshotName() { return serverlessCacheSnapshotName; }
    public void setServerlessCacheSnapshotName(String name) { this.serverlessCacheSnapshotName = name; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public String getSnapshotType() { return snapshotType; }
    public void setSnapshotType(String snapshotType) { this.snapshotType = snapshotType; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getKmsKeyId() { return kmsKeyId; }
    public void setKmsKeyId(String kmsKeyId) { this.kmsKeyId = kmsKeyId; }

    public Instant getCreateTime() { return createTime; }
    public void setCreateTime(Instant createTime) { this.createTime = createTime; }

    public String getServerlessCacheName() { return serverlessCacheName; }
    public void setServerlessCacheName(String serverlessCacheName) { this.serverlessCacheName = serverlessCacheName; }

    public String getEngine() { return engine; }
    public void setEngine(String engine) { this.engine = engine; }

    public String getMajorEngineVersion() { return majorEngineVersion; }
    public void setMajorEngineVersion(String majorEngineVersion) { this.majorEngineVersion = majorEngineVersion; }

    public long getBytesUsedForCache() { return bytesUsedForCache; }
    public void setBytesUsedForCache(long bytesUsedForCache) { this.bytesUsedForCache = bytesUsedForCache; }

    public String getArchive() { return archive; }
    public void setArchive(String archive) { this.archive = archive; }

    public String getPendingBackingClusterId() { return pendingBackingClusterId; }
    public void setPendingBackingClusterId(String id) { this.pendingBackingClusterId = id; }

    public String getPendingContainerId() { return pendingContainerId; }
    public void setPendingContainerId(String id) { this.pendingContainerId = id; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) {
        this.tags = tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
    }
}

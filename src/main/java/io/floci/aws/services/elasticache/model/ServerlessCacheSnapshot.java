package io.floci.aws.services.elasticache.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A manual snapshot of a serverless cache: the record CreateServerlessCacheSnapshot and DescribeServerlessCacheSnapshots
 * answer with, and the RDB archive it holds, as the base64 text a cluster snapshot keeps apart.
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
    private String archive;
    /** True from the final snapshot of a delete until that delete has gone through. */
    private boolean pendingFinal;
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

    public boolean isPendingFinal() { return pendingFinal; }
    public void setPendingFinal(boolean pendingFinal) { this.pendingFinal = pendingFinal; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) {
        this.tags = tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
    }
}

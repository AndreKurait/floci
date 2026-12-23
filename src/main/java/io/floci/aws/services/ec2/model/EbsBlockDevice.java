package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class EbsBlockDevice {

    private Integer iops;
    private Integer throughput;
    private String snapshotId;
    private Integer volumeSize;
    private String volumeType;
    private Boolean deleteOnTermination;
    private Boolean encrypted;
    /** The volume a captured device is snapshotted from and that volume's key, for its snapshot; never stored. */
    @JsonIgnore
    private String capturedVolumeId;
    @JsonIgnore
    private String kmsKeyId;

    public EbsBlockDevice() {}

    public Integer getIops() { return iops; }
    public void setIops(Integer value) { iops = value; }
    public Integer getThroughput() { return throughput; }
    public void setThroughput(Integer value) { throughput = value; }

    public String getSnapshotId() { return snapshotId; }
    public void setSnapshotId(String snapshotId) { this.snapshotId = snapshotId; }

    public Integer getVolumeSize() { return volumeSize; }
    public void setVolumeSize(Integer volumeSize) { this.volumeSize = volumeSize; }

    public String getVolumeType() { return volumeType; }
    public void setVolumeType(String volumeType) { this.volumeType = volumeType; }

    public Boolean getDeleteOnTermination() { return deleteOnTermination; }
    public void setDeleteOnTermination(Boolean deleteOnTermination) { this.deleteOnTermination = deleteOnTermination; }

    public Boolean getEncrypted() { return encrypted; }
    public void setEncrypted(Boolean encrypted) { this.encrypted = encrypted; }

    @JsonIgnore
    public String getCapturedVolumeId() { return capturedVolumeId; }
    public void setCapturedVolumeId(String capturedVolumeId) { this.capturedVolumeId = capturedVolumeId; }

    @JsonIgnore
    public String getKmsKeyId() { return kmsKeyId; }
    public void setKmsKeyId(String kmsKeyId) { this.kmsKeyId = kmsKeyId; }
}

package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class NetworkInterfaceAttachment {

    private String attachmentId;
    private int deviceIndex;
    private int networkCardIndex;
    private String status = "attached";
    private String instanceId;
    private String instanceOwnerId;
    private String attachTime;
    private boolean deleteOnTermination = true;

    public NetworkInterfaceAttachment() {}

    public NetworkInterfaceAttachment copy() {
        NetworkInterfaceAttachment copy = new NetworkInterfaceAttachment();
        copy.attachmentId = attachmentId;
        copy.deviceIndex = deviceIndex;
        copy.networkCardIndex = networkCardIndex;
        copy.status = status;
        copy.instanceId = instanceId;
        copy.instanceOwnerId = instanceOwnerId;
        copy.attachTime = attachTime;
        copy.deleteOnTermination = deleteOnTermination;
        return copy;
    }

    public String getAttachmentId() { return attachmentId; }
    public void setAttachmentId(String attachmentId) { this.attachmentId = attachmentId; }

    public int getDeviceIndex() { return deviceIndex; }
    public void setDeviceIndex(int deviceIndex) { this.deviceIndex = deviceIndex; }

    public int getNetworkCardIndex() { return networkCardIndex; }
    public void setNetworkCardIndex(int networkCardIndex) { this.networkCardIndex = networkCardIndex; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getInstanceId() { return instanceId; }
    public void setInstanceId(String instanceId) { this.instanceId = instanceId; }

    public String getInstanceOwnerId() { return instanceOwnerId; }
    public void setInstanceOwnerId(String instanceOwnerId) { this.instanceOwnerId = instanceOwnerId; }

    public String getAttachTime() { return attachTime; }
    public void setAttachTime(String attachTime) { this.attachTime = attachTime; }

    public boolean isDeleteOnTermination() { return deleteOnTermination; }
    public void setDeleteOnTermination(boolean deleteOnTermination) { this.deleteOnTermination = deleteOnTermination; }
}

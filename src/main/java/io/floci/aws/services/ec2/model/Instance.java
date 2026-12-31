package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Instance {

    private String instanceId;
    private String imageId;
    private volatile InstanceState state;
    private String stateTransitionReason;
    private String instanceType;
    private boolean spot;
    private String capacityReservationPlatform = "Linux/UNIX";
    private String capacityReservationPreference = "open";
    private String capacityReservationTarget;
    private String capacityReservationGroupArn;
    private Placement placement;
    private String subnetId;
    private String vpcId;
    private String privateIpAddress;
    private String logicalPrivateIpAddress;
    private String publicIpAddress;
    private String privateDnsName;
    private String publicDnsName;
    // Whether this instance's launch asked for an automatic public IP: the launch's
    // AssociatePublicIpAddress, else its subnet's MapPublicIpOnLaunch, and never for an
    // interface the caller created. AutomaticPublicAddress decides from it in every mode.
    private boolean associatePublicIp = false;
    private String keyName;
    private String keyPairPublicKey;
    private List<GroupIdentifier> securityGroups = new ArrayList<>();
    /** Other requests walk through them while an attachment or the end of the instance changes them. */
    private List<InstanceNetworkInterface> networkInterfaces = new CopyOnWriteArrayList<>();
    private String architecture;
    private String hypervisor = "xen";
    private String virtualizationType = "hvm";
    private String rootDeviceName = "/dev/xvda";
    private String rootDeviceType = "ebs";
    private Instant launchTime;
    /**
     * The devices of the EBS volumes other than the root attached when the instance last launched or started, as the
     * instance metadata's {@code block-device-mapping/} lists them until the next start.
     */
    private List<String> startBlockDevices = new ArrayList<>();
    private int amiLaunchIndex;
    private String clientToken;
    private String launchingGroupArn;
    private boolean replayProtected;
    private List<String> runInstancesRequest;
    private String monitoring = "disabled";
    private boolean sourceDestCheck = true;
    private boolean ebsOptimized = false;
    private boolean enaSupport = true;
    private String iamInstanceProfileArn;
    private String iamInstanceProfileId;
    private String iamInstanceProfileAssociationId;
    private Instant iamInstanceProfileAssociationTime;
    private String stateReasonCode;
    private String stateReasonMessage;
    private String region;
    private String ownerId;
    private String reservationId;
    private List<Tag> tags = new ArrayList<>();
    private InstanceOperator operator;

    private String rootVolumeId;

    private boolean disableApiStop = false;
    private boolean disableApiTermination = false;
    private String instanceInitiatedShutdownBehavior;
    // EC2's copy of an instance a cluster serves, its node, which a change through EC2 stores.
    private boolean clusterNodeCopy;

    // Null for an instance persisted before metadata options were stored; reads fall back to
    // AWS's launch defaults through effectiveMetadataOptions(). Volatile because IMDS reads it on
    // its event loop while ModifyInstanceMetadataOptions replaces it from a request thread.
    private volatile LaunchTemplateData.MetadataOptions metadataOptions;

    // Null for an instance stored before its host name options were, which has the defaults.
    private volatile LaunchTemplateData.PrivateDnsNameOptions privateDnsNameOptions;

    // What a launch fixes about the instance's CPU, hibernation and enclave support. Null when none was
    // asked for, which DescribeInstances reports as the defaults: one core with one thread, hibernation
    // not configured and no enclave.
    private LaunchTemplateData.CpuOptions cpuOptions;
    private LaunchTemplateData.HibernationOptions hibernationOptions;
    private LaunchTemplateData.EnclaveOptions enclaveOptions;
    private LaunchTemplateData.MaintenanceOptions maintenanceOptions = automaticRecovery();
    // Null where the launch and ModifyInstanceAttribute gave none.
    private String kernelId;
    private String ramdiskId;
    private String sriovNetSupport;
    // The license configurations of the launch; none for an instance launched without.
    private List<LaunchTemplateData.LicenseSpecification> licenses = new ArrayList<>();

    // The credit option this instance acquired, at launch from the request or from its burstable
    // family's default, or at a resize onto a burstable type. Stored rather than derived from the
    // current instance type on read, because AWS keeps reporting the unlimited option of an
    // instance that was configured as a T2, T3 or T3a and then resized onto another family. Null
    // for an instance that never acquired one. CreditSpecification is not a member of the Instance
    // shape DescribeInstances returns, so this reaches the wire only through
    // DescribeInstanceCreditSpecifications.
    private String creditSpecificationCpuCredits;

    // Docker backing fields (not serialised to AWS wire format)
    // Retain the admitted runtime ancestor when a shared AMI later becomes unavailable.
    private String launchableImageId;
    private String dockerContainerId;
    // Whether the container boots a full guest VM: its emulator's container, never the guest itself.
    private boolean guestVm;
    // The size of the local disk that Floci made for the instance; 0 without one.
    private int localDiskGib;
    private String containerBridgeIp;
    // Separate from IMDS source registration: set only after public routing is prepared.
    private String containerPublicIp;
    /**
     * The container's default-bridge address, kept alongside {@code containerBridgeIp} when the
     * instance is also attached to its VPC's Docker network. IMDS identifies a caller by the
     * source address of its request, and that is whichever interface carries the container's
     * default route, the bridge, while the address Floci reports is the VPC one. Both are
     * registered so metadata answers either way.
     */
    private String imdsSourceIp;
    /**
     * The instance's address on Floci's own Docker network, recorded at launch, start and
     * restore when {@code publicIpFromServiceNetwork} is on, so reporting it needs no Docker call.
     */
    private String serviceNetworkIp;
    /**
     * The local GPU devices this instance's container was given at launch, in {@code cdi} and
     * {@code device-ids} modes. Held until the instance is terminated and its container is gone,
     * including while it is stopped, so a launch takes only devices no other container can use.
     * Null for an instance that holds none. Not part of the AWS wire format.
     */
    private List<String> gpuDevices;
    /**
     * Set when the instance's container was given GPUs and could not say which: by count, where
     * the daemon chose them, with no devices recorded here. Stored so that the hold outlives a
     * restart, and cleared with the devices once the container is gone. Not part of the AWS wire
     * format.
     */
    private boolean gpuDevicesUnidentified;
    private String userData;
    /** Whether the UserData has still to run, as the instance was stopped before its launch came to it. */
    private boolean userDataDue;
    private String encodedUserData;
    private int sshHostPort;
    private long terminatedAt;
    // Whether the guest of this terminating instance has stopped, which is when EC2 takes its interfaces from it. Not
    // stored: it says what a teardown under way has done.
    @JsonIgnore
    private volatile boolean interfacesFreed;
    // The freed interfaces a caller has deleted before this instance's end did. Not stored either.
    @JsonIgnore
    private final Set<String> deletedInterfaces = ConcurrentHashMap.newKeySet();

    // Whether its private address and its SSH host port were given back, after which others may have them. Not stored: a
    // new run of Floci takes them anew for the instances that have them.
    @JsonIgnore
    private boolean privateAddressReleased;
    @JsonIgnore
    private boolean sshHostPortReleased;

    // What the console showed last, once the instance's container is removed. Not stored.
    @JsonIgnore
    private volatile String lastConsoleOutput;

    // Security-group ingress ports published on the host via socat sidecars:
    // container app port -> allocated host port. Not part of the AWS wire format.
    private Map<Integer, Integer> publishedPorts = new LinkedHashMap<>();
    // The family each published port admits, when it is not ANY: with security-group enforcement on,
    // a port only one family's world-open rule opens. Not part of the AWS wire format.
    private Map<Integer, PublishedPortFamily> publishedPortFamilies = new LinkedHashMap<>();

    public Instance() {}

    public String getInstanceId() { return instanceId; }
    public void setInstanceId(String instanceId) { this.instanceId = instanceId; }

    public String getImageId() { return imageId; }
    public void setImageId(String imageId) { this.imageId = imageId; }

    /** Runtime ancestor admitted at launch, independent of later source-image permission changes. */
    public String getLaunchableImageId() { return launchableImageId; }
    /** Persist the runtime binding without changing the AWS-visible ImageId. */
    public void setLaunchableImageId(String launchableImageId) { this.launchableImageId = launchableImageId; }

    public InstanceState getState() { return state; }
    public synchronized void setState(InstanceState state) {
        this.state = state;
        notifyAll();
    }

    public synchronized boolean compareAndSetState(InstanceState expected, InstanceState updated) {
        if (state != expected) {
            return false;
        }
        state = updated;
        notifyAll();
        return true;
    }

    /**
     * Moves the instance to {@code terminated} and starts its retention clock. The clock starts
     * once: terminating an already terminated record never extends how long it stays listed. Wakes
     * those waiting on the instance's launch, as {@link #setState} does.
     */
    public synchronized void markTerminated(long nowMillis) {
        state = InstanceState.terminated();
        if (terminatedAt <= 0) {
            terminatedAt = nowMillis;
        }
        notifyAll();
    }

    public String getStateTransitionReason() { return stateTransitionReason; }
    public void setStateTransitionReason(String stateTransitionReason) { this.stateTransitionReason = stateTransitionReason; }

    public String getCapacityReservationPlatform() { return capacityReservationPlatform; }
    public void setCapacityReservationPlatform(String platform) { capacityReservationPlatform = platform; }
    public String getCapacityReservationPreference() { return capacityReservationPreference; }
    public void setCapacityReservationPreference(String preference) { capacityReservationPreference = preference; }
    public String getCapacityReservationTarget() { return capacityReservationTarget; }
    public void setCapacityReservationTarget(String target) { capacityReservationTarget = target; }
    public String getCapacityReservationGroupArn() { return capacityReservationGroupArn; }
    public void setCapacityReservationGroupArn(String arn) { capacityReservationGroupArn = arn; }

    public boolean isSpot() { return spot; }
    public void setSpot(boolean spot) { this.spot = spot; }

    public String getInstanceType() { return instanceType; }
    public void setInstanceType(String instanceType) { this.instanceType = instanceType; }

    public Placement getPlacement() { return placement; }
    public void setPlacement(Placement placement) { this.placement = placement; }

    public String getSubnetId() { return subnetId; }
    public void setSubnetId(String subnetId) { this.subnetId = subnetId; }

    public String getVpcId() { return vpcId; }
    public void setVpcId(String vpcId) { this.vpcId = vpcId; }

    public String getPrivateIpAddress() { return privateIpAddress; }
    public void setPrivateIpAddress(String privateIpAddress) { this.privateIpAddress = privateIpAddress; }
    public String getLogicalPrivateIpAddress() { return logicalPrivateIpAddress; }
    public void setLogicalPrivateIpAddress(String logicalPrivateIpAddress) {
        this.logicalPrivateIpAddress = logicalPrivateIpAddress;
    }

    public String getPublicIpAddress() { return publicIpAddress; }
    public void setPublicIpAddress(String publicIpAddress) { this.publicIpAddress = publicIpAddress; }

    public String getPrivateDnsName() { return privateDnsName; }
    public void setPrivateDnsName(String privateDnsName) { this.privateDnsName = privateDnsName; }

    public String getPublicDnsName() { return publicDnsName; }
    public void setPublicDnsName(String publicDnsName) { this.publicDnsName = publicDnsName; }
    public boolean isAssociatePublicIp() { return associatePublicIp; }
    public void setAssociatePublicIp(boolean associatePublicIp) { this.associatePublicIp = associatePublicIp; }

    public String getKeyName() { return keyName; }
    public void setKeyName(String keyName) { this.keyName = keyName; }
    public String getKeyPairPublicKey() { return keyPairPublicKey; }
    public void setKeyPairPublicKey(String keyPairPublicKey) { this.keyPairPublicKey = keyPairPublicKey; }

    public List<GroupIdentifier> getSecurityGroups() { return securityGroups; }
    public void setSecurityGroups(List<GroupIdentifier> securityGroups) { this.securityGroups = securityGroups; }

    public List<InstanceNetworkInterface> getNetworkInterfaces() { return networkInterfaces; }
    public void setNetworkInterfaces(List<InstanceNetworkInterface> networkInterfaces) {
        this.networkInterfaces = networkInterfaces == null ? null : new CopyOnWriteArrayList<>(networkInterfaces);
    }

    public String getArchitecture() { return architecture; }
    public void setArchitecture(String architecture) { this.architecture = architecture; }

    public String getHypervisor() { return hypervisor; }
    public void setHypervisor(String hypervisor) { this.hypervisor = hypervisor; }

    public String getVirtualizationType() { return virtualizationType; }
    public void setVirtualizationType(String virtualizationType) { this.virtualizationType = virtualizationType; }

    public String getRootDeviceName() { return rootDeviceName; }
    public void setRootDeviceName(String rootDeviceName) { this.rootDeviceName = rootDeviceName; }

    public String getRootDeviceType() { return rootDeviceType; }
    public void setRootDeviceType(String rootDeviceType) { this.rootDeviceType = rootDeviceType; }

    public Instant getLaunchTime() { return launchTime; }
    public void setLaunchTime(Instant launchTime) { this.launchTime = launchTime; }

    public List<String> getStartBlockDevices() { return startBlockDevices; }
    public void setStartBlockDevices(List<String> startBlockDevices) {
        this.startBlockDevices = startBlockDevices == null ? new ArrayList<>() : startBlockDevices;
    }

    public int getAmiLaunchIndex() { return amiLaunchIndex; }
    public void setAmiLaunchIndex(int amiLaunchIndex) { this.amiLaunchIndex = amiLaunchIndex; }

    public boolean isReplayProtected() { return replayProtected; }
    public void setReplayProtected(boolean replayProtected) { this.replayProtected = replayProtected; }

    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }

    /**
     * The Auto Scaling group that launched the instance and still owns it. Null for one that was attached to its group,
     * or detached from it, and for one launched before this was stored.
     */
    public String getLaunchingGroupArn() { return launchingGroupArn; }
    public void setLaunchingGroupArn(String launchingGroupArn) { this.launchingGroupArn = launchingGroupArn; }

    /** The parameters of the RunInstances call that launched the instance, which a retry with its token must repeat. */
    public List<String> getRunInstancesRequest() { return runInstancesRequest; }
    public void setRunInstancesRequest(List<String> runInstancesRequest) { this.runInstancesRequest = runInstancesRequest; }

    public String getMonitoring() { return monitoring; }
    public void setMonitoring(String monitoring) { this.monitoring = monitoring; }

    public boolean isSourceDestCheck() { return sourceDestCheck; }
    public void setSourceDestCheck(boolean sourceDestCheck) { this.sourceDestCheck = sourceDestCheck; }

    public boolean isEbsOptimized() { return ebsOptimized; }
    public void setEbsOptimized(boolean ebsOptimized) { this.ebsOptimized = ebsOptimized; }

    public boolean isEnaSupport() { return enaSupport; }
    public void setEnaSupport(boolean enaSupport) { this.enaSupport = enaSupport; }

    public String getIamInstanceProfileArn() { return iamInstanceProfileArn; }
    public void setIamInstanceProfileArn(String iamInstanceProfileArn) { this.iamInstanceProfileArn = iamInstanceProfileArn; }
    public String getIamInstanceProfileId() { return iamInstanceProfileId; }
    public void setIamInstanceProfileId(String iamInstanceProfileId) { this.iamInstanceProfileId = iamInstanceProfileId; }
    /** The id of the association with the profile; null on an instance stored before associations had their own. */
    public String getIamInstanceProfileAssociationId() { return iamInstanceProfileAssociationId; }
    public void setIamInstanceProfileAssociationId(String iamInstanceProfileAssociationId) {
        this.iamInstanceProfileAssociationId = iamInstanceProfileAssociationId;
    }

    public Instant getIamInstanceProfileAssociationTime() { return iamInstanceProfileAssociationTime; }
    public void setIamInstanceProfileAssociationTime(Instant iamInstanceProfileAssociationTime) { this.iamInstanceProfileAssociationTime = iamInstanceProfileAssociationTime; }

    public String getStateReasonCode() { return stateReasonCode; }
    public void setStateReasonCode(String stateReasonCode) { this.stateReasonCode = stateReasonCode; }

    public String getStateReasonMessage() { return stateReasonMessage; }
    public void setStateReasonMessage(String stateReasonMessage) { this.stateReasonMessage = stateReasonMessage; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public String getReservationId() { return reservationId; }
    public void setReservationId(String reservationId) { this.reservationId = reservationId; }

    public String getOwnerId() { return ownerId; }
    public void setOwnerId(String ownerId) { this.ownerId = ownerId; }

    /** The service provider that manages the instance, or null for an instance the account manages itself. */
    public InstanceOperator getOperator() { return operator; }
    public void setOperator(InstanceOperator operator) { this.operator = operator; }

    public List<Tag> getTags() { return tags; }
    public void setTags(List<Tag> tags) { this.tags = tags; }

    public String getDockerContainerId() { return dockerContainerId; }
    public boolean isGuestVm() { return guestVm; }
    public void setGuestVm(boolean guestVm) { this.guestVm = guestVm; }
    public void setDockerContainerId(String dockerContainerId) { this.dockerContainerId = dockerContainerId; }

    public String getEncodedUserData() { return encodedUserData; }
    public void setEncodedUserData(String encodedUserData) { this.encodedUserData = encodedUserData; }
    public String getUserData() { return userData; }
    public void setUserData(String userData) { this.userData = userData; }
    public boolean isUserDataDue() { return userDataDue; }
    public void setUserDataDue(boolean userDataDue) { this.userDataDue = userDataDue; }

    public int getSshHostPort() { return sshHostPort; }
    public void setSshHostPort(int sshHostPort) { this.sshHostPort = sshHostPort; }

    public boolean isPrivateAddressReleased() { return privateAddressReleased; }
    public void setPrivateAddressReleased(boolean released) { this.privateAddressReleased = released; }

    public boolean isSshHostPortReleased() { return sshHostPortReleased; }
    public void setSshHostPortReleased(boolean released) { this.sshHostPortReleased = released; }

    public boolean isInterfacesFreed() { return interfacesFreed; }
    public void setInterfacesFreed(boolean interfacesFreed) { this.interfacesFreed = interfacesFreed; }

    public boolean hasDeletedInterface(String networkInterfaceId) { return deletedInterfaces.contains(networkInterfaceId); }
    public void addDeletedInterface(String networkInterfaceId) { deletedInterfaces.add(networkInterfaceId); }

    public String getLastConsoleOutput() { return lastConsoleOutput; }
    public void setLastConsoleOutput(String lastConsoleOutput) { this.lastConsoleOutput = lastConsoleOutput; }

    public long getTerminatedAt() { return terminatedAt; }
    public void setTerminatedAt(long terminatedAt) { this.terminatedAt = terminatedAt; }

    public String getContainerBridgeIp() { return containerBridgeIp; }
    public String getContainerPublicIp() { return containerPublicIp; }
    public void setContainerPublicIp(String containerPublicIp) { this.containerPublicIp = containerPublicIp; }
    public void setContainerBridgeIp(String containerBridgeIp) { this.containerBridgeIp = containerBridgeIp; }

    public String getServiceNetworkIp() { return serviceNetworkIp; }
    public void setServiceNetworkIp(String serviceNetworkIp) { this.serviceNetworkIp = serviceNetworkIp; }

    public String getImdsSourceIp() { return imdsSourceIp; }
    public void setImdsSourceIp(String imdsSourceIp) { this.imdsSourceIp = imdsSourceIp; }

    public Map<Integer, Integer> getPublishedPorts() {
        if (publishedPorts == null) {
            publishedPorts = new LinkedHashMap<>();
        }
        return publishedPorts;
    }
    public void setPublishedPorts(Map<Integer, Integer> publishedPorts) { this.publishedPorts = publishedPorts; }

    public Map<Integer, PublishedPortFamily> getPublishedPortFamilies() {
        if (publishedPortFamilies == null) {
            publishedPortFamilies = new LinkedHashMap<>();
        }
        return publishedPortFamilies;
    }
    public void setPublishedPortFamilies(Map<Integer, PublishedPortFamily> publishedPortFamilies) {
        this.publishedPortFamilies = publishedPortFamilies;
    }

    public int getLocalDiskGib() { return localDiskGib; }
    public void setLocalDiskGib(int localDiskGib) { this.localDiskGib = localDiskGib; }

    public String getRootVolumeId() { return rootVolumeId; }
    public void setRootVolumeId(String rootVolumeId) { this.rootVolumeId = rootVolumeId; }

    public boolean isDisableApiStop() { return disableApiStop; }
    public void setDisableApiStop(boolean disableApiStop) { this.disableApiStop = disableApiStop; }

    public boolean isDisableApiTermination() { return disableApiTermination; }
    public void setDisableApiTermination(boolean disableApiTermination) { this.disableApiTermination = disableApiTermination; }

    public String getInstanceInitiatedShutdownBehavior() { return instanceInitiatedShutdownBehavior; }
    public void setInstanceInitiatedShutdownBehavior(String instanceInitiatedShutdownBehavior) {
        this.instanceInitiatedShutdownBehavior = instanceInitiatedShutdownBehavior;
    }

    public List<String> getGpuDevices() { return gpuDevices; }
    public void setGpuDevices(List<String> gpuDevices) { this.gpuDevices = gpuDevices; }

    public boolean isGpuDevicesUnidentified() { return gpuDevicesUnidentified; }
    public void setGpuDevicesUnidentified(boolean gpuDevicesUnidentified) {
        this.gpuDevicesUnidentified = gpuDevicesUnidentified;
    }

    public boolean isClusterNodeCopy() { return clusterNodeCopy; }
    public void setClusterNodeCopy(boolean clusterNodeCopy) { this.clusterNodeCopy = clusterNodeCopy; }

    public LaunchTemplateData.CpuOptions getCpuOptions() { return cpuOptions; }
    public void setCpuOptions(LaunchTemplateData.CpuOptions cpuOptions) { this.cpuOptions = cpuOptions; }

    public LaunchTemplateData.HibernationOptions getHibernationOptions() { return hibernationOptions; }
    public void setHibernationOptions(LaunchTemplateData.HibernationOptions hibernationOptions) {
        this.hibernationOptions = hibernationOptions;
    }

    public List<LaunchTemplateData.LicenseSpecification> getLicenses() { return licenses; }
    public void setLicenses(List<LaunchTemplateData.LicenseSpecification> licenses) {
        this.licenses = licenses == null ? new ArrayList<>() : new ArrayList<>(licenses);
    }

    public LaunchTemplateData.EnclaveOptions getEnclaveOptions() { return enclaveOptions; }
    public void setEnclaveOptions(LaunchTemplateData.EnclaveOptions enclaveOptions) {
        this.enclaveOptions = enclaveOptions;
    }

    /** Whether the instance is enabled for AWS Nitro Enclaves. */
    @JsonIgnore
    public boolean isEnclaveEnabled() {
        return enclaveOptions != null && Boolean.TRUE.equals(enclaveOptions.getEnabled());
    }

    public LaunchTemplateData.MaintenanceOptions getMaintenanceOptions() { return maintenanceOptions; }
    public void setMaintenanceOptions(LaunchTemplateData.MaintenanceOptions maintenanceOptions) {
        this.maintenanceOptions = maintenanceOptions == null || maintenanceOptions.getAutoRecovery() == null
                ? automaticRecovery() : maintenanceOptions;
    }

    /** The options of an instance whose launch gives none, which a check of it reads as well. */
    private static LaunchTemplateData.MaintenanceOptions automaticRecovery() {
        LaunchTemplateData.MaintenanceOptions options = new LaunchTemplateData.MaintenanceOptions();
        options.setAutoRecovery("default");
        return options;
    }

    /** What the instance does when its hardware fails: {@code default} or {@code disabled}. */
    public String autoRecovery() {
        return maintenanceOptions.getAutoRecovery();
    }

    public String getKernelId() { return kernelId; }
    public void setKernelId(String kernelId) { this.kernelId = kernelId; }

    public String getRamdiskId() { return ramdiskId; }
    public void setRamdiskId(String ramdiskId) { this.ramdiskId = ramdiskId; }

    public String getSriovNetSupport() { return sriovNetSupport; }
    public void setSriovNetSupport(String sriovNetSupport) { this.sriovNetSupport = sriovNetSupport; }

    public LaunchTemplateData.MetadataOptions getMetadataOptions() { return metadataOptions; }
    public void setMetadataOptions(LaunchTemplateData.MetadataOptions metadataOptions) { this.metadataOptions = metadataOptions; }

    public LaunchTemplateData.PrivateDnsNameOptions getPrivateDnsNameOptions() { return privateDnsNameOptions; }
    public void setPrivateDnsNameOptions(LaunchTemplateData.PrivateDnsNameOptions privateDnsNameOptions) {
        this.privateDnsNameOptions = privateDnsNameOptions;
    }

    public String getCreditSpecificationCpuCredits() { return creditSpecificationCpuCredits; }
    public void setCreditSpecificationCpuCredits(String creditSpecificationCpuCredits) { this.creditSpecificationCpuCredits = creditSpecificationCpuCredits; }

    /** The stored metadata options, or AWS's launch defaults for a record that has none. */
    public LaunchTemplateData.MetadataOptions effectiveMetadataOptions() {
        return metadataOptions != null ? metadataOptions : LaunchTemplateData.MetadataOptions.launchDefaults();
    }
}

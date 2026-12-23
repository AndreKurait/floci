package io.floci.aws.services.autoscaling.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class LaunchConfiguration {

    private String launchConfigurationName;
    private String launchConfigurationArn;
    private String imageId;
    private String instanceType;
    private String keyName;
    private List<String> securityGroups = new ArrayList<>();
    private String userData;
    // Historical configurations mixed API base64 and decoded instance text. An absent marker
    // retains their existing launch behavior; only newly created records have known encoding.
    private Boolean userDataBase64Encoded;
    private String iamInstanceProfile;
    private LaunchTemplateData.MetadataOptions metadataOptions;
    // Nullable on purpose: AWS treats an absent flag as "fall back to the
    // subnet's MapPublicIpOnLaunch" and an explicit false as an override.
    private Boolean associatePublicIpAddress;
    // Set on create to the caller's value or AWS's documented default of true. Left without
    // a field default so a record persisted before the field existed reads back as unset
    // rather than as monitored.
    private Boolean instanceMonitoringEnabled;
    private List<LaunchConfigurationBlockDeviceMapping> blockDeviceMappings = new ArrayList<>();
    // Stored and described as given. Nothing reads them when an instance launches: the settings
    // that name hardware or a market (kernel, RAM disk, tenancy, spot price, EBS optimisation)
    // and the retired ClassicLink link are kept so a template's values round-trip.
    private String classicLinkVpcId;
    private List<String> classicLinkVpcSecurityGroups = new ArrayList<>();
    private Boolean ebsOptimized;
    private String kernelId;
    private String ramDiskId;
    private String placementTenancy;
    private String spotPrice;
    private Instant createdTime;
    private String region;

    public LaunchConfiguration() {}

    public String getLaunchConfigurationName() { return launchConfigurationName; }
    public void setLaunchConfigurationName(String v) { this.launchConfigurationName = v; }

    public String getLaunchConfigurationArn() { return launchConfigurationArn; }
    public void setLaunchConfigurationArn(String v) { this.launchConfigurationArn = v; }

    public String getImageId() { return imageId; }
    public void setImageId(String v) { this.imageId = v; }

    public String getInstanceType() { return instanceType; }
    public void setInstanceType(String v) { this.instanceType = v; }

    public String getKeyName() { return keyName; }
    public void setKeyName(String v) { this.keyName = v; }

    public List<String> getSecurityGroups() { return securityGroups; }
    public void setSecurityGroups(List<String> v) { this.securityGroups = v; }

    public String getUserData() { return userData; }
    public void setUserData(String v) { this.userData = v; }

    public Boolean getUserDataBase64Encoded() { return userDataBase64Encoded; }
    public void setUserDataBase64Encoded(Boolean v) { this.userDataBase64Encoded = v; }

    public LaunchTemplateData.MetadataOptions getMetadataOptions() { return metadataOptions; }
    public void setMetadataOptions(LaunchTemplateData.MetadataOptions value) { this.metadataOptions = value; }

    public String getIamInstanceProfile() { return iamInstanceProfile; }
    public void setIamInstanceProfile(String v) { this.iamInstanceProfile = v; }

    public Boolean getAssociatePublicIpAddress() { return associatePublicIpAddress; }
    public void setAssociatePublicIpAddress(Boolean v) { this.associatePublicIpAddress = v; }

    public Boolean getInstanceMonitoringEnabled() { return instanceMonitoringEnabled; }
    public void setInstanceMonitoringEnabled(Boolean v) { this.instanceMonitoringEnabled = v; }

    public List<LaunchConfigurationBlockDeviceMapping> getBlockDeviceMappings() { return blockDeviceMappings; }
    public void setBlockDeviceMappings(List<LaunchConfigurationBlockDeviceMapping> v) { this.blockDeviceMappings = v; }

    public String getClassicLinkVpcId() { return classicLinkVpcId; }
    public void setClassicLinkVpcId(String v) { this.classicLinkVpcId = v; }

    public List<String> getClassicLinkVpcSecurityGroups() { return classicLinkVpcSecurityGroups; }
    public void setClassicLinkVpcSecurityGroups(List<String> v) {
        this.classicLinkVpcSecurityGroups = v != null ? v : new ArrayList<>();
    }

    public Boolean getEbsOptimized() { return ebsOptimized; }
    public void setEbsOptimized(Boolean v) { this.ebsOptimized = v; }

    public String getKernelId() { return kernelId; }
    public void setKernelId(String v) { this.kernelId = v; }

    public String getRamDiskId() { return ramDiskId; }
    public void setRamDiskId(String v) { this.ramDiskId = v; }

    public String getPlacementTenancy() { return placementTenancy; }
    public void setPlacementTenancy(String v) { this.placementTenancy = v; }

    public String getSpotPrice() { return spotPrice; }
    public void setSpotPrice(String v) { this.spotPrice = v; }

    public Instant getCreatedTime() { return createdTime; }
    public void setCreatedTime(Instant v) { this.createdTime = v; }

    public String getRegion() { return region; }
    public void setRegion(String v) { this.region = v; }
}

package io.floci.aws.services.elasticbeanstalk.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BeanstalkConfigurationTemplate {

    private String applicationName;
    private String templateName;
    private String description;
    private String solutionStackName;
    private String platformArn;
    private Instant dateCreated;
    private Instant dateUpdated;
    private final List<ConfigurationOptionSetting> optionSettings = new ArrayList<>();
    private final Map<String, String> tags = new LinkedHashMap<>();

    public String getApplicationName() {
        return applicationName;
    }

    public void setApplicationName(String applicationName) {
        this.applicationName = applicationName;
    }

    public String getTemplateName() {
        return templateName;
    }

    public void setTemplateName(String templateName) {
        this.templateName = templateName;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getSolutionStackName() {
        return solutionStackName;
    }

    public void setSolutionStackName(String solutionStackName) {
        this.solutionStackName = solutionStackName;
    }

    public String getPlatformArn() {
        return platformArn;
    }

    public void setPlatformArn(String platformArn) {
        this.platformArn = platformArn;
    }

    public Instant getDateCreated() {
        return dateCreated;
    }

    public void setDateCreated(Instant dateCreated) {
        this.dateCreated = dateCreated;
    }

    public Instant getDateUpdated() {
        return dateUpdated;
    }

    public void setDateUpdated(Instant dateUpdated) {
        this.dateUpdated = dateUpdated;
    }

    public List<ConfigurationOptionSetting> getOptionSettings() {
        return optionSettings;
    }

    public Map<String, String> getTags() {
        return tags;
    }
}

package io.floci.aws.services.eventbridge.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class NetworkConfiguration {

    private AwsVpcConfiguration awsvpcConfiguration;

    public NetworkConfiguration() {
    }

    @JsonProperty("awsvpcConfiguration")
    public AwsVpcConfiguration getAwsvpcConfiguration() {
        return awsvpcConfiguration;
    }

    @JsonProperty("awsvpcConfiguration")
    public void setAwsvpcConfiguration(AwsVpcConfiguration awsvpcConfiguration) {
        this.awsvpcConfiguration = awsvpcConfiguration;
    }
}

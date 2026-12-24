package io.floci.aws.services.athena.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** The canned ACL the results of queries are stored with. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AclConfiguration {

    @JsonProperty("S3AclOption")
    private String s3AclOption;

    public AclConfiguration() {}

    public AclConfiguration(String s3AclOption) {
        this.s3AclOption = s3AclOption;
    }

    public String getS3AclOption() { return s3AclOption; }
    public void setS3AclOption(String s3AclOption) { this.s3AclOption = s3AclOption; }
}

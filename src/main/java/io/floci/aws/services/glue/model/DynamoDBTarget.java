package io.floci.aws.services.glue.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
public class DynamoDBTarget {
    @JsonProperty("Path")
    private String path;

    // The API's names; CloudFormation capitalizes them, as state saved by an earlier version does.
    @JsonProperty("scanAll")
    @JsonAlias("ScanAll")
    private Boolean scanAll;

    @JsonProperty("scanRate")
    @JsonAlias("ScanRate")
    private Double scanRate;

    public DynamoDBTarget() {}

    public String getPath() { return path; }
    public void setPath(String path) { this.path = path; }

    public Boolean getScanAll() { return scanAll; }
    public void setScanAll(Boolean scanAll) { this.scanAll = scanAll; }

    public Double getScanRate() { return scanRate; }
    public void setScanRate(Double scanRate) { this.scanRate = scanRate; }
}

package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@code OperationPreferences} a stack set operation was started with: how many accounts it deploys to at once, how
 * many failures it tolerates and in which order it visits Regions. An operation reports them as it was given them;
 * every member is absent unless the request set it.
 *
 * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_StackSetOperationPreferences.html">StackSetOperationPreferences</a>
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class StackSetOperationPreferences {
    private String regionConcurrencyType;
    private List<String> regionOrder = new ArrayList<>();
    private Integer failureToleranceCount;
    private Integer failureTolerancePercentage;
    private Integer maxConcurrentCount;
    private Integer maxConcurrentPercentage;
    private String concurrencyMode;

    public StackSetOperationPreferences() {}

    public String getRegionConcurrencyType() { return regionConcurrencyType; }
    public void setRegionConcurrencyType(String regionConcurrencyType) { this.regionConcurrencyType = regionConcurrencyType; }
    public List<String> getRegionOrder() { return regionOrder; }
    public void setRegionOrder(List<String> regionOrder) {
        this.regionOrder = regionOrder == null ? new ArrayList<>() : new ArrayList<>(regionOrder);
    }
    public Integer getFailureToleranceCount() { return failureToleranceCount; }
    public void setFailureToleranceCount(Integer failureToleranceCount) { this.failureToleranceCount = failureToleranceCount; }
    public Integer getFailureTolerancePercentage() { return failureTolerancePercentage; }
    public void setFailureTolerancePercentage(Integer failureTolerancePercentage) {
        this.failureTolerancePercentage = failureTolerancePercentage;
    }
    public Integer getMaxConcurrentCount() { return maxConcurrentCount; }
    public void setMaxConcurrentCount(Integer maxConcurrentCount) { this.maxConcurrentCount = maxConcurrentCount; }
    public Integer getMaxConcurrentPercentage() { return maxConcurrentPercentage; }
    public void setMaxConcurrentPercentage(Integer maxConcurrentPercentage) { this.maxConcurrentPercentage = maxConcurrentPercentage; }
    public String getConcurrencyMode() { return concurrencyMode; }
    public void setConcurrencyMode(String concurrencyMode) { this.concurrencyMode = concurrencyMode; }

    /** Whether the request set none of the members, which AWS treats as no preferences at all. */
    public boolean setsNothing() {
        return regionConcurrencyType == null && regionOrder.isEmpty() && failureToleranceCount == null
                && failureTolerancePercentage == null && maxConcurrentCount == null && maxConcurrentPercentage == null
                && concurrencyMode == null;
    }
}

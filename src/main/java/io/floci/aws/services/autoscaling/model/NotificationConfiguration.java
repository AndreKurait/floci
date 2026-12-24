package io.floci.aws.services.autoscaling.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * One event type a group sends to one SNS topic (PutNotificationConfiguration), as
 * DescribeNotificationConfigurations lists it: a topic that takes several event types is several entries.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class NotificationConfiguration {

    private String autoScalingGroupName;
    private String topicArn;
    private String notificationType;

    public NotificationConfiguration() {}

    public String getAutoScalingGroupName() { return autoScalingGroupName; }
    public void setAutoScalingGroupName(String v) { this.autoScalingGroupName = v; }

    public String getTopicArn() { return topicArn; }
    public void setTopicArn(String v) { this.topicArn = v; }

    public String getNotificationType() { return notificationType; }
    public void setNotificationType(String v) { this.notificationType = v; }
}

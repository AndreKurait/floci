package io.floci.aws.services.ec2.model;

/**
 * What a {@code CreateFlowLogs} request or a stack's {@code AWS::EC2::FlowLog} asks for, as it was sent: a member that
 * was left out is {@code null}, and {@link FlowLog} holds what Floci makes of it.
 */
public record FlowLogSettings(String trafficType, String logDestinationType, String logDestination,
                              String logGroupName, String deliverLogsPermissionArn, String logFormat,
                              int maxAggregationInterval, String fileFormat, Boolean hiveCompatiblePartitions,
                              Boolean perHourPartition, FlowLogExtras extras) {

    /** Whether any of the DestinationOptions was sent. */
    public boolean hasDestinationOptions() {
        return fileFormat != null || hiveCompatiblePartitions != null || perHourPartition != null;
    }
}

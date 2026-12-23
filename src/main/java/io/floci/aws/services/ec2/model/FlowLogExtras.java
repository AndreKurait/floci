package io.floci.aws.services.ec2.model;

import java.util.List;

/**
 * The members of {@code CreateFlowLogs} that a flow log keeps only to report them back: the role that
 * publishes its records across accounts and the tag keys its records carry. Either may be empty, as the
 * request leaves them out.
 */
public record FlowLogExtras(String deliverCrossAccountRole, List<FlowLogTagFieldSpecification> tagFieldSpecifications) {

    public static final FlowLogExtras NONE = new FlowLogExtras(null, List.of());
}

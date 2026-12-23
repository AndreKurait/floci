package io.floci.aws.services.dynamodb;

import java.util.List;
import java.util.Set;

/**
 * The Region lists of global tables. {@link #CURRENT} and {@link #CREATE_GLOBAL_TABLE_ENUM} are the ones AWS quotes when
 * it refuses a replica Region, transcribed verbatim from its answers on 2026-12-17 (us-east-1) and kept in the order AWS
 * gave them. They are message text for a label no partition publishes, not a list Floci checks a Region against.
 */
final class DynamoDbGlobalTableRegions {

    /** The Regions the current version of global tables supports, as UpdateTable's refusal lists them. */
    static final List<String> CURRENT = List.of(
            "ap-south-2", "ap-south-1", "eu-south-1", "eu-south-2", "me-central-1", "il-central-1", "ca-central-1",
            "ap-east-2", "mx-central-1", "eu-central-1", "eu-central-2", "us-west-1", "us-west-2", "me-west-1",
            "af-south-1", "eu-north-1", "eu-west-3", "eu-west-2", "eu-west-1", "ap-northeast-3", "ap-northeast-2",
            "ap-northeast-1", "me-south-1", "sa-west-1", "sa-east-1", "ap-east-1", "ca-west-1", "ap-southeast-1",
            "ap-southeast-2", "ap-southeast-3", "ap-southeast-4", "ap-southeast-5", "us-east-1", "ap-southeast-6",
            "us-east-2", "ap-southeast-7");

    /** The Region enum of CreateGlobalTable's ReplicationGroup member, as its validation error lists it. */
    static final List<String> CREATE_GLOBAL_TABLE_ENUM = List.of(
            "ap-east-2", "sa-east-1", "us-gov-west-1", "ca-west-1", "us-west-1", "us-isob-east-1", "us-west-2",
            "me-central-1", "cn-north-1", "me-west-1", "ap-northeast-1", "ap-northeast-2", "af-south-1",
            "ca-central-1", "ap-northeast-3", "us-iso-west-1", "eu-north-1", "il-central-1", "us-gov-east-1",
            "ap-southeast-1", "us-east-1", "eu-west-1", "ap-southeast-2", "eu-west-2", "us-east-2", "sa-west-1",
            "ap-southeast-3", "eu-west-3", "ap-southeast-4", "ap-south-1", "eu-south-1", "ap-southeast-5",
            "ap-south-2", "us-isob-west-1", "us-isof-south-1", "eu-south-2", "ap-southeast-6", "cn-northwest-1",
            "ap-southeast-7", "mx-central-1", "us-northeast-1", "us-iso-east-1", "eu-central-1", "me-south-1",
            "eu-central-2", "us-isof-east-1", "ap-east-1");

    /**
     * The Regions that support multi-Region strong consistency, from the table of the
     * <a href="https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/global-tables-mrsc.html">developer
     * guide</a>. A global table in any other is refused.
     */
    static final Set<String> STRONGLY_CONSISTENT = Set.of(
            "us-east-1", "us-east-2", "us-west-2", "ca-central-1", "eu-west-1", "eu-west-2", "eu-west-3",
            "eu-central-1", "eu-north-1", "eu-south-2", "ap-northeast-1", "ap-northeast-2", "ap-northeast-3",
            "ap-south-1", "ap-southeast-1");

    private DynamoDbGlobalTableRegions() {
    }
}

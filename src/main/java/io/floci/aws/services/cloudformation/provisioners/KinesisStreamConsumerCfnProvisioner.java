package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.kinesis.KinesisRequestShapes;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.model.KinesisConsumer;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Kinesis::StreamConsumer}. {@code Ref} is the consumer's ARN, which holds the time it was
 * registered. Every property is create-only: a change registers a new consumer, and the old one goes once the update
 * commits.
 */
@ApplicationScoped
public class KinesisStreamConsumerCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Kinesis::StreamConsumer";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final KinesisService kinesis;

    public KinesisStreamConsumerCfnProvisioner(KinesisService kinesis) {
        this.kinesis = kinesis;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (ctx.isUpdate() && !stub && !ctx.changes(TYPE, props).requiresReplacement()) {
            return;
        }
        String name = ctx.resolveOptional(props, "ConsumerName");
        String streamArn = ctx.resolveOptional(props, "StreamARN");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        ObjectNode request = MAPPER.createObjectNode();
        if (name != null) {
            request.put("ConsumerName", name);
        }
        if (streamArn != null) {
            request.put("StreamARN", streamArn);
        }
        if (!tags.isEmpty()) {
            request.set("Tags", MAPPER.valueToTree(tags));
        }
        KinesisRequestShapes.check("RegisterStreamConsumer", request);
        kinesis.describeStreamByArn(streamArn, ctx.region());
        if (kinesis.listStreamConsumers(streamArn, ctx.region()).stream()
                .anyMatch(consumer -> name.equals(consumer.getConsumerName()))) {
            throw CfnExceptions.alreadyExists(TYPE, name);
        }

        KinesisConsumer consumer = kinesis.registerStreamConsumer(streamArn, name, tags, ctx.region());
        r.setPhysicalId(consumer.getConsumerArn());
        r.getAttributes().put("ConsumerARN", consumer.getConsumerArn());
        r.getAttributes().put("ConsumerName", name);
        r.getAttributes().put("ConsumerStatus", consumer.getConsumerStatus());
        r.getAttributes().put("ConsumerCreationTimestamp", consumer.getConsumerCreationTimestamp().toString());
        r.getAttributes().put("StreamARN", streamArn);
    }

    /** A consumer goes with its stream, so one that is no longer there is deleted, as is one never registered. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (!AwsArnUtils.isArn(physicalId)) {
            return;
        }
        CfnDeletes.safeDelete("Kinesis stream consumer", physicalId, () -> {
            KinesisConsumer consumer = kinesis.describeStreamConsumer(null, null, physicalId, region);
            kinesis.deregisterStreamConsumer(null, null, consumer.getConsumerArn(), region);
        }, "ResourceNotFoundException");
    }
}

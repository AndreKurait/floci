package io.floci.aws.services.guardduty;

import io.floci.aws.core.common.TagHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * {@link TagHandler} implementation for GuardDuty.
 *
 * <p>ARN format: {@code arn:aws:guardduty:<region>:<account>:detector/<detectorId>}. GuardDuty's
 * tag wire shape matches every {@code TagHandler} default: a {@code tags} map in the body and a
 * {@code tagKeys} query parameter on untag.
 */
@ApplicationScoped
public class GuardDutyTagHandler implements TagHandler {

    private final GuardDutyService service;

    @Inject
    public GuardDutyTagHandler(GuardDutyService service) {
        this.service = service;
    }

    @Override
    public String serviceKey() {
        return "guardduty";
    }

    /** {@code tags} is a map of strings, so a null in it is refused, as a create refuses it. */
    @Override
    public void checkTagRequest(String arn, JsonNode request) {
        if (request.path("tags").valueStream().anyMatch(JsonNode::isNull)) {
            throw GuardDutyService.badRequest("tags contains a non-string value.");
        }
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return service.listTags(arn);
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        service.tagResource(arn, tags);
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        service.untagResource(arn, tagKeys);
    }
}

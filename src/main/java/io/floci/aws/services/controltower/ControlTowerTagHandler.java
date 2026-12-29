package io.floci.aws.services.controltower;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.TagHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/**
 * {@link TagHandler} implementation for Control Tower landing zones, enabled baselines and enabled controls.
 *
 * <p>ARN formats: {@code arn:<partition>:controltower:<region>:<account>:landingzone/<id>}, {@code enabledbaseline/<id>}
 * and {@code enabledcontrol/<id>}. The wire shape matches the {@code TagHandler} defaults. Validation is strict because the model requires
 * {@code tags} on TagResource and {@code tagKeys} on UntagResource. Resources are looked up in the
 * caller's account and Region, so an ARN naming another one is not found.
 */
@ApplicationScoped
public class ControlTowerTagHandler implements TagHandler {

    private static final List<ControlTowerResourceType> TAGGED = List.of(ControlTowerResourceType.LANDING_ZONE,
            ControlTowerResourceType.ENABLED_BASELINE, ControlTowerResourceType.ENABLED_CONTROL);

    private final ControlTowerService landingZones;
    private final ControlTowerControlService controls;
    private final RequestContext requestContext;

    @Inject
    public ControlTowerTagHandler(ControlTowerService landingZones, ControlTowerControlService controls,
                                  RequestContext requestContext) {
        this.landingZones = landingZones;
        this.controls = controls;
        this.requestContext = requestContext;
    }

    @Override
    public String serviceKey() {
        return "controltower";
    }

    @Override
    public String malformedArnMessage(String value) {
        return BAD_ARN_SYNTAX;
    }

    @Override
    public boolean strictTagValidation() {
        return true;
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return switch (type(arn)) {
            case LANDING_ZONE -> landingZones.listLandingZoneTags(requestContext.getAccountId(), region, arn);
            case ENABLED_BASELINE -> landingZones.listEnabledBaselineTags(requestContext.getAccountId(), region, arn);
            default -> controls.listTags(region, arn);
        };
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        switch (type(arn)) {
            case LANDING_ZONE -> landingZones.tagLandingZone(requestContext.getAccountId(), region, arn, tags);
            case ENABLED_BASELINE -> landingZones.tagEnabledBaseline(requestContext.getAccountId(), region, arn, tags);
            default -> controls.tagResource(region, arn, tags);
        }
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        switch (type(arn)) {
            case LANDING_ZONE -> landingZones.untagLandingZone(requestContext.getAccountId(), region, arn, tagKeys);
            case ENABLED_BASELINE ->
                    landingZones.untagEnabledBaseline(requestContext.getAccountId(), region, arn, tagKeys);
            default -> controls.untagResource(region, arn, tagKeys);
        }
    }

    /** The type of the resource {@code arn} names, one of the three that take tags. */
    private static ControlTowerResourceType type(String arn) {
        String resource = AwsArnUtils.parse(arn).resource();
        return TAGGED.stream()
                .filter(type -> resource.startsWith(type.prefix()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "The requested resource does not exist: " + arn, 404));
    }
}

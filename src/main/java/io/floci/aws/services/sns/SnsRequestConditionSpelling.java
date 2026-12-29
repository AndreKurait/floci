package io.floci.aws.services.sns;

import io.floci.aws.core.common.RequestConditionSpelling;
import jakarta.enterprise.context.ApplicationScoped;

/** The protocol of a Subscribe request as the subscription gets it, which {@code sns:Protocol} is compared with. */
@ApplicationScoped
public class SnsRequestConditionSpelling implements RequestConditionSpelling {

    @Override
    public String namespace() {
        return "sns";
    }

    @Override
    public String spell(String shape, String value) {
        return "protocol".equals(shape) ? SnsSubscriptionChecks.protocol(value) : value;
    }
}

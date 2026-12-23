package io.floci.aws.services.ec2;

import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService;

import java.util.Optional;

/** Lets a test of a service that launches instances see whom {@link Ec2Service} is called for. */
public final class EbsKeyUsers {

    private EbsKeyUsers() {
    }

    public static Optional<Caller> current(IamService iam) {
        return EbsKeyUser.current().caller(iam);
    }
}

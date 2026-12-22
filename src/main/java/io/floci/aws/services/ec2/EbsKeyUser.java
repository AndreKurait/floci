package io.floci.aws.services.ec2;

import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService;

import java.util.Optional;
import java.util.function.Function;

/**
 * Who the AWS KMS requests Amazon EC2 makes for an encrypted EBS volume are made as: the caller of the request that
 * makes, attaches or copies it, or the role a service launches the instance as. Whoever calls {@link Ec2Service} for
 * someone says so with {@link #enter}; a call that says nothing is made as nobody, which IAM enforcement refuses.
 */
public final class EbsKeyUser {

    private static final EbsKeyUser NOBODY = of(Caller.signer(null));
    private static final EbsKeyUser UNCHECKED = new EbsKeyUser(iam -> Optional.empty());
    private static final ThreadLocal<EbsKeyUser> CURRENT = new ThreadLocal<>();

    private final Function<IamService, Optional<Caller>> caller;

    private EbsKeyUser(Function<IamService, Optional<Caller>> caller) {
        this.caller = caller;
    }

    public static EbsKeyUser of(Caller caller) {
        return new EbsKeyUser(iam -> Optional.of(caller));
    }

    /**
     * The service-linked role {@code service}, a principal, launches instances as, made when it is first needed as AWS
     * makes it: "Amazon EC2 will create the role again if you request Spot Instances".
     */
    public static EbsKeyUser serviceLinkedRole(String service) {
        return new EbsKeyUser(iam -> Optional.of(
                Caller.role(iam.ensureServiceLinkedRole(service, null, null).getArn())));
    }

    /** For a caller none of whose requests is checked: only the key itself has to be usable. */
    public static EbsKeyUser unchecked() {
        return UNCHECKED;
    }

    /** A stretch of the thread's work for one user. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    /** Has the volumes this thread makes, attaches and copies use their keys as this user until the scope is closed. */
    public Scope enter() {
        EbsKeyUser previous = CURRENT.get();
        CURRENT.set(this);
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    static EbsKeyUser current() {
        EbsKeyUser user = CURRENT.get();
        return user == null ? NOBODY : user;
    }

    /** Whom the requests are decided for; empty for {@link #unchecked}. */
    Optional<Caller> caller(IamService iam) {
        return caller.apply(iam);
    }
}

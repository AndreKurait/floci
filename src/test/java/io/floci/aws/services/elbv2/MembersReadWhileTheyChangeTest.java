package io.floci.aws.services.elbv2;

import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.elb.model.ClassicLoadBalancer;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Health checks, metrics and requests walk these lists while hosts come up and leave. Each has to be walked to its end,
 * whether it was made empty or read from storage, where a plain list ends the walk in
 * {@link java.util.ConcurrentModificationException}.
 */
class MembersReadWhileTheyChangeTest {

    @Test
    void theMembersOfAGroupAndOfLoadBalancersCanChangeUnderAReader() {
        AutoScalingGroup group = new AutoScalingGroup();
        changedUnderAReader(group.getInstances(), AsgInstance::new);
        group.setInstances(List.of(new AsgInstance(), new AsgInstance()));
        changedUnderAReader(group.getInstances(), AsgInstance::new);

        ClassicLoadBalancer classic = new ClassicLoadBalancer();
        changedUnderAReader(classic.getInstanceIds(), () -> "i-1");
        classic.setInstanceIds(List.of("i-1", "i-2"));
        changedUnderAReader(classic.getInstanceIds(), () -> "i-3");

        TargetGroup targets = new TargetGroup();
        changedUnderAReader(targets.getTargets(), TargetDescription::new);
        targets.setTargets(List.of(new TargetDescription(), new TargetDescription()));
        changedUnderAReader(targets.getTargets(), TargetDescription::new);
        changedUnderAReader(targets.getLoadBalancerArns(), () -> "arn-1");
        targets.setLoadBalancerArns(List.of("arn-1", "arn-2"));
        changedUnderAReader(targets.getLoadBalancerArns(), () -> "arn-3");
    }

    private static <T> void changedUnderAReader(List<T> members, Supplier<T> another) {
        members.add(another.get());
        int before = members.size();
        int read = 0;
        for (T ignored : members) {
            members.add(another.get());
            read++;
        }
        assertEquals(before, read);
        assertEquals(before * 2, members.size());
    }
}

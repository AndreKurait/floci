"""For tests that tidy up behind a group deleted with its instances."""

import time


def wait_until_group_is_gone(autoscaling, name, timeout=60):
    """The group stays until its instances are terminated, and botocore has no waiter for Auto Scaling."""
    deadline = time.monotonic() + timeout
    while groups := autoscaling.describe_auto_scaling_groups(AutoScalingGroupNames=[name])["AutoScalingGroups"]:
        assert time.monotonic() < deadline, groups
        time.sleep(0.2)

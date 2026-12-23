package io.floci.aws.services.transfer.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** The POSIX user, group and secondary groups a Transfer user takes on an Amazon EFS file system. */
@RegisterForReflection
public record PosixProfile(Long uid, Long gid, List<Long> secondaryGids) {
}

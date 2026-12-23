package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** One Kubernetes version of DescribeClusterVersions; dates are seconds since the epoch, absent where none is known. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ClusterVersionInformation(
        String clusterVersion,
        String clusterType,
        String defaultPlatformVersion,
        boolean defaultVersion,
        Long releaseDate,
        Long endOfStandardSupportDate,
        Long endOfExtendedSupportDate,
        String status,
        String versionStatus,
        String kubernetesPatchVersion
) {}

package io.floci.aws.services.ec2.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** What a resource planning pool divides the address space of: a VPC. */
@RegisterForReflection
public record IpamPoolSourceResource(String resourceId, String resourceType, String resourceRegion,
                                     String resourceOwner) {}

package io.floci.aws.services.elbv2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * One value of a client certificate a Network Load Balancer's listener admits: {@code field} names what of the
 * certificate it is compared with, {@code matchType} how.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record ClientCertificateIdentityFilter(String field, String action, String matchType, String value) {
}

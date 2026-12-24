package io.floci.aws.services.elbv2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** How a listener handles client certificates. All but {@code mode} is null where the mode is not {@code verify}. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MutualAuthentication(String mode, String trustStoreArn, Boolean ignoreClientCertificateExpiry,
                                   String advertiseTrustStoreCaNames,
                                   List<ClientCertificateIdentityFilter> clientCertificateIdentityFilters) {

    public static final String OFF = "off";
    public static final String PASSTHROUGH = "passthrough";
    public static final String VERIFY = "verify";
    public static final String ON = "on";

    public static MutualAuthentication of(String mode) {
        return new MutualAuthentication(mode, null, null, null, null);
    }

    /** Whether clients are asked for a certificate: in every mode but {@code off}, one Floci does not know included. */
    public boolean asksForCertificate() {
        return !OFF.equals(mode);
    }

    public boolean passesThrough() {
        return PASSTHROUGH.equals(mode);
    }

    public boolean ignoresExpiry() {
        return Boolean.TRUE.equals(ignoreClientCertificateExpiry);
    }

    public boolean advertisesCaNames() {
        return ON.equals(advertiseTrustStoreCaNames);
    }
}

package io.floci.aws.services.ec2;

import io.floci.aws.lifecycle.InfoContributor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;

/** Reports the native peer policy through the shared manifest's contributor interface. */
@ApplicationScoped
public class Ec2NativePeerInfoContributor implements InfoContributor {

    private final Ec2NativePeerDependencies dependencies;

    @Inject
    public Ec2NativePeerInfoContributor(Ec2NativePeerDependencies dependencies) {
        this.dependencies = dependencies;
    }

    @Override
    public Section section() {
        return Section.IDENTITY;
    }

    @Override
    public void contribute(Map<String, Object> body) {
        body.put("ec2_native_peer_dependencies", dependencies.attestation());
    }
}

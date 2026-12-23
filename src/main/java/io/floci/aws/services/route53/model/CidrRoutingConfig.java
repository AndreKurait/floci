package io.floci.aws.services.route53.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Objects;

/** The CIDR collection and location a CIDR routing record answers for. */
@RegisterForReflection
public class CidrRoutingConfig {

    private String collectionId;
    private String locationName;

    public CidrRoutingConfig() {}

    public String getCollectionId() { return collectionId; }
    public void setCollectionId(String collectionId) { this.collectionId = collectionId; }

    public String getLocationName() { return locationName; }
    public void setLocationName(String locationName) { this.locationName = locationName; }

    public boolean sameAs(CidrRoutingConfig other) {
        return other != null && Objects.equals(collectionId, other.collectionId)
                && Objects.equals(locationName, other.locationName);
    }
}

package io.floci.aws.services.route53.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Objects;

/** The location an AZ-affinity record answers for, such as an Availability Zone or a Region. */
@RegisterForReflection
public class AzAffinity {

    private String locationType;
    private String locationId;

    public AzAffinity() {}

    public AzAffinity(String locationType, String locationId) {
        this.locationType = locationType;
        this.locationId = locationId;
    }

    public String getLocationType() { return locationType; }
    public void setLocationType(String locationType) { this.locationType = locationType; }

    public String getLocationId() { return locationId; }
    public void setLocationId(String locationId) { this.locationId = locationId; }

    public boolean sameAs(AzAffinity other) {
        return other != null && Objects.equals(locationType, other.locationType)
                && Objects.equals(locationId, other.locationId);
    }
}

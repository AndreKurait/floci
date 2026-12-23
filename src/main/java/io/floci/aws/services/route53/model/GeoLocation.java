package io.floci.aws.services.route53.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Objects;

/** The place a geolocation record answers for: a continent, a country, or a subdivision of a country. */
@RegisterForReflection
public class GeoLocation {

    private String continentCode;
    private String countryCode;
    private String subdivisionCode;

    public GeoLocation() {}

    public String getContinentCode() { return continentCode; }
    public void setContinentCode(String continentCode) { this.continentCode = continentCode; }

    public String getCountryCode() { return countryCode; }
    public void setCountryCode(String countryCode) { this.countryCode = countryCode; }

    public String getSubdivisionCode() { return subdivisionCode; }
    public void setSubdivisionCode(String subdivisionCode) { this.subdivisionCode = subdivisionCode; }

    public boolean sameAs(GeoLocation other) {
        return other != null && Objects.equals(continentCode, other.continentCode)
                && Objects.equals(countryCode, other.countryCode)
                && Objects.equals(subdivisionCode, other.subdivisionCode);
    }
}

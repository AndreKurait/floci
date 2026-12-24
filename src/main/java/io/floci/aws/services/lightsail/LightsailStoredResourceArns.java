package io.floci.aws.services.lightsail;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * What IAM asks Lightsail of the resources a request names: the instance, disk, static IP or key pair a request names
 * by its name, whose ARN carries an id Lightsail mints ({@code Instance/${Id}}), which the request-resources table asks
 * the service to find, those of every type where the request says none (a tag call's {@code resourceName}); and the tags
 * it keeps on the resource an ARN names, which the table's resource-tag keys for the type take as their values
 * ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class LightsailStoredResourceArns implements StoredResourceArns {

    private final LightsailService lightsail;

    @Inject
    public LightsailStoredResourceArns(LightsailService lightsail) {
        this.lightsail = lightsail;
    }

    @Override
    public String namespace() {
        return "lightsail";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return names.size() == 1 ? lightsail.findArn(region, type, names.getFirst()) : Optional.empty();
    }

    @Override
    public List<String> through(String member, String value, String region) {
        return Stream.of(LightsailResourceType.values())
                .flatMap(type -> lightsail.findArn(region, type.typeName(), value).stream()).toList();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(lightsail.storedTags(arn));
    }
}

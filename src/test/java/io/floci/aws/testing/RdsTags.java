package io.floci.aws.testing;

import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.Map;
import java.util.stream.Collectors;

/** The tags of an RDS resource, for a test of a stack that declares them. */
public final class RdsTags {

    private RdsTags() {
    }

    /** The tags of {@code arn} without the {@code aws:} ones, which only AWS gives. */
    public static Map<String, String> declared(RdsClient rds, String arn) {
        return rds.listTagsForResource(request -> request.resourceName(arn)).tagList().stream()
                .filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }
}

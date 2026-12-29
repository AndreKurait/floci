package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.glue.model.Connection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Glue of the resources a request names: the lower case a database, a table or a function is stored in,
 * the tables and functions in the database a delete names, the registry a schema is made in when its request names
 * none, the tags of the resource an ARN names, and the connection a job names.
 */
@ApplicationScoped
public class GlueStoredResourceArns implements StoredResourceArns {

    private final GlueService glue;

    @Inject
    public GlueStoredResourceArns(GlueService glue) {
        this.glue = glue;
    }

    @Override
    public String namespace() {
        return "glue";
    }

    /** Glue mints no id into an ARN a request names by its name, so there is nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /** The registry {@code CreateSchema} uses for a request that names none, which it makes when there is none yet. */
    @Override
    public Optional<String> findDefault(String type, String region) {
        return "registry".equals(type) ? Optional.of(glue.defaultRegistryArn(region)) : Optional.empty();
    }

    /** The tables and functions in the database {@code DeleteDatabase} names by its {@code Name}. */
    @Override
    public List<String> through(String member, String value, String region) {
        return "Name".equals(member) ? glue.heldArns(value, region) : List.of();
    }

    @Override
    public Optional<String> spelled(String arn) {
        return Optional.of(GlueService.storedArn(arn));
    }

    /** The connection {@code arn} names, without its passwords: the network a job naming it runs in. */
    @Override
    public Optional<Object> heldRecord(String arn) {
        String resource = AwsArnUtils.parse(arn).resource();
        String connection = GlueResourceType.CONNECTION.prefix();
        return resource.startsWith(connection)
                ? glue.findConnection(resource.substring(connection.length())).map(Connection::withoutPassword)
                : Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return glue.storedTags(arn);
    }
}

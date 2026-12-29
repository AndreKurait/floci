package io.floci.aws.services.amplifygen3.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** A zip a deployment can be made of, and the presigned URL it is uploaded to. S3 knows whether it arrived. */
@JsonIgnoreProperties(ignoreUnknown = true)
@RegisterForReflection
public record Gen3SourceUpload(String id, String digest, String url, double createdAt, double expiresAt) {
}

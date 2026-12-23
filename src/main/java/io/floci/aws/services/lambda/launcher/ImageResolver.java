package io.floci.aws.services.lambda.launcher;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Map;

/**
 * Maps AWS Lambda runtime identifiers to ECR Public image URIs.
 * Custom image URIs (containing '/' or ':') are passed through unchanged.
 * The built-in images carry the multi-arch digest of their tag. The digest identifies the content
 * AWS published on {@code public.ecr.aws}, so it applies only to that registry: a different
 * {@code ecr-base-uri} (a mirror) gets the tag alone, and a {@code runtime-images} entry is used as given.
 */
@ApplicationScoped
public class ImageResolver {

    private static final String PINNED_BASE_URI = "public.ecr.aws"; // partition-literal: ECR Public's registry host, where AWS publishes the Lambda runtime images

    private static final Map<String, String> RUNTIME_TO_IMAGE = Map.ofEntries(
            Map.entry("java25", "java:25@sha256:024102c5f0913df8eb790d93e29af8287f3ad3676c31667df6a513e9fc3c73ef"),
            Map.entry("java21", "java:21@sha256:11fbda777b26755274f32528b4a76e7c964bca43c08a0131621e70ca058c8b7b"),
            Map.entry("java17.al2023", "java:17.al2023@sha256:00fb45274779c4a35c3e1e651871c7361e79af81757ffbb4df2c93cc98a00803"),
            Map.entry("java17", "java:17@sha256:8755e0e010aa033f05dc288d6cdc15cb5183d14e6d796b024a7aae928c2fecde"),
            Map.entry("java11.al2023", "java:11.al2023@sha256:295afe72588284966399595cf48c95f8dccc95faf8f46a166bf8320bd2845c7c"),
            Map.entry("java11", "java:11@sha256:5ef495dcf0bbd3d9dba1129a69c7f89ca7b02c25450e1b1c80055be803cde8ee"),
            Map.entry("java8.al2023", "java:8.al2023@sha256:710bf78513ded0d185896de7e9a7a72519acbec087e72a769b968146467a8b97"),
            Map.entry("java8.al2", "java:8.al2@sha256:35587dbf6eb979697a59c82ef8e329aa159f86535f68cc32c60a1dfe5086231c"),
            Map.entry("java8", "java:8@sha256:abba0e2396891b08e65798d838274152fb8d5b395a048ec3f8942f154f5c616b"),
            Map.entry("python3.15", "python:3.15@sha256:cb07232b2c06ad9e488d0f14b1837fc4c86151e5d5b6f215c7c0eecfa58c4811"),
            Map.entry("python3.14", "python:3.14@sha256:ac9733382b5be786342d4b61733b9ffac44c1d8868158137052ac542b20437f7"),
            Map.entry("python3.13", "python:3.13@sha256:52dd585ea7dcaf2f13d7fc3c8413472c9afac1747dd56177e37bdaa94852c23a"),
            Map.entry("python3.12", "python:3.12@sha256:ac81fb445707cc12a7779355c6665683dbe1b52df528b67d87965cce11726fc1"),
            Map.entry("python3.11", "python:3.11@sha256:0140f355eecd3de698dac44b989644e37ac1eb0638859eb1183f77763f6b2157"),
            Map.entry("python3.10", "python:3.10@sha256:7e9c0dfa2e3ff9ae725c6950787ad6b425df844d5f8ddfbf4221a39e5c2a01d1"),
            Map.entry("python3.9", "python:3.9@sha256:ed423f4168b793088d341d8bc1c5ae0ca26a56d04adfd2f3254aca8445aa34c4"),
            Map.entry("nodejs26.x", "nodejs:26@sha256:2d58cedb1f7e8006e034aafb31cc9321dedd3ebf8d9d35d47b0ace7a236a9136"),
            Map.entry("nodejs24.x", "nodejs:24@sha256:7614fb6a59bdd56e29b23f0fc05cf6a260e5553f7359ca38961e267d8aa01525"),
            Map.entry("nodejs22.x", "nodejs:22@sha256:18cfc8420afe1eab075764dbca56f9694fcd7ddbe717161db3ef581f65227fec"),
            Map.entry("nodejs20.x", "nodejs:20@sha256:a4440274d6f0fb4e6cb92cd5f2a97254efe6612f631d9974b197ecbd4a61fcab"),
            Map.entry("nodejs18.x", "nodejs:18@sha256:daf6a5c0a2b36153b94c91f3563e8ef89b3b19e4129963c6ccb07b8c5251f7ef"),
            Map.entry("nodejs16.x", "nodejs:16@sha256:6fdc77957531595540041e0da8b9ddd9b5e9ff1561f855df179ea1a3978d0e2c"),
            Map.entry("ruby4.0", "ruby:4.0@sha256:447f204098d530e530fd7f293e577bf080203797ac1d26d7a439ae93b7288334"),
            Map.entry("ruby3.4", "ruby:3.4@sha256:008fc0a84878dfc388153efa35bd4285059adea8ab37def1ce8be9929f835b43"),
            Map.entry("ruby3.3", "ruby:3.3@sha256:e7f7fe8b57c4bdc7926640398f03af5e866ab2b9eeb8ad9292dca4cd47111f75"),
            Map.entry("ruby3.2", "ruby:3.2@sha256:0a37e221cb12d35c0193632d1d1e11f39a668dbf33a78022f56db9c22175719a"),
            Map.entry("dotnet10", "dotnet:10@sha256:9b82f773449317c6d02ebc29e898a126b205c6de18f87540b9f8c051354b3b33"),
            Map.entry("dotnet9", "dotnet:9@sha256:7d9718b1762331c9c2f2c72c01af761a8f91cd214a5ee315cc1f4cb93cbb6332"),
            Map.entry("dotnet8", "dotnet:8@sha256:e3d227d43c61349381826f0ca57f9f76fa16252542439e99dd476366ad6e7310"),
            Map.entry("dotnet6", "dotnet:6@sha256:c48000be860898f1a1c5bbffc1801673927942fd516f14fee458167ebe1dfa02"),
            Map.entry("go1.x", "go:1@sha256:b4b00b112aeae7fe81b70c308374b342125a96a9ca2a916f38dd1f8bb737378f"),
            Map.entry("provided.al2023", "provided:al2023@sha256:a1413faebf7e769ee4f70e8dbb1ba45a2902add1362b230086bb3b1a6d2821fb"),
            Map.entry("provided.al2", "provided:al2@sha256:d1436c15a970d8568e681df168ce1e3c5c2e7f8f8c025496b6c5f5a8a80284cb"),
            Map.entry("provided", "provided:latest@sha256:a1413faebf7e769ee4f70e8dbb1ba45a2902add1362b230086bb3b1a6d2821fb")
    );

    private final String baseUri;
    private final Map<String, String> runtimeImages;

    public ImageResolver(EmulatorConfig config) {
        this.baseUri = config.services().lambda().ecrBaseUri();
        this.runtimeImages = config.services().lambda().runtimeImages();
    }

    public String resolve(String runtime) {
        return resolve(runtime, null);
    }

    /** A platform-specific override precedes the runtime-wide image when a launcher selects a platform. */
    public String resolve(String runtime, String platform) {
        if (runtime == null || runtime.isBlank()) {
            throw new AwsException("InvalidParameterValueException", "Runtime is required", 400);
        }
        // Custom image URI passthrough
        if (runtime.contains("/") || runtime.contains(":")) {
            return runtime;
        }
        String image = RUNTIME_TO_IMAGE.get(runtime);
        if (image == null) {
            throw new AwsException("InvalidParameterValueException",
                    "The runtime parameter " + runtime + " is not supported.", 400);
        }
        if (runtimeImages != null) {
            if (platform != null) {
                String override = runtimeImages.get(runtime + "." + platform.replace('/', '.'));
                if (override != null) {
                    return override;
                }
            }
            if (runtimeImages.containsKey(runtime)) {
                return runtimeImages.get(runtime);
            }
        }
        return baseUri + "/lambda/" + (PINNED_BASE_URI.equals(baseUri) ? image : withoutDigest(image));
    }

    private static String withoutDigest(String image) {
        int digestStart = image.indexOf('@');
        return digestStart < 0 ? image : image.substring(0, digestStart);
    }
}

package io.floci.aws.config;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.TestImages;
import io.smallrye.config.WithDefault;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every container image Floci starts by default names an exact version and the digest of that tag's
 * multi-architecture index: {@code <name>:<tag>@sha256:<64 hex>}. {@code ImageCacheService} never
 * pulls a tag it already has again, so a moving tag such as {@code latest} or {@code 2022-latest}, or
 * no tag at all (which Docker reads as {@code latest}), leaves each machine on whatever the tag
 * pointed to at its first pull. An exact tag alone is not enough either: a publisher can move it, and
 * a machine that pulled it earlier keeps the old build. The scans cover the image keys of both
 * {@code application.yml} files, the {@code @WithDefault} values of {@link EmulatorConfig}, every
 * image-shaped string literal in {@code src/main/java} and the EC2 image catalog. An image a user
 * sets is used as given and is not checked.
 *
 * <p>What stays without a digest is listed with its reason: images Floci builds locally, templates
 * whose version the request or the release label picks at run time, and the one catalog image the
 * AMI tool produces. A new image that is none of these fails here until it is pinned.
 */
class ImageDefaultsPinnedTest {

    private static final List<Path> CONFIGS = List.of(
            Path.of("src/main/resources/application.yml"),
            Path.of("src/test/resources/application.yml"));
    private static final Path MAIN_SOURCES = Path.of("src/main/java");
    private static final Path EC2_IMAGE_CATALOG = Path.of("src/main/resources/ec2/image-catalog.yaml");

    private static final Pattern IMAGE_REFERENCE = Pattern.compile("[a-z0-9][a-z0-9._/:@%-]*");
    private static final Pattern MOVING_TAG = Pattern.compile("(^|[-_.])latest($|[-_.])");

    @Test
    void applicationYmlImageDefaultsNameAnExactVersion() throws IOException {
        List<String> moving = new ArrayList<>();
        for (Path config : CONFIGS) {
            collectMovingYamlImages(JacksonConfig.yamlMapper().readTree(config.toFile()), config.toString(), moving);
        }

        assertTrue(moving.isEmpty(),
                "Image defaults must name an exact version, not a moving tag or no tag: " + moving);
    }

    @Test
    void withDefaultImageDefaultsNameAnExactVersion() {
        List<String> moving = new ArrayList<>();
        collectMovingAnnotatedImages(EmulatorConfig.class, moving);

        assertTrue(moving.isEmpty(),
                "@WithDefault images must name an exact version, not a moving tag or no tag: " + moving);
    }

    @Test
    void movingTagDetectionCoversTheLatestVariants() {
        for (String image : List.of("redpandadata/redpanda:latest", "mcr.microsoft.com/mssql/server:2022-latest",
                "container-registry.oracle.com/database/free:latest-26ai", "example/image:LATEST")) {
            assertTrue(isUnpinned(image), image);
        }
        for (String image : List.of("redpandadata/redpanda:v26.3.1", "rancher/k3s:v1.34.1-k3s1",
                "mcr.microsoft.com/mssql/server:2022-CU28-ubuntu-22.04", "registry.example.com:5000/latest-tools:1.0",
                "trinodb/trino:%s")) {
            assertFalse(isUnpinned(image), image);
        }
    }

    @Test
    void untaggedImagesCountAsMovingAndDigestsAsPinned() {
        for (String image : List.of("redpandadata/redpanda", "alpine/socat", "busybox",
                "registry.example.com:5000/tools", "registry.example.com:5000/team/tools")) {
            assertTrue(isUnpinned(image), image);
        }
        String digest = "@sha256:c95c67c1b486a8a5bc8c2a8cdc1b1c4d6ae77a8f4f8a6d9e2c1a2b3c4d5e6f70";
        for (String image : List.of("registry.example.com:5000/tools:1.0", "alpine/socat" + digest,
                "registry.example.com:5000/tools:1.0" + digest)) {
            assertFalse(isUnpinned(image), image);
        }
    }

    private static void collectMovingYamlImages(JsonNode node, String path, List<String> moving) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String fieldPath = path + " -> " + field.getKey();
                JsonNode value = field.getValue();
                if (value.isString() && isImageKey(field.getKey()) && isUnpinned(value.asString())) {
                    moving.add(fieldPath + " = " + value.asString());
                }
                collectMovingYamlImages(value, fieldPath, moving);
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                collectMovingYamlImages(element, path, moving);
            }
        }
    }

    private static void collectMovingAnnotatedImages(Class<?> type, List<String> moving) {
        for (Method method : type.getDeclaredMethods()) {
            WithDefault fallback = method.getAnnotation(WithDefault.class);
            if (fallback != null && isImageKey(method.getName()) && isUnpinned(fallback.value())) {
                moving.add(type.getName() + "#" + method.getName() + " = " + fallback.value());
            }
        }
        for (Class<?> nested : type.getDeclaredClasses()) {
            collectMovingAnnotatedImages(nested, moving);
        }
    }

    private static final Pattern LOCAL_IMAGE = Pattern.compile(":local$");
    private static final Pattern TAG_AND_DIGEST = Pattern.compile(
            "[a-z0-9][a-z0-9._-]*(:[0-9]+)?(/[a-z0-9._-]+)*:[A-Za-z0-9_][A-Za-z0-9._-]*@sha256:[0-9a-f]{64}");

    /**
     * A quoted {@code <repository>:<version-like tag>} in Java source, with the digest when there is
     * one. The tag starts like a version, or is {@code latest}, {@code stable} or a {@code %s}
     * template, so {@code "ec2:RunInstances"} and {@code "12:30"} are not read as images.
     */
    private static final Pattern IMAGE_LITERAL = Pattern.compile(
            "\"((?:[a-z0-9%][a-z0-9.%-]*(?::[0-9]+)?/)+[a-z0-9%][a-z0-9._%-]*|[a-z][a-z0-9._-]*)"
                    + ":((?:v?[0-9]|latest|stable|%s)[A-Za-z0-9._%-]*)(@sha256:[0-9a-f]{64})?\"");

    private static final Pattern CATALOG_IMAGE = Pattern.compile(
            "\\s*(?:- )?(?:default)?[dD]ockerImage:\\s*\"?([^\"\\s#]+)\"?\\s*");

    /** References that start a container and have no digest to name, each with the reason. */
    private static final Map<String, String> FLOATING_BY_DESIGN = Map.ofEntries(
            Map.entry("trinodb/trino:%s", "the tag is the Trino version the cluster asks for"),
            Map.entry("prestodb/presto:%s", "the tag is the Presto version the cluster asks for"),
            Map.entry("gethue/hue:%s", "the tag is the Hue version of the cluster's EMR release"),
            Map.entry("jupyter/scipy-notebook:hub-%s", "the tag is the JupyterHub version of the cluster's EMR release"),
            Map.entry("apache/airflow:%s-%s", "the tag joins the Airflow and Python versions the environment names"),
            Map.entry("public.ecr.aws/emr-on-eks/flink/%s-flink:latest",
                    "AWS publishes one repository per EMR release label, the release comes from the request"),
            Map.entry("public.ecr.aws/emr-serverless/spark/%s:latest",
                    "AWS publishes one repository per EMR release label, the release comes from the request"),
            Map.entry("public.ecr.aws/emr-serverless/spark4/%s:latest",
                    "AWS publishes one repository per EMR release label, the release comes from the request"),
            Map.entry("public.ecr.aws/emr-serverless/hive/%s:latest",
                    "AWS publishes one repository per EMR release label, the release comes from the request"),
            Map.entry("floci/ami-ubuntu:24.04-arm64",
                    "the AMI tool produces this image locally, it is not published with a digest"));

    /** Quoted strings in {@code src/main/java} that look like an image reference and are not one. */
    private static final Map<String, String> LITERALS_THAT_ARE_NOT_IMAGES = Map.ofEntries(
            Map.entry("rsa:2048", "an openssl key specification"),
            Map.entry("ubuntu:24.04", "a spelling the AMI tool refuses as a guest image source"),
            Map.entry("library/ubuntu:24.04", "a spelling the AMI tool refuses as a guest image source"),
            Map.entry("docker.io/ubuntu:24.04", "a spelling the AMI tool refuses as a guest image source"),
            Map.entry("docker.io/library/ubuntu:24.04", "a spelling the AMI tool refuses as a guest image source"),
            Map.entry("public.ecr.aws/docker/library/ubuntu:24.04",
                    "a spelling the AMI tool refuses as a guest image source"));

    /** CodeBuild's curated image names are API data a build project lists, never pulled. */
    private static final String CODEBUILD_CURATED_PREFIX = "aws/codebuild/";

    @Test
    void applicationYmlImageDefaultsCarryADigest() throws IOException {
        List<String> floating = new ArrayList<>();
        for (Path config : CONFIGS) {
            collectFloatingYamlImages(JacksonConfig.yamlMapper().readTree(config.toFile()), config.toString(), floating);
        }

        assertTrue(floating.isEmpty(),
                "Image defaults must be <name>:<tag>@sha256:<digest>, not a tag alone: " + floating);
    }

    @Test
    void withDefaultImageDefaultsCarryADigest() {
        List<String> floating = new ArrayList<>();
        collectFloatingAnnotatedImages(EmulatorConfig.class, floating);

        assertTrue(floating.isEmpty(),
                "@WithDefault images must be <name>:<tag>@sha256:<digest>, not a tag alone: " + floating);
    }

    @Test
    void mainSourceImageLiteralsCarryADigest() throws IOException {
        List<String> floating = new ArrayList<>();
        for (Path source : mainJavaSources()) {
            collectFloatingLiterals(source, floating);
        }

        assertTrue(floating.isEmpty(),
                "An image named in src/main/java must be <name>:<tag>@sha256:<digest>. Pin it, or if it is not an"
                        + " image Floci starts add it to LITERALS_THAT_ARE_NOT_IMAGES with a reason: " + floating);
    }

    @Test
    void ec2ImageCatalogImagesCarryADigest() throws IOException {
        List<String> floating = new ArrayList<>();
        int images = 0;
        for (String line : Files.readAllLines(EC2_IMAGE_CATALOG)) {
            Matcher entry = CATALOG_IMAGE.matcher(line);
            if (entry.matches()) {
                images++;
                if (isFloating(entry.group(1))) {
                    floating.add(entry.group(1));
                }
            }
        }

        assertTrue(images > 30, "The catalog scan found only " + images + " images");
        assertTrue(floating.isEmpty(),
                "Catalog images must be <name>:<tag>@sha256:<digest>, not a tag alone: " + floating);
    }

    @Test
    void everyDocumentedExceptionIsStillInTheSources() throws IOException {
        StringBuilder text = new StringBuilder(Files.readString(EC2_IMAGE_CATALOG));
        for (Path source : mainJavaSources()) {
            text.append(Files.readString(source));
        }
        List<String> stale = new ArrayList<>();
        for (String image : FLOATING_BY_DESIGN.keySet()) {
            if (!text.toString().contains(image)) {
                stale.add(image);
            }
        }
        for (String literal : LITERALS_THAT_ARE_NOT_IMAGES.keySet()) {
            if (!text.toString().contains(literal)) {
                stale.add(literal);
            }
        }

        assertTrue(stale.isEmpty(), "Remove the exception, nothing names it any more: " + stale);
    }

    @Test
    void referencesWithoutADigestAreFlaggedWhateverTheirTag() {
        for (String image : List.of("redpandadata/redpanda:latest", "mcr.microsoft.com/mssql/server:2022-latest",
                "container-registry.oracle.com/database/free:latest-26ai", "example/image:LATEST",
                "redpandadata/redpanda:v26.3.1", "rancher/k3s:v1.34.1-k3s1",
                "mcr.microsoft.com/mssql/server:2022-CU28-ubuntu-22.04", "registry.example.com:5000/latest-tools:1.0",
                "trinodb/trino:%s-extra", "redpandadata/redpanda", "alpine/socat", "busybox",
                "registry.example.com:5000/tools", "registry.example.com:5000/team/tools")) {
            assertTrue(isFloating(image), image);
        }
    }

    @Test
    void digestPinnedLocalAndDocumentedReferencesAreNotFlagged() {
        String digest = "@sha256:" + "a".repeat(64);
        for (String image : List.of("registry.example.com:5000/tools:1.0" + digest, "alpine/socat:1.8.0.3" + digest,
                "busybox:1.37" + digest, "floci/network-helper:local", "floci/eks-auto-mode-ebs-csi:local",
                "trinodb/trino:%s", "floci/ami-ubuntu:24.04-arm64", "", "${FLOCI_EXAMPLE_IMAGE:redis:7}")) {
            assertFalse(isFloating(image), image);
        }
    }

    @Test
    void imageLiteralPatternFindsTaggedReferencesAndSkipsOtherStrings() {
        for (String literal : List.of("\"redis:7\"", "\"busybox:stable\"", "\"example/tools:latest\"",
                "\"public.ecr.aws/lambda/python:3.11\"", "\"trinodb/trino:%s\"", "\"registry:5000\"")) {
            assertTrue(IMAGE_LITERAL.matcher(literal).find(), literal);
        }
        for (String literal : List.of("\"ec2:RunInstances\"", "\"arn:aws:s3:::bucket\"", "\"12:30\"", "\"redis\"",
                "\"a:b\"", "\"example/tools\"")) {
            assertFalse(IMAGE_LITERAL.matcher(literal).find(), literal);
        }
        Matcher pinned = IMAGE_LITERAL.matcher("\"alpine/socat:1.8.0.3@sha256:" + "b".repeat(64) + "\"");
        assertTrue(pinned.find());
        assertEquals("alpine/socat", pinned.group(1));
        assertEquals("1.8.0.3", pinned.group(2));
        assertEquals("@sha256:" + "b".repeat(64), pinned.group(3));
    }

    /**
     * The ECR backing registry keeps its {@code registry:2} tag and adds the digest of the tag's
     * multi-architecture index. A bare {@code registry:2} names a tag that a machine with an old
     * cached copy keeps running: an old registry build reads query strings differently, which
     * changes how ECR access checks behave. {@code ImageCacheService} reuses a local image only when
     * its digests include the one in the reference, whichever repository name it was pulled under, so
     * the pin also keeps the CI prefetch and Floci on one image. Where no registry answers, it falls
     * back to the local image of the tag, with a warning.
     */
    @Test
    void ecrRegistryDefaultKeepsItsTagAndPinsAnImageDigest() throws Exception {
        JsonNode config = JacksonConfig.yamlMapper().readTree(CONFIGS.get(0).toFile());
        String effective = config.path("floci").path("services").path("ecr").path("registry-image").asString();
        String fallback = EmulatorConfig.EcrServiceConfig.class.getMethod("registryImage")
                .getAnnotation(WithDefault.class).value();

        assertTrue(TAG_AND_DIGEST.matcher(effective).matches(),
                "floci.services.ecr.registry-image in application.yml must be <name>:<tag>@sha256:<64 hex>: " + effective);
        assertTrue(TAG_AND_DIGEST.matcher(fallback).matches(),
                "EcrServiceConfig#registryImage @WithDefault must be <name>:<tag>@sha256:<64 hex>: " + fallback);
        assertEquals(effective, fallback, "application.yml and the @WithDefault must name the same image");
        assertTrue(effective.startsWith("registry:2@sha256:"), "The registry:2 tag stays in the reference: " + effective);
        assertEquals(effective, TestImages.REGISTRY,
                "TestImages.REGISTRY must be the image the default starts, so the Docker tests and the prefetch use it");
    }

    @Test
    void tagAndDigestPatternRejectsATagOnlyOrDigestOnlyReference() {
        String digest = "@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373";
        assertTrue(TAG_AND_DIGEST.matcher("registry:2" + digest).matches());
        assertTrue(TAG_AND_DIGEST.matcher("registry.example.com:5000/team/tools:1.0" + digest).matches());
        for (String image : List.of("registry:2", "registry" + digest, "registry:2@sha256:abc",
                "registry:2@sha256:" + "A".repeat(64), "registry:2@sha512:" + "a".repeat(64),
                "registry.example.com:5000/tools" + digest)) {
            assertFalse(TAG_AND_DIGEST.matcher(image).matches(), image);
        }
    }

    private static List<Path> mainJavaSources() throws IOException {
        try (Stream<Path> sources = Files.walk(MAIN_SOURCES)) {
            return sources.filter(source -> source.toString().endsWith(".java")).sorted().toList();
        }
    }

    private static void collectFloatingLiterals(Path source, List<String> floating) throws IOException {
        List<String> lines = Files.readAllLines(source);
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            String trimmed = line.trim();
            if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")) {
                continue;
            }
            Matcher literal = IMAGE_LITERAL.matcher(line);
            while (literal.find()) {
                String image = literal.group(1) + ":" + literal.group(2);
                if (literal.group(3) == null && !isNotAnImage(image) && isFloating(image)) {
                    floating.add(source + ":" + (index + 1) + " = " + image);
                }
            }
        }
    }

    private static void collectFloatingYamlImages(JsonNode node, String path, List<String> floating) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String fieldPath = path + " -> " + field.getKey();
                JsonNode value = field.getValue();
                if (value.isString() && isImageKey(field.getKey()) && isFloating(value.asString())) {
                    floating.add(fieldPath + " = " + value.asString());
                }
                collectFloatingYamlImages(value, fieldPath, floating);
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                collectFloatingYamlImages(element, path, floating);
            }
        }
    }

    private static void collectFloatingAnnotatedImages(Class<?> type, List<String> floating) {
        for (Method method : type.getDeclaredMethods()) {
            WithDefault fallback = method.getAnnotation(WithDefault.class);
            if (fallback != null && isImageKey(method.getName()) && isFloating(fallback.value())) {
                floating.add(type.getName() + "#" + method.getName() + " = " + fallback.value());
            }
        }
        for (Class<?> nested : type.getDeclaredClasses()) {
            collectFloatingAnnotatedImages(nested, floating);
        }
    }

    // Keys that hold an image reference: "socat-image", "defaultImage", "image-version". Not
    // "image-pull-behavior" or "prefer-local-images", whose values are settings, not images.
    private static boolean isImageKey(String key) {
        String normalized = key.replace("-", "").toLowerCase(Locale.ROOT);
        return normalized.endsWith("image") || normalized.endsWith("imageversion");
    }

    private static boolean isUnpinned(String image) {
        String value = image.trim().replace("\"", "");
        if (!IMAGE_REFERENCE.matcher(value.toLowerCase(Locale.ROOT)).matches()) {
            return false;
        }
        if (value.contains("@sha256:")) {
            return false;
        }
        // A colon before the last slash is a registry port (host:5000/img), not a tag.
        int lastSlash = value.lastIndexOf('/');
        int tagStart = value.indexOf(':', lastSlash + 1);
        if (tagStart < 0) {
            return true;
        }
        String tag = value.substring(tagStart + 1).toLowerCase(Locale.ROOT);
        return MOVING_TAG.matcher(tag).find();
    }

    private static boolean isNotAnImage(String literal) {
        return LITERALS_THAT_ARE_NOT_IMAGES.containsKey(literal)
                || literal.startsWith(CODEBUILD_CURATED_PREFIX)
                || literal.startsWith("localhost:");
    }

    // An image reference Floci would start that is not <name>:<tag>@sha256:<digest>: a tag alone,
    // however exact, or no tag. An image built locally (":local") and the documented exceptions are
    // not flagged; neither is a value that is not an image reference at all.
    private static boolean isFloating(String image) {
        String value = image.trim().replace("\"", "");
        if (!IMAGE_REFERENCE.matcher(value.toLowerCase(Locale.ROOT)).matches()) {
            return false;
        }
        if (LOCAL_IMAGE.matcher(value).find() || FLOATING_BY_DESIGN.containsKey(value)) {
            return false;
        }
        return !TAG_AND_DIGEST.matcher(value).matches();
    }
}

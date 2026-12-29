package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RandomPasswordGeneratorTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void defaultGenerates32Chars() {
        String password = RandomPasswordGenerator.generate(MAPPER.createObjectNode());
        assertThat(password, hasLength(32));
    }

    @Test
    void nullNodeGenerates32Chars() {
        String password = RandomPasswordGenerator.generate(null);
        assertThat(password, hasLength(32));
    }

    @Test
    void customLength() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("PasswordLength", 64);
        assertThat(RandomPasswordGenerator.generate(node), hasLength(64));
    }

    @Test
    void lengthOfOne_withRequireEachDisabled() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("PasswordLength", 1);
        node.put("RequireEachIncludedType", false);
        assertThat(RandomPasswordGenerator.generate(node), hasLength(1));
    }

    /** Four types are required of a password by default, the space not being one of them. */
    @Test
    void aLengthBelowTheRequiredTypesThrows() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("IncludeSpace", true);
        node.put("PasswordLength", 4);
        assertThat(RandomPasswordGenerator.generate(node), hasLength(4));
        node.put("PasswordLength", 3);
        assertRefused("InvalidParameterException", "Password length is too short based on the required types.", node);
    }

    @Test
    void aRequiredTypeWithoutACharacterThrows() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ExcludeCharacters", "0123456789");
        node.put("PasswordLength", 2);
        assertRefused("InvalidParameterException", "All characters of the desired type have been excluded.", node);
        node.put("RequireEachIncludedType", false);
        assertThat(RandomPasswordGenerator.generate(node), hasLength(2));
    }

    private static void assertRefused(String code, String message, ObjectNode node) {
        AwsException refused = assertThrows(AwsException.class, () -> RandomPasswordGenerator.generate(node));
        assertThat(refused.getErrorCode(), is(code));
        assertThat(refused.getMessage(), is(message));
    }

    @Test
    void lengthAbove4096Throws() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("PasswordLength", 4097);
        assertThrows(AwsException.class, () -> RandomPasswordGenerator.generate(node));
    }

    @Test
    void lengthZeroThrows() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("PasswordLength", 0);
        assertThrows(AwsException.class, () -> RandomPasswordGenerator.generate(node));
    }

    @Test
    void negativeLengthThrows() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("PasswordLength", -5);
        assertThrows(AwsException.class, () -> RandomPasswordGenerator.generate(node));
    }

    @Test
    void excludeLowercase() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ExcludeLowercase", true);
        node.put("PasswordLength", 100);
        assertThat(RandomPasswordGenerator.generate(node), not(matchesPattern(".*[a-z].*")));
    }

    @Test
    void excludeUppercase() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ExcludeUppercase", true);
        node.put("PasswordLength", 100);
        assertThat(RandomPasswordGenerator.generate(node), not(matchesPattern(".*[A-Z].*")));
    }

    @Test
    void excludeNumbers() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ExcludeNumbers", true);
        node.put("PasswordLength", 100);
        assertThat(RandomPasswordGenerator.generate(node), not(matchesPattern(".*[0-9].*")));
    }

    @Test
    void excludePunctuation() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ExcludePunctuation", true);
        node.put("PasswordLength", 100);
        assertThat(RandomPasswordGenerator.generate(node),
                not(matchesPattern(".*[!\"#$%&'()*+,\\-./:;<=>?@\\[\\\\\\]^_`{|}~].*")));
    }

    @Test
    void includeSpace() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("IncludeSpace", true);
        node.put("ExcludeLowercase", true);
        node.put("ExcludeUppercase", true);
        node.put("ExcludeNumbers", true);
        node.put("ExcludeCharacters", "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}");
        node.put("PasswordLength", 100);
        assertThat(RandomPasswordGenerator.generate(node), matchesPattern("[~ ]*~[~ ]*"));
    }

    @Test
    void theSpaceAloneIsNoSelection() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("IncludeSpace", true);
        node.put("ExcludeLowercase", true);
        node.put("ExcludeUppercase", true);
        node.put("ExcludeNumbers", true);
        node.put("ExcludePunctuation", true);
        assertRefused("InvalidRequestException", "All characters have been excluded from selection.", node);
    }

    @Test
    void excludeCharacters() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ExcludeCharacters", "abcABC123");
        node.put("PasswordLength", 100);
        String password = RandomPasswordGenerator.generate(node);
        assertThat(password, not(matchesPattern(".*[abcABC123].*")));
    }

    @Test
    void requireEachIncludedTypeDefaultTrue() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("PasswordLength", 100);
        String password = RandomPasswordGenerator.generate(node);
        assertThat(password, matchesPattern(".*[a-z].*"));
        assertThat(password, matchesPattern(".*[A-Z].*"));
        assertThat(password, matchesPattern(".*[0-9].*"));
    }

    @Test
    void requireEachIncludedTypeFalse() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ExcludeLowercase", true);
        node.put("ExcludeUppercase", true);
        node.put("ExcludePunctuation", true);
        node.put("RequireEachIncludedType", false);
        node.put("PasswordLength", 32);
        assertThat(RandomPasswordGenerator.generate(node), matchesPattern("[0-9]+"));
    }

    @Test
    void emptyCharsetThrows() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ExcludeLowercase", true);
        node.put("ExcludeUppercase", true);
        node.put("ExcludeNumbers", true);
        node.put("ExcludePunctuation", true);
        assertRefused("InvalidRequestException", "All characters have been excluded from selection.", node);
    }

    @Test
    void maxLength4096Works() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("PasswordLength", 4096);
        assertThat(RandomPasswordGenerator.generate(node), hasLength(4096));
    }

    @Test
    void excludeAllButDigitsWithExcludeCharacters() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ExcludeLowercase", true);
        node.put("ExcludeUppercase", true);
        node.put("ExcludePunctuation", true);
        node.put("ExcludeCharacters", "02468");
        node.put("PasswordLength", 20);
        // Only odd digits should remain: 1, 3, 5, 7, 9
        assertThat(RandomPasswordGenerator.generate(node), matchesPattern("[13579]+"));
    }
}

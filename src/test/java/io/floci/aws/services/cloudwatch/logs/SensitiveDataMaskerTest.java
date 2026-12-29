package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.DataProtectionPolicies;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a data protection policy masks in a log event. */
class SensitiveDataMaskerTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "EmailAddress | from jane.doe@example.com, twice | from ********************, twice",
            "EmailAddress | jane at example.com | jane at example.com",
            "IpAddress | 10.1.2.3 -> [2001:db8::1] ::1 | ******** -> [***********] ***",
            "IpAddress | arn:aws:s3:::abc at 12:34:56, v1.2.3 | arn:aws:s3:::abc at 12:34:56, v1.2.3",
            "CreditCardNumber | card 4539148803436467 | card ****************",
            "CreditCardNumber | cardNumber=4539-1488-0343-6467; | cardNumber=*******************;",
            "CreditCardNumber | 4539148803436467 is the card | **************** is the card",
            "CreditCardNumber | order 4539148803436467 | order 4539148803436467",
            "CreditCardNumber | card 4539148803436468 | card 4539148803436468",
            "CreditCardNumber | card 4111111111111111 | card 4111111111111111",
            "CreditCardNumber | card 45391488034364670000001 | card 45391488034364670000001",
            "BankAccountNumber-DE | IBAN: DE89 3704 0044 0532 0130 00 | IBAN: ***************************",
            "BankAccountNumber-DE | IBAN: DE88 3704 0044 0532 0130 00 | IBAN: DE88 3704 0044 0532 0130 00",
            "BankAccountNumber-GB | iban GB29NWBK60161331926819 | iban **********************",
            "Ssn-US | ssn 123-45-6789 | ssn ***********",
            "Ssn-US | SSN=123456789 | SSN=*********",
            "Ssn-US | assn 123-45-6789 | assn 123-45-6789",
            "PhoneNumber-US | call +1 415-555-2671 | call ***************",
            "PhoneNumber-US | phone_number: (415) 555-2671 | phone_number: **************",
            "PhoneNumber-US | id (415) 555-2671 | id (415) 555-2671",
            "Address | 1600 Pennsylvania Avenue, Washington | 1600 Pennsylvania Avenue, Washington"})
    void managedDataIsMaskedByItsForm(String identifier, String text, String masked) {
        assertEquals(masked, masker(DataProtectionPolicies.masking(identifier)).mask(text));
    }

    @Test
    void aKeywordCountsOnlyWithinThirtyCharacters() {
        SensitiveDataMasker masker = masker(DataProtectionPolicies.masking("Ssn-US"));
        assertEquals("ssn" + ".".repeat(30) + "*".repeat(11), masker.mask("ssn" + ".".repeat(30) + "123-45-6789"));
        assertEquals("ssn" + ".".repeat(31) + "123-45-6789", masker.mask("ssn" + ".".repeat(31) + "123-45-6789"));
        assertEquals("*".repeat(11) + ".".repeat(30) + "ssn", masker.mask("123-45-6789" + ".".repeat(30) + "ssn"));
        assertEquals("123-45-6789" + ".".repeat(31) + "ssn", masker.mask("123-45-6789" + ".".repeat(31) + "ssn"));
    }

    @Test
    void anAwsSecretKeyAndAPrivateKeyAreMasked() {
        assertEquals("aws_secret_access_key = " + "*".repeat(40), masker(DataProtectionPolicies.masking("AwsSecretKey"))
                .mask("aws_secret_access_key = " + "abcdefghij".repeat(4)));
        String key = "-----BEGIN RSA PRIVATE KEY-----\nMIIB+/=\n-----END RSA PRIVATE KEY-----";
        assertEquals("key " + "*".repeat(key.length()) + ".",
                masker(DataProtectionPolicies.masking("PkcsPrivateKey")).mask("key " + key + "."));
    }

    @Test
    void whatACustomExpressionFindsIsMaskedWhereverItIs() {
        SensitiveDataMasker masker = masker(DataProtectionPolicies.maskingCustom("EmployeeId", "EID-[0-9]{4}"));
        assertEquals("a******** b ********", masker.mask("aEID-1234 b EID-9876"));
        assertEquals("****56", masker(DataProtectionPolicies.maskingCustom("Start", "^[0-9]{4}")).mask("123456"));
        assertEquals("abc", masker(DataProtectionPolicies.maskingCustom("Nothing", "x*")).mask("abc"));
    }

    /** AWS's list of the characters of an expression leaves the colon out, but it is reported to be taken. */
    @Test
    void aCustomExpressionMayHaveAColon() {
        String policy = DataProtectionPolicies.maskingCustom("Badge", "Badge:\\\\s*[^\\\\s]+");
        DataProtectionPolicyDocument.requested(policy);
        assertEquals("a ************ b", masker(policy).mask("a Badge: 12345 b"));
    }

    @Test
    void severalPoliciesMaskTogether() {
        assertEquals("******* ********", SensitiveDataMasker.of(List.of(DataProtectionPolicies.masking("EmailAddress"),
                DataProtectionPolicies.masking("IpAddress"))).mask("a@b.com 10.0.0.1"));
        assertEquals("a@b.com", SensitiveDataMasker.of(List.of()).mask("a@b.com"));
    }

    /** One that an earlier version stored without reading it does not say what to mask. */
    @Test
    void aStoredPolicyThatIsNoneMasksTheWholeEvent() {
        assertEquals("*********", masker("{}").mask("some\ntext"));
    }

    private static SensitiveDataMasker masker(String policy) {
        return SensitiveDataMasker.of(List.of(policy));
    }
}

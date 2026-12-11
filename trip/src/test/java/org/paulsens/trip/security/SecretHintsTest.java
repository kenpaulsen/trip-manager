package org.paulsens.trip.security;

import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;

public class SecretHintsTest {

    @Test
    public void aSecretShowsItsKindAndLastFourOnly() {
        assertEquals(SecretHints.mask("sk_test_51AbCdEfGhIjKlMnOpQa1b2"), "sk_test_…a1b2");
        assertEquals(SecretHints.mask("rk_live_51AbCdEfGhIjKlMnOp9f3c"), "rk_live_…" + "9f3c");
        assertEquals(SecretHints.mask("whsec_AbCdEfGhIjKlMnOp77ab"), "whsec_…" + "77ab");
        assertEquals(SecretHints.mask("  EPayPalClientSecretValueZZ12  "), "…ZZ12", "PayPal: no kind, trimmed");
    }

    @Test
    public void aShortSecretShowsNoCharacters() {
        assertEquals(SecretHints.mask("sk_test_fake1"), "sk_test_…", "the kind only");
        assertEquals(SecretHints.mask("fake12345"), "", "saved, nothing shown");
        assertEquals(SecretHints.mask("x".repeat(SecretHints.MIN_LENGTH_FOR_CHARS)).length(), 5);
    }

    @Test
    public void nothingStoredIsNull() {
        assertNull(SecretHints.mask(null));
        assertNull(SecretHints.mask("   "));
    }
}

package com.campusslot.common;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StartupSecretValidatorTest {

    @Test
    void rejectsMissingBlankShortOrPlaceholderJwtSecrets() {
        assertThatThrownBy(() -> StartupSecretValidator.validateJwtSecret(null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> StartupSecretValidator.validateJwtSecret("   "))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> StartupSecretValidator.validateJwtSecret("too_short_secret_123"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes");
        assertThatThrownBy(() -> StartupSecretValidator.validateJwtSecret("replace_with_at_least_32_bytes_random_base64_secret"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("placeholder");
        assertThatThrownBy(() -> StartupSecretValidator.validateJwtSecret("campusslot_dev_jwt_secret_key_change_in_prod_32bytes_min"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("placeholder");
    }

    @Test
    void acceptsStrong32ByteJwtSecret() {
        assertThatCode(() -> StartupSecretValidator.validateJwtSecret("k9Pq2vX8mR4tL7wN1zB5cF0hJ3yU6aE9dG2sK8pQ"))
                .doesNotThrowAnyException();
    }
}

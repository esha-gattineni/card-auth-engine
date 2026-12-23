package com.cardauth.engine.payments;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class RoutingNumberTest {

    @ParameterizedTest
    @ValueSource(strings = {"021000021", "011401533", "091000019"})
    void realRoutingNumbersPass(String number) {
        assertThat(RoutingNumber.isValid(number)).isTrue();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "12345678", "0210000210", "02100002a", "000000000"})
    void malformedNumbersFail(String number) {
        assertThat(RoutingNumber.isValid(number)).isFalse();
    }

    @Test
    void everySingleMistypedDigitIsCaught() {
        String good = "021000021";
        for (int i = 0; i < 9; i++) {
            for (char digit = '0'; digit <= '9'; digit++) {
                if (digit != good.charAt(i)) {
                    String typo = good.substring(0, i) + digit + good.substring(i + 1);
                    assertThat(RoutingNumber.isValid(typo)).as(typo).isFalse();
                }
            }
        }
    }
}

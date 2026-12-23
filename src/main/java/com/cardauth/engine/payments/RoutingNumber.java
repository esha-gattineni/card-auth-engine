package com.cardauth.engine.payments;

/**
 * US bank routing numbers have a built-in checksum: 3, 7, 1 repeated across the nine digits,
 * summed, must be a multiple of 10. It catches any single mistyped digit before money is sent.
 */
final class RoutingNumber {

    private static final int[] WEIGHTS = {3, 7, 1, 3, 7, 1, 3, 7, 1};

    private RoutingNumber() {
    }

    static boolean isValid(String digits) {
        if (digits == null || !digits.matches("[0-9]{9}") || digits.equals("000000000")) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < 9; i++) {
            sum += WEIGHTS[i] * (digits.charAt(i) - '0');
        }
        return sum % 10 == 0;
    }
}

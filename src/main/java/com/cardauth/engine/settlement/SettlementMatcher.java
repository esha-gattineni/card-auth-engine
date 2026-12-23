package com.cardauth.engine.settlement;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compares the network's file with our books, line by line. A pure function with no database
 * access, so every kind of mistake is easy to unit test.
 *
 * <p>Our lines go into a hash map by id and the file is walked once, so it takes time
 * proportional to the number of lines rather than comparing every line with every other.
 */
final class SettlementMatcher {

    /** Something the two sides disagree on. An amount is null when that side doesn't have the line. */
    record Break(Kind kind, SettlementLine.Type type, String networkId, Long fileMinor, Long ourMinor) {
    }

    enum Kind {
        /** We recorded it, the network didn't. */
        MISSING_FROM_FILE,
        /** The network has it, we don't. */
        MISSING_FROM_LEDGER,
        AMOUNT_MISMATCH,
        /** The network listed it more than once. */
        DUPLICATE_IN_FILE;

        String dbValue() {
            return name().toLowerCase();
        }
    }

    record Result(int matched, List<Break> breaks) {
    }

    private record Key(SettlementLine.Type type, String networkId) {
        static Key of(SettlementLine line) {
            return new Key(line.type(), line.networkId());
        }
    }

    private SettlementMatcher() {
    }

    static Result match(List<SettlementLine> file, List<SettlementLine> ours) {
        Map<Key, SettlementLine> unmatched = new LinkedHashMap<>();
        for (SettlementLine line : ours) {
            unmatched.put(Key.of(line), line);
        }

        int matched = 0;
        List<Break> breaks = new ArrayList<>();
        Set<Key> seen = new LinkedHashSet<>();
        for (SettlementLine line : file) {
            Key key = Key.of(line);
            if (!seen.add(key)) {
                breaks.add(new Break(Kind.DUPLICATE_IN_FILE, line.type(), line.networkId(), line.amountMinor(), null));
                continue;
            }
            SettlementLine our = unmatched.remove(key);
            if (our == null) {
                breaks.add(new Break(Kind.MISSING_FROM_LEDGER, line.type(), line.networkId(), line.amountMinor(), null));
            } else if (our.amountMinor() != line.amountMinor()) {
                breaks.add(new Break(Kind.AMOUNT_MISMATCH, line.type(), line.networkId(),
                        line.amountMinor(), our.amountMinor()));
            } else {
                matched++;
            }
        }
        for (SettlementLine our : unmatched.values()) {
            breaks.add(new Break(Kind.MISSING_FROM_FILE, our.type(), our.networkId(), null, our.amountMinor()));
        }
        return new Result(matched, List.copyOf(breaks));
    }
}

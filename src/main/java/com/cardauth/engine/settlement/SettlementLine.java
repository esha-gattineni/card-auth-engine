package com.cardauth.engine.settlement;

/**
 * One money movement between us and the card network.
 *
 * @param type        charge (we owe the network), refund or chargeback (the network owes us)
 * @param networkId   the id both sides know it by
 * @param amountMinor always positive; the type says which way it goes
 */
public record SettlementLine(Type type, String networkId, long amountMinor) {

    public enum Type {
        CHARGE, REFUND, CHARGEBACK;

        public String dbValue() {
            return name().toLowerCase();
        }

        static Type fromFile(String value) {
            for (Type type : values()) {
                if (type.dbValue().equals(value)) {
                    return type;
                }
            }
            throw new IllegalArgumentException("unknown line type \"" + value + "\"");
        }
    }

    public SettlementLine {
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("amounts must be positive");
        }
    }

    /** What this line adds to the total we owe the network. */
    long signedMinor() {
        return type == Type.CHARGE ? amountMinor : -amountMinor;
    }

    static long total(java.util.List<SettlementLine> lines) {
        return lines.stream().mapToLong(SettlementLine::signedMinor).reduce(0, Math::addExact);
    }
}

package com.cardauth.engine.settlement;

import com.cardauth.engine.error.ApiException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;

/**
 * The network's daily file:
 * <pre>
 * HEADER,2026-01-31,2026-01-31T18:00:00Z     business date (UTC), and the moment the file was cut
 * charge,cap_123,4900
 * refund,ref_456,1000
 * TRAILER,2,3900                             number of lines, and charges minus the rest
 * </pre>
 * The trailer lets us reject a file that was cut short on the way, before trusting any of it.
 */
record SettlementFile(LocalDate businessDate, Instant cutoff, List<SettlementLine> lines) {

    static final int MAX_CHARS = 10_000_000;

    static SettlementFile parse(String text) {
        if (text.length() > MAX_CHARS) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "settlement_file_too_large", "The file is too large");
        }
        List<String> rows = text.lines().map(String::strip).filter(row -> !row.isEmpty()).toList();
        if (rows.size() < 2) {
            throw invalid("it needs a HEADER and a TRAILER line");
        }

        String[] header = columns(rows.getFirst(), "HEADER", 1);
        LocalDate date;
        Instant cutoff;
        try {
            date = LocalDate.parse(header[1]);
            cutoff = Instant.parse(header[2]);
        } catch (DateTimeParseException e) {
            throw invalid("the HEADER dates can't be read");
        }
        Instant dayStart = date.atStartOfDay(ZoneOffset.UTC).toInstant();
        if (cutoff.isBefore(dayStart) || cutoff.isAfter(date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant())) {
            throw invalid("the cutoff isn't within the business date");
        }

        List<SettlementLine> lines = new ArrayList<>(rows.size() - 2);
        for (int i = 1; i < rows.size() - 1; i++) {
            String[] cols = columns(rows.get(i), null, i + 1);
            if (cols[1].isEmpty() || cols[1].length() > 200) {
                throw invalid("line " + (i + 1) + " has no usable id");
            }
            try {
                lines.add(new SettlementLine(SettlementLine.Type.fromFile(cols[0]), cols[1], Long.parseLong(cols[2])));
            } catch (NumberFormatException e) {
                throw invalid("line " + (i + 1) + " has an amount that isn't a whole number of cents");
            } catch (IllegalArgumentException e) {
                throw invalid("line " + (i + 1) + ": " + e.getMessage());
            }
        }

        String[] trailer = columns(rows.getLast(), "TRAILER", rows.size());
        try {
            if (Long.parseLong(trailer[1]) != lines.size() || Long.parseLong(trailer[2]) != SettlementLine.total(lines)) {
                throw invalid("the lines don't add up to the TRAILER, so part of the file is probably missing");
            }
        } catch (NumberFormatException e) {
            throw invalid("the TRAILER can't be read");
        } catch (ArithmeticException e) {
            throw invalid("the amounts are too large");
        }
        return new SettlementFile(date, cutoff, List.copyOf(lines));
    }

    String toCsv() {
        StringBuilder csv = new StringBuilder("HEADER,").append(businessDate).append(',').append(cutoff).append('\n');
        for (SettlementLine line : lines) {
            csv.append(line.type().dbValue()).append(',').append(line.networkId()).append(',')
                    .append(line.amountMinor()).append('\n');
        }
        return csv.append("TRAILER,").append(lines.size()).append(',')
                .append(SettlementLine.total(lines)).append('\n').toString();
    }

    private static String[] columns(String row, String expectedFirst, int number) {
        String[] cols = row.split(",", -1);
        if (cols.length != 3) {
            throw invalid("line " + number + " should have 3 columns");
        }
        if (expectedFirst != null && !cols[0].equals(expectedFirst)) {
            throw invalid("line " + number + " should start with " + expectedFirst);
        }
        return cols;
    }

    private static ApiException invalid(String why) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid_settlement_file",
                "The settlement file was rejected: " + why);
    }
}

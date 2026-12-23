package com.cardauth.engine.reconciliation;

import com.cardauth.engine.error.ApiException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;

/**
 * The network's daily clearing file:
 * <pre>
 * HEADER,2026-01-31,2026-01-31T18:00:00Z     business date (UTC), and the moment the file was cut
 * clr_123,auth_987,4900                      clearing id, authorization id, amount in cents
 * TRAILER,1,4900                             number of records, and their total
 * </pre>
 * The trailer lets us reject a file that was cut short on the way, before trusting any of it.
 */
record ClearingFile(LocalDate businessDate, Instant cutoff, List<Presentment> presentments) {

    static final int MAX_CHARS = 10_000_000;

    static ClearingFile parse(String text) {
        if (text.length() > MAX_CHARS) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "clearing_file_too_large", "The file is too large");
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

        List<Presentment> lines = new ArrayList<>(rows.size() - 2);
        for (int i = 1; i < rows.size() - 1; i++) {
            String[] cols = columns(rows.get(i), null, i + 1);
            if (cols[0].isEmpty() || cols[0].length() > 200 || cols[1].isEmpty() || cols[1].length() > 200) {
                throw invalid("line " + (i + 1) + " has no usable id");
            }
            long cents;
            try {
                cents = Long.parseLong(cols[2]);
            } catch (NumberFormatException e) {
                throw invalid("line " + (i + 1) + " has an amount that isn't a whole number of cents");
            }
            if (cents <= 0) {
                throw invalid("line " + (i + 1) + " has an amount that isn't positive");
            }
            lines.add(new Presentment(cols[0], cols[1], cents));
        }

        String[] trailer = columns(rows.getLast(), "TRAILER", rows.size());
        try {
            if (Long.parseLong(trailer[1]) != lines.size() || Long.parseLong(trailer[2]) != total(lines)) {
                throw invalid("the lines don't add up to the TRAILER, so part of the file is probably missing");
            }
        } catch (NumberFormatException e) {
            throw invalid("the TRAILER can't be read");
        } catch (ArithmeticException e) {
            throw invalid("the amounts are too large");
        }
        return new ClearingFile(date, cutoff, List.copyOf(lines));
    }

    long totalMinor() {
        return total(presentments);
    }

    String toCsv() {
        StringBuilder csv = new StringBuilder("HEADER,").append(businessDate).append(',').append(cutoff).append('\n');
        for (Presentment p : presentments) {
            csv.append(p.clearingId()).append(',').append(p.networkAuthId()).append(',')
                    .append(p.amountMinor()).append('\n');
        }
        return csv.append("TRAILER,").append(presentments.size()).append(',').append(totalMinor()).append('\n').toString();
    }

    private static long total(List<Presentment> presentments) {
        return presentments.stream().mapToLong(Presentment::amountMinor).reduce(0, Math::addExact);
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
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid_clearing_file",
                "The clearing file was rejected: " + why);
    }
}

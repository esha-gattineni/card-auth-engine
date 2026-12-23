package com.cardauth.engine.settlement;

import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.error.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Settlement: once a day the card network sends a file of everything it processed, and that is
 * what the bank really pays. We compare it with our own books and list every difference
 * ("break") for a person to look into. Nothing is corrected automatically. See docs/banking.md.
 */
@Service
public class SettlementService {

    /** Charges still being saved at this very moment could be missed, so a file is cut slightly in the past. */
    private static final int CUTOFF_LAG_SECONDS = 5;

    private final SettlementRepository settlements;

    public SettlementService(SettlementRepository settlements) {
        this.settlements = settlements;
    }

    /** Compares a file with our books. The same file again returns the first result. */
    @Transactional
    public SettlementRun process(String text) {
        String sha256 = sha256(text);
        Optional<UUID> earlier = settlements.findBySha(sha256);
        if (earlier.isPresent()) {
            return get(earlier.get());
        }
        SettlementFile file = SettlementFile.parse(text);
        List<SettlementLine> ours = settlements.ourLines(startOf(file.businessDate()), file.cutoff());
        SettlementMatcher.Result result = SettlementMatcher.match(file.lines(), ours);

        Optional<UUID> inserted = settlements.insertRun(file, sha256, ours, result.matched());
        if (inserted.isEmpty()) {
            return get(settlements.findBySha(sha256).orElseThrow()); // the same file arrived twice at once
        }
        for (SettlementMatcher.Break b : result.breaks()) {
            settlements.insertBreak(inserted.get(), b);
        }
        return get(inserted.get());
    }

    @Transactional(readOnly = true)
    public List<SettlementRun> recent(int limit) {
        return settlements.recent(limit);
    }

    @Transactional(readOnly = true)
    public SettlementRun get(UUID id) {
        return settlements.find(id).orElseThrow(() -> new NotFoundException("settlement_run", id));
    }

    /** A person explains a break. The explanation is kept; the books aren't touched. */
    @Transactional
    public SettlementRun resolve(UUID breakId, String by, String resolution) {
        UUID runId = settlements.runOfBreak(breakId)
                .orElseThrow(() -> new NotFoundException("settlement_break", breakId));
        if (!settlements.resolve(breakId, by.strip(), resolution.strip())) {
            throw new ApiException(HttpStatus.CONFLICT, "break_already_resolved", "Someone already resolved this");
        }
        return get(runId);
    }

    /**
     * Plays the card network: writes the file it would send for a day.
     *
     * @param withMistakes plant one of each kind of mistake, as far as there are enough lines
     */
    @Transactional(readOnly = true)
    public String simulateFile(LocalDate date, boolean withMistakes) {
        Instant cutoff = Instant.now().minusSeconds(CUTOFF_LAG_SECONDS).truncatedTo(ChronoUnit.MILLIS);
        Instant endOfDay = startOf(date.plusDays(1));
        cutoff = cutoff.isAfter(endOfDay) ? endOfDay : cutoff;
        if (cutoff.isBefore(startOf(date))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "day_not_started", "That day hasn't started yet (UTC)");
        }
        List<SettlementLine> lines = new ArrayList<>(settlements.ourLines(startOf(date), cutoff));
        if (withMistakes) {
            plantMistakes(lines);
        }
        return new SettlementFile(date, cutoff, lines).toCsv();
    }

    private static void plantMistakes(List<SettlementLine> lines) {
        int real = lines.size();
        if (real >= 3) {
            lines.add(lines.get(2)); // listed twice
        }
        if (real >= 2) {
            SettlementLine line = lines.get(1);
            lines.set(1, new SettlementLine(line.type(), line.networkId(), line.amountMinor() + 900)); // $9 too much
        }
        lines.add(new SettlementLine(SettlementLine.Type.CHARGE, "cap_unknown_" + UUID.randomUUID(), 4_200));
        if (real >= 1) {
            lines.removeFirst(); // left out
        }
    }

    private static Instant startOf(LocalDate date) {
        return date.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

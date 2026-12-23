package com.cardauth.engine.terminal;

import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.security.Caller;
import com.cardauth.engine.security.CompanyGuard;
import com.cardauth.engine.simulator.CardNetworkSimulator;
import com.cardauth.engine.simulator.CardNetworkSimulator.SimulatedSwipe;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The phone-as-card-terminal demo. Someone scans the QR code on the dashboard, picks a
 * card and a merchant on their phone, taps Pay, and the receipt prints on the big screen.
 */
@RestController
@RequestMapping("/terminal")
public class TerminalController {

    /** Largest phone payment: $1,000.00. */
    static final long MAX_TAP_MINOR = 100_000;

    private final CardNetworkSimulator simulator;
    private final JdbcClient jdbc;
    private final CompanyGuard guard;

    public TerminalController(CardNetworkSimulator simulator, JdbcClient jdbc, CompanyGuard guard) {
        this.simulator = simulator;
        this.jdbc = jdbc;
        this.guard = guard;
    }

    public record TerminalCard(UUID id, String last4, String cardholderName, String companyName, String status) {
    }

    public record TapRequest(
            @NotNull UUID cardId,
            @Positive @Max(MAX_TAP_MINOR) long amountMinor,
            @NotNull @Valid Merchant merchant) {

        public record Merchant(
                @NotBlank @Size(max = 60) String name,
                @NotNull @Pattern(regexp = "\\d{4}", message = "must be a 4-digit merchant category code") String mcc) {
        }
    }

    /**
     * @param decidedBy "issuer" (our engine) or "network_stand_in" (the engine was down)
     */
    public record TapResult(
            boolean approved,
            String decidedBy,
            DeclineReason declineReason,
            String standInReason,
            UUID authorizationId,
            Long availableAfterMinor,
            BigDecimal decisionMs) {
    }

    public record LanAddresses(List<String> addresses) {
    }

    /** Every card the caller may see, so the phone can offer a picker. */
    @GetMapping("/cards")
    public List<TerminalCard> cards() {
        return jdbc.sql("""
                        SELECT c.id, c.last4, c.cardholder_name, co.name AS company_name, c.status::text AS status
                          FROM cards c JOIN companies co ON co.id = c.company_id
                         WHERE CAST(:company AS uuid) IS NULL OR c.company_id = :company
                         ORDER BY co.created_at, c.created_at
                        """)
                .param("company", Caller.current().companyId(), java.sql.Types.OTHER)
                .query((rs, row) -> new TerminalCard(
                        rs.getObject("id", UUID.class),
                        rs.getString("last4"),
                        rs.getString("cardholder_name"),
                        rs.getString("company_name"),
                        rs.getString("status")))
                .list();
    }

    @PostMapping("/payments")
    public TapResult pay(@Valid @RequestBody TapRequest request) {
        guard.requireCard(request.cardId());
        SimulatedSwipe swipe = simulator.tap(request.cardId(), request.merchant().name().strip(),
                request.merchant().mcc(), request.amountMinor());
        if (swipe.response() != null) {
            var r = swipe.response();
            return new TapResult(r.approved(), "issuer", r.declineReason(), null,
                    r.authorizationId(), r.availableAfterMinor(), r.decisionMs());
        }
        var s = swipe.standIn();
        return new TapResult(s.approved(), "network_stand_in",
                s.approved() ? null : DeclineReason.STAND_IN_DECLINED, s.reason(), null, null, null);
    }

    /**
     * This computer's addresses on the local network, so the dashboard can put a QR code
     * a phone on the same Wi-Fi can open. Wi-Fi/Ethernet first, then everything else.
     */
    @GetMapping("/address")
    public LanAddresses lanAddresses() {
        List<NetworkInterface> interfaces;
        try {
            interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
        } catch (SocketException e) {
            return new LanAddresses(List.of());
        }
        record Found(String name, String address) {
        }
        List<Found> found = new ArrayList<>();
        for (NetworkInterface nic : interfaces) {
            try {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
            } catch (SocketException e) {
                continue;
            }
            for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
                    found.add(new Found(nic.getName(), address.getHostAddress()));
                }
            }
        }
        found.sort(Comparator.comparingInt((Found f) -> rank(f.name())).thenComparing(Found::name));
        return new LanAddresses(found.stream().map(Found::address).distinct().toList());
    }

    /** en0/eth0/wlan0 are usually the real Wi-Fi or Ethernet; docker/bridge/vm ones go last. */
    private static int rank(String name) {
        if (name.startsWith("en") || name.startsWith("eth") || name.startsWith("wl")) {
            return 0;
        }
        if (name.startsWith("docker") || name.startsWith("br") || name.startsWith("veth")
                || name.startsWith("vmnet") || name.startsWith("utun") || name.startsWith("bridge")) {
            return 2;
        }
        return 1;
    }
}

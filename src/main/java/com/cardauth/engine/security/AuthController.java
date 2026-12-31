package com.cardauth.engine.security;

import com.cardauth.engine.config.AppProperties;
import com.cardauth.engine.security.AccountService.Session;
import com.cardauth.engine.security.AccountService.User;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Signing in and out. See docs/security.md. */
@RestController
public class AuthController {

    private final AccountService accounts;
    private final LoginLimiter limiter;
    private final AppProperties properties;

    public AuthController(AccountService accounts, LoginLimiter limiter, AppProperties properties) {
        this.accounts = accounts;
        this.limiter = limiter;
        this.properties = properties;
    }

    public record LoginRequest(@NotBlank @Size(max = 200) String email, @NotBlank @Size(max = 72) String password) {
    }

    public record DemoLoginRequest(@NotBlank @Size(max = 200) String email) {
    }

    /** An accented letter is more than one byte, so {@link AccountService#createUser} checks the bytes as well. */
    public record NewUserRequest(@NotNull @Email @Size(max = 200) String email, @NotBlank @Size(max = 100) String name,
                                 @NotNull @Size(min = 12, max = 72) String password, UUID companyId) {
    }

    public record DemoUser(String email, String name, Role role) {
    }

    @PostMapping("/auth/login")
    public Session login(@Valid @RequestBody LoginRequest r, HttpServletRequest request) {
        return limiter.attempt(r.email(), request.getRemoteAddr(), () -> accounts.login(r.email(), r.password()));
    }

    @PostMapping("/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@RequestHeader("Authorization") String header) {
        accounts.logout(TokenFilter.bearer(header));
    }

    /** Who a visitor can sign in as with one click. Empty unless this is the demo. */
    @GetMapping("/auth/demo-users")
    public List<DemoUser> demoUsers() {
        return !properties.demo().enabled() ? List.of() : accounts.usersWithoutPassword().stream()
                .map(u -> new DemoUser(u.email(), u.name(), u.role())).toList();
    }

    /** Blocked in SecurityConfig unless this is the demo. */
    @PostMapping("/auth/demo-login")
    public Session demoLogin(@Valid @RequestBody DemoLoginRequest r) {
        return accounts.loginWithoutPassword(r.email());
    }

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    public User createUser(@Valid @RequestBody NewUserRequest r) {
        return accounts.createUser(r.email(), r.name(), r.password(), r.companyId());
    }
}

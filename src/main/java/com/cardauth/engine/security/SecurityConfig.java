package com.cardauth.engine.security;

import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.HttpMethod.PUT;

import com.cardauth.engine.config.AppProperties;
import com.cardauth.engine.error.ApiExceptionHandler.ErrorBody;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

/**
 * Which role may call what. Anything not listed needs a signed-in admin, so a new endpoint
 * is closed until someone opens it. Which <em>company's</em> data they get is {@link CompanyGuard}'s job.
 */
@Configuration
public class SecurityConfig {

    private static final String ISSUER = Role.ISSUER_ADMIN.name();
    private static final String FINANCE = Role.FINANCE_ADMIN.name();

    @Bean
    SecurityFilterChain security(HttpSecurity http, AccountService accounts, AppProperties properties,
                                 ObjectMapper json) throws Exception {
        boolean demo = properties.demo().enabled();
        return http
                .cors(Customizer.withDefaults())
                // Safe to turn off: the token is a header our own page adds, not a cookie browsers send by themselves
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new TokenFilter(accounts, properties.networkApiKey(),
                        properties.investigator().key()), AuthorizationFilter.class)
                .authorizeHttpRequests(a -> {
                    // The end of a live stream; the request itself was already checked
                    a.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll();
                    a.requestMatchers("/actuator/health", "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll();
                    a.requestMatchers(POST, "/auth/login").permitAll();
                    a.requestMatchers(GET, "/auth/demo-users").permitAll();
                    if (demo) {
                        a.requestMatchers(POST, "/auth/demo-login").permitAll();
                        a.requestMatchers(POST, "/simulator/swipes", "/simulator/double-swipes").hasAnyRole(ISSUER, FINANCE);
                        a.requestMatchers("/simulator/**").hasRole(ISSUER);
                        a.requestMatchers(PUT, "/engine/status").hasRole(ISSUER);
                        a.requestMatchers("/users").denyAll(); // anyone can be the demo's admin
                    } else {
                        a.requestMatchers("/auth/demo-login", "/terminal/**", "/simulator/**").denyAll();
                        a.requestMatchers(PUT, "/engine/status").denyAll();
                        a.requestMatchers("/users").hasRole(ISSUER);
                    }
                    a.requestMatchers("/network/**").hasRole(Role.NETWORK.name());
                    // Read-only, and the only thing the AI's key opens
                    a.requestMatchers(GET, "/evidence/**").hasRole(Role.INVESTIGATOR.name());
                    a.requestMatchers("/evidence/**").denyAll();
                    a.requestMatchers(POST, "/companies").hasRole(ISSUER);
                    // The network's files list every company's payments, so only the bank's staff see and resolve them
                    a.requestMatchers("/reconciliation/**").hasRole(ISSUER);
                    a.requestMatchers("/ledger/**", "/actuator/**").hasRole(ISSUER); // totals across all companies
                    a.anyRequest().hasAnyRole(ISSUER, FINANCE);
                })
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((request, response, x) ->
                                write(json, response, 401, "not_signed_in", "Sign in first"))
                        .accessDeniedHandler((request, response, x) ->
                                write(json, response, 403, "not_allowed", "Your role can't do this")))
                .build();
    }

    /** We check passwords ourselves; this stops Spring from inventing a default user. */
    @Bean
    UserDetailsService noDefaultUser() {
        return name -> {
            throw new UsernameNotFoundException(name);
        };
    }

    private static void write(ObjectMapper json, HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), new ErrorBody(new ErrorBody.Detail(code, message)));
    }
}

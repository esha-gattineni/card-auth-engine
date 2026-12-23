package com.cardauth.engine.config;

import com.cardauth.engine.security.CompanyGuard;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Lets the dashboard (a different website in production) call the API, and puts the company check in front of it. */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final AppProperties properties;
    private final CompanyGuard guard;

    public WebConfig(AppProperties properties, CompanyGuard guard) {
        this.properties = properties;
        this.guard = guard;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(guard);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        String[] origins = properties.cors().allowedOrigins().toArray(String[]::new);
        if (origins.length > 0) {
            registry.addMapping("/**")
                    .allowedOrigins(origins)
                    .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                    .allowedHeaders("*");
        }
    }
}

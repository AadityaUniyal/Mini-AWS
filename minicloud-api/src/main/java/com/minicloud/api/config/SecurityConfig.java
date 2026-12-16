package com.minicloud.api.config;

import com.minicloud.api.auth.JwtFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
@Profile("!test") // Exclude this configuration during tests
public class SecurityConfig {

    private final JwtFilter jwtFilter;

    @Value("${minicloud.cors.allowed-origins:" + AllowedOrigins.LOCALHOST + "}")
    private String allowedOrigins;

    private static final String[] PUBLIC_PATHS = {
            "/auth/**",
            "/api/v1/auth/**",
            "/h2-console/**",
            "/actuator/health", "/actuator/health/**", "/actuator/info", // metrics need a login
            "/swagger-ui/**",
            "/swagger-ui.html",
            "/v3/api-docs/**",
            // Not public: /ws-events/** (needs a Bearer token on the handshake) and /s3/**
            // (needs a Bearer token or a verified SigV4 signature). Unauthenticated callers
            // used to reach both and act as the root user.
    };

    private static final com.minicloud.api.auth.ApiAuthenticationErrors AUTH_ERRORS =
            new com.minicloud.api.auth.ApiAuthenticationErrors();

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .csrf(AbstractHttpConfigurer::disable)
            .headers(headers -> headers
                .frameOptions(frame -> frame.sameOrigin())
            )
            .sessionManagement(session ->
                session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
            )
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(PUBLIC_PATHS).permitAll()
                // MiniCDN: a bucket its owner turned into a website is served without a login.
                // Configuring it (PUT .../config) still needs one.
                .requestMatchers(HttpMethod.GET, "/api/v1/site/**").permitAll()
                .anyRequest().authenticated()
            )
            .exceptionHandling(errors -> errors
                .authenticationEntryPoint(AUTH_ERRORS)   // 401, not Spring's default 403
                .accessDeniedHandler(AUTH_ERRORS)
            )
            .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    /**
     * Browsers may call the API only from the origins in {@code minicloud.cors.allowed-origins}
     * (localhost by default). Credentials mode stays off: the API is authenticated with a
     * Bearer token or a SigV4 signature, never a cookie, so a page has nothing ambient to borrow.
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(AllowedOrigins.parse(allowedOrigins));
        config.setAllowedMethods(List.of("GET", "HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setExposedHeaders(List.of("ETag", "Content-Range", "Content-Length", "Last-Modified"));
        config.setAllowCredentials(false);
        config.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }
}

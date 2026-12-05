package com.example.delivery_backend.security;

import com.example.delivery_backend.college.CollegeDirectory;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.me.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;


@Configuration
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    @Bean
    TokenVerifier tokenVerifier(AppProperties props) {
        if (props.auth().devMode()) {
            log.warn("############################################################");
            log.warn("AUTH_MODE=dev: unsigned dev tokens are accepted. LOCAL USE ONLY.");
            log.warn("############################################################");
            return new DevTokenVerifier();
        }
        return new FirebaseTokenVerifier(props.auth().firebaseProjectId());
    }

    @Bean
    FilterRegistrationBean<AuthFilter> authFilter(TokenVerifier verifier, CollegeDirectory colleges, UserRepository users) {
        FilterRegistrationBean<AuthFilter> bean = new FilterRegistrationBean<>(new AuthFilter(verifier, colleges, users));
        bean.addUrlPatterns("/v1/*");
        bean.setOrder(10);
        return bean;
    }

    @Bean
    FilterRegistrationBean<RateLimitFilter> rateLimitFilter(
            @org.springframework.beans.factory.annotation.Value("${app.rate-limits.enabled:true}") boolean enabled) {
        FilterRegistrationBean<RateLimitFilter> bean = new FilterRegistrationBean<>(new RateLimitFilter());
        bean.addUrlPatterns("/v1/*");
        bean.setOrder(20);
        bean.setEnabled(enabled);
        if (!enabled) {
            log.warn("Rate limits are DISABLED (app.rate-limits.enabled=false)");
        }
        return bean;
    }

    @Bean
    FilterRegistrationBean<IdempotencyFilter> idempotencyFilter(JdbcClient jdbc) {
        FilterRegistrationBean<IdempotencyFilter> bean = new FilterRegistrationBean<>(new IdempotencyFilter(jdbc));
        bean.addUrlPatterns("/v1/*");
        bean.setOrder(30);
        return bean;
    }
}

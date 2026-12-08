package io.ledgerlog.registration;

import jakarta.servlet.DispatcherType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import java.util.List;
import org.springframework.context.annotation.*;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
class RegistrationSecurity {
    @Bean
    PasswordEncoder passwords() { return new BCryptPasswordEncoder(); }

    @Bean
    @Profile("api")
    UserDetailsService accounts(JdbcTemplate db) {
        return username -> {
            List<String> hashes = db.query("select password_hash from ledger_users where username=?",
                    (rs, n) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("Unknown account");
            return User.withUsername(username).password(hashes.getFirst()).authorities("ACCOUNT").build();
        };
    }

    @Bean
    @Profile("api")
    SecurityFilterChain apiSecurity(HttpSecurity http, ObjectMapper json) throws Exception {
        http.authorizeHttpRequests(a -> a.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/health", "/api/v1/auth/csrf", "/api/v1/streams/*/head").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/logs", "/api/v1/logs/batch").permitAll()
                .anyRequest().authenticated())
            .csrf(c -> c.ignoringRequestMatchers("/api/v1/logs", "/api/v1/logs/batch"))
            .requestCache(c -> c.disable())
            .exceptionHandling(e -> e.authenticationEntryPoint((req,res,err) -> RegistrationErrors.write(res, json, HttpStatus.UNAUTHORIZED))
                    .accessDeniedHandler((req,res,err) -> RegistrationErrors.write(res, json, HttpStatus.FORBIDDEN)))
            .formLogin(f -> f.loginProcessingUrl("/api/v1/auth/login")
                    .successHandler((req,res,auth) -> res.setStatus(204))
                    .failureHandler((req,res,err) -> RegistrationErrors.write(res, json, HttpStatus.UNAUTHORIZED)).permitAll())
            .logout(l -> l.logoutUrl("/api/v1/auth/logout")
                    .logoutSuccessHandler((req,res,auth) -> res.setStatus(204)));
        return http.build();
    }

    @Bean
    @Profile("worker")
    SecurityFilterChain workerSecurity(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(a -> a.requestMatchers(HttpMethod.GET, "/api/v1/health").permitAll()
                .anyRequest().denyAll()).build();
    }
}

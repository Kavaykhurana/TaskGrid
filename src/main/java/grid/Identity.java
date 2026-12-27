package grid;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.context.annotation.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.*;

@Configuration(proxyBeanMethods = false)
class Security {
    @Bean
    SecurityFilterChain filters(HttpSecurity http, Access access) throws Exception {
        var decoder = NimbusJwtDecoder.withSecretKey(access.signing).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer("taskgrid"));
        return http.csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll()
                        .requestMatchers("/api/auth/**", "/api/hooks/**", "/actuator/health", "/actuator/prometheus",
                                "/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**").permitAll()
                        .requestMatchers("/api/**").authenticated().requestMatchers("/actuator/**").denyAll()
                        .anyRequest().permitAll())
                .oauth2ResourceServer(o -> o.jwt(j -> j.decoder(decoder))).build();
    }
}

@RestController
@RequestMapping("/api/auth")
class Identity {
    private final JdbcTemplate db;
    private final Teams teams;
    private final JwtEncoder encoder;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(11);
    private final String dummy = passwords.encode(UUID.randomUUID().toString());

    Identity(JdbcTemplate db, Teams teams, Access access) {
        this.db = db;
        this.teams = teams;
        this.encoder = NimbusJwtEncoder.withSecretKey(access.signing).algorithm(MacAlgorithm.HS256).build();
    }

    @ModelAttribute
    void sameOrigin(HttpServletRequest req) {
        String site = req.getHeader("Sec-Fetch-Site");
        if (site != null && !site.equals("same-origin") && !site.equals("none"))
            throw new ResponseStatusException(FORBIDDEN);
    }

    record Login(@NotBlank @Email @Size(max=254) String email, @NotBlank @Size(min=10,max=72) String password) {
        String address() {
            if (password.getBytes(UTF_8).length > 72) throw new IllegalArgumentException("Password exceeds 72 bytes");
            return email.toLowerCase(Locale.ROOT);
        }
    }

    @PostMapping("/register")
    @Transactional
    public Map<String,String> register(@Valid @RequestBody Login login, HttpServletRequest req, HttpServletResponse res) {
        UUID user = UUID.randomUUID();
        if (db.update("insert into users values(?,?,?) on conflict do nothing", user, login.address(), passwords.encode(login.password())) == 0)
            throw new ResponseStatusException(CONFLICT, "Address already registered");
        teams.create(user, "My workspace", "Personal");
        return issue(user, req, res);
    }

    @PostMapping("/login")
    Map<String,String> login(@Valid @RequestBody Login login, HttpServletRequest req, HttpServletResponse res) {
        var users = db.queryForList("select id,password_hash from users where email=?", login.address());
        var hash = users.isEmpty() ? dummy : (String) users.getFirst().get("password_hash");
        if (!passwords.matches(login.password(), hash) || users.isEmpty()) throw new ResponseStatusException(UNAUTHORIZED);
        return issue((UUID) users.getFirst().get("id"), req, res);
    }

    @PostMapping("/refresh")
    @Transactional
    public Map<String,String> refresh(@CookieValue(value="tg_refresh", defaultValue="") String cookie,
                                      HttpServletRequest req, HttpServletResponse res) {
        var ids = db.queryForList("delete from refresh_tokens where digest=? and expires>now() returning account",
                UUID.class, digest(cookie));
        if (ids.isEmpty()) throw new ResponseStatusException(UNAUTHORIZED);
        return issue(ids.getFirst(), req, res);
    }

    @PostMapping("/logout")
    void logout(@CookieValue(value="tg_refresh", defaultValue="") String cookie, HttpServletRequest req, HttpServletResponse res) {
        db.update("delete from refresh_tokens where digest=?", digest(cookie));
        cookie(req, res, "");
    }

    private byte[] digest(String cookie) {
        return Access.hmac("taskgrid/refresh", cookie);
    }

    private Map<String,String> issue(UUID user, HttpServletRequest req, HttpServletResponse res) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer("taskgrid").subject(user.toString()).issuedAt(now)
                .id(UUID.randomUUID().toString()).expiresAt(now.plusSeconds(900)).build();
        var jwt = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims));
        var random = new byte[32];
        Access.RANDOM.nextBytes(random);
        String refresh = HexFormat.of().formatHex(random);
        db.update("delete from refresh_tokens where expires<=now()");
        db.update("insert into refresh_tokens(digest,account) values(?,?)", digest(refresh), user);
        cookie(req, res, refresh);
        return Map.of("token", jwt.getTokenValue());
    }

    private void cookie(HttpServletRequest req, HttpServletResponse res, String value) {
        boolean local = Set.of("localhost", "127.0.0.1", "[::1]").contains(req.getServerName());
        res.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from("tg_refresh", value).path("/api/auth")
                .secure(!local || req.isSecure()).sameSite("Strict").httpOnly(true)
                .maxAge(value.isEmpty() ? Duration.ZERO : Duration.ofDays(7)).build().toString());
    }
}

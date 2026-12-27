package grid;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.client.endpoint.*;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/workspaces")
class Teams {
    private final JdbcTemplate db;
    private final Access access;
    private final Environment env;

    Teams(JdbcTemplate db, Access access, Environment env) {
        this.db = db;
        this.access = access;
        this.env = env;
    }

    @GetMapping
    List<Map<String,Object>> list() {
        return db.queryForList("""
                select w.id,w.name,o.name as organization,m.role from workspaces w
                join organizations o on o.id=w.organization join memberships m on m.workspace=w.id
                where m.account=? order by o.name,w.name,w.id
                """, access.user());
    }

    record Workspace(@NotBlank @Size(max=80) String name, @Size(max=80) String organization) {}

    @PostMapping
    @Transactional
    public Map<String,Object> create(@Valid @RequestBody Workspace body) {
        String org = body.organization();
        return create(access.user(), body.name().strip(), org == null || org.isBlank() ? "Personal" : org.strip());
    }

    Map<String,Object> create(UUID user, String name, String org) {
        var organization = db.queryForObject("""
                insert into organizations values(?,?,?) on conflict(owner_id,name)
                do update set name=excluded.name returning id
                """, UUID.class, UUID.randomUUID(), user, org);
        UUID id = UUID.randomUUID();
        db.update("insert into workspaces values(?,?,?)", id, organization, name);
        db.update("insert into memberships values(?,?,'ADMIN')", id, user);
        db.update("insert into audit_log(workspace,actor,action) values(?,?,'workspace.create')", id, user);
        return Map.of("id", id, "name", name, "organization", org, "role", "ADMIN");
    }

    @GetMapping("/{wid}/members")
    List<Map<String,Object>> members(@PathVariable UUID wid) {
        access.require(wid, "VIEWER");
        return db.queryForList("select email,role from memberships join users on account=id where workspace=? order by email", wid);
    }

    record Member(@NotBlank @Email String email, @NotBlank @Pattern(regexp="ADMIN|EDITOR|VIEWER") String role) {}

    @PostMapping("/{wid}/members")
    @Transactional
    public void saveMember(@PathVariable UUID wid, @Valid @RequestBody Member body) {
        setMember(wid, body.email(), body.role());
    }

    @DeleteMapping("/{wid}/members/{email}")
    @Transactional
    public void deleteMember(@PathVariable UUID wid, @PathVariable String email) {
        setMember(wid, email, null);
    }

    private void setMember(UUID wid, String email, String role) {
        access.require(wid, "ADMIN");
        // Serialize role changes and recheck to avoid concurrent removal of all admins.
        db.queryForObject("select id from workspaces where id=? for update", UUID.class, wid);
        UUID actor = access.require(wid, "ADMIN");
        var ids = db.queryForList("select id from users where email=?", UUID.class, email.toLowerCase(Locale.ROOT));
        if (ids.isEmpty()) throw new ResponseStatusException(NOT_FOUND);
        UUID member = ids.getFirst();
        if (actor.equals(member)) throw new IllegalArgumentException("Cannot change your own access");
        if (role == null) db.update("delete from memberships where workspace=? and account=?", wid, member);
        else db.update("insert into memberships values(?,?,?) on conflict(workspace,account) do update set role=excluded.role", wid, member, role);
        access.audit(wid, "membership." + (role == null ? "remove" : role) + " " + member);
    }

    @GetMapping("/{wid}/audit")
    List<Map<String,Object>> history(@PathVariable UUID wid) {
        access.require(wid, "ADMIN");
        return db.queryForList("select actor,action,at from audit_log where workspace=? order by id desc limit 100", wid);
    }

    @GetMapping("/{wid}/credentials")
    List<Map<String,Object>> names(@PathVariable UUID wid) {
        access.require(wid, "EDITOR");
        return db.queryForList("select name,host from credentials where workspace=? order by name", wid);
    }

    record Credential(@NotBlank @Size(min=8,max=8192) String value, String host) {}

    @PutMapping("/{wid}/credentials/{name}")
    @Transactional
    public void store(@PathVariable UUID wid, @PathVariable String name, @Valid @RequestBody Credential body) {
        access.require(wid, "ADMIN");
        String host = "webhook".equals(name) ? "" : Objects.toString(body.host(), "").toLowerCase(Locale.ROOT);
        if (!name.matches("[A-Za-z0-9_-]{1,64}") || !name.equals("webhook") && !host.matches("[a-z0-9.-]{1,253}"))
            throw new IllegalArgumentException("Invalid credential name or host");
        byte[] encrypted = access.crypt(wid, name, host, body.value().getBytes(UTF_8), true);
        db.update("""
                insert into credentials values(?,?,?,?) on conflict(workspace,name)
                do update set host=excluded.host,encrypted=excluded.encrypted
                """, wid, name, host, encrypted);
        access.audit(wid, "credential.store " + name);
    }

    @DeleteMapping("/{wid}/credentials/{name}")
    @Transactional
    public void remove(@PathVariable UUID wid, @PathVariable String name) {
        access.require(wid, "ADMIN");
        if (db.update("delete from credentials where workspace=? and name=?", wid, name) > 0)
            access.audit(wid, "credential.delete " + name);
    }

    private boolean enabled(UUID wid) {
        return wid.toString().equals(env.getProperty("GRID_OAUTH_WORKSPACE"))
                && env.getProperty("GRID_OAUTH_TOKEN_URL", "").startsWith("https://")
                && env.containsProperty("GRID_OAUTH_CLIENT_ID") && env.containsProperty("GRID_OAUTH_CLIENT_SECRET")
                && env.containsProperty("GRID_OAUTH_HOST");
    }

    @GetMapping("/{wid}/oauth2")
    Map<String,Object> provider(@PathVariable UUID wid) {
        access.require(wid, "ADMIN");
        return Map.of("enabled", enabled(wid), "host", enabled(wid) ? env.getRequiredProperty("GRID_OAUTH_HOST") : "");
    }

    @PostMapping("/{wid}/credentials/{name}/oauth2")
    @Transactional
    public void connect(@PathVariable UUID wid, @PathVariable String name) {
        access.require(wid, "ADMIN");
        if (!enabled(wid) || name.equals("webhook")) throw new ResponseStatusException(FORBIDDEN);
        String token;
        try {
            var client = ClientRegistration.withRegistrationId("integration")
                    .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                    .clientId(env.getRequiredProperty("GRID_OAUTH_CLIENT_ID"))
                    .clientSecret(env.getRequiredProperty("GRID_OAUTH_CLIENT_SECRET"))
                    .tokenUri(env.getRequiredProperty("GRID_OAUTH_TOKEN_URL")).build();
            token = new RestClientClientCredentialsTokenResponseClient()
                    .getTokenResponse(new OAuth2ClientCredentialsGrantRequest(client)).getAccessToken().getTokenValue();
        } catch (RuntimeException ignored) {
            throw new ResponseStatusException(BAD_GATEWAY, "OAuth2 authorization failed");
        }
        store(wid, name, new Credential(token, env.getRequiredProperty("GRID_OAUTH_HOST")));
    }
}

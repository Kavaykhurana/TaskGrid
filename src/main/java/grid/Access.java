package grid;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.*;
import javax.crypto.spec.*;
import java.nio.ByteBuffer;
import java.security.*;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.*;

@Service
public class Access {
    static final List<String> ROLES = List.of("VIEWER", "EDITOR", "ADMIN");
    private final JdbcTemplate db;
    private final SecretKey vault;
    final SecretKey signing;
    static final SecureRandom RANDOM = new SecureRandom();

    public Access(JdbcTemplate db, @Value("${GRID_SECRET}") String secret) {
        this.db = db;
        if (secret.getBytes(UTF_8).length < 32) throw new IllegalStateException("GRID_SECRET requires at least 32 bytes");
        vault = new SecretKeySpec(hmac(secret, "taskgrid/vault"), "AES");
        signing = new SecretKeySpec(hmac(secret, "taskgrid/access"), "HmacSHA256");
    }

    static byte[] hmac(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(UTF_8), mac.getAlgorithm()));
            return mac.doFinal(data.getBytes(UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC unavailable", e);
        }
    }

    private UUID actor() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof Jwt jwt ? UUID.fromString(jwt.getSubject()) : null;
    }

    UUID user() {
        UUID id = actor();
        if (id == null) throw new ResponseStatusException(UNAUTHORIZED);
        return id;
    }

    public UUID require(UUID workspace, String role) {
        return require(workspace, role, user());
    }

    UUID require(UUID workspace, String role, UUID user) {
        var roles = db.queryForList("select role from memberships where workspace=? and account=?", String.class, workspace, user);
        if (!ROLES.contains(role) || roles.isEmpty() || ROLES.indexOf(roles.getFirst()) < ROLES.indexOf(role))
            throw new ResponseStatusException(FORBIDDEN);
        return user;
    }

    public void audit(UUID workspace, String action) {
        db.update("insert into audit_log(workspace,actor,action) values(?,?,?)", workspace, actor(), action);
    }

    // Bind the envelope to the tenant, credential and destination. The IV prefixes the ciphertext.
    byte[] crypt(UUID workspace, String name, String host, byte[] input, boolean seal) {
        var iv = new byte[12];
        if (seal) RANDOM.nextBytes(iv);
        else System.arraycopy(input, 0, iv, 0, iv.length);
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(seal ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, vault, new GCMParameterSpec(128, iv));
            cipher.updateAAD((workspace + "/" + name + "/" + host).getBytes(UTF_8));
            if (!seal) return cipher.doFinal(input, iv.length, input.length - iv.length);
            return ByteBuffer.allocate(iv.length + cipher.getOutputSize(input.length)).put(iv).put(cipher.doFinal(input)).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Credential unavailable");
        }
    }

    public String secret(UUID workspace, String name, String host) {
        if (host == null || host.isBlank() || "webhook".equals(name))
            throw new IllegalArgumentException("Invalid HTTP credential");
        return read(workspace, name, host.toLowerCase(Locale.ROOT));
    }

    private String read(UUID workspace, String name, String host) {
        var values = db.queryForList("select encrypted from credentials where workspace=? and name=? and host=?",
                byte[].class, workspace, name, host);
        if (values.isEmpty()) throw new IllegalArgumentException("No credential configured for this destination");
        return new String(crypt(workspace, name, host, values.getFirst(), false), UTF_8);
    }

    public void verify(UUID workspace, String body, String signature) {
        try {
            if (signature != null && signature.length() == 64 &&
                    MessageDigest.isEqual(hmac(read(workspace, "webhook", ""), body), HexFormat.of().parseHex(signature))) return;
        } catch (IllegalArgumentException ignored) {
            // Return the same response for a missing key and an invalid signature.
        }
        throw new ResponseStatusException(UNAUTHORIZED);
    }
}

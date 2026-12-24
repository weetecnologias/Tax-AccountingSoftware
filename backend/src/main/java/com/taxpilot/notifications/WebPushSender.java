package com.taxpilot.notifications;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.taxpilot.common.ApiException;
import com.taxpilot.common.crypto.FieldEncryptor;
import com.taxpilot.security.TenantContext;

import jakarta.annotation.PreDestroy;

/**
 * Web Push with VAPID (RFC 8292). Messages carry no content, so nothing about a client reaches the browser vendor's
 * push service; the browser shows a generic "new notification" and the user opens the app to read it.
 */
@Component
public class WebPushSender {

    private static final Logger log = LoggerFactory.getLogger(WebPushSender.class);
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final List<String> SERVICES = List.of("fcm.googleapis.com", ".push.services.mozilla.com",
            ".notify.windows.com", ".push.apple.com");

    private record Keys(String publicKey, PrivateKey privateKey) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenants;
    private final FieldEncryptor encryptor;
    private final String contact;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor();
    private volatile Keys keys;

    public WebPushSender(JdbcTemplate jdbc, TenantContext tenants, FieldEncryptor encryptor,
                         @Value("${taxpilot.push.contact}") String contact) {
        this.jdbc = jdbc;
        this.tenants = tenants;
        this.encryptor = encryptor;
        this.contact = contact;
    }

    /** Only browser vendors' push services are called, so a subscription cannot point the server at another host. */
    static void requireKnownService(String endpoint) {
        try {
            URI u = URI.create(endpoint);
            String host = u.getHost();
            if ("https".equals(u.getScheme()) && host != null && u.getPort() == -1 && u.getUserInfo() == null
                    && SERVICES.stream().anyMatch(s -> s.startsWith(".") ? host.endsWith(s) : host.equals(s))) return;
        } catch (IllegalArgumentException e) {
            // reported below
        }
        throw ApiException.field("endpoint", "This browser's push service is not supported");
    }

    public String publicKey() {
        return keys().publicKey();
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onPush(NotificationService.PushRequested e) {
        worker.submit(() -> {
            try {
                record Sub(UUID id, String endpoint) {
                }
                List<Sub> subs = tenants.asSystem(() -> jdbc.query("select id, endpoint from push_subscriptions where user_id = any(?)",
                        (rs, i) -> new Sub(rs.getObject(1, UUID.class), rs.getString(2)), (Object) e.userIds().toArray(UUID[]::new)));
                for (Sub s : subs) {
                    int status = send(s.endpoint());
                    if (status == 404 || status == 410) { // the browser dropped the subscription
                        tenants.asSystem(() -> jdbc.update("delete from push_subscriptions where id = ?", s.id()));
                    } else if (status >= 300) {
                        log.warn("Push service {} answered {}", URI.create(s.endpoint()).getHost(), status);
                    }
                }
            } catch (Exception ex) {
                log.warn("Push messages could not be sent: {}", ex.toString());
            }
        });
    }

    private int send(String endpoint) throws Exception {
        URI uri = URI.create(endpoint);
        HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).header("TTL", "86400")
                .header("Authorization", "vapid t=" + token(uri.getScheme() + "://" + uri.getHost()) + ", k=" + publicKey())
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        return http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private String token(String audience) throws GeneralSecurityException {
        String head = B64.encodeToString("{\"typ\":\"JWT\",\"alg\":\"ES256\"}".getBytes(StandardCharsets.UTF_8));
        String claims = B64.encodeToString(("{\"aud\":\"" + audience + "\",\"exp\":" + Instant.now().plusSeconds(43200).getEpochSecond()
                + ",\"sub\":\"" + contact + "\"}").getBytes(StandardCharsets.UTF_8));
        Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
        s.initSign(keys().privateKey());
        s.update((head + "." + claims).getBytes(StandardCharsets.US_ASCII));
        return head + "." + claims + "." + B64.encodeToString(s.sign());
    }

    /** One key pair for the platform, created on first use and stored encrypted. */
    private synchronized Keys keys() {
        if (keys != null) return keys;
        keys = tenants.asSystem(() -> {
            try {
                KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
                g.initialize(new ECGenParameterSpec("secp256r1"));
                KeyPair pair = g.generateKeyPair();
                ECPublicKey pub = (ECPublicKey) pair.getPublic();
                byte[] point = new byte[65];
                point[0] = 4;
                fixed(pub.getW().getAffineX(), point, 1);
                fixed(pub.getW().getAffineY(), point, 33);
                String stored = B64.encodeToString(point) + ":" + Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded());
                jdbc.update("insert into platform_secrets (name, value_encrypted) values ('vapid', ?) on conflict (name) do nothing",
                        (Object) encryptor.encryptString(stored));
                String[] parts = encryptor.decryptString(jdbc.queryForObject(
                        "select value_encrypted from platform_secrets where name = 'vapid'", byte[].class)).split(":");
                return new Keys(parts[0], KeyFactory.getInstance("EC").generatePrivate(
                        new PKCS8EncodedKeySpec(Base64.getDecoder().decode(parts[1]))));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Push keys are not available", e);
            }
        });
        return keys;
    }

    private static void fixed(BigInteger v, byte[] out, int at) {
        byte[] b = v.toByteArray();
        int from = Math.max(0, b.length - 32), len = b.length - from;
        System.arraycopy(b, from, out, at + 32 - len, len);
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }
}

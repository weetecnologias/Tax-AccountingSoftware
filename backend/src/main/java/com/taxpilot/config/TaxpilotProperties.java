package com.taxpilot.config;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** All application settings. Secrets are supplied through environment variables, never committed. */
@ConfigurationProperties(prefix = "taxpilot")
public record TaxpilotProperties(
        Security security,
        Crypto crypto,
        Storage storage,
        Scan scan,
        Bootstrap bootstrap,
        Cors cors,
        Mail mail,
        Ocr ocr,
        /** Address people open in the browser; used for links in emails. */
        String publicUrl) {

    public record Mail(String host, int port, String username, String password, String from, boolean starttls) {
    }

    /** Command that reads an image on standard input and writes its text to standard output. Empty: scans are refused. */
    public record Ocr(String command, Duration timeout) {
    }

    public record Security(
            String jwtSecret,
            String jwtIssuer,
            Duration accessTokenTtl,
            Duration refreshTokenTtl,
            boolean cookieSecure,
            int authRequestsPerMinute,
            int maxFailedLogins,
            Duration lockoutDuration) {
    }

    /** Base64-encoded 256-bit keys. Old keys ("1:key,2:key") stay readable until everything is re-encrypted. */
    public record Crypto(String encryptionKey, String hmacKey, Integer encryptionKeyVersion, String encryptionOldKeys) {
    }

    public record Storage(String type, String localPath, S3 s3, long maxUploadBytes) {
        public record S3(String endpoint, String region, String bucket, String accessKey, String secretKey) {
        }
    }

    public record Scan(boolean enabled, String host, int port, Duration timeout) {
    }

    public record Bootstrap(String adminEmail, String adminPassword, String adminName) {
    }

    public record Cors(List<String> allowedOrigins) {
    }
}

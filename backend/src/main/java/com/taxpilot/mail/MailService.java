package com.taxpilot.mail;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.taxpilot.common.ApiException;
import com.taxpilot.common.crypto.FieldEncryptor;
import com.taxpilot.config.TaxpilotProperties;
import com.taxpilot.jobs.JobHandler;
import com.taxpilot.jobs.JobService;
import com.taxpilot.notifications.NotificationService;
import com.taxpilot.security.TenantContext;

/** Email through any SMTP server. Off until a host is configured. Messages are queued, encrypted, and retried. */
@Service
public class MailService {

    static final String JOB = "EMAIL";

    private final JobService jobs;
    private final JdbcTemplate jdbc;
    private final TenantContext tenants;
    private final FieldEncryptor encryptor;
    private final TaxpilotProperties props;

    public MailService(JobService jobs, JdbcTemplate jdbc, TenantContext tenants, FieldEncryptor encryptor, TaxpilotProperties props) {
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.tenants = tenants;
        this.encryptor = encryptor;
        this.props = props;
    }

    /** Links in messages need the public address, so both settings are required. */
    public boolean enabled() {
        return configured(props);
    }

    static boolean configured(TaxpilotProperties p) {
        return p.mail() != null && p.mail().host() != null && !p.mail().host().isBlank() && p.publicUrl() != null && !p.publicUrl().isBlank();
    }

    public String link(String path) {
        return props.publicUrl().replaceAll("/+$", "") + path;
    }

    public void send(UUID organisationId, String to, String subject, String text) {
        if (!enabled()) return;
        String sealed = Base64.getEncoder().encodeToString(encryptor.encryptString(to + "\n" + subject + "\n" + text));
        jobs.enqueue(organisationId, null, null, JOB, "Email: " + subject, Map.of("sealed", sealed), 6);
    }

    /** One email an hour at most, saying only that something waits. Client details stay inside the application. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onNotification(NotificationService.PushRequested e) {
        if (!enabled()) return;
        record To(UUID org, String email) {
        }
        tenants.asSystem(() -> {
            List<To> due = jdbc.query("""
                    update users set last_alert_email_at = now() where id = any(?) and active and email_alerts
                      and (last_alert_email_at is null or last_alert_email_at < now() - interval '1 hour') returning organisation_id, email""",
                    (rs, i) -> new To(rs.getObject(1, UUID.class), rs.getString(2)), (Object) e.userIds().toArray(UUID[]::new));
            for (To t : due) {
                send(t.org(), t.email(), "Something needs your attention in TaxPilot",
                        "You have a new notification. Sign in to read it:\n\n" + link("/") + "\n\nYou can turn these emails off under My account.");
            }
            return null;
        });
    }

    @Component
    static class Sender implements JobHandler {
        private final TaxpilotProperties props;
        private final FieldEncryptor encryptor;

        Sender(TaxpilotProperties props, FieldEncryptor encryptor) {
            this.props = props;
            this.encryptor = encryptor;
        }

        @Override
        public String type() {
            return JOB;
        }

        @Override
        public boolean clearPayload() {
            return true;
        }

        @Override
        public Map<String, ?> run(Job job) {
            if (!configured(props)) throw ApiException.badRequest("MAIL_OFF", "Email is not configured on this server");
            TaxpilotProperties.Mail cfg = props.mail();
            String[] parts = encryptor.decryptString(Base64.getDecoder().decode(job.payload().get("sealed").asString())).split("\n", 3);
            JavaMailSenderImpl smtp = new JavaMailSenderImpl();
            smtp.setHost(cfg.host());
            smtp.setPort(cfg.port());
            Properties p = smtp.getJavaMailProperties();
            if (cfg.username() != null && !cfg.username().isBlank()) {
                smtp.setUsername(cfg.username());
                smtp.setPassword(cfg.password());
                p.put("mail.smtp.auth", "true");
            }
            p.put("mail.smtp.starttls.enable", String.valueOf(cfg.starttls()));
            p.put("mail.smtp.starttls.required", String.valueOf(cfg.starttls()));
            p.put("mail.smtp.ssl.checkserveridentity", "true");
            for (String t : List.of("connectiontimeout", "timeout", "writetimeout")) p.put("mail.smtp." + t, "15000");
            SimpleMailMessage m = new SimpleMailMessage();
            m.setFrom(cfg.from());
            m.setTo(parts[0]);
            m.setSubject(parts[1]);
            m.setText(parts[2]);
            smtp.send(m);
            return Map.of();
        }
    }
}

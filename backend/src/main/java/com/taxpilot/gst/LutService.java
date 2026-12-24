package com.taxpilot.gst;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.security.CurrentUser;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** Letters of undertaking (form RFD-11), one per GSTIN and financial year. */
@Service
public class LutService {

    public record Lut(String financialYear, String arn, LocalDate filedOn) {
    }

    public record LutRequest(@NotBlank @Pattern(regexp = "^\\d{4}-\\d{2}$", message = "Use the format 2026-27") String financialYear,
                             @NotBlank @Pattern(regexp = "^[A-Za-z0-9]{10,20}$", message = "10 to 20 letters and digits, as on the acknowledgement") String arn, @NotNull LocalDate filedOn) {
    }

    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final AuditService audit;

    public LutService(JdbcTemplate jdbc, ClientService clients, AuditService audit) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Lut> list(UUID registration) {
        client(registration);
        return jdbc.query("select financial_year, arn, filed_on from gst_luts where gst_registration_id = ? order by financial_year desc",
                (rs, i) -> new Lut(rs.getString(1), rs.getString(2), rs.getObject(3, LocalDate.class)), registration);
    }

    @Transactional
    public List<Lut> save(UUID registration, LutRequest r) {
        UUID client = client(registration);
        clients.findOpen(client);
        int start = Integer.parseInt(r.financialYear().substring(0, 4));
        if ((start + 1) % 100 != Integer.parseInt(r.financialYear().substring(5))) throw ApiException.field("financialYear", "Use two years in a row, for example 2026-27");
        if (r.filedOn().isAfter(LocalDate.now())) throw ApiException.field("filedOn", "The date cannot be in the future");
        jdbc.update("""
                insert into gst_luts (gst_registration_id, financial_year, arn, filed_on, recorded_by) values (?, ?, ?, ?, ?)
                on conflict (gst_registration_id, financial_year) do update set arn = excluded.arn, filed_on = excluded.filed_on, recorded_by = excluded.recorded_by, recorded_at = now()""",
                registration, r.financialYear(), r.arn().toUpperCase(), r.filedOn(), CurrentUser.require().id());
        audit.record("LUT_RECORDED", "GST_REGISTRATION", registration, client, Map.of("financialYear", r.financialYear(), "arn", r.arn().toUpperCase()));
        return list(registration);
    }

    private UUID client(UUID registration) {
        return jdbc.queryForList("select client_id from gst_registrations where id = ?", UUID.class, registration).stream().findFirst().orElseThrow(() -> ApiException.notFound("GST registration"));
    }

    @RestController
    @RequestMapping("/api/v1/gst/{registration}/luts")
    static class Controller {
        private final LutService service;

        Controller(LutService service) {
            this.service = service;
        }

        @GetMapping
        @PreAuthorize("hasAuthority('ACCOUNTING_READ')")
        List<Lut> list(@PathVariable UUID registration) {
            return service.list(registration);
        }

        @PutMapping
        @PreAuthorize("hasAnyAuthority('TAX_WRITE','CLIENT_WRITE')")
        List<Lut> save(@PathVariable UUID registration, @Valid @RequestBody LutRequest r) {
            return service.save(registration, r);
        }
    }
}

package com.taxpilot.reporting;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReportingController {

    private final ReportExportService exports;
    private final TaxInvoicePdf invoicePdf;
    private final ReportVersionService versions;

    public ReportingController(ReportExportService exports, TaxInvoicePdf invoicePdf, ReportVersionService versions) {
        this.exports = exports;
        this.invoicePdf = invoicePdf;
        this.versions = versions;
    }

    /** A fresh copy. It carries the sign-off when its figures equal the latest version, and says so when nobody reviewed them. */
    @GetMapping("/api/v1/accounting/export")
    @PreAuthorize("hasAuthority('ACCOUNTING_READ')")
    public ResponseEntity<byte[]> export(@RequestParam ReportExportService.Report report,
                                         @RequestParam(defaultValue = "PDF") String format,
                                         @RequestParam UUID clientId, ReportExportService.Params p) {
        ReportDocument d = exports.build(report, clientId, p);
        d.note(versions.matching(clientId, report, p, d).map(ReportExportService::signOff).orElse("Draft: these figures have not been reviewed."));
        return file(exports.render(d, ReportExportService.Format.parse(format), report + "-" + (p.asOf() != null ? p.asOf() : p.from() + "-to-" + p.to()), clientId, Map.of("report", report.name())));
    }

    @GetMapping("/api/v1/invoices/{id}/pdf")
    @PreAuthorize("hasAuthority('ACCOUNTING_READ')")
    public ResponseEntity<byte[]> invoicePdf(@PathVariable UUID id) {
        TaxInvoicePdf.Rendered r = invoicePdf.render(id);
        return file(r.filename(), "application/pdf", r.data());
    }

    static ResponseEntity<byte[]> file(ReportExportService.Exported e) {
        return file(e.filename(), e.contentType(), e.data());
    }

    private static ResponseEntity<byte[]> file(String name, String type, byte[] data) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.parseMediaType(type))
                .body(data);
    }
}

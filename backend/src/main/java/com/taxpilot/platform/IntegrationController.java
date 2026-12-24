package com.taxpilot.platform;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.assistant.AssistantModel;

/** What is connected on this server and how the work is done where nothing is. Nothing here pretends to be connected. */
@RestController
@RequestMapping("/api/v1/integrations")
@PreAuthorize("hasAnyAuthority('SETTINGS_WRITE','PLATFORM_FIRMS')")
public class IntegrationController {

    public record Integration(String name, String purpose, boolean connected, String today, String needed) {
    }

    private final AssistantModel assistant;
    private final boolean scan;
    private final com.taxpilot.documents.TextReader texts;

    public IntegrationController(AssistantModel assistant, com.taxpilot.documents.TextReader texts, @Value("${taxpilot.scan.enabled:false}") boolean scan) {
        this.assistant = assistant;
        this.scan = scan;
        this.texts = texts;
    }

    @GetMapping
    public List<Integration> list() {
        return List.of(
                new Integration("GST portal (GSTN)", "File GSTR-1 and GSTR-3B, download GSTR-2B", false, "Download the JSON file here and upload it on the portal; upload the GSTR-2B JSON here", "Agreement with a GST Suvidha Provider"),
                new Integration("E-invoice portal (IRP)", "Get the IRN and QR code", false, "Download the JSON file here, then record the IRN from the portal", "API access from the IRP or a GST Suvidha Provider"),
                new Integration("E-way bill portal", "Create e-way bills", false, "Download the JSON file here, then record the number from the portal", "API access from the e-way bill system"),
                new Integration("Income tax portal", "File returns, fetch AIS and Form 26AS", false, "Import AIS and 26AS as CSV; type the computed figures into the department's utility", "Registration as an e-Return Intermediary"),
                new Integration("TRACES", "File TDS statements, download certificates", false, "Use the statement working here in the department's return utility", "Not offered to software by the department"),
                new Integration("Bank feeds", "Fetch bank statements automatically", false, "Upload CSV, Excel or PDF statements", "Account Aggregator or bank agreement"),
                new Integration("Browser notifications", "Alerts on phones and computers", true, "Each user switches them on from the bell menu", null),
                new Integration("Assistant (Claude)", "Suggested answers and draft replies", assistant.available(), assistant.available() ? "Each firm switches it on in Settings" : "Switched off on this server", assistant.available() ? null : "TAXPILOT_ASSISTANT_ENABLED=true and ANTHROPIC_API_KEY on the server"),
                new Integration("Reading scanned pictures", "Bank statements and bills that are photographs or scans", texts.available(), texts.available() ? "Read on this server; a person checks the result" : "Files with real text work; scans are refused", texts.available() ? null : "TAXPILOT_OCR_COMMAND naming a program such as Tesseract"),
                new Integration("Virus scanner (ClamAV)", "Check uploaded files", scan, scan ? "Every upload is scanned" : "Uploads are marked as not scanned", scan ? null : "TAXPILOT_SCAN_ENABLED=true and a ClamAV server"));
    }
}

package com.taxpilot.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import com.taxpilot.AccountingTestSupport;

class KycAndVersionsIT extends AccountingTestSupport {

    @BeforeEach
    void books() throws Exception {
        setUpBooks();
    }

    private ResultActions send(String url, String token, String name, byte[] data, String... params) throws Exception {
        var r = multipart(url).file(new MockMultipartFile("file", name, "application/octet-stream", data));
        for (int i = 0; i < params.length; i += 2) r.param(params[i], params[i + 1]);
        r.header("Authorization", "Bearer " + token);
        return mvc.perform(r);
    }

    private ResultActions kyc(String token, String item, String status, String doc, String note) throws Exception {
        Map<String, Object> b = new HashMap<>(Map.of("status", status));
        b.put("documentId", doc);
        b.put("note", note);
        return mvc.perform(authed(put("/api/v1/clients/" + clientId + "/kyc/" + item), token).content(body(b)));
    }

    @Test
    void aNewVersionReplacesTheOldOneAndUndoesItsChecks() throws Exception {
        String v1 = read(send("/api/v1/documents/upload", accountant.token(), "pan.pdf", "%PDF-1.4 first".getBytes(), "clientId", clientId, "documentType", "KYC").andExpect(status().isCreated()).andReturn()).get("id").asString();
        send("/api/v1/documents/" + v1 + "/versions", accountant.token(), "pan.pdf", "%PDF-1.4 first".getBytes()).andExpect(status().isBadRequest());
        kyc(accountant.token(), "PAN", "VERIFIED", null, null).andExpect(status().isBadRequest());
        kyc(accountant.token(), "PAN", "RECEIVED", v1, null).andExpect(status().isOk());
        kyc(accountant.token(), "PAN", "VERIFIED", v1, null).andExpect(status().isForbidden());
        kyc(partner.token(), "PAN", "VERIFIED", v1, null).andExpect(status().isOk()).andExpect(jsonPath("$.done").value(1)).andExpect(jsonPath("$.items[0].status").value("VERIFIED"));

        String v2 = read(send("/api/v1/documents/" + v1 + "/versions", accountant.token(), "pan-new.pdf", "%PDF-1.4 second".getBytes()).andExpect(status().isCreated()).andExpect(jsonPath("$.versionNo").value(2)).andReturn()).get("id").asString();
        var list = getJson("/api/v1/clients/" + clientId + "/kyc", partner.token());
        assertThat(list.get("done").asInt()).isZero();
        assertThat(list.get("items").get(0).get("status").asString()).isEqualTo("RECEIVED");
        assertThat(list.get("items").get(0).get("documentId").asString()).isEqualTo(v2);

        kyc(partner.token(), "PAN", "VERIFIED", v1, null).andExpect(status().isBadRequest()); // checking the old version would vouch for the new one
        assertThat(getJson("/api/v1/clients/" + clientId + "/documents", partner.token()).get("totalItems").asInt()).isEqualTo(1);
        var versions = getJson("/api/v1/documents/" + v1 + "/versions", partner.token());
        assertThat(versions).hasSize(2);
        assertThat(versions.get(1).get("current").asBoolean()).isFalse();
        mvc.perform(authed(post("/api/v1/documents/" + v1 + "/approve"), partner.token())).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NOT_CURRENT"));
        send("/api/v1/documents/" + v1 + "/versions", accountant.token(), "x.pdf", "%PDF-1.4 third".getBytes()).andExpect(status().isConflict());
        mvc.perform(authed(post("/api/v1/documents/" + v2 + "/approve"), partner.token())).andExpect(status().isOk());
    }

    @Test
    void theChecklistFollowsTheEntityAndKeepsToTheClient() throws Exception {
        var list = getJson("/api/v1/clients/" + clientId + "/kyc", accountant.token());
        assertThat(list.get("items").valueStream().map(i -> i.get("item").asString())).contains("PAN", "INCORPORATION", "MOA_AOA", "DIRECTORS", "ENGAGEMENT");
        assertThat(list.get("complete").asBoolean()).isFalse();
        kyc(accountant.token(), "OWNERS", "NOT_APPLICABLE", null, " ").andExpect(status().isBadRequest());
        kyc(accountant.token(), "OWNERS", "NOT_APPLICABLE", null, "Listed company").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(list.get("total").asInt() - 1));
        kyc(accountant.token(), "NOTHING", "PENDING", null, null).andExpect(status().isNotFound());
        mvc.perform(authed(post("/api/v1/clients/" + clientId + "/kyc"), accountant.token()).content(body(Map.of("label", "Factory licence")))).andExpect(status().isOk()).andExpect(jsonPath("$.items[-1].label").value("Factory licence"));

        String first = clientId;
        String theirs = read(send("/api/v1/documents/upload", accountant.token(), "a.pdf", "%PDF-1.4 theirs".getBytes(), "clientId", first, "documentType", "KYC").andReturn()).get("id").asString();
        setUpBooks();
        kyc(accountant.token(), "PAN", "RECEIVED", theirs, null).andExpect(status().isBadRequest());
    }

    @Test
    void aScannedBillFillsTheFormWithoutSavingAnything() throws Exception {
        int before = getJson("/api/v1/invoices?clientId=" + clientId, accountant.token()).get("totalItems").asInt();
        send("/api/v1/invoices/read-bill", accountant.token(), "bill.pdf", TextReaderTest.scannedPdf(), "clientId", clientId).andExpect(status().isOk())
                .andExpect(jsonPath("$.scanned").value(true)).andExpect(jsonPath("$.invoiceNumber").value("SPM/26-27/118")).andExpect(jsonPath("$.gstRate").value("18")).andExpect(jsonPath("$.taxable").value("10000.00"));
        send("/api/v1/invoices/read-bill", accountant.token(), "bill.csv", "a,b".getBytes(), "clientId", clientId).andExpect(status().isBadRequest());
        assertThat(getJson("/api/v1/invoices?clientId=" + clientId, accountant.token()).get("totalItems").asInt()).isEqualTo(before);
    }
}

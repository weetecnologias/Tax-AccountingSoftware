package com.taxpilot.imports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import com.taxpilot.AccountingTestSupport;

import tools.jackson.databind.JsonNode;

class TallyImportIT extends AccountingTestSupport {

    private static final String XML = """
            <ENVELOPE><BODY><IMPORTDATA><REQUESTDATA>
            <TALLYMESSAGE><GROUP NAME="Local Debtors"><PARENT>Sundry Debtors</PARENT></GROUP></TALLYMESSAGE>
            <TALLYMESSAGE><LEDGER NAME="Cash"><PARENT>Cash-in-Hand</PARENT><OPENINGBALANCE>-50000.00</OPENINGBALANCE></LEDGER></TALLYMESSAGE>
            <TALLYMESSAGE><LEDGER NAME="Mehta &amp; Sons"><PARENT>&#4; Local Debtors</PARENT><OPENINGBALANCE>-25000.00</OPENINGBALANCE></LEDGER></TALLYMESSAGE>
            <TALLYMESSAGE><LEDGER NAME="Owner Capital"><PARENT>Capital Account</PARENT><OPENINGBALANCE>75000.00</OPENINGBALANCE></LEDGER></TALLYMESSAGE>
            <TALLYMESSAGE><LEDGER NAME="Shop Rent"><PARENT>Indirect Expenses</PARENT></LEDGER></TALLYMESSAGE>
            <TALLYMESSAGE><VOUCHER VCHTYPE="Payment"><DATE>20260415</DATE><GUID>g-1</GUID><VOUCHERTYPENAME>Payment</VOUCHERTYPENAME><VOUCHERNUMBER>1</VOUCHERNUMBER><NARRATION>April rent</NARRATION>
             <ALLLEDGERENTRIES.LIST><LEDGERNAME>Shop Rent</LEDGERNAME><AMOUNT>-8000.00</AMOUNT></ALLLEDGERENTRIES.LIST>
             <ALLLEDGERENTRIES.LIST><LEDGERNAME>Cash</LEDGERNAME><AMOUNT>8000.00</AMOUNT></ALLLEDGERENTRIES.LIST></VOUCHER></TALLYMESSAGE>
            <TALLYMESSAGE><VOUCHER VCHTYPE="Receipt"><DATE>20260420</DATE><GUID>g-2</GUID><VOUCHERTYPENAME>Receipt</VOUCHERTYPENAME><VOUCHERNUMBER>1</VOUCHERNUMBER>
             <ALLLEDGERENTRIES.LIST><LEDGERNAME>Mehta &amp; Sons</LEDGERNAME><AMOUNT>10000.00</AMOUNT></ALLLEDGERENTRIES.LIST>
             <ALLLEDGERENTRIES.LIST><LEDGERNAME>Cash</LEDGERNAME><AMOUNT>-10000.00</AMOUNT></ALLLEDGERENTRIES.LIST></VOUCHER></TALLYMESSAGE>
            </REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>""";

    private JsonNode run(String xml, boolean commit, int status) throws Exception {
        return read(mvc.perform(multipart("/api/v1/imports/tally").file(new MockMultipartFile("file", "tally.xml", "text/xml", xml.getBytes())).param("clientId", clientId).param("openingOn", "2026-04-01").param("commit", "" + commit)
                .header("Authorization", "Bearer " + accountant.token())).andExpect(status().is(status)).andReturn());
    }

    @Test
    void previewImportApproveAndRepeat() throws Exception {
        JsonNode p = run(XML, false, 200);
        assertThat(p.get("problems")).isEmpty();
        assertThat(p.get("vouchers").asInt()).isEqualTo(2);
        assertThat(p.get("ledgers").valueStream().filter(l -> l.get("name").asString().equals("Cash")).findFirst().orElseThrow().get("accountName").asString()).startsWith("1110");
        assertThat(db.queryForObject("select count(*) from journal_entries where client_id=?::uuid", Long.class, clientId)).isZero();
        JsonNode done = run(XML, true, 200);
        assertThat(done.get("ledgersCreated").asInt()).isEqualTo(3);
        assertThat(done.get("journalsCreated").asInt()).isEqualTo(3);
        List<String> ids = db.queryForList("select id::text from journal_entries where client_id=?::uuid", String.class, clientId);
        mvc.perform(authed(post("/api/v1/accounting/journals/bulk"), accountant.token()).content(body(Map.of("ids", ids, "action", "APPROVE_AND_POST")))).andExpect(status().isForbidden());
        mvc.perform(authed(post("/api/v1/accounting/journals/bulk"), accountant.token()).content(body(Map.of("ids", ids, "action", "SUBMIT")))).andExpect(status().isOk());
        mvc.perform(authed(post("/api/v1/accounting/journals/bulk"), partner.token()).content(body(Map.of("ids", ids, "action", "APPROVE_AND_POST")))).andExpect(status().isOk());
        JsonNode tb = getJson("/api/v1/accounting/trial-balance?clientId=" + clientId + "&asOf=2026-04-30", accountant.token());
        assertThat(tb.get("totalDebit").asString()).isEqualTo("75000.00"); // cash 52,000 + Mehta 15,000 + rent 8,000
        JsonNode again = run(XML, true, 200);
        assertThat(again.get("alreadyImported").asInt()).isEqualTo(2);
        assertThat(again.get("journalsCreated").asInt() + again.get("ledgersCreated").asInt()).isZero();
    }

    @Test
    void badFilesAreRefusedWithoutWriting() throws Exception {
        String unbalanced = XML.replace("<AMOUNT>8000.00</AMOUNT>", "<AMOUNT>7000.00</AMOUNT>");
        assertThat(run(unbalanced, false, 200).get("problems").toString()).contains("differ by Rs. 1000.00");
        run(unbalanced, true, 409);
        run("<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><ENVELOPE>&e;</ENVELOPE>", false, 400);
        assertThat(db.queryForObject("select count(*) from journal_entries where client_id=?::uuid", Long.class, clientId)).isZero();
    }
}

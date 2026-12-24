package com.taxpilot.gst;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.taxpilot.invoicing.Invoice.GstTreatment;

/** Posted invoices as GST return lines. Credit and debit notes carry a sign of -1 against the document they adjust. */
@Component
public class GstData {

    record Tax(BigDecimal taxable, BigDecimal igst, BigDecimal cgst, BigDecimal sgst) {
        static final Tax ZERO = new Tax(new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));

        Tax plus(Tax o) {
            return new Tax(taxable.add(o.taxable), igst.add(o.igst), cgst.add(o.cgst), sgst.add(o.sgst));
        }

        Tax times(int sign) {
            BigDecimal s = BigDecimal.valueOf(sign);
            return new Tax(taxable.multiply(s), igst.multiply(s), cgst.multiply(s), sgst.multiply(s));
        }

        Tax minus(Tax o) {
            return plus(o.times(-1));
        }

        BigDecimal tax() {
            return igst.add(cgst).add(sgst);
        }
    }

    record Line(UUID invoiceId, String type, String number, LocalDate date, String party, String gstin, String pos, boolean inter,
                boolean reverseCharge, BigDecimal invoiceTotal, String hsn, String description, BigDecimal qty, BigDecimal rate, Tax tax,
                String originalNumber, LocalDate originalDate, BigDecimal originalTotal, GstTreatment treatment, String shippingBill, LocalDate shippingDate, String port) {
        /** Exports and supplies to SEZ. Deemed exports are not zero-rated. */
        boolean zeroRated() {
            return treatment.export() || treatment.sez();
        }

        /** Nil rated or exempt; a zero-rated supply without tax is neither. */
        boolean nil() {
            return rate.signum() == 0 && !zeroRated();
        }

        boolean note() {
            return type.endsWith("_NOTE");
        }

        int sign() {
            return note() ? -1 : 1;
        }
    }

    private final JdbcTemplate jdbc;

    public GstData(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Line> lines(UUID registration, LocalDate from, LocalDate to, boolean sales) {
        return jdbc.query("""
                select i.id, i.invoice_type, coalesce(i.invoice_number, i.supplier_invoice_number) no, i.invoice_date, p.name, p.gstin, i.place_of_supply,
                  i.supply_type, i.reverse_charge, i.grand_total, l.hsn_sac, l.description, l.quantity, l.gst_rate, l.taxable_value, l.igst, l.cgst, l.sgst,
                  coalesce(o.invoice_number, o.supplier_invoice_number) ono, o.invoice_date odt, o.grand_total ototal,
                  i.gst_treatment, i.shipping_bill_no, i.shipping_bill_date, i.port_code
                from invoices i join invoice_lines l on l.invoice_id = i.id join parties p on p.id = i.party_id
                left join invoices o on o.id = i.original_invoice_id
                where i.gst_registration_id = ? and i.status = 'POSTED' and i.invoice_date between ? and ? and i.invoice_type = any(?)
                order by i.invoice_date, no, l.line_no""", (rs, n) -> new Line(rs.getObject("id", UUID.class), rs.getString("invoice_type"),
                rs.getString("no"), rs.getObject("invoice_date", LocalDate.class), rs.getString("name"), rs.getString("gstin"),
                rs.getString("place_of_supply"), "INTER".equals(rs.getString("supply_type")), rs.getBoolean("reverse_charge"),
                rs.getBigDecimal("grand_total"), rs.getString("hsn_sac"), rs.getString("description"), rs.getBigDecimal("quantity"),
                rs.getBigDecimal("gst_rate"), new Tax(rs.getBigDecimal("taxable_value"), rs.getBigDecimal("igst"), rs.getBigDecimal("cgst"),
                rs.getBigDecimal("sgst")), rs.getString("ono"), rs.getObject("odt", LocalDate.class), rs.getBigDecimal("ototal"),
                GstTreatment.valueOf(rs.getString("gst_treatment")), rs.getString("shipping_bill_no"), rs.getObject("shipping_bill_date", LocalDate.class), rs.getString("port_code")),
                registration, from, to, sales ? new String[]{"SALES", "CREDIT_NOTE"} : new String[]{"PURCHASE", "DEBIT_NOTE"});
    }

    String gstin(UUID registration) {
        return jdbc.queryForObject("select gstin from gst_registrations where id = ?", String.class, registration);
    }

    static Tax sum(java.util.stream.Stream<Line> lines) {
        return lines.map(l -> l.tax().times(l.sign())).reduce(Tax.ZERO, Tax::plus);
    }
}

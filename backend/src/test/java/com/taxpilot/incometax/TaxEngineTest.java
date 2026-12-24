package com.taxpilot.incometax;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import com.taxpilot.incometax.TaxEngine.IndividualRules;
import com.taxpilot.incometax.TaxEngine.Special;
import com.taxpilot.incometax.TaxEngine.Tier;
import com.taxpilot.rules.RuleVersion;

import tools.jackson.databind.json.JsonMapper;

/** Hand-worked examples for FY 2025-26 / tax year 2026-27 rates. */
class TaxEngineTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final RuleVersion NEW = rule("{\"slabs\":[{\"upTo\":\"400000\",\"rate\":\"0\"},{\"upTo\":\"800000\",\"rate\":\"5\"},{\"upTo\":\"1200000\",\"rate\":\"10\"},{\"upTo\":\"1600000\",\"rate\":\"15\"},{\"upTo\":\"2000000\",\"rate\":\"20\"},{\"upTo\":\"2400000\",\"rate\":\"25\"},{\"upTo\":\"\",\"rate\":\"30\"}]}");
    private static final RuleVersion OLD = rule("{\"slabs\":[{\"upTo\":\"250000\",\"rate\":\"0\"},{\"upTo\":\"500000\",\"rate\":\"5\"},{\"upTo\":\"1000000\",\"rate\":\"20\"},{\"upTo\":\"\",\"rate\":\"30\"}]}");
    private static final RuleVersion NEW_LIMITS = rule("{\"rebateIncomeLimit\":\"1200000\",\"rebateMax\":\"60000\",\"rebateMarginalRelief\":\"yes\"}");
    private static final RuleVersion OLD_LIMITS = rule("{\"rebateIncomeLimit\":\"500000\",\"rebateMax\":\"12500\",\"rebateMarginalRelief\":\"no\"}");
    private static final RuleVersion SURCHARGE = rule("{\"items\":[{\"above\":\"5000000\",\"rate\":\"10\",\"newRegimeRate\":\"10\",\"specialIncomeRate\":\"10\"},{\"above\":\"10000000\",\"rate\":\"15\",\"newRegimeRate\":\"15\",\"specialIncomeRate\":\"15\"},{\"above\":\"20000000\",\"rate\":\"25\",\"newRegimeRate\":\"25\",\"specialIncomeRate\":\"15\"},{\"above\":\"50000000\",\"rate\":\"37\",\"newRegimeRate\":\"25\",\"specialIncomeRate\":\"15\"}]}");
    private static final RuleVersion GAINS = rule("{\"stcgEquityRate\":\"20\",\"ltcgEquityRate\":\"12.5\",\"ltcgEquityExempt\":\"125000\",\"ltcgOtherRate\":\"12.5\"}");
    private static final Special NONE = new Special(TaxEngine.ZERO, TaxEngine.ZERO, TaxEngine.ZERO);

    private static RuleVersion rule(String params) {
        return new RuleVersion(UUID.randomUUID(), UUID.randomUUID(), "T", "T", "VALUES", 1, LocalDate.of(2025, 4, 1), null, "APPROVED", JSON.readTree(params));
    }

    private static BigDecimal tax(boolean fresh, String normal, Special sp) {
        return TaxEngine.individual(new IndividualRules(fresh ? NEW : OLD, fresh ? NEW_LIMITS : OLD_LIMITS, SURCHARGE, GAINS, new BigDecimal("4"), fresh, true), new BigDecimal(normal), sp).payable();
    }

    @ParameterizedTest
    @CsvSource({"true,1200000,0", "true,1210000,10400", "true,1300000,78000", "true,3000000,499200", "true,5000000,1123200", "true,5100000,1227200", "true,6000000,1578720", "false,500000,0", "false,1000000,117000", "false,1500000,273000"})
    void normalIncome(boolean fresh, String income, String expected) {
        assertThat(tax(fresh, income, NONE)).isEqualByComparingTo(expected);
    }

    @Test
    void specialRateGains() {
        // 5 lakh listed short-term gain only: 4 lakh basic exemption is used, 20% on the rest, no rebate in the new regime
        assertThat(tax(true, "0", new Special(new BigDecimal("500000.00"), TaxEngine.ZERO, TaxEngine.ZERO))).isEqualByComparingTo("20800");
        // salary uses the exemption; long-term listed gains are free up to 1.25 lakh
        assertThat(tax(true, "1300000", new Special(TaxEngine.ZERO, new BigDecimal("225000.00"), TaxEngine.ZERO))).isEqualByComparingTo("91000");
    }

    @Test
    void firmsAndCompanies() {
        BigDecimal four = new BigDecimal("4");
        List<Tier> firm = List.of(new Tier(new BigDecimal("10000000"), new BigDecimal("12")));
        assertThat(TaxEngine.flat(new BigDecimal("30"), firm, four, new BigDecimal("5000000.00"), NONE, GAINS).payable()).isEqualByComparingTo("1560000");
        // 1.01 crore: 30.30 lakh + 12% is capped at tax on 1 crore (30 lakh) plus the 1 lakh above it
        assertThat(TaxEngine.flat(new BigDecimal("30"), firm, four, new BigDecimal("10100000.00"), NONE, GAINS).payable()).isEqualByComparingTo("3224000");
        assertThat(TaxEngine.flat(new BigDecimal("22"), List.of(new Tier(TaxEngine.ZERO, BigDecimal.TEN)), four, new BigDecimal("1000000.00"), NONE, GAINS).payable()).isEqualByComparingTo("251680");
    }
}

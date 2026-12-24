package com.taxpilot.incometax;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.taxpilot.incometax.LossSetOff.Head;
import com.taxpilot.incometax.LossSetOff.Losses;

/** Which loss may be used against which income. */
class LossSetOffTest {

    private static BigDecimal n(long v) {
        return new BigDecimal(v + ".00");
    }

    private static Losses losses(long st, long lt, long house, long business, long oldSt, long oldLt) {
        return new Losses(n(st), n(lt), n(house), n(business), n(oldSt), n(oldLt));
    }

    @Test
    void longTermLossNeverReachesShortTermGains() {
        LossSetOff s = new LossSetOff(Map.of(Head.STCG_EQUITY, n(100), Head.LTCG_OTHER, n(40))).run(losses(0, 70, 0, 0, 0, 0), n(0));
        assertThat(s.get(Head.LTCG_OTHER)).isEqualByComparingTo("0");
        assertThat(s.get(Head.STCG_EQUITY)).isEqualByComparingTo("100");
        assertThat(s.carry).containsOnlyKeys("Long-term capital loss").containsValue(n(30));
    }

    @Test
    void shortTermLossUsesBothKindsOfGainsButNoOtherHead() {
        LossSetOff s = new LossSetOff(Map.of(Head.SALARY, n(500), Head.STCG_EQUITY, n(30), Head.LTCG_EQUITY, n(50))).run(losses(100, 0, 0, 0, 0, 0), n(0));
        assertThat(s.get(Head.SALARY)).isEqualByComparingTo("500");
        assertThat(s.get(Head.LTCG_EQUITY)).isEqualByComparingTo("0");
        assertThat(s.carry.get("Short-term capital loss")).isEqualByComparingTo("20");
    }

    @Test
    void businessLossReachesSpecialRateGainsButNotSalary() {
        LossSetOff s = new LossSetOff(Map.of(Head.SALARY, n(500), Head.BUSINESS, n(-100), Head.OTHER, n(20), Head.STCG_EQUITY, n(50))).run(losses(0, 0, 0, 0, 10, 0), n(0));
        assertThat(s.get(Head.SALARY)).isEqualByComparingTo("500");
        assertThat(s.get(Head.STCG_EQUITY)).isEqualByComparingTo("0"); // this year's loss comes before the earlier capital loss
        assertThat(s.carry.get("Business loss")).isEqualByComparingTo("30");
        assertThat(s.carry.get("Short-term capital loss")).isEqualByComparingTo("10");
    }

    @Test
    void houseLossIsLimitedInTheOldRegimeAndLapsesInTheNew() {
        Map<Head, BigDecimal> heads = Map.of(Head.SALARY, n(900_000), Head.HOUSE, n(-250_000));
        LossSetOff old = new LossSetOff(heads).run(losses(0, 0, 0, 0, 0, 0), n(200_000)), fresh = new LossSetOff(heads).run(losses(0, 0, 0, 0, 0, 0), n(0));
        assertThat(old.get(Head.SALARY)).isEqualByComparingTo("700000");
        assertThat(old.carry.get("House property loss")).isEqualByComparingTo("50000");
        assertThat(fresh.get(Head.SALARY)).isEqualByComparingTo("900000");
        assertThat(fresh.houseLapsed).isEqualByComparingTo("250000");
        assertThat(fresh.carry).isEmpty();
    }

    @Test
    void earlierBusinessLossIsForBusinessIncomeOnly() {
        LossSetOff s = new LossSetOff(Map.of(Head.BUSINESS, n(60), Head.OTHER, n(100))).run(losses(0, 0, 0, 90, 0, 0), n(0));
        assertThat(s.get(Head.OTHER)).isEqualByComparingTo("100");
        assertThat(s.carry.get("Business loss")).isEqualByComparingTo("30");
    }
}

package com.taxpilot.filings;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import com.taxpilot.accounting.Money;
import com.taxpilot.rules.RuleVersion;

import tools.jackson.databind.JsonNode;

/** Computes one kind of return from the books and the user's inputs. Implementations never change data in compute(). */
public interface FilingCalculator {

    record Scope(UUID filingId, UUID clientId, String type, UUID gstRegistrationId, LocalDate from, LocalDate to, JsonNode inputs) {

        public BigDecimal amount(String field) {
            String t = inputs.path(field).asString("");
            return t.isBlank() ? Money.ZERO : Money.parse(t, field);
        }

        public String text(String field) {
            return inputs.path(field).asString("").trim();
        }

        public boolean yes(String field) {
            return "yes".equals(text(field)) || "true".equals(text(field));
        }
    }

    record Column(String label, boolean numeric) {
    }

    record Section(String title, List<Column> columns, List<List<String>> rows, String note) {
    }

    record Figure(String label, String value) {
    }

    /** What every return shows and exports: key figures, tables, warnings, things that block approval, and machine values. */
    record Result(List<Figure> figures, List<Section> sections, List<String> warnings, List<String> blockers, Object values,
                  List<RuleVersion> rules) {

        public Result() {
            this(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), java.util.Map.of(), new ArrayList<>());
        }

        public Result with(Object newValues) {
            return new Result(figures, sections, warnings, blockers, newValues, rules);
        }

        public Result figure(String label, BigDecimal v) {
            figures.add(new Figure(label, Money.str(v)));
            return this;
        }

        public Result section(String title, String columns, List<List<String>> rows, String note) {
            sections.add(new Section(title, Arrays.stream(columns.split("\\|"))
                    .map(c -> c.startsWith("#") ? new Column(c.substring(1), true) : new Column(c, false)).toList(), rows, note));
            return this;
        }
    }

    boolean supports(String type);

    boolean needsRegistration();

    /** False for schedules that end with approval, such as depreciation. */
    default boolean fileable() {
        return true;
    }

    Result compute(Scope s);

    /** Whether an official upload file can be made for this type and period. */
    default boolean hasPortalFile(String type, LocalDate periodEnd) {
        return false;
    }

    default String portalFileExtension() {
        return "json";
    }

    /** Official upload file, when the type has one. */
    default byte[] portalFile(Scope s, JsonNode data) {
        return null;
    }

    default void onApproved(Scope s, JsonNode values) {
    }

    default void onReopened(Scope s) {
    }

    default void onFiled(Scope s, JsonNode values, LocalDate filedOn) {
    }

    /** Prefix of the compliance calendar items this filing completes. */
    default String calendarPrefix(String type) {
        return null;
    }
}

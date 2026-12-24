import type { FormField } from "@/components/form-dialog";

const amt = (name: string, label: string, hint?: string): FormField => ({ name, label, type: "amount", hint });

/** Facts the books cannot supply, by kind of return. Blank means nil. */
export const RETURN_INPUTS: Record<string, FormField[]> = {
  GSTR1: [],
  GSTR3B: [{ name: "filingDate", label: "Expected filing date", type: "date", hint: "Used for interest and late fee" }, amt("otherExempt", "Other exempt supplies", "Non-GST sales, and sales where the buyer pays the tax. Added to the exempt share for Rules 42 and 43"), amt("openingIgst", "Opening IGST credit", "Only for the first return prepared here"), amt("openingCgst", "Opening CGST credit"), amt("openingSgst", "Opening SGST credit")],
  GSTR9: [],
  TDS_STATEMENT: [{ name: "filingDate", label: "Expected filing date", type: "date", hint: "Used for the late filing fee" }],
  TCS_STATEMENT: [{ name: "filingDate", label: "Expected filing date", type: "date", hint: "Used for the late filing fee" }],
  DEPRECIATION: [],
  TAX_AUDIT: [],
  INCOME_TAX: [
    { name: "regime", label: "Regime", type: "select", options: [{ value: "NEW", label: "New regime" }, { value: "OLD", label: "Old regime" }], hint: "Blank picks the cheaper one" },
    { name: "age", label: "Age during the year", type: "select", options: [{ value: "60", label: "60 to 79" }, { value: "80", label: "80 or above" }], hint: "Blank means below 60" },
    { name: "filingDate", label: "Expected filing date", type: "date" }, { name: "nonResident", label: "Non-resident", type: "checkbox" },
    amt("salary", "Gross salary"), amt("exemptAllowances", "Exempt allowances"), amt("professionalTax", "Professional tax"), amt("rentReceived", "Rent received"), amt("municipalTax", "Municipal tax paid"), amt("homeLoanInterest", "Home loan interest"),
    amt("presumptiveIncome", "Presumptive business income"), amt("disallowances", "Business expenses not allowed"), amt("otherAllowances", "Other business allowances"), amt("incomeOfOtherHeads", "Income in the books taxed under other heads"), amt("broughtForwardBusinessLoss", "Business loss brought forward"),
    amt("stcgEquity", "Short-term gain: listed shares"), amt("ltcgEquity", "Long-term gain: listed shares"), amt("stcgOther", "Short-term gain: other"), amt("ltcgOther", "Long-term gain: other"),
    amt("savingsInterest", "Savings bank interest"), amt("otherInterest", "Other interest"), amt("dividend", "Dividend"), amt("otherIncome", "Other income"),
    amt("d80C", "80C investments"), amt("d80CCD1B", "80CCD(1B) NPS"), amt("employerNps", "Employer's NPS contribution"), amt("d80D", "80D health insurance: self"), amt("d80DParents", "80D: parents"), { name: "parentsSenior", label: "Parents are 60 or above", type: "checkbox" }, amt("otherDeductions", "Other deductions"),
    amt("tdsCredit", "TDS and TCS credit", "Blank uses the accepted 26AS lines"),
  ],
};
/** Checkboxes are sent as "yes" and blanks are left out. */
export function toInputs(v: Record<string, string>): Record<string, string> {
  return Object.fromEntries(Object.entries(v).filter(([, x]) => x !== "" && x !== "false").map(([k, x]) => [k, x === "true" ? "yes" : x]));
}
export const fromInputs = (i: Record<string, string>) => Object.fromEntries(Object.entries(i).map(([k, x]) => [k, x === "yes" ? "true" : String(x)]));

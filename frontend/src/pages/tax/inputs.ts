import type { FormField } from "@/components/form-dialog";

const amt = (name: string, label: string, hint?: string): FormField => ({ name, label, type: "amount", hint });

const tdsInputs: FormField[] = [{ name: "filingDate", label: "Expected filing date", type: "date", hint: "Used for the late filing fee" }, { name: "previousToken", label: "Token number of the last statement of this form", max: 15, hint: "15 digits. Blank uses the one recorded here" }];
const presumptive = (v: Record<string, string>) => !!v.presumptiveIncome;
/** One figure for every year, or one for each year. */
const each = (name: string, label: string, hint?: string): FormField => ({ name, label, max: 100, hint: hint ?? "One figure, or one for each year: 15; 12; 10" });

/** Facts the books cannot supply, by kind of return. Blank means nil. */
export const RETURN_INPUTS: Record<string, FormField[]> = {
  GSTR1: [],
  GSTR3B: [{ name: "filingDate", label: "Expected filing date", type: "date", hint: "Used for interest and late fee" }, amt("otherExempt", "Other exempt supplies", "Non-GST sales, and sales where the buyer pays the tax. Added to the exempt share for Rules 42 and 43"), amt("openingIgst", "Opening IGST credit", "Only for the first return prepared here"), amt("openingCgst", "Opening CGST credit"), amt("openingSgst", "Opening SGST credit")],
  GSTR9: [],
  TDS_STATEMENT: tdsInputs, TDS_SALARY: tdsInputs, TDS_NON_RESIDENT: tdsInputs,
  TCS_STATEMENT: [{ name: "filingDate", label: "Expected filing date", type: "date", hint: "Used for the late filing fee" }],
  DEPRECIATION: [],
  TAX_AUDIT: [],
  CMA: [
    { name: "years", label: "Years to project", type: "number", hint: "1 to 5. Blank means 3" }, each("salesGrowth", "Sales growth, %"), each("materialPercent", "Materials, % of sales", "Blank keeps the last year's share"), each("expenseGrowth", "Growth of other costs, %", "Blank follows sales"),
    each("taxPercent", "Income tax, % of profit"), each("interestRate", "Interest rate, %", "Blank keeps the last year's rate"), each("depreciationPercent", "Depreciation, %", "Blank keeps the last year's rate"),
    each("capex", "Fixed assets to buy"), each("newTermLoan", "New term loans"), each("termLoanRepayment", "Term loan repayments"), each("bankLimit", "Working capital limit", "Blank keeps the present borrowing"),
    each("capitalIntroduced", "Capital to be brought in"), each("drawings", "Drawings or dividend"), each("receivableDays", "Days customers take to pay", "Blank keeps the present level, as for the next two"), each("stockDays", "Days of stock"), each("payableDays", "Days taken to pay suppliers"),
  ],
  INCOME_TAX: [
    { name: "regime", label: "Regime", type: "select", options: [{ value: "NEW", label: "New regime" }, { value: "OLD", label: "Old regime" }], hint: "Blank picks the cheaper one" },
    { name: "age", label: "Age during the year", type: "select", options: [{ value: "60", label: "60 to 79" }, { value: "80", label: "80 or above" }], hint: "Blank means below 60" },
    { name: "filingDate", label: "Expected filing date", type: "date" }, { name: "nonResident", label: "Non-resident", type: "checkbox" },
    amt("salary", "Gross salary"), amt("exemptAllowances", "Exempt allowances"), amt("professionalTax", "Professional tax"), amt("rentReceived", "Rent received"), amt("municipalTax", "Municipal tax paid"), amt("homeLoanInterest", "Home loan interest"),
    amt("presumptiveIncome", "Presumptive business income"),
    { name: "presumptiveSection", label: "Presumptive section", type: "select", options: [{ value: "44AD", label: "44AD: business" }, { value: "44ADA", label: "44ADA: profession" }], when: presumptive }, { ...amt("turnoverBank", "Turnover received through banks"), when: presumptive }, { ...amt("turnoverCash", "Turnover received in cash"), when: presumptive },
    { name: "businessName", label: "Name of the business", max: 75, when: presumptive }, { name: "businessCode", label: "Business code", max: 7, hint: "From the department's list, for example 09028", when: presumptive },
    amt("disallowances", "Business expenses not allowed"), amt("otherAllowances", "Other business allowances"), amt("incomeOfOtherHeads", "Income in the books taxed under other heads"), 
    amt("stcgEquity", "Short-term gain: listed shares"), amt("ltcgEquity", "Long-term gain: listed shares"), amt("stcgOther", "Short-term gain: other"), amt("ltcgOther", "Long-term gain: other"),
    amt("shortTermLoss", "Short-term capital loss", "Loss of this year. Enter gains above before taking it off"), amt("longTermLoss", "Long-term capital loss", "Set off against long-term gains only"),
    amt("broughtForwardBusinessLoss", "Earlier business loss", "From the last 8 years"), amt("broughtForwardHouseLoss", "Earlier house property loss"), amt("broughtForwardShortTermLoss", "Earlier short-term capital loss"), amt("broughtForwardLongTermLoss", "Earlier long-term capital loss"),
    amt("savingsInterest", "Savings bank interest"), amt("otherInterest", "Other interest"), amt("dividend", "Dividend"), amt("otherIncome", "Other income"),
    amt("d80C", "80C investments"), amt("d80CCD1B", "80CCD(1B) NPS"), amt("employerNps", "Employer's NPS contribution"), amt("d80D", "80D health insurance: self"), amt("d80DParents", "80D: parents"), { name: "parentsSenior", label: "Parents are 60 or above", type: "checkbox" }, amt("otherDeductions", "Other deductions"),
    amt("profitDeductions", "Profit-linked deductions", "80-IA to 80RRB and 10AA. They bring in alternate minimum tax. Enter 80P under other deductions"), amt("amtAddBack", "Add back for alternate minimum tax", "35AD deduction above normal depreciation"),
    amt("bookProfitAdditions", "Companies: add to book profit", "Income tax, deferred tax, reserves, provisions for losses and revaluation depreciation in the profit and loss account"), amt("bookProfitReductions", "Companies: take off book profit", "Exempt income, and the lower of loss or depreciation brought forward in the books"),
    amt("minimumTaxCredit", "Earlier minimum tax credit", "MAT or AMT credit from the last 15 years"),
    amt("tdsCredit", "TDS and TCS credit", "Blank uses the accepted 26AS lines"),
    { name: "fatherName", label: "Father's name", max: 125, hint: "For the draft return file" }, { name: "verifyPlace", label: "Place of signing", max: 25 },
    { name: "employerCategory", label: "Kind of employer", type: "select", options: [["OTH", "Private or other"], ["CGOV", "Central Government"], ["SGOV", "State Government"], ["PSU", "Public sector"], ["PE", "Pensioner: Central Government"], ["PESG", "Pensioner: State Government"], ["PEPS", "Pensioner: public sector"], ["PEO", "Pensioner: other"]].map(([value, label]) => ({ value, label })) },
  ],
};
/** Checkboxes are sent as "yes" and blanks are left out. */
export function toInputs(v: Record<string, string>): Record<string, string> {
  return Object.fromEntries(Object.entries(v).filter(([, x]) => x !== "" && x !== "false").map(([k, x]) => [k, x === "true" ? "yes" : x]));
}
export const fromInputs = (i: Record<string, string>) => Object.fromEntries(Object.entries(i).map(([k, x]) => [k, x === "yes" ? "true" : String(x)]));

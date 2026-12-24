import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { JsonEditor, blankLike, labelOf } from "./json-editor";

describe("rule value editor", () => {
  it("names fields in words", () => {
    expect(labelOf("ltcgEquityExempt")).toBe("LTCG equity exempt");
    expect(labelOf("upTo")).toBe("Up to");
  });
  it("adds a blank row with the same columns", () => {
    expect(blankLike({ upTo: "250000", rate: "5", list: [1] })).toEqual({ upTo: "", rate: "", list: [] });
    const change = vi.fn();
    render(<JsonEditor value={{ slabs: [{ upTo: "250000", rate: "0" }] }} onChange={change} />);
    fireEvent.click(screen.getByRole("button", { name: "Add row" }));
    expect(change).toHaveBeenCalledWith({ slabs: [{ upTo: "250000", rate: "0" }, { upTo: "", rate: "" }] });
    fireEvent.change(screen.getByLabelText("Rate"), { target: { value: "5" } });
    expect(change).toHaveBeenLastCalledWith({ slabs: [{ upTo: "250000", rate: "5" }] });
  });
});

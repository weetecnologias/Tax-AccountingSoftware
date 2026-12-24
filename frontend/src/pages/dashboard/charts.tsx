import { Bar, BarChart, CartesianGrid, Cell, ResponsiveContainer, Tooltip, XAxis, YAxis } from "recharts";

const STATUS_COLORS: Record<string, string> = {
  DRAFT: "#9aa5a0",
  DOCUMENTS_PENDING: "#E9A23B",
  UNDER_VERIFICATION: "#d4912f",
  READY_FOR_APPROVAL: "#4f9d86",
  ACTIVE: "#26846B",
  ON_HOLD: "#c98a2c",
  CLOSED: "#D9534F",
  UPLOADED: "#E9A23B",
  DUPLICATE_SUSPECTED: "#D9534F",
  REVIEW_REQUIRED: "#d4912f",
  APPROVED: "#26846B",
  REJECTED: "#b94a47",
  ARCHIVED: "#9aa5a0",
};

export function StatusChart({ data }: { data: { status: string; label: string; count: number }[] }) {
  return (
    <ResponsiveContainer width="100%" height="100%">
      <BarChart data={data} layout="vertical" margin={{ left: 20 }}>
        <CartesianGrid strokeDasharray="3 3" horizontal={false} stroke="#e2e7e4" />
        <XAxis type="number" allowDecimals={false} tick={{ fontSize: 11, fill: "#69756F" }} />
        <YAxis type="category" dataKey="label" width={130} tick={{ fontSize: 11, fill: "#69756F" }} />
        <Tooltip cursor={{ fill: "#E8F3EE" }} />
        <Bar dataKey="count" name="Count" radius={[0, 4, 4, 0]}>
          {data.map((e) => <Cell key={e.status} fill={STATUS_COLORS[e.status] ?? "#26846B"} />)}
        </Bar>
      </BarChart>
    </ResponsiveContainer>
  );
}

export function UploadsChart({ data }: { data: { label: string; count: number }[] }) {
  return (
    <ResponsiveContainer width="100%" height="100%">
      <BarChart data={data}>
        <CartesianGrid strokeDasharray="3 3" vertical={false} stroke="#e2e7e4" />
        <XAxis dataKey="label" tick={{ fontSize: 11, fill: "#69756F" }} />
        <YAxis allowDecimals={false} tick={{ fontSize: 11, fill: "#69756F" }} width={30} />
        <Tooltip cursor={{ fill: "#E8F3EE" }} />
        <Bar dataKey="count" name="Uploads" fill="#26846B" radius={[4, 4, 0, 0]} />
      </BarChart>
    </ResponsiveContainer>
  );
}

import { useEffect, useRef } from "react";
import { Link } from "react-router-dom";
import * as echarts from "echarts/core";
import { LineChart, PieChart } from "echarts/charts";
import {
  GridComponent,
  TooltipComponent,
  AriaComponent,
} from "echarts/components";
import { CanvasRenderer } from "echarts/renderers";
import {
  Activity,
  Boxes,
  Database,
  Layers3,
  ShieldAlert,
  ArrowUpRight,
} from "lucide-react";
import { fmt, stamp, useRead, type Scan, type LogRow } from "./console";
import {
  Badge,
  Empty,
  ErrorLine,
  PageHeading,
  Panel,
  ScanScope,
} from "./widgets";

echarts.use([
  LineChart,
  PieChart,
  GridComponent,
  TooltipComponent,
  AriaComponent,
  CanvasRenderer,
]);
function Chart({
  options,
  label,
}: {
  options: echarts.EChartsCoreOption;
  label: string;
}) {
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    const chart = echarts.init(ref.current);
    chart.setOption({ ...options, animation: false, aria: { enabled: true } });
    const observer = new ResizeObserver(() => chart.resize());
    observer.observe(ref.current!);
    return () => {
      observer.disconnect();
      chart.dispose();
    };
  }, [options]);
  return <div className="chart" ref={ref} role="img" aria-label={label} />;
}
const palette = [
  "#308874",
  "#6b94ca",
  "#bf883d",
  "#da6a56",
  "#66717e",
  "#a597b4",
];
export default function Dashboard() {
  const overview = useRead<{
    records: number;
    activeApplications: number;
    streams: number;
    openViolations: number;
    lastScan: (Scan & { applicationId: string; streamId: string }) | null;
  }>("/analytics/overview");
  const ingestion = useRead<{
    hours: { hour: string; records: number }[];
    severity: { level: string; records: number }[];
  }>("/analytics/ingestion");
  const recent = useRead<{ items: LogRow[] }>("/logs?limit=5");
  const { data: d } = overview,
    hours = ingestion.data?.hours || [],
    levels = ingestion.data?.severity || [];
  return (
    <>
      <PageHeading title="Workspace overview">
        <Link className="button" to="/logs">
          Explore logs <ArrowUpRight size={15} />
        </Link>
      </PageHeading>
      <ErrorLine error={overview.error || ingestion.error || recent.error} />
      <div className="metrics">
        {[
          { name: "Signed records", n: d?.records, icon: Database },
          {
            name: "Active applications",
            n: d?.activeApplications,
            icon: Boxes,
          },
          { name: "Streams", n: d?.streams, icon: Layers3 },
          { name: "Open violations", n: d?.openViolations, icon: ShieldAlert },
        ].map(({ name, n, icon: Icon }) => (
          <div className="metric" key={name}>
            <div>
              <Icon size={17} />
              <span>{name}</span>
            </div>
            <strong>{n == null ? "—" : fmt(n)}</strong>
          </div>
        ))}
      </div>
      <div className="dashboard-grid">
        <Panel title="Ingestion rate">
          <div className="chart-caption">
            Records per hour · last 24 hourly buckets
          </div>
          <Chart
            label={
              "Hourly ingestion. " +
              hours.reduce((s, b) => s + b.records, 0) +
              " records in the displayed period."
            }
            options={{
              grid: { left: 44, right: 18, top: 20, bottom: 35 },
              tooltip: { trigger: "axis" },
              xAxis: {
                type: "category",
                data: hours.map((b) =>
                  new Date(b.hour).toLocaleTimeString([], {
                    hour: "2-digit",
                    minute: "2-digit",
                  }),
                ),
                axisLabel: { color: "#63726d", hideOverlap: true },
                axisLine: { lineStyle: { color: "#d1dbd6" } },
              },
              yAxis: {
                type: "value",
                minInterval: 1,
                splitLine: { lineStyle: { color: "#e5ebe7", type: "dashed" } },
              },
              series: [
                {
                  type: "line",
                  data: hours.map((b) => b.records),
                  showSymbol: false,
                  lineStyle: { width: 3, color: palette[0] },
                  areaStyle: { color: "rgba(48,136,116,.12)" },
                },
              ],
            }}
          />
        </Panel>
        <Panel title="Severity distribution">
          <div className="chart-caption">
            Volume by level · last 24 hourly buckets
          </div>
          {levels.length ? (
            <>
              <Chart
                label={levels.map((x) => x.level + " " + x.records).join(", ")}
                options={{
                  color: palette,
                  tooltip: { trigger: "item" },
                  series: [
                    {
                      type: "pie",
                      radius: ["49%", "72%"],
                      label: { show: false },
                      data: levels.map((l) => ({
                        name: l.level,
                        value: l.records,
                      })),
                    },
                  ],
                }}
              />
              <div className="legend">
                {levels.map((l, i) => (
                  <span key={l.level}>
                    <i style={{ background: palette[i] }} />
                    {l.level} {fmt(l.records)}
                  </span>
                ))}
              </div>
            </>
          ) : (
            <Empty>No events in this period</Empty>
          )}
        </Panel>
      </div>
      <Panel title="Latest verification" link="/jobs">
        {d?.lastScan ? (
          <div className="scan-strip">
            <Activity />
            <div>
              <strong>
                {d.lastScan.applicationId} / {d.lastScan.streamId}
              </strong>
              <ScanScope scan={d.lastScan} />
            </div>
            <Badge value={d.lastScan.outcome} />
          </div>
        ) : (
          <Empty>No completed verification runs</Empty>
        )}
      </Panel>
      <Panel title="Recent records" link="/logs">
        {recent.data?.items.length ? (
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>Event</th>
                  <th>Application / stream</th>
                  <th>Level</th>
                  <th>Source time</th>
                </tr>
              </thead>
              <tbody>
                {recent.data.items.map((r) => (
                  <tr key={r.id}>
                    <td>
                      <Link to={"/logs/" + r.id}>{r.event}</Link>
                    </td>
                    <td>
                      {r.applicationId} / {r.streamId}
                    </td>
                    <td>
                      <Badge value={r.level} />
                    </td>
                    <td>{stamp(r.sourceTime)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <Empty>No signed records yet</Empty>
        )}
      </Panel>
    </>
  );
}

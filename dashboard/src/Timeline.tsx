import { count } from "./parts";

export interface Moment {
  name: string;
  /** Milliseconds since 1970. */
  start: number;
  /** Null while there is no answer yet. */
  end: number | null;
  answer: string;
  failed: boolean;
  reply?: string | null;
}

/** Whole units are enough: the point is to see how the gaps compare. */
function span(ms: number): string {
  if (ms < 1000) return `${Math.round(ms)} ms`;
  if (ms < 60_000) return count(Number((ms / 1000).toFixed(ms < 10_000 ? 1 : 0)), "second");
  if (ms < 3_600_000) return count(Math.round(ms / 60_000), "minute");
  return count(Number((ms / 3_600_000).toFixed(1)), "hour");
}

/**
 * One row for each webhook sent, all on the same clock. Bars that start together were sent together.
 * Everything the bars show is also written in the row.
 */
export function Timeline({ moments }: { moments: Moment[] }) {
  if (moments.length === 0) return null;
  const first = Math.min(...moments.map((moment) => moment.start));
  const last = Math.max(...moments.map((moment) => moment.end ?? moment.start));
  const total = Math.max(last - first, 1);
  return (
    <ol className="timeline">
      {moments.map((moment, i) => {
        const wait = moment.start - first;
        return (
          <li key={i}>
            <span className="timeline-name">{moment.name}</span>
            <span className="timeline-start">{wait < 1 ? "at the start" : `${span(wait)} later`}</span>
            <span className="timeline-track" aria-hidden="true">
              <span
                className={moment.failed ? "timeline-bar failed" : "timeline-bar"}
                style={{
                  left: `${(wait / total) * 100}%`,
                  width: `${(((moment.end ?? moment.start) - moment.start) / total) * 100}%`,
                }}
              />
            </span>
            <span className="timeline-answer">
              {moment.answer}
              {moment.end !== null ? <span className="timeline-took"> in {span(moment.end - moment.start)}</span> : null}
            </span>
            {moment.reply ? <code className="timeline-reply">{moment.reply}</code> : null}
          </li>
        );
      })}
    </ol>
  );
}

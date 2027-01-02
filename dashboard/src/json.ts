const TOKEN = /"(?:\\.|[^"\\])*"|[{}[\],:]|[^\s{}[\],:"]+/g;

/** Adds line breaks only, because JSON.stringify(JSON.parse(text)) would lose digits of long numbers.
 * Null when the text is not JSON. */
export function indent(text: string): string | null {
  try {
    JSON.parse(text);
  } catch {
    return null;
  }
  const tokens = text.match(TOKEN) ?? [];
  let depth = 0;
  let out = "";
  const line = () => "\n" + "  ".repeat(depth);
  tokens.forEach((token, i) => {
    if (token === "{" || token === "[") {
      depth++;
      out += token + (/[}\]]/.test(tokens[i + 1]) ? "" : line());
    } else if (token === "}" || token === "]") {
      depth--;
      out += (/^[{[]$/.test(tokens[i - 1]) ? "" : line()) + token;
    } else if (token === ",") out += token + line();
    else out += token === ":" ? ": " : token;
  });
  return out;
}

export interface JsonField {
  /** A JSON pointer, such as /data/reference. */
  path: string;
  value: string | number;
}

/** Every text and number in the webhook, so that a field can be picked instead of typed. */
export function fields(text: string): JsonField[] {
  const found: JsonField[] = [];
  const visit = (value: unknown, path: string) => {
    if (typeof value === "string" || typeof value === "number") found.push({ path, value });
    else if (value && typeof value === "object") {
      for (const [key, child] of Object.entries(value)) {
        visit(child, `${path}/${key.replaceAll("~", "~0").replaceAll("/", "~1")}`);
      }
    }
  };
  try {
    visit(JSON.parse(text), "");
  } catch {
    return [];
  }
  return found.filter((field) => field.path !== "");
}

const REFERENCES = [
  /^(transaction|payment|tx|trx)_?(reference|ref)$/i,
  // Less certain, because an account can have a reference too.
  /^reference$/i,
];
const PAYMENT_ID = /\/(transfer|payment|transaction|charge)\/(data\/)?id$/i;
const AMOUNT = /^amount(_?paid)?$/i;
const DATE = /(_at|At|_on|On|date|Date)$/;
const EVENT_ID = /^\/((data|event)\/)?(id|event_?id)$/i;

/** Likely fields by their names, which are much the same from one provider to another. Empty when unsure. */
export function guess(all: JsonField[]) {
  const name = (field: JsonField) => field.path.slice(field.path.lastIndexOf("/") + 1);
  const text = (field: JsonField) => typeof field.value === "string" && field.value !== "";
  const reference =
    REFERENCES.map((names) => all.find((field) => text(field) && names.test(name(field)))).find(Boolean) ??
    all.find((field) => text(field) && PAYMENT_ID.test(field.path));
  const amount = all.find((field) => field.value !== "" && AMOUNT.test(name(field)) && !Number.isNaN(Number(field.value)));
  const date = all.find((field) => DATE.test(name(field)) && !Number.isNaN(new Date(field.value).getTime()));
  return {
    reference: reference?.path ?? "",
    amount: amount?.path ?? "",
    date: date?.path ?? "",
    unique: all.filter((field) => EVENT_ID.test(field.path)).map((field) => field.path),
  };
}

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

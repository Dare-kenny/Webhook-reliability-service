import useSWR, { mutate } from "swr";

export interface Me {
  login: string;
  verificationCode: string;
  verificationPath: string;
  verificationDnsPrefix: string;
  /** Null when this copy of the service has no GitHub App. */
  chooseReposUrl: string | null;
  receiveUrl: string;
}

/** The ways to prove that a server is yours. */
export type Proof = "GITHUB" | "DNS" | "FILE";

/** The API calls this an endpoint. */
export interface Server {
  id: string;
  name: string;
  ingestKey: string;
  targetUrl: string;
  verifiedAt: string | null;
  createdAt: string;
  signatureSaved: boolean;
  /** The ones that can work for this server, easiest first. */
  proofs: Proof[];
  /** The tests need a new proof. Webhooks still arrive. */
  proofRanOut: boolean;
}

export type DeliveryStatus = "PENDING" | "DELIVERING" | "SUCCEEDED" | "DEAD";

export interface WebhookSummary {
  id: string;
  receivedAt: string;
  status: DeliveryStatus | null;
  attemptCount: number | null;
}

export interface Attempt {
  attemptNumber: number;
  startedAt: string;
  finishedAt: string | null;
  statusCode: number | null;
  error: string | null;
  responseSnippet: string | null;
}

export interface Delivery {
  id: string;
  status: DeliveryStatus;
  dueAt: string;
  createdAt: string;
  finishedAt: string | null;
  attempts: Attempt[];
}

export interface Webhook {
  id: string;
  endpointId: string;
  receivedAt: string;
  deliveries: Delivery[];
}

export interface Content {
  headers: Record<string, string>;
  body: string;
  base64: boolean;
}

export interface Signature {
  /** KNOWN is every way in the presets together. */
  method: "KNOWN" | "HMAC" | "TOKEN" | "NONE";
  header: string | null;
  timestampHeader: string | null;
  algorithm: "SHA1" | "SHA256" | "SHA512" | null;
  encoding: "HEX" | "HEX_UPPERCASE" | "BASE64" | "HEX_THEN_BASE64" | null;
  signedText: string | null;
  headerValue: string | null;
}

export interface Preset {
  name: string;
  settings: Signature;
}

/** Either a webhook that arrived, or one pasted in. */
export interface Sample {
  eventId?: string | null;
  headers?: Record<string, string> | null;
  body?: string | null;
}

export interface RunRequest {
  testServer: boolean;
  event: Sample;
  referencePath: string;
  uniquePaths?: string[] | null;
  amountPath?: string | null;
  datePath?: string | null;
  earlierEvent?: Sample | null;
  creditsAfterBoth?: number | null;
  /** Sends the real payment, for servers that ask the provider about each one. */
  keepReference?: boolean | null;
}

export interface TestSetup {
  signature: Signature | null;
  lastRequest: RunRequest | null;
}

export type RunStatus = "RUNNING" | "FINISHED" | "STOPPED" | "INTERRUPTED";

export interface RunSummary {
  id: string;
  status: RunStatus;
  problem: string | null;
  startedAt: string;
  passed: number;
  failed: number;
  checkYourself: number;
  skipped: number;
}

export type Outcome = "PASSED" | "FAILED" | "CHECK_YOURSELF" | "SKIPPED";

export interface TestResult {
  test: string;
  outcome: Outcome;
  reason: string;
  /** What to change if the result is wrong. */
  fix: string | null;
  creditsExpected: number | null;
  requests: {
    reference: string;
    sentAt: string;
    durationMs: number;
    statusCode: number | null;
    error: string | null;
    responseSnippet: string | null;
  }[];
}

export interface Report {
  id: string;
  endpointId: string;
  status: RunStatus;
  problem: string | null;
  startedAt: string;
  finishedAt: string | null;
  results: TestResult[];
}

export interface ApiKey {
  id: string;
  name: string;
  hint: string;
}

export class ApiError extends Error {
  readonly status: number;

  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

async function request(method: string, path: string, body?: unknown): Promise<Response> {
  // Proves the request comes from this page. Another site cannot read the cookie to copy it.
  const csrf = /(?:^|; )XSRF-TOKEN=([^;]+)/.exec(document.cookie)?.[1] ?? "";
  let response: Response;
  try {
    response = await fetch(path, {
      method,
      headers: { "Content-Type": "application/json", "X-XSRF-TOKEN": decodeURIComponent(csrf) },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch {
    throw new ApiError(0, "The service could not be reached. Check your connection and try again.");
  }
  if (!response.ok) {
    const problem = await response.json().catch(() => ({}));
    // The sign-in has ended, so the start page takes over.
    if (response.status === 401 && path !== "/api/me") void mutate("/api/me");
    throw new ApiError(
      response.status,
      problem.detail ?? `The service answered ${response.status}. Reload the page and try again.`,
    );
  }
  return response;
}

export async function load<T>(path: string): Promise<T> {
  return (await request("GET", path)).json();
}

export async function send<T = void>(method: string, path: string, body?: unknown): Promise<T> {
  const response = await request(method, path, body);
  // Deleting answers with nothing, and signing out with a page.
  return (response.headers.get("content-type")?.includes("json") ? response.json() : undefined) as T;
}

/** Null when nobody is signed in. */
export function useMe() {
  return useSWR<Me | null>("/api/me", (path: string) =>
    load<Me>(path).catch((error) => {
      if (error instanceof ApiError && error.status === 401) return null;
      throw error;
    }),
  );
}

export function useServers() {
  return useSWR<Server[]>("/api/endpoints");
}

export function receivingAddress(me: Me, server: Server): string {
  return `${me.receiveUrl.replace(/\/$/, "")}/in/${server.ingestKey}`;
}

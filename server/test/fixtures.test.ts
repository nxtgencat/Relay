import { describe, expect, test } from "bun:test";
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";

import {
  heartbeatRequestSchema,
  heartbeatResponseSchema,
  reportMessageRequestSchema,
  sendMessageRequestSchema,
  sendMessageResponseSchema,
} from "../src/protocol/schemas.ts";

/**
 * Golden fixtures (protocol/v1/*.json at repo root): generated from the
 * protocol Zod schemas by scripts/gen-golden.ts. Each fixture must parse
 * cleanly against its schema and survive a parse/re-serialize round-trip.
 */
const DIR = join(import.meta.dir, "..", "..", "protocol", "v1");

const CASES = [
  { file: "send-message.request.json", schema: sendMessageRequestSchema },
  { file: "send-message.response.json", schema: sendMessageResponseSchema },
  { file: "report.request.json", schema: reportMessageRequestSchema },
  { file: "heartbeat.request.json", schema: heartbeatRequestSchema },
  { file: "heartbeat.response.json", schema: heartbeatResponseSchema },
] as const;

describe("golden fixtures protocol/v1", () => {
  test("exactly the expected fixture files exist", () => {
    const files = readdirSync(DIR).sort();
    expect(files).toEqual(CASES.map((c) => c.file).sort());
  });

  for (const { file, schema } of CASES) {
    test(`${file} parses against its schema and round-trips`, () => {
      const raw = readFileSync(join(DIR, file), "utf8");
      const parsed: unknown = JSON.parse(raw);
      const result = schema.parse(parsed);
      expect(JSON.parse(JSON.stringify(result))).toEqual(parsed);
    });
  }
});

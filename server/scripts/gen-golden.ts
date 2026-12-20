/**
 * Generate the golden wire fixtures (protocol/v1/*.json at repo root) from
 * the protocol Zod schemas. Run: bun run scripts/gen-golden.ts
 * Each example is parsed through its schema before writing, so a fixture
 * can never drift from the contract it documents.
 */
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";

import {
  heartbeatRequestSchema,
  heartbeatResponseSchema,
  reportMessageRequestSchema,
  sendMessageRequestSchema,
  sendMessageResponseSchema,
} from "../src/protocol/schemas.ts";

const NOW = 1_735_689_600_000;

const fixtures = [
  {
    file: "send-message.request.json",
    schema: sendMessageRequestSchema,
    example: {
      to: "+14155552671",
      body: "Hello from Relay",
      subscription_ref: "default",
      client_ref: "smoke-1",
    },
  },
  {
    file: "send-message.response.json",
    schema: sendMessageResponseSchema,
    example: {
      message: {
        id: "0192b8f0-0000-7000-8000-000000000001",
        account_id: "acc_primary",
        device_id: null,
        direction: "out",
        to: "+14155552671",
        from: null,
        state: "pending",
        subscription_ref: "default",
        client_ref: "smoke-1",
        scheduled_at: NOW,
        expires_at: NOW + 3_600_000,
        attempts: 0,
        error_code: null,
        sent_at: null,
        delivered_at: null,
        received_at: null,
        created_at: NOW,
        updated_at: NOW,
        body: "Hello from Relay",
      },
    },
  },
  {
    file: "report.request.json",
    schema: reportMessageRequestSchema,
    example: {
      event: "sent",
      parts: [{ index: 0, result: "ok" }],
      part_count: 1,
      at: NOW,
    },
  },
  {
    file: "heartbeat.request.json",
    schema: heartbeatRequestSchema,
    example: {
      battery: 87,
      sims: [
        {
          slot: 0,
          sub_id: 101,
          carrier: "Example Mobile",
          number_last4: "4567",
        },
      ],
      app_version: "0.1.0",
    },
  },
  {
    file: "heartbeat.response.json",
    schema: heartbeatResponseSchema,
    example: {
      server_time: NOW,
      heartbeat_interval_s: 60,
      sms_per_minute: 30,
    },
  },
] as const;

const outDir = join(import.meta.dir, "..", "..", "protocol", "v1");
mkdirSync(outDir, { recursive: true });

for (const { file, schema, example } of fixtures) {
  const parsed = schema.parse(example);
  const text = `${JSON.stringify(parsed, null, 2)}\n`;
  writeFileSync(join(outDir, file), text);
  process.stdout.write(`wrote protocol/v1/${file}\n`);
}

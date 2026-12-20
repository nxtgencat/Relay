import { accounts } from "./accounts.ts";
import { apiKeys } from "./api-keys.ts";
import { devices } from "./devices.ts";
import { idempotencyKeys } from "./idempotency.ts";
import { inboundMessages, messageEvents, messages } from "./messages.ts";
import { pairings } from "./pairings.ts";
import { settings } from "./settings.ts";
import { webhookDeliveries, webhooks } from "./webhooks.ts";

export * from "./accounts.ts";
export * from "./api-keys.ts";
export * from "./devices.ts";
export * from "./idempotency.ts";
export * from "./messages.ts";
export * from "./pairings.ts";
export * from "./settings.ts";
export * from "./webhooks.ts";

/** Full schema object passed to drizzle() (relational query support). */
export const schema = {
  accounts,
  apiKeys,
  devices,
  pairings,
  messages,
  messageEvents,
  inboundMessages,
  webhooks,
  webhookDeliveries,
  idempotencyKeys,
  settings,
};

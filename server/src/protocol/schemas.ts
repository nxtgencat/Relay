import { z } from "zod";
import "zod-openapi";

import {
  DELIVERY_STATUSES,
  DIRECTIONS,
  MSG_STATES,
} from "../db/schema/index.ts";
import { SCOPES } from "../lib/auth.ts";
import { WEBHOOK_EVENT_TYPES } from "../services/webhooks.ts";

/**
 * Wire protocol schemas (docs/blueprint/catalogs/wire.md "supreme" for
 * contracts): single source of truth for route validation AND OpenAPI
 * generation. Request/response bodies are strict objects; query objects
 * are non-strict (unknown query params are ignored, documented params are
 * coerced). The messages service re-validates defensively at its own
 * boundary; route and service schemas carry identical constraints.
 */

// Fingerprint paths (wire.md §Idempotency storage): the messages service
// hashes `method + " " + path + "\n" + canonical(body)` with these exact
// strings. Pinned equal to the service constants by test.
export const SINGLE_SEND_PATH = "POST /v1/messages";
export const BULK_SEND_PATH = "POST /v1/messages/bulk";

/** Idempotency-Key header format (wire.md §Conventions). */
export const idempotencyKeySchema = z
  .string()
  .regex(
    /^[\x21-\x7e]{8,128}$/,
    "idempotency key required (8-128 printable ASCII)",
  );

const subscriptionRefSchema = z
  .string()
  .regex(/^(default|slot:[0-3]|sub:\d+)$/);

// --------------------------------------------------------------------- health

export const healthResponseSchema = z.strictObject({
  status: z.literal("ok"),
  version: z.string(),
});
export type HealthResponse = z.infer<typeof healthResponseSchema>;

// --------------------------------------------------------------------- errors

export const errorBodySchema = z.strictObject({
  error: z.strictObject({
    code: z.string(),
    message: z.string(),
    details: z.record(z.string(), z.unknown()).optional(),
  }),
});
export type ErrorBody = z.infer<typeof errorBodySchema>;

// ------------------------------------------------------------------- messages

export const messageDtoSchema = z
  .strictObject({
    id: z.string(),
    account_id: z.string(),
    device_id: z.string().nullable(),
    direction: z.enum(DIRECTIONS),
    to: z.string().nullable(),
    from: z.string().nullable(),
    state: z.enum(MSG_STATES),
    subscription_ref: z.string().nullable(),
    client_ref: z.string().nullable(),
    scheduled_at: z.number().int(),
    expires_at: z.number().int(),
    attempts: z.number().int(),
    error_code: z.string().nullable(),
    sent_at: z.number().int().nullable(),
    delivered_at: z.number().int().nullable(),
    received_at: z.number().int().nullable(),
    created_at: z.number().int(),
    updated_at: z.number().int(),
    body: z.string().nullable(),
    body_hash: z.string().optional(),
  })
  .meta({ id: "MessageDto" });
export type MessageDto = z.infer<typeof messageDtoSchema>;

export const claimedMessageDtoSchema = z
  .strictObject({
    id: z.string(),
    device_id: z.string().nullable(),
    direction: z.enum(DIRECTIONS),
    to: z.string().nullable(),
    from: z.string().nullable(),
    state: z.enum(MSG_STATES),
    subscription_ref: z.string().nullable(),
    client_ref: z.string().nullable(),
    scheduled_at: z.number().int(),
    expires_at: z.number().int(),
    attempts: z.number().int(),
    error_code: z.string().nullable(),
    sent_at: z.number().int().nullable(),
    delivered_at: z.number().int().nullable(),
    received_at: z.number().int().nullable(),
    created_at: z.number().int(),
    updated_at: z.number().int(),
    body: z.string().nullable(),
    body_hash: z.string().optional(),
  })
  .meta({ id: "ClaimedMessageDto" });
export type ClaimedMessageDto = z.infer<typeof claimedMessageDtoSchema>;

const sendFields = {
  to: z.string().min(1),
  body: z.string().min(1),
  device_id: z.string().min(1).optional(),
  subscription_ref: subscriptionRefSchema.optional(),
  ttl_seconds: z.number().int().min(1).optional(),
  client_ref: z.string().min(1).max(128).optional(),
};

export const sendMessageRequestSchema = z
  .strictObject({
    ...sendFields,
    scheduled_at: z.number().int().min(0).optional(),
  })
  .meta({ id: "SendMessageRequest" });
export type SendMessageRequest = z.infer<typeof sendMessageRequestSchema>;

export const sendMessageResponseSchema = z
  .strictObject({ message: messageDtoSchema })
  .meta({ id: "SendMessageResponse" });
export type SendMessageResponse = z.infer<typeof sendMessageResponseSchema>;

export const bulkItemSchema = z
  .strictObject(sendFields)
  .meta({ id: "BulkItemRequest" });
export type BulkItemRequest = z.infer<typeof bulkItemSchema>;

/** Contract shape shown in OpenAPI/golden fixtures (strict items). */
export const bulkSendRequestSchema = z
  .strictObject({
    messages: z.array(bulkItemSchema).min(1).max(500),
  })
  .meta({ id: "BulkSendRequest" });
export type BulkSendRequest = z.infer<typeof bulkSendRequestSchema>;

/**
 * Route-side outer envelope for bulk: item schema failures are per-item
 * entries inside the 202 result (wire.md Round-3 "Bulk errors"), so the
 * route validates only the envelope and the service validates each item.
 */
export const bulkSendEnvelopeSchema = z.strictObject({
  messages: z.array(z.unknown()).min(1).max(500),
});

export const bulkItemResultSchema = z
  .strictObject({
    index: z.number().int(),
    message_id: z.string().optional(),
    error: z.strictObject({ code: z.string(), message: z.string() }).optional(),
  })
  .meta({ id: "BulkItemResult" });

export const bulkSendResponseSchema = z
  .strictObject({ results: z.array(bulkItemResultSchema) })
  .meta({ id: "BulkSendResponse" });
export type BulkSendResponse = z.infer<typeof bulkSendResponseSchema>;

export const listMessagesQuerySchema = z.object({
  state: z.enum(MSG_STATES).optional(),
  direction: z.enum(DIRECTIONS).optional(),
  device_id: z.string().min(1).optional(),
  from_ts: z.coerce.number().int().min(0).optional(),
  to_ts: z.coerce.number().int().min(0).optional(),
  /** Older aliases (catalogs/api.md table) accepted alongside from_ts/to_ts. */
  from: z.coerce.number().int().min(0).optional(),
  to: z.coerce.number().int().min(0).optional(),
  limit: z.coerce.number().int().min(1).max(200).optional(),
  offset: z.coerce.number().int().min(0).max(10_000).optional(),
  /** Opaque keyset cursor "<created_at>.<id>" (alternative to offset). */
  cursor: z.string().min(1).optional(),
});
export type ListMessagesQuery = z.infer<typeof listMessagesQuerySchema>;

export const listMessagesResponseSchema = z
  .strictObject({
    items: z.array(messageDtoSchema),
    total: z.number().int(),
    limit: z.number().int(),
    offset: z.number().int(),
    next_cursor: z.string().nullable().optional(),
  })
  .meta({ id: "ListMessagesResponse" });
export type ListMessagesResponse = z.infer<typeof listMessagesResponseSchema>;

export const getMessageResponseSchema = z
  .strictObject({ message: messageDtoSchema })
  .meta({ id: "GetMessageResponse" });

export const resolveMessageRequestSchema = z
  .strictObject({ outcome: z.enum(["delivered", "failed"]) })
  .meta({ id: "ResolveMessageRequest" });
export type ResolveMessageRequest = z.infer<typeof resolveMessageRequestSchema>;

// ---------------------------------------------------------------- device API

export const claimRequestSchema = z
  .strictObject({ max: z.number().int().min(1).max(50).optional() })
  .meta({ id: "ClaimRequest" });
export type ClaimRequest = z.infer<typeof claimRequestSchema>;

export const claimResponseSchema = z
  .strictObject({
    messages: z.array(claimedMessageDtoSchema),
    retry_after_s: z.number().int().optional(),
  })
  .meta({ id: "ClaimResponse" });
export type ClaimResponse = z.infer<typeof claimResponseSchema>;

export const reportPartSchema = z.strictObject({
  index: z.number().int().min(0),
  result: z
    .string()
    .min(1)
    .max(64)
    .regex(/^(ok|[A-Z][A-Z0-9_]*)$/),
});

export const reportMessageRequestSchema = z
  .strictObject({
    event: z.enum([
      "radio_started",
      "sent",
      "delivered",
      "failed",
      "duplicate_skip",
    ]),
    parts: z.array(reportPartSchema).max(10),
    part_count: z.number().int().min(1).max(10),
    at: z.number().int().min(0),
  })
  .meta({ id: "ReportMessageRequest" });
export type ReportMessageRequest = z.infer<typeof reportMessageRequestSchema>;

export const reportMessageResponseSchema = z
  .strictObject({
    message: messageDtoSchema,
    deduplicated: z.literal(true).optional(),
  })
  .meta({ id: "ReportMessageResponse" });
export type ReportMessageResponse = z.infer<typeof reportMessageResponseSchema>;

export const inboundMessageRequestSchema = z
  .strictObject({
    dedupe_key: z.string().min(1).max(256),
    from: z.string().min(1).max(64),
    body: z.string().min(1).max(10_000),
    received_at: z.number().int().min(0),
    subscription_ref: subscriptionRefSchema.optional(),
  })
  .meta({ id: "InboundMessageRequest" });
export type InboundMessageRequest = z.infer<typeof inboundMessageRequestSchema>;

export const inboundMessageResponseSchema = z
  .strictObject({
    id: z.string(),
    deduplicated: z.boolean(),
  })
  .meta({ id: "InboundMessageResponse" });
export type InboundMessageResponse = z.infer<
  typeof inboundMessageResponseSchema
>;

export const simSchema = z
  .strictObject({
    slot: z.number().int().min(0).max(3),
    sub_id: z.number().int().min(0),
    carrier: z.string().min(1).max(64).optional(),
    number_last4: z
      .string()
      .regex(/^\d{4}$/)
      .optional(),
  })
  .meta({ id: "Sim" });
export type Sim = z.infer<typeof simSchema>;

export const heartbeatRequestSchema = z
  .strictObject({
    battery: z.number().int().min(0).max(100),
    sims: z.array(simSchema).max(4),
    app_version: z.string().min(1).max(64),
  })
  .meta({ id: "HeartbeatRequest" });
export type HeartbeatRequest = z.infer<typeof heartbeatRequestSchema>;

export const heartbeatResponseSchema = z
  .strictObject({
    server_time: z.number().int(),
    heartbeat_interval_s: z.number().int(),
    sms_per_minute: z.number().int(),
  })
  .meta({ id: "HeartbeatResponse" });
export type HeartbeatResponse = z.infer<typeof heartbeatResponseSchema>;

// -------------------------------------------------------------------- devices

export const deviceInfoRequestSchema = z
  .strictObject({
    device_name: z.string().min(1).max(128),
    model: z.string().min(1).max(64).optional(),
    android_version: z.string().min(1).max(64).optional(),
    app_version: z.string().min(1).max(64).optional(),
    sims: z.array(simSchema).max(4).default([]),
  })
  .meta({ id: "DeviceInfoRequest" });
export type DeviceInfoRequest = z.infer<typeof deviceInfoRequestSchema>;

export const deviceDtoSchema = z
  .strictObject({
    id: z.string(),
    account_id: z.string(),
    name: z.string(),
    model: z.string().nullable(),
    android_version: z.string().nullable(),
    app_version: z.string().nullable(),
    sims: z.array(simSchema),
    sms_per_minute: z.number().int().nullable(),
    online: z.boolean(),
    last_seen_at: z.number().int().nullable(),
    revoked_at: z.number().int().nullable(),
    created_at: z.number().int(),
  })
  .meta({ id: "DeviceDto" });
export type DeviceDto = z.infer<typeof deviceDtoSchema>;

export const listDevicesResponseSchema = z
  .strictObject({ items: z.array(deviceDtoSchema) })
  .meta({ id: "ListDevicesResponse" });

export const getDeviceResponseSchema = z
  .strictObject({ device: deviceDtoSchema })
  .meta({ id: "GetDeviceResponse" });

export const rotateCredentialResponseSchema = z
  .strictObject({
    device_id: z.string(),
    credential: z.string(),
  })
  .meta({ id: "RotateCredentialResponse" });
export type RotateCredentialResponse = z.infer<
  typeof rotateCredentialResponseSchema
>;

// ------------------------------------------------------------------- pairings

export const createPairingRequestSchema = z
  .strictObject({})
  .meta({ id: "CreatePairingRequest" });

export const createPairingResponseSchema = z
  .strictObject({
    pairing_id: z.string(),
    qr_payload: z.string(),
    qr_svg: z.string(),
    expires_at: z.number().int(),
    sas_code: z.string(),
  })
  .meta({ id: "CreatePairingResponse" });
export type CreatePairingResponse = z.infer<typeof createPairingResponseSchema>;

export const pairingStep1ResponseSchema = z
  .strictObject({ sas_required: z.literal(true) })
  .meta({ id: "PairingStep1Response" });

export const sasConfirmRequestSchema = z
  .strictObject({ code: z.string().regex(/^\d{6}$/) })
  .meta({ id: "SasConfirmRequest" });
export type SasConfirmRequest = z.infer<typeof sasConfirmRequestSchema>;

export const sasConfirmResponseSchema = z
  .strictObject({
    device_id: z.string(),
    credential: z.string(),
  })
  .meta({ id: "SasConfirmResponse" });
export type SasConfirmResponse = z.infer<typeof sasConfirmResponseSchema>;

export const pairingPollResponseSchema = z
  .strictObject({
    state: z.enum(["open", "used", "expired"]),
    device_id: z.string().nullable(),
  })
  .meta({ id: "PairingPollResponse" });
export type PairingPollResponse = z.infer<typeof pairingPollResponseSchema>;

// ------------------------------------------------------------------ api keys

export const createApiKeyRequestSchema = z
  .strictObject({
    name: z.string().min(1).max(128),
    scopes: z
      .array(z.enum(SCOPES))
      .min(1)
      .max(SCOPES.length)
      .refine((scopes) => new Set(scopes).size === scopes.length, {
        error: "duplicate scopes",
      }),
  })
  .meta({ id: "CreateApiKeyRequest" });
export type CreateApiKeyRequest = z.infer<typeof createApiKeyRequestSchema>;

export const createApiKeyResponseSchema = z
  .strictObject({
    id: z.string(),
    name: z.string(),
    prefix: z.string(),
    scopes: z.array(z.enum(SCOPES)),
    created_at: z.number().int(),
    /** Plaintext key — returned exactly once at creation. */
    key: z.string(),
  })
  .meta({ id: "CreateApiKeyResponse" });
export type CreateApiKeyResponse = z.infer<typeof createApiKeyResponseSchema>;

export const apiKeyListItemSchema = z.strictObject({
  id: z.string(),
  name: z.string(),
  prefix: z.string(),
  scopes: z.array(z.enum(SCOPES)),
  created_at: z.number().int(),
  last_used_at: z.number().int().nullable(),
  revoked_at: z.number().int().nullable(),
});

export const listApiKeysResponseSchema = z
  .strictObject({ items: z.array(apiKeyListItemSchema) })
  .meta({ id: "ListApiKeysResponse" });

export const revokeApiKeyResponseSchema = z
  .strictObject({
    id: z.string(),
    revoked_at: z.number().int().nullable(),
  })
  .meta({ id: "RevokeApiKeyResponse" });

// ------------------------------------------------------------------ webhooks

export const webhookEventTypeSchema = z.enum(WEBHOOK_EVENT_TYPES);

export const webhookDtoSchema = z
  .strictObject({
    id: z.string(),
    url: z.string(),
    events: z.array(webhookEventTypeSchema),
    enabled: z.boolean(),
    created_at: z.number().int(),
  })
  .meta({ id: "WebhookDto" });
export type WebhookDto = z.infer<typeof webhookDtoSchema>;

export const createWebhookRequestSchema = z
  .strictObject({
    url: z.string().min(1).max(2048),
    events: z.array(webhookEventTypeSchema).min(1),
    secret: z.string().min(16).max(512).optional(),
  })
  .meta({ id: "CreateWebhookRequest" });
export type CreateWebhookRequest = z.infer<typeof createWebhookRequestSchema>;

export const createWebhookResponseSchema = z
  .strictObject({
    webhook: webhookDtoSchema,
    secret: z.string().optional(),
  })
  .meta({ id: "CreateWebhookResponse" });
export type CreateWebhookResponse = z.infer<typeof createWebhookResponseSchema>;

export const updateWebhookRequestSchema = z
  .strictObject({
    url: z.string().min(1).max(2048).optional(),
    events: z.array(webhookEventTypeSchema).min(1).optional(),
    enabled: z.boolean().optional(),
    rotate_secret: z.boolean().optional(),
  })
  .meta({ id: "UpdateWebhookRequest" });
export type UpdateWebhookRequest = z.infer<typeof updateWebhookRequestSchema>;

export const updateWebhookResponseSchema = z
  .strictObject({
    webhook: webhookDtoSchema,
    secret: z.string().optional(),
  })
  .meta({ id: "UpdateWebhookResponse" });

export const listWebhooksResponseSchema = z
  .strictObject({ items: z.array(webhookDtoSchema) })
  .meta({ id: "ListWebhooksResponse" });

/** Delivery row for the dashboard list — payload deliberately excluded. */
export const webhookDeliveryDtoSchema = z
  .strictObject({
    id: z.string(),
    event_type: z.string(),
    attempts: z.number().int(),
    last_status: z.string().nullable(),
    status: z.enum(DELIVERY_STATUSES),
    next_attempt_at: z.number().int(),
    created_at: z.number().int(),
  })
  .meta({ id: "WebhookDeliveryDto" });
export type WebhookDeliveryDto = z.infer<typeof webhookDeliveryDtoSchema>;

export const listWebhookDeliveriesQuerySchema = z.object({
  limit: z.coerce.number().int().min(1).max(200).optional(),
});
export type ListWebhookDeliveriesQuery = z.infer<
  typeof listWebhookDeliveriesQuerySchema
>;

export const listWebhookDeliveriesResponseSchema = z
  .strictObject({ items: z.array(webhookDeliveryDtoSchema) })
  .meta({ id: "ListWebhookDeliveriesResponse" });
export type ListWebhookDeliveriesResponse = z.infer<
  typeof listWebhookDeliveriesResponseSchema
>;

// ----------------------------------------------------------------------- auth

export const loginRequestSchema = z
  .strictObject({ password: z.string().min(1).max(1024) })
  .meta({ id: "LoginRequest" });
export type LoginRequest = z.infer<typeof loginRequestSchema>;

export const emptyBodySchema = z.strictObject({});

export const authStatusResponseSchema = z
  .strictObject({ status: z.literal("ok") })
  .meta({ id: "AuthStatusResponse" });

// ------------------------------------------------------------ WS frame shapes
// Frozen wire envelope (catalogs/ws-events.md): {v:1, type, ...}. Services
// publish the doorbell as `{type:"messages.available", ids:[...]}` (ids
// capped at 100, no message body/recipient); the realtime layer adds `v:1`.

/** Doorbell frame published to device topics (catalogs/ws-events.md). */
export const doorbellFrameSchema = z.strictObject({
  v: z.literal(1),
  type: z.literal("messages.available"),
  ids: z.array(z.string()).max(100),
});

export const messageUpdatedFrameSchema = z.strictObject({
  v: z.literal(1),
  type: z.literal("message.updated"),
  message: messageDtoSchema,
});

export const devicePresenceFrameSchema = z.strictObject({
  v: z.literal(1),
  type: z.literal("device.presence"),
  device_id: z.string(),
  online: z.boolean(),
  last_seen_at: z.number().int().nullable(),
});

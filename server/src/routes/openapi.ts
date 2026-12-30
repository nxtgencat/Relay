import { z } from "zod";
import { createDocument } from "zod-openapi";

// Relative-path import per server/SPIKES.md: Scalar's exports map does not
// expose the standalone browser asset as a bare subpath, but the relative
// node_modules path embeds correctly in the compiled binary.
import scalarStandalonePath from "../../node_modules/@scalar/api-reference/dist/browser/standalone.js" with { type: "file" };

import {
  bulkSendRequestSchema,
  bulkSendResponseSchema,
  claimRequestSchema,
  claimResponseSchema,
  createApiKeyRequestSchema,
  createApiKeyResponseSchema,
  createPairingRequestSchema,
  createPairingResponseSchema,
  createWebhookRequestSchema,
  createWebhookResponseSchema,
  deviceInfoRequestSchema,
  emptyBodySchema,
  errorBodySchema,
  getDeviceResponseSchema,
  getMessageResponseSchema,
  heartbeatRequestSchema,
  heartbeatResponseSchema,
  healthResponseSchema,
  idempotencyKeySchema,
  inboundMessageRequestSchema,
  inboundMessageResponseSchema,
  listApiKeysResponseSchema,
  listDevicesResponseSchema,
  listWebhookDeliveriesQuerySchema,
  listWebhookDeliveriesResponseSchema,
  listMessagesQuerySchema,
  listMessagesResponseSchema,
  listWebhooksResponseSchema,
  loginRequestSchema,
  authStatusResponseSchema,
  pairingPollResponseSchema,
  pairingStep1ResponseSchema,
  reportMessageRequestSchema,
  reportMessageResponseSchema,
  resolveMessageRequestSchema,
  revokeApiKeyResponseSchema,
  rotateCredentialResponseSchema,
  sasConfirmRequestSchema,
  sasConfirmResponseSchema,
  sendMessageRequestSchema,
  sendMessageResponseSchema,
  updateWebhookRequestSchema,
  updateWebhookResponseSchema,
} from "../protocol/schemas.ts";
import { type RouteCtx } from "./shared.ts";

/**
 * OpenAPI surface (plan Task 6): `GET /openapi.json` generated from the
 * protocol Zod schemas via zod-openapi (single source with route
 * validation), and `GET /docs` serving the Scalar UI over the embedded
 * standalone asset (served at /docs/scalar-standalone.js).
 */

const jsonContent = (schema: z.ZodType) => ({
  content: { "application/json": { schema } },
});

const ok = (description: string, schema: z.ZodType) => ({
  description,
  ...jsonContent(schema),
});

const err = (description: string) => ({
  description,
  ...jsonContent(errorBodySchema),
});

const idParam = z.object({ id: z.string() });
const idempotencyHeader = z.object({
  "Idempotency-Key": idempotencyKeySchema,
});

function buildDocument(version: string) {
  return createDocument({
    openapi: "3.1.0",
    info: { title: "Relay Server API", version },
    paths: {
      "/healthz": {
        get: {
          summary: "Liveness probe",
          responses: { "200": ok("OK", healthResponseSchema) },
        },
      },
      "/v1/messages": {
        post: {
          summary: "Send a message (Idempotency-Key required)",
          requestParams: { header: idempotencyHeader },
          requestBody: jsonContent(sendMessageRequestSchema),
          responses: {
            "201": ok("Created (fresh)", sendMessageResponseSchema),
            "200": ok(
              "Replayed idempotent response",
              sendMessageResponseSchema,
            ),
            "400": err("Validation failed"),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "409": err("Idempotency in flight"),
            "413": err("Payload too large"),
            "422": err("Idempotency key reused with different payload"),
          },
        },
        get: {
          summary: "List messages (keyset/offset pagination)",
          requestParams: { query: listMessagesQuerySchema },
          responses: {
            "200": ok("OK", listMessagesResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
          },
        },
      },
      "/v1/messages/bulk": {
        post: {
          summary: "Bulk send (Idempotency-Key covers the whole request)",
          requestParams: { header: idempotencyHeader },
          requestBody: jsonContent(bulkSendRequestSchema),
          responses: {
            "202": ok("Accepted", bulkSendResponseSchema),
            "400": err("Validation failed"),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "413": err("Payload too large"),
          },
        },
      },
      "/v1/messages/{id}": {
        get: {
          summary: "Get one message",
          requestParams: { path: idParam },
          responses: {
            "200": ok("OK", getMessageResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "404": err("Not found"),
          },
        },
        delete: {
          summary: "Cancel a pending/claimed message",
          requestParams: { path: idParam },
          responses: {
            "200": ok("OK", getMessageResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "404": err("Not found"),
            "409": err("Not cancellable in current state"),
          },
        },
      },
      "/v1/messages/{id}/resolve": {
        post: {
          summary: "Operator-resolve an unknown message (admin only)",
          requestParams: { path: idParam },
          requestBody: jsonContent(resolveMessageRequestSchema),
          responses: {
            "200": ok("OK", getMessageResponseSchema),
            "400": err("Validation failed"),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "404": err("Not found"),
            "409": err("Not in unknown state"),
          },
        },
      },
      "/v1/devices": {
        get: {
          summary: "List devices",
          responses: {
            "200": ok("OK", listDevicesResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
          },
        },
      },
      "/v1/devices/{id}": {
        get: {
          summary: "Get one device",
          requestParams: { path: idParam },
          responses: {
            "200": ok("OK", getDeviceResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "404": err("Not found"),
          },
        },
        delete: {
          summary: "Revoke a device (admin)",
          requestParams: { path: idParam },
          responses: {
            "200": ok("OK", getDeviceResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "404": err("Not found"),
          },
        },
      },
      "/v1/devices/{id}/rotate-credential": {
        post: {
          summary: "Rotate a device credential (admin)",
          requestParams: { path: idParam },
          requestBody: jsonContent(emptyBodySchema),
          responses: {
            "200": ok("OK", rotateCredentialResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "404": err("Not found"),
          },
        },
      },
      "/v1/pairings": {
        post: {
          summary: "Create a pairing (admin, rate-limited)",
          requestBody: jsonContent(createPairingRequestSchema),
          responses: {
            "201": ok("Created", createPairingResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "429": err("Rate limited"),
          },
        },
      },
      "/v1/pairings/{id}": {
        get: {
          summary: "Poll pairing state (admin)",
          requestParams: { path: idParam },
          responses: {
            "200": ok("OK", pairingPollResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "404": err("Not found"),
          },
        },
      },
      "/v1/pairings/{id}/complete": {
        post: {
          summary: "Pairing step 1: submit device info (pairing-secret Bearer)",
          requestParams: { path: idParam },
          requestBody: jsonContent(deviceInfoRequestSchema),
          responses: {
            "200": ok("SAS required", pairingStep1ResponseSchema),
            "400": err("Validation failed"),
            "401": err("Pairing invalid"),
            "429": err("Rate limited"),
          },
        },
      },
      "/v1/pairings/{id}/sas-confirm": {
        post: {
          summary: "Pairing step 2: confirm SAS code, mint device credential",
          requestParams: { path: idParam },
          requestBody: jsonContent(sasConfirmRequestSchema),
          responses: {
            "201": ok("Created", sasConfirmResponseSchema),
            "400": err("Validation failed"),
            "401": err("Pairing invalid"),
            "429": err("Rate limited"),
          },
        },
      },
      "/v1/api-keys": {
        post: {
          summary: "Create API key (admin; plaintext returned once)",
          requestBody: jsonContent(createApiKeyRequestSchema),
          responses: {
            "201": ok("Created", createApiKeyResponseSchema),
            "400": err("Validation failed"),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
          },
        },
        get: {
          summary: "List API keys (admin, masked)",
          responses: {
            "200": ok("OK", listApiKeysResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
          },
        },
      },
      "/v1/api-keys/{id}": {
        delete: {
          summary: "Revoke API key (admin)",
          requestParams: { path: idParam },
          responses: {
            "200": ok("OK", revokeApiKeyResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "404": err("Not found"),
          },
        },
      },
      "/v1/webhooks": {
        post: {
          summary: "Create webhook (webhooks:manage)",
          requestBody: jsonContent(createWebhookRequestSchema),
          responses: {
            "201": ok("Created", createWebhookResponseSchema),
            "400": err("Validation failed"),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
          },
        },
        get: {
          summary: "List webhooks",
          responses: {
            "200": ok("OK", listWebhooksResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
          },
        },
      },
      "/v1/webhooks/{id}": {
        patch: {
          summary: "Update webhook (webhooks:manage)",
          requestParams: { path: idParam },
          requestBody: jsonContent(updateWebhookRequestSchema),
          responses: {
            "200": ok("OK", updateWebhookResponseSchema),
            "400": err("Validation failed"),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "404": err("Not found"),
          },
        },
        delete: {
          summary: "Delete webhook",
          requestParams: { path: idParam },
          responses: {
            "204": { description: "Deleted" },
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "404": err("Not found"),
          },
        },
      },
      "/v1/webhooks/{id}/deliveries": {
        get: {
          summary: "List webhook deliveries (webhooks:manage, no payload)",
          requestParams: {
            path: idParam,
            query: listWebhookDeliveriesQuerySchema,
          },
          responses: {
            "200": ok("OK", listWebhookDeliveriesResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Scope required"),
            "404": err("Not found"),
          },
        },
      },
      "/v1/device/messages/claim": {
        post: {
          summary: "Claim due messages (device credential)",
          requestBody: jsonContent(claimRequestSchema),
          responses: {
            "200": ok("OK", claimResponseSchema),
            "400": err("Validation failed"),
            "401": err("Unauthorized"),
            "403": err("Device actor required"),
          },
        },
      },
      "/v1/device/messages/{id}/report": {
        post: {
          summary: "Report radio progress for a claimed message",
          requestParams: { path: idParam },
          requestBody: jsonContent(reportMessageRequestSchema),
          responses: {
            "200": ok("OK", reportMessageResponseSchema),
            "400": err("Validation failed"),
            "401": err("Unauthorized"),
            "403": err("Device actor required"),
            "404": err("Not found"),
          },
        },
      },
      "/v1/device/heartbeat": {
        post: {
          summary: "Device heartbeat (returns server_time + interval + pacing)",
          requestBody: jsonContent(heartbeatRequestSchema),
          responses: {
            "200": ok("OK", heartbeatResponseSchema),
            "400": err("Validation failed"),
            "401": err("Unauthorized"),
            "403": err("Device actor required"),
          },
        },
      },
      "/v1/device/inbound": {
        post: {
          summary: "Upload an inbound (received) message from the phone",
          requestBody: jsonContent(inboundMessageRequestSchema),
          responses: {
            "201": ok("Created (fresh)", inboundMessageResponseSchema),
            "200": ok("Duplicate (deduplicated)", inboundMessageResponseSchema),
            "400": err("Validation failed"),
            "401": err("Unauthorized"),
            "403": err("Device actor required"),
          },
        },
      },
      "/v1/device/rotate-credential": {
        post: {
          summary: "Self-rotate device credential (old invalid immediately)",
          requestBody: jsonContent(emptyBodySchema),
          responses: {
            "200": ok("OK", rotateCredentialResponseSchema),
            "401": err("Unauthorized"),
            "403": err("Device actor required"),
          },
        },
      },
      "/v1/auth/login": {
        post: {
          summary: "Dashboard login (sets relay_session cookie)",
          requestBody: jsonContent(loginRequestSchema),
          responses: {
            "200": ok("OK", authStatusResponseSchema),
            "400": err("Validation failed"),
            "401": err("Invalid credentials"),
            "429": err("Rate limited"),
          },
        },
      },
      "/v1/auth/logout": {
        post: {
          summary: "Dashboard logout (clears session cookie)",
          requestBody: jsonContent(emptyBodySchema),
          responses: {
            "200": ok("OK", authStatusResponseSchema),
            "401": err("Unauthorized"),
          },
        },
      },
      "/v1/device/ws": {
        get: {
          summary:
            "WebSocket upgrade: device doorbell topic (device credential)",
          responses: {
            "101": { description: "WebSocket upgraded (device:<id> topic)" },
            "401": err("Unauthorized"),
            "426": err("Upgrade required"),
          },
        },
      },
      "/v1/events/ws": {
        get: {
          summary: "WebSocket upgrade: dashboard events topic (session)",
          responses: {
            "101": { description: "WebSocket upgraded (account:<id> topic)" },
            "401": err("Unauthorized"),
            "426": err("Upgrade required"),
          },
        },
      },
    },
    components: {
      securitySchemes: {
        bearerAuth: { type: "http", scheme: "bearer" },
        sessionCookie: {
          type: "apiKey",
          in: "cookie",
          name: "relay_session",
        },
      },
    },
  });
}

const documentCache = new Map<string, unknown>();

/** GET /openapi.json — generated from the protocol schemas. */
export async function openApiHandler(ctx: RouteCtx): Promise<Response> {
  let doc = documentCache.get(ctx.version);
  if (doc === undefined) {
    doc = buildDocument(ctx.version);
    documentCache.set(ctx.version, doc);
  }
  return Response.json(doc);
}

const DOCS_HTML = `<!doctype html>
<html>
  <head>
    <title>Relay Server API</title>
    <meta charset="utf-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1" />
  </head>
  <body>
    <div id="app"></div>
    <script src="/docs/scalar-standalone.js"></script>
    <script>
      Scalar.createApiReference('#app', { url: '/openapi.json' });
    </script>
  </body>
</html>
`;

/** GET /docs — Scalar UI shell; the asset is embedded (offline-safe). */
export async function docsHandler(): Promise<Response> {
  return new Response(DOCS_HTML, {
    headers: { "content-type": "text/html; charset=utf-8" },
  });
}

let scalarAssetText: string | null = null;

/** GET /docs/scalar-standalone.js — embedded Scalar standalone bundle. */
export async function scalarAssetHandler(): Promise<Response> {
  if (scalarAssetText === null) {
    scalarAssetText = await Bun.file(scalarStandalonePath).text();
  }
  return new Response(scalarAssetText, {
    headers: { "content-type": "text/javascript; charset=utf-8" },
  });
}

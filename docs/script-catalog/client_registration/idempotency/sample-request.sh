#!/bin/sh
# Registers a client twice with the same idempotency key.
# First call returns 201 and a new client. Repeated call with the same key and body
# returns 201 with the same client (same client_id and client_secret). No new client is created.

REGISTRATION_ENDPOINT="https://jans.example.org/jans-auth/restv1/register"
IDEMPOTENCY_KEY="3f2b6c1e-8a47-4d5e-9a0b-1c2d3e4f5a6b"

BODY='{
  "application_type": "web",
  "client_name": "idempotent-client",
  "redirect_uris": ["https://client.example.org/cb"],
  "grant_types": ["authorization_code"],
  "response_types": ["code"],
  "token_endpoint_auth_method": "client_secret_basic"
}'

# Key in header
curl -sS -i -X POST "$REGISTRATION_ENDPOINT" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: $IDEMPOTENCY_KEY" \
  -d "$BODY"

# Same key as request parameter instead of header
curl -sS -i -X POST "$REGISTRATION_ENDPOINT" \
  -H "Content-Type: application/json" \
  -d '{
  "idempotency_key": "'"$IDEMPOTENCY_KEY"'",
  "application_type": "web",
  "client_name": "idempotent-client",
  "redirect_uris": ["https://client.example.org/cb"],
  "grant_types": ["authorization_code"],
  "response_types": ["code"],
  "token_endpoint_auth_method": "client_secret_basic"
}'

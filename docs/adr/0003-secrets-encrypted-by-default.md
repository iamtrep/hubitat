<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# 0003. Secrets encrypted at rest by default, with an opt-out

## Status

Accepted, 2026-12-28.

## Context

Anyone with admin access to a hub can read app settings, `state`, device preferences and data
values, attributes, events and logs, and these end up in screenshots, forum posts and diagnostics.
The hub's `encrypt()` keeps a value unreadable there, but its key stays with the hub: a backup
restored onto other hardware cannot decrypt anything, so every login, password, pairing and token
has to be entered or made again. `decrypt()` costs 350 to 830 ms.

## Decision

A secret the user types is read once, stored with `encrypt()` in `state`, and its setting is
removed; a token received from a service is stored only encrypted. Encryption is on by default,
and any app or driver that stores a secret offers an `encryptSecrets` setting to turn it off. With
it off, a typed secret stays in its setting and a token in plain `state`, and both survive a move to
other hardware. Plain-text values from an earlier version are encrypted on upgrade unless the
setting is off. The shared `secret-store-app` and `secret-store-driver` blocks implement this.

Rules: `secret-encrypted-at-rest`, `secret-encrypt-setting`, `secret-no-plaintext-elsewhere`,
`secret-migrate-on-upgrade`, `secret-store-block`, `secret-cache`
([Secrets: storage and display](../../ARCHITECTURE.md#secrets-storage-and-display)).

## Consequences

- With the default, a hub migration needs every secret entered again; the setting's help text
  says so.
- A user who moves hubs often can turn encryption off and accept readable secrets.
- Decrypted values are cached in memory, so the decrypt cost falls on the first read after a
  reboot or code save.

# Cipher for Android

Cipher is an independent Android messaging application maintained by Flash Team.
It is based on the Signal Android codebase and retains the upstream cryptographic
and licensing notices required by the applicable open-source licenses.

## Project identity
- Application name: Cipher
- Android application ID: `org.flash.cipher`
- Maintainer: Flash Team
- Support: flash@deltadev.me

## Backend
Cipher's dedicated backend project is hosted on Supabase (AG Chat).
The backend schema and row-level security policies are maintained in the
Supabase project migrations. The current backend foundation stores encrypted
message payloads only; encryption and decryption must remain on client devices.

The existing Signal-compatible service endpoints are intentionally not redirected
to Supabase until the Cipher service adapter is implemented and tested. Supabase
is not a drop-in replacement for Signal's websocket, calling, key-transparency,
CDN, or TURN/SFU services.

## License
This repository contains upstream Signal code. See [LICENSE](LICENSE) and
[NOTICE](NOTICE) for the applicable license terms and third-party notices.
Do not remove upstream copyright or attribution notices.

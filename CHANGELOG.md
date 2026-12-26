# Changelog

## 0.1.0

First release.

- `NtfyClient`: publish as JSON or with headers, file uploads, clear and delete by sequence id, poll.
- `subscribe` returns a `Flow` over the JSON stream with reconnect, resume by id or time, and duplicate skipping.
- Token and Basic auth, extra headers, and credential headers dropped on cross-origin redirects.

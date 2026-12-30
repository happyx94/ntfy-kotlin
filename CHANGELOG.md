# Changelog

## 0.1.0

First release.

- `NtfyClient`: publish as JSON or with headers, file uploads, clear and delete by sequence id, poll.
- `subscribe` returns a `Flow` over the JSON stream with reconnect, resume by id or time, and duplicate skipping.
- Token and Basic auth, extra headers, and credential headers dropped on cross-origin redirects.
- Terms of service from ntfy 2.41: `serverConfig()` and `account()` read the terms settings and when the user
  last accepted them, `Account.mustAcceptTerms` says whether they still have to, and `acceptTerms()` accepts them.
- `NtfyException.Server.isTermsNotAccepted` matches the 403 with code 40303 that a server sends after its terms
  deadline. Subscriptions stop on it.

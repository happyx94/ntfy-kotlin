# ntfy-kotlin

[![CI](https://github.com/happyx94/ntfy-kotlin/actions/workflows/ci.yml/badge.svg)](https://github.com/happyx94/ntfy-kotlin/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.happyx94/ntfy-kotlin)](https://central.sonatype.com/artifact/io.github.happyx94/ntfy-kotlin)

Kotlin client for [ntfy](https://ntfy.sh): publish notifications and subscribe to topics on ntfy.sh or your own
server. Built on OkHttp 4 and coroutines, runs on the JVM (11+) and Android.

This is an unofficial library and isn't affiliated with the ntfy project.

## Install

```kotlin
dependencies {
    implementation("io.github.happyx94:ntfy-kotlin:0.1.0")
}
```

0.1.0 isn't on Maven Central yet. Until it is, clone this repo, run `./gradlew publishToMavenLocal -PVERSION_NAME=0.1.0`
and add `mavenLocal()` to your repositories.

It depends on OkHttp 4.12 (works with OkHttp 5 too) and kotlinx-coroutines 1.10, and needs kotlin-stdlib 2.1 or
newer. No `java.time`, so it's fine on older Android versions without desugaring.

## Publish

```kotlin
import io.github.happyx94.ntfy.*

val ntfy = NtfyClient()  // https://ntfy.sh
ntfy.publish("my-alerts", "Backup finished")

val home = NtfyClient("https://ntfy.example.com", auth = NtfyClient.Auth.Token("tk_..."))
val sent = home.publish(
    Message(
        "backups",
        message = "Nightly backup failed on nas01",
        title = "Backup",
        priority = Priority.HIGH,
        tags = listOf("warning", "floppy_disk"),
        click = "https://nas01.example.com/logs",
        actions = listOf(
            Action.View("Logs", "https://nas01.example.com/logs"),
            Action.Http("Retry", "https://nas01.example.com/api/retry", method = "POST", clear = true),
        ),
    ),
)
println("${sent.id} expires at ${sent.expires}")
```

Every publish parameter is on `Message`: `title`, `priority`, `tags`, `click`, `icon`, `attach` (a URL),
`filename`, `markdown`, `actions`, `delay`, `timezone`, `email`, `call`, `sequenceId`, `cache` and `firebase`.

By default the message goes out as one JSON object. Pass `NtfyClient.PublishMode.HEADERS` to POST the text to the
topic URL with `X-*` headers instead (non-ASCII values are RFC 2047 encoded, which ntfy decodes).

Attach a file:

```kotlin
home.publish(Message("cameras", message = "Motion at the door"), jpegBytes, filename = "door.jpg")
home.publish(Message("reports", message = "Weekly report"), File("report.pdf"))
```

Update, clear or delete a notification by sequence id:

```kotlin
home.publish(Message("jobs", message = "Export 10%", sequenceId = "export-42"))
home.publish(Message("jobs", message = "Export done", sequenceId = "export-42"))
home.clear("jobs", "export-42")
home.delete("jobs", "export-42")
```

## Subscribe

```kotlin
home.subscribe(listOf("backups", "cameras"))
    .filter { it.isMessage }
    .collect { println("${it.topic}: ${it.title} ${it.message}") }
```

`subscribe` returns a cold `Flow` over ntfy's JSON stream. When the connection drops it reconnects with `since=`
set to the last message it saw, so nothing the server still has in its cache is missed, and it skips messages it
already gave you. Bad credentials or a forbidden topic end the flow with an error instead of retrying. Tune it with
`SubscribeOptions` (backoff, idle timeout, keepalives). Cancel the collector, or use `first()` or `take(n)`, to
stop.

To read what's cached and return:

```kotlin
val recent = home.poll(listOf("backups"), since = Since.Duration(3600))
val urgent = home.poll(listOf("backups"), filter = Filter(priorities = listOf(Priority.HIGH, Priority.MAX)))
```

Every call is a `suspend` function, and the blocking work runs on OkHttp's threads or `Dispatchers.IO`, so it's
safe to call from an Android main thread.

## Auth and redirects

`Auth.Token("tk_...")` sends `Authorization: Bearer`, `Auth.Basic(username, password)` sends Basic auth (use
HTTPS). Extra headers, such as a reverse proxy's access header, go in `headers`. `toString()` on the client and
on `Auth` never shows a secret.

OkHttp on its own keeps every header except `Authorization` when it follows a redirect to another host. This
client turns OkHttp's redirects off and follows them itself, dropping `Authorization`, `Cookie` and your extra
headers when a redirect leads to another host or port, or from https down to http. An http to https upgrade on the
same host keeps them. You can pass your own `OkHttpClient` to share its connection pool or proxy settings; the
client builds a copy with the same redirect handling. `CredentialStrippingRedirectInterceptor` is public if you
want it elsewhere.

## Terms of service

When a server sets or changes its terms (ntfy 2.41+), users who haven't accepted the current ones are asked to,
and after the server's deadline their topic requests fail with code 40303 until they do:

```kotlin
val config = ntfy.serverConfig()
if (ntfy.account().mustAcceptTerms(config)) {
    // Show config.termsUrl; calling acceptTerms() is the acceptance.
    ntfy.acceptTerms()
}
```

`NtfyException.Server.isTermsNotAccepted` matches that error. A subscription ends on it instead of reconnecting,
so start it again after `acceptTerms()`. Admins never have to accept.

## Errors

Server errors throw `NtfyException.Server` with the HTTP status and ntfy's own error code, for example `40301` for
a forbidden topic. `isTransient` is true for 408, 429 and 5xx. `NtfyException` is an `IOException`, so catching
`IOException` covers network and server failures together. Topic names and sequence ids are checked locally (1 to
64 letters, digits, `-`, `_`) and throw `IllegalArgumentException` before anything is sent.

## Notes

- Messages over the server's size limit (4096 bytes by default) are stored as an attachment by the server.
- Tests run against a real ntfy server in CI, plus MockWebServer tests for redirects and stream handling.
- There's also a Swift version: [ntfy-swift](https://github.com/happyx94/ntfy-swift).

## License

Apache-2.0

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.common.UrlLogin.UNREADABLE
import io.prometheus.common.UrlLogin.withoutLogin
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.Utils.sanitizeUrlsInText
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

// UrlLogin, through what shows a URL: sanitizeUrl, and sanitizeUrlsInText for one in a message. UtilsTest has the rest
// of what those two do.
class UrlLoginTest : StringSpec() {
  init {
    // Each of these characters should have been percent-encoded in the login, and ends the authority before its "@"
    "sanitizeUrl should mask a login with an unencoded slash, question mark, hash, or backslash in it" {
      ["/", "?", "#", "\\"].forEach { char ->
        withClue(char) {
          sanitizeUrl("http://ops:Sek${char}ret2@host:9100/metrics") shouldBe "http://***@host:9100/metrics"
          sanitizeUrl("http://ops:p@ss${char}ret2+@host/metrics") shouldContain "@host/metrics"
          sanitizeUrl("http://ops:a${char}b${char}c@d@host/metrics") shouldBe "http://***@host/metrics"
          sanitizeUrl("http://o ps:x${char}y@[::1]:9100/metrics") shouldBe "http://***@[::1]:9100/metrics"
        }
      }
      sanitizeUrl("http://ops:Sek/ret2@host/m?token=abc#top") shouldBe "http://***@host/m?token=***#top"
      sanitizeUrl("http://ops:Sek?ret2=x@host/metrics") shouldNotContain "ret2=x"
      sanitizeUrl("http://ops:Sek?re=t2@host/metrics") shouldNotContain "Sek"
    }

    // Ktor scrapes one that starts with a scheme and a colon, or with neither, and then two slashes or more. It takes
    // the others for a path on this machine, but the login in one is no less a login, and the slip is easy to make.
    "sanitizeUrl should mask the login of a URL with more or fewer slashes, or no scheme or colon" {
      sanitizeUrl("http:///user:password@host/metrics") shouldBe "http:///***@host/metrics"
      sanitizeUrl("https:////user:password@host/metrics") shouldBe "https:////***@host/metrics"
      sanitizeUrl("http:/user:password@host/metrics") shouldBe "http:/***@host/metrics"
      sanitizeUrl("http:user:password@host/metrics") shouldBe "http:***@host/metrics"
      sanitizeUrl("http//user:password@host/metrics") shouldBe "http//***@host/metrics"
      sanitizeUrl("HTTP://user:password@host/metrics") shouldBe "HTTP://***@host/metrics"
      sanitizeUrl("//user:password@host/metrics") shouldBe "//***@host/metrics"
      sanitizeUrl("user:password@host/metrics") shouldBe "***@host/metrics"
      sanitizeUrl("user:pass/word@host/metrics") shouldBe "***@host/metrics"
      sanitizeUrl(" http://user:password@host/metrics") shouldBe " http://***@host/metrics"
    }

    // Where that "@" may be in a query value, what follows it may be the value's rest, and only the scheme is sure
    "sanitizeUrl should mask the query values of a URL whose login has a question mark, and all of one it can't split" {
      sanitizeUrl("http://ops:Sek?k=abc#def@host/metrics?token=ret2") shouldBe "http://***@host/metrics?token=***"
      sanitizeUrl("http://ops:Sek/k@ret?2=x@host/metrics") shouldBe "http://***"
      sanitizeUrl("http://ops:Sek/k@host/m?a@b&token=ret2") shouldNotContain "ret2"
    }

    // What stands for a port can't be one, past 65535 or with a letter in it, nor what stands for a host be one
    "sanitizeUrl should mask a login whose start reads as no host and port" {
      sanitizeUrl("http://ops:99999/pw@host/metrics") shouldBe "http://***@host/metrics"
      sanitizeUrl("http://ops:123456/pw@host/metrics") shouldBe "http://***@host/metrics"
      sanitizeUrl("http://ops:80a/pw@host/metrics") shouldBe "http://***@host/metrics"
      sanitizeUrl("http://tok$/en@host/metrics") shouldBe "http://***@host/metrics"
      sanitizeUrl("http://ops:p@s$/word@host/metrics") shouldBe "http://***@host/metrics"
    }

    // Where a host stands before the character, the URL is one with an "@" in its path, so its host is shown. A login
    // that reads as one is shown too, which percent-encoding it avoids, as the docs say
    "sanitizeUrl should show a host with an @ after it" {
      [
        "http://host:9100/@alice",
        "http://host/u/ops@example.com/metrics",
        "http://my_host.internal:80/a@b",
        "http://bücher.example/a@b",
        "http://[fe80::1%25en0]:9100/a@b",
        "https://host:/a@b",
        "host:9100/a@b",
        "//host/a@b",
        "/d/abc@x",
        "/@x",
        "file:///etc/a@b.conf",
        "http://",
        "http:///metrics",
        "http://@host/metrics",
        "http//host/a@b",
        "#/d/abc@home",
      ].forEach { url -> sanitizeUrl(url) shouldBe url }
      sanitizeUrl("?orgId=1&user=ops@example.com") shouldBe "?orgId=***&user=***"
      sanitizeUrl("/d/abc?user=ops@example.com") shouldBe "/d/abc?user=***"
      sanitizeUrl("http://user:pw@host/u/ops@example.com") shouldBe "http://***@host/u/ops@example.com"
    }

    "sanitizeUrl should mask the login of a URL that another holds" {
      sanitizeUrl("http://gateway/fetch/http://user:password@host/metrics") shouldBe
        "http://gateway/fetch/http://***@host/metrics"
      sanitizeUrl("http://ops:x/y@gateway/http://user:password@host/metrics") shouldNotContain "password"
    }

    "sanitizeUrlsInText should redact a login with an unencoded slash in it" {
      sanitizeUrlsInText("timed out [url=http://ops:Sek/ret2@host:9100/m, connect_timeout=1 ms]") shouldBe
        "timed out [url=http://***@host:9100/m, connect_timeout=1 ms]"
      sanitizeUrlsInText("read file:///etc/a@b.conf and http://host/a@b") shouldBe
        "read file:///etc/a@b.conf and http://host/a@b"
      sanitizeUrlsInText("id 1http://ops:Sek/ret2@host/m, http:host") shouldBe "id 1http://***@host/m, http:host"
    }

    // As an agent through 4.11.0 reports them
    "sanitizeUrlsInText should redact a URL that Ktor couldn't parse to its end, with a space in it or no scheme" {
      sanitizeUrlsInText("URLParserException - Fail to parse url: http://ops:Sek/ret2 x@host/m") shouldBe
        "URLParserException - Fail to parse url: http://***@host/m"
      sanitizeUrlsInText("Fail to parse url: //ops:Sek/ret2@host/m?token=abc") shouldBe
        "Fail to parse url: //***@host/m?token=***"
      sanitizeUrlsInText("Fail to parse url: http://host:x/m") shouldBe "Fail to parse url: http://host:x/m"
    }

    // Looking for a scheme at each letter took 7 seconds for a run of 50,000
    "sanitizeUrlsInText should take no longer for each character of a long word" {
      val long = "a".repeat(100_000)
      measureTime { sanitizeUrlsInText(long) shouldBe long } shouldBeLessThan 5.seconds
    }

    // The client is given the URL without a login it reads, so its message has none of one
    "withoutLogin should keep the message where the client read the login, or the URL has none" {
      [
        "http://ops:Sek ret2@host/m",
        "http://ops:Sek%20ret2@host/m",
        "http://ops@host/m",
        "//ops:Sek@host/m",
        // Ktor reads the host here as "ss", which find can't tell from one either
        "http://ops:p@ss/word@host/m",
        "http://host/a@b",
        "http://@host/m",
        "http://ops:80/ret2@host/m",
      ].forEach { withClue(it) { withoutLogin("Connection refused", it) shouldBe "Connection refused" } }
    }

    "withoutLogin should replace the message where the client didn't read all of the login, or couldn't read it" {
      withoutLogin("s$: nodename nor servname provided", "http://ops:p@s$/word@host/m") shouldBe UNREADABLE
      withoutLogin("ops: nodename nor servname provided", "//ops:Sek/ret2@host/m") shouldBe UNREADABLE
      withoutLogin("Wrong HEX escape: %xy, in Sek%xy, at 3", "http://ops:Sek%xy@host/m") shouldBe UNREADABLE
      withoutLogin("Connection refused", "http//ops:Sek@host/m") shouldBe UNREADABLE
    }
  }
}

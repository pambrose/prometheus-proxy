@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText

// How the options report a command line they can't read. Each goes through the real parser, whose messages
// CommandLineError reads by their text, so a release of it that words one otherwise fails here.
class CommandLineErrorTest : StringSpec() {
  // What an embedded agent given [args] throws, which a standalone process logs before it exits. Fails when the secret
  // is anywhere in what's thrown or logged, or a stack trace is logged, which quotes the parser.
  private fun failure(vararg args: String): String {
    lateinit var thrown: ConfigLoadException
    val logged =
      captureLogs<BaseOptions> {
        thrown = shouldThrow { agentOptions(args.toList(), exitOnMissingConfig = false) }
      }
    val message = thrown.message.orEmpty()
    withClue("thrown: $message") {
      message shouldNotContain SECRET
      thrown.cause.shouldBeNull()
      logged.map { it.formattedMessage } shouldBe [message]
      logged.filter { it.throwableProxy != null }.shouldBeEmpty()
    }
    return message
  }

  // [failure] for an options file that holds [lines]
  private fun fileFailure(vararg lines: String): String {
    val file = createTempFile("options", ".txt")
    try {
      file.writeText(lines.joinToString("\n"))
      return failure("@$file")
    } finally {
      file.deleteIfExists()
    }
  }

  init {
    "an option given its value with an equals sign should be named, without the value" {
      val message = "Unknown option: --agent_token=***. $TWO_ARGUMENTS"
      failure("--agent_token=$SECRET") shouldBe message
      failure("--proxy", "host", "--agent_token=$SECRET==") shouldBe message
      failure("--agent_token=$SECRET\nmore") shouldBe message
      fileFailure("--proxy host", "--agent_token=$SECRET") shouldBe message
    }

    "an option followed by another character should be named, without what follows" {
      failure("--agent_token:$SECRET") shouldBe "Unknown option: --agent_token***. $TWO_ARGUMENTS"
      // Both in one argument, as in a list of a container's arguments
      failure("--agent_token $SECRET") shouldBe "Unknown option: --agent_token***. $TWO_ARGUMENTS"
      // With nothing between them, where the whole reads as an option's name
      failure("--agent_token$SECRET") shouldBe "Unknown option: --agent_token***. $TWO_ARGUMENTS"
      failure("--HTTPS_truststore_password$SECRET") shouldBe
        "Unknown option: --HTTPS_truststore_password***. $TWO_ARGUMENTS"
    }

    // The parser takes -Dkey=value as one argument only from the command line itself
    "a -D joined to its value in an options file should be told apart, and show a setting's key alone" {
      fileFailure("-Dagent.agentToken=$SECRET") shouldBe "Unknown option: -Dagent.agentToken=***. $D_IN_FILE"
      fileFailure("-D$SECRET") shouldBe "Unknown option: -D***. $D_IN_FILE"
    }

    // The rest of a token with a space in it, left without quotes, is one, even where it reads as an option
    "an argument that isn't an option should be left out, and its place given" {
      fun message(place: String) = "$place is neither an option nor an option's value. $NOT_SHOWN"

      val afterToken = message("The argument after --agent_token and its value")
      failure("--agent_token", "my", SECRET) shouldBe afterToken
      failure("--admin", "--agent_token", "my", "/$SECRET==") shouldBe afterToken
      failure("--agent_token", "my", "-${SECRET}cd") shouldBe afterToken
      failure("--agent_token", "my", "@$SECRET") shouldBe afterToken
      failure(" --agent_token ", "my", "-$SECRET") shouldBe afterToken
      failure("-D", "agent.agentToken=my", "-$SECRET") shouldBe message("The argument after -D and its value")
      failure("-Dagent.agentToken=my", "-$SECRET") shouldBe message("The argument after a -D")
      failure("--admin", SECRET) shouldBe message("The argument after --admin")
      // The same text as an option's value, earlier on the line, isn't it
      failure("--agent_token", SECRET, "--admin", SECRET) shouldBe message("The argument after --admin")
      failure(SECRET) shouldBe message("The first argument")
      fileFailure("--admin $SECRET") shouldBe
        message("An argument in an options file").replace("needs quotes", "goes on its option's line, without quotes")
    }

    "an option taken as another's value should be shown without its value" {
      failure("--timeout", "--agent_token=$SECRET") shouldBe
        """"--timeout": couldn't convert "--agent_token=***" to an integer"""
      failure("--timeout", "--agent_token $SECRET") shouldBe
        """"--timeout": couldn't convert "--agent_token***" to an integer"""
    }

    "a -D value without an equals sign should be shown up to its key" {
      val message = "-D takes key=value, and agent.agentToken*** has no equals sign"
      failure("-D", "agent.agentToken:$SECRET") shouldBe message
      failure("-D", "agent.agentToken $SECRET") shouldBe message
      failure("-D", "agent.name") shouldBe "-D takes key=value, and agent.name has no equals sign"
      failure("-D", SECRET) shouldBe "-D takes key=value, and its value has no equals sign"
    }

    "an error that quotes no value should say what the parser says" {
      failure("--agent_token") shouldBe "Expected a value after parameter --agent_token"
      failure("--agent_token", "a", "--agent_token", SECRET) shouldBe "Can only specify option --agent_token once."
      failure("--no-such-option") shouldBe "Unknown option: --no-such-option"
    }

    "a value of the wrong type and an options file that can't be read should be named" {
      failure("--timeout", "soon") shouldBe """"--timeout": couldn't convert "soon" to an integer"""
      failure("@no_such_file.txt") shouldStartWith "Could not read file no_such_file.txt: "
      failure("--admin", "@no_such_file.txt") shouldStartWith "Could not read file no_such_file.txt: "
    }

    // These forms work, and go on working: taking --option=value too would have the parser split the third's token
    "a value after a space should be read whole, whatever is in it" {
      fun token(vararg args: String) = agentOptions(["--proxy", "host"] + args, exitOnMissingConfig = false).agentToken

      ["dG9rZW4==", "a=b", "-nXy==", "--name=x", "my token"].forEach { token("--agent_token", it) shouldBe it }
      token("-Dagent.agentToken=dG9rZW4==") shouldBe "dG9rZW4=="
      token("-D", "agent.agentToken=a=b") shouldBe "a=b"
    }
  }

  companion object {
    private const val SECRET = "s3cr3t"
    private const val TWO_ARGUMENTS = "An option and its value are two arguments, with no equals sign between them"
    private const val D_IN_FILE = "-D takes key=value, and in a file given with @, a space after -D"
    private const val NOT_SHOWN =
      "It isn't shown, as it may be part of a token or a password. A value with a space in it needs quotes, and an " +
        "option such as --admin takes no value"
  }
}

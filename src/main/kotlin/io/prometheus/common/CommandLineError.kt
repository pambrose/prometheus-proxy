package io.prometheus.common

import com.beust.jcommander.JCommander
import com.beust.jcommander.ParameterException

/**
 * Says what's wrong with a command line, from the message of the parser, JCommander, which quotes the argument it
 * stopped at, and so a token or a password with a slip in how it's given, as in `--agent_token=…`, whose value should
 * follow a space.
 *
 * So an option is shown by its name, without what it's given. An argument that doesn't read as an option isn't shown,
 * nor is one right after a token or a password, which may be its rest, when a space in it isn't in quotes: the error
 * says which option it's after. What's shown as it is: a value of the wrong type, such as a port's, and the name of an
 * options file that can't be read.
 *
 * @param parser the parser, which knows the options
 * @param args the command line it stopped in
 */
internal class CommandLineError(
  parser: JCommander,
  private val args: List<String>,
) {
  // Each name of each option, lowercased, as the parser takes a name in any case, with whether a value follows it
  private val options: Map<String, Boolean> =
    parser.parameters
      .flatMap { option -> option.parameter.names().map { it.lowercase() to option.parameterized.type } }
      .associate { (name, type) -> name to (type != Boolean::class.javaPrimitiveType) }

  /** What [e], the parser's, says is wrong. */
  fun shown(e: ParameterException): String {
    val message = e.message ?: return "Invalid command-line options"
    return STRAY_ARGUMENT.matchEntire(message)?.let { stray(it.groupValues[1]) }
      ?: UNREADABLE_FILE.matchEntire(message)?.let { file(it.groupValues[1], message) }
      ?: VALUE_WITHOUT_KEY.matchEntire(message)?.let { withoutKey(it.groupValues[1], it.groupValues[2]) }
      ?: message.replace(WRONG_TYPE) { it.groupValues[1] + named(it.groupValues[2]) + it.groupValues[3] }
  }

  // [argument] stands where an option should
  private fun stray(argument: String): String {
    val place = placeOf(argument)
    return if (OPTION.matches(argument) && !place.isAfterSecret)
      "Unknown option: ${named(argument)}${hint(argument)}"
    else
      place.notShown()
  }

  // The options file [name], given as @name, can't be read, as [message] says
  private fun file(
    name: String,
    message: String,
  ): String {
    val place = placeOf("@$name")
    return if (place.isAfterSecret) place.notShown() else message
  }

  // A -D value has no equals sign: it's [key], the start of it that reads as a setting's, if any, and then [rest]
  private fun withoutKey(
    key: String,
    rest: String,
  ): String {
    val shown = if (key.isEmpty()) "its value" else key + masked(rest)
    return "$D_FORM, and $shown has no equals sign"
  }

  // Where an argument is, in words, how a value with a space in it is given there, and whether what's before it is a
  // token's value or a password's, or a -D value, which can be either
  private class Place(
    private val words: String,
    val isAfterSecret: Boolean = false,
    private val howToGiveSpaces: String = "needs quotes",
  ) {
    fun notShown() =
      "$words is neither an option nor an option's value. It isn't shown, as it may be part of a token or a " +
        "password. A value with a space in it $howToGiveSpaces, and an option such as --admin takes no value"
  }

  // The place of the first [argument] that stands where an option should, which is where the parser stops. It trims an
  // option, but not the argument its message quotes.
  private fun placeOf(argument: String): Place {
    var place = Place("The first argument")
    var i = 0
    while (i < args.size && args[i] != argument) {
      val arg = args[i].trim()
      val takesValue = options[arg.lowercase()] == true
      val isSetting = arg.equals(D, ignoreCase = true)
      place =
        when {
          takesValue -> Place("The argument after $arg and its value", isAfterSecret = isSetting || isSecret(arg))
          arg.startsWith(D) -> Place("The argument after a $D", isAfterSecret = true)
          else -> Place("The argument after $arg")
        }
      i += if (takesValue) 2 else 1
    }
    return if (i < args.size) place else IN_A_FILE
  }

  // [argument] as far as it names an option, with the rest masked. That's up to an equals sign, or another character a
  // name doesn't have; an option that takes a token or a password, when one is joined to it; and -D, when what's joined
  // to it isn't a setting's key
  private fun named(argument: String): String {
    val (name, rest) = OPTION.matchEntire(argument)?.destructured ?: return argument
    val secret = options.keys.firstOrNull { isSecret(it) && name.startsWith(it, ignoreCase = true) }
    return when {
      secret != null && name.trimEnd('=').length > secret.length -> name.take(secret.length) + MASK
      name.startsWith(D) && !SETTING.matches(name.drop(D.length)) -> D + MASK
      else -> name + masked(rest)
    }
  }

  // What to do about [argument], an option the program doesn't have
  private fun hint(argument: String): String {
    val shown = named(argument)
    return when {
      shown.startsWith(D) -> ". $D_FORM, and in a file given with @, a space after -D"
      shown != argument || shown.endsWith('=') -> ". $TWO_ARGUMENTS"
      else -> ""
    }
  }

  private fun isSecret(option: String) = SECRET.containsMatchIn(option)

  private fun masked(text: String): String = if (text.isEmpty()) "" else MASK

  companion object {
    private const val MASK = "***"
    private const val D = "-D"
    private const val D_FORM = "-D takes key=value"
    private const val TWO_ARGUMENTS = "An option and its value are two arguments, with no equals sign between them"

    // The place of an argument that isn't on the command line, but in a file given with @, each of whose lines has an
    // option, and the rest is its value
    private val IN_A_FILE =
      Place("An argument in an options file", howToGiveSpaces = "goes on its option's line, without quotes")

    // An argument that reads as an option: its name, which may have a dot in it, as -Dagent.name does, with the equals
    // sign after it, if any, and the rest
    private val OPTION = Regex("""(?is)(--?[a-z][\w.-]*=?)(.*)""")

    // What the names of the options that take a secret have in them
    private val SECRET = Regex("token|password", RegexOption.IGNORE_CASE)

    // A setting's key, as -D takes one, with the equals sign after it, if any
    private val SETTING = Regex("""(?:agent|proxy)\.[\w.]*=?""")

    // The parser's messages: for an argument that's neither an option nor an option's value, for a file given with @
    // that can't be read, for a -D value without an equals sign, and for a value of the wrong type
    private val STRAY_ARGUMENT = Regex("(?s)Was passed main parameter '(.*)' but no main parameter was defined.*")
    private val UNREADABLE_FILE = Regex("""(?s)Could not read file (.*?): java\..*""")
    private val VALUE_WITHOUT_KEY =
      Regex("""(?s)Dynamic parameter expected a value of the form a=b but got:((?:(?:agent|proxy)\.[\w.]*)?)(.*)""")
    private val WRONG_TYPE = Regex("""(?s)(couldn't convert ")(.*)(" to )""")
  }
}

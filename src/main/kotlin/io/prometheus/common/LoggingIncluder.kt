package io.prometheus.common

import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigIncludeContext
import com.typesafe.config.ConfigIncluder
import com.typesafe.config.ConfigIncluderClasspath
import com.typesafe.config.ConfigIncluderFile
import com.typesafe.config.ConfigIncluderURL
import com.typesafe.config.ConfigObject
import com.typesafe.config.ConfigParseOptions
import com.typesafe.config.ConfigSyntax
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URL
import java.nio.file.Files

/**
 * Reads a config's includes as Typesafe Config does, and logs each plain one that it leaves out, which Typesafe does
 * without a word: at WARN one that's there but can't be read, such as a file only its owner may read, and at INFO one
 * that isn't there, since an include may be optional. An `include required(...)` that fails still fails the load.
 *
 * The file of an `include file(...)` is read by its absolute path, since Typesafe looks for a file's plain includes in
 * the parent directory of the File it's given, and one of a bare name has none, so its includes were skipped.
 *
 * [show] gives a message about the config as a log shows it, without credentials. Typesafe hands [typesafe], its own
 * includer, which reads each include, to [withFallback] before the first.
 */
internal class LoggingIncluder(
  private val show: (String) -> String,
  private val typesafe: ConfigIncluder? = null,
) : ConfigIncluder,
  ConfigIncluderFile,
  ConfigIncluderURL,
  ConfigIncluderClasspath {
  // How an include required(...) failed, which a plain include of its file fails with too
  private var requiredFailure: ConfigException.IO? = null

  override fun withFallback(fallback: ConfigIncluder): ConfigIncluder = LoggingIncluder(show, fallback)

  override fun include(
    context: ConfigIncludeContext,
    what: String,
  ): ConfigObject {
    val url = runCatching { URL(what) }.getOrNull()
    val extensions = if (url == null) extensionsOf(what) else AS_NAMED
    return read(context, what, extensions, { if (url == null) besideConfig(context, it) else fileOf(url) }) {
      checkNotNull(typesafe).include(it, what)
    }
  }

  override fun includeFile(
    context: ConfigIncludeContext,
    what: File,
  ): ConfigObject {
    val file = what.absoluteFile
    return read(context, file.path, extensionsOf(file.path), ::File) {
      (typesafe as ConfigIncluderFile).includeFile(it, file)
    }
  }

  override fun includeURL(
    context: ConfigIncludeContext,
    what: URL,
  ): ConfigObject =
    read(context, what.toString(), AS_NAMED, { fileOf(what) }) {
      (typesafe as ConfigIncluderURL).includeURL(it, what)
    }

  override fun includeResources(
    context: ConfigIncludeContext,
    what: String,
  ): ConfigObject =
    read(context, what, extensionsOf(what), { null }) {
      (typesafe as ConfigIncluderClasspath).includeResources(it, what)
    }

  // The include [what] names, read by [reader], a required one just as Typesafe reads it. A plain one is read with each
  // of [extensions], an earlier one's settings over a later one's, as Typesafe merges them. [fileOf] gives the file a
  // name is of, or null for one that's no file's.
  private fun read(
    context: ConfigIncludeContext,
    what: String,
    extensions: List<String>,
    fileOf: (String) -> File?,
    reader: (ConfigIncludeContext) -> ConfigObject,
  ): ConfigObject {
    val options = context.parseOptions()
    if (!options.allowMissing) return required { reader(context) }

    // Read as a required one, so that a failure says why, and only once, since a server's second answer could hide the
    // first's failure
    val strict = options.setAllowMissing(false)
    val unread = mutableListOf<String>()
    val found =
      extensions.mapNotNull { extension ->
        try {
          reader(OptionsContext(context, strict.setSyntax(SYNTAXES[extension])))
        } catch (e: ConfigException.IO) {
          whyUnread(skipped(e, extension), fileOf(what + extension))?.also { unread += it }
          null
        }
      }
    if (unread.isNotEmpty())
      logUnread(what, unread)
    else if (found.isEmpty())
      logMissing(what, extensions, fileOf(what))
    return found.fold(ConfigFactory.empty().root()) { settings, next -> settings.withFallback(next) }
  }

  private fun required(reader: () -> ConfigObject): ConfigObject =
    try {
      reader()
    } catch (e: ConfigException.IO) {
      requiredFailure = e
      throw e
    }

  // The failure [e] tells of, when Typesafe skips it in a plain include. Any other fails the load, so it's thrown.
  // Typesafe skips every one of a name with no extension, and wraps it in another, which names the include.
  private fun skipped(
    e: ConfigException.IO,
    extension: String,
  ): ConfigException.IO =
    when {
      extension.isNotEmpty() -> e.cause as? ConfigException.IO ?: e
      isSkipped(e) -> e
      else -> throw e
    }

  // Whether Typesafe skips a plain include that fails with [e]: only for an IOException it hasn't wrapped until then,
  // whose class and message then end [e]'s, as for a file that can't be opened. An answer that breaks off as it's
  // parsed, whose message says "read error", fails the load, as does an include that the file requires.
  private fun isSkipped(e: ConfigException.IO): Boolean {
    val cause = e.cause as? IOException
    return cause != null &&
      e !== requiredFailure &&
      e.message.orEmpty().endsWith("${cause.javaClass.name}: ${cause.message}")
  }

  // Why an include that's there couldn't be read, or null when it isn't there. It's looked for as [beside], the file
  // it names, since Typesafe takes one in a directory the process may not search for a missing one, and so doesn't say
  // why. With no such file, a URL's 404 is a FileNotFoundException. An include that it requires, and that failed, says
  // that it's there.
  private fun whyUnread(
    e: ConfigException.IO,
    beside: File?,
  ): String? {
    val cause =
      when {
        e === requiredFailure -> e
        beside != null -> if (isMissing(beside)) null else failureToOpen(beside) ?: e
        e.origin()?.url() != null -> e.takeUnless { it.rootCause is FileNotFoundException }
        else -> null
      }
    return cause?.shownRootCause(show)
  }

  private fun failureToOpen(file: File): Throwable? = runCatching { file.inputStream().close() }.exceptionOrNull()

  private fun logUnread(
    what: String,
    reasons: List<String>,
  ) = reasons.forEach { why ->
    logger.warn { shown("The config's include \"$what\" can't be read, so its settings are left out: $why", what) }
  }

  private fun logMissing(
    what: String,
    extensions: List<String>,
    file: File?,
  ) {
    if (extensions.size > 1 && file?.isFile == true)
      logger.warn {
        "The config's include \"$what\" is left out: a file it names needs a .conf, .json, or .properties extension"
      }
    else
      logger.info { shown("The config's include \"$what\" isn't there, so it's skipped", what) }
  }

  // [text], about the include [what] names, as a log shows it: an included URL's login masked as the config's is
  private fun shown(
    text: String,
    what: String,
  ): String = show(ConfigUrlHandler.shownText(text, what))

  // [context] with [options], whose syntax its own setParseOptions clears
  private class OptionsContext(
    context: ConfigIncludeContext,
    private val options: ConfigParseOptions,
  ) : ConfigIncludeContext by context {
    override fun parseOptions(): ConfigParseOptions = options
  }

  private companion object {
    private val logger = logger {}

    // The extension of each file Typesafe reads for a name without one, and the syntax it reads it as
    private val SYNTAXES: Map<String, ConfigSyntax> =
      mapOf(".conf" to ConfigSyntax.CONF, ".json" to ConfigSyntax.JSON, ".properties" to ConfigSyntax.PROPERTIES)

    // For a name read as it is, in the syntax Typesafe picks
    private val AS_NAMED: List<String> = [""]

    private fun extensionsOf(what: String): List<String> =
      if (SYNTAXES.keys.any { what.endsWith(it) }) AS_NAMED else SYNTAXES.keys.toList()

    // The file [name] names in a config that is itself a file, whose directory Typesafe gives for an empty name
    private fun besideConfig(
      context: ConfigIncludeContext,
      name: String,
    ): File? =
      File(name).takeIf { it.isAbsolute } ?: context.relativeTo("")?.origin()?.filename()?.let { File(it, name) }

    // The file a file: URL names, as Typesafe reads one, or null for any other URL
    private fun fileOf(url: URL): File? =
      if (url.protocol == "file") runCatching { File(url.toURI()) }.getOrElse { File(url.path) } else null

    // False for a file that can't be checked, as in a directory the process may not search, where File.exists() is too
    private fun isMissing(file: File): Boolean = runCatching { Files.notExists(file.toPath()) }.getOrDefault(true)
  }
}

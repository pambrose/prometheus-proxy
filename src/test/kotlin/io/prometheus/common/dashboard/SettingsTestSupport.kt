@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.common.dashboard

// Lookups into a Settings view's groups, shared by the specs of the groups both sides share and of each side's own.

/** The group titled [title]. */
internal fun List<SettingsGroup>.group(title: String): SettingsGroup = single { it.title == title }

/** The value of the setting named [name]. */
internal fun SettingsGroup.value(name: String): String = rows.single { it.name == name }.value

/** The value of the setting named [name] in the group titled [title]. */
internal fun List<SettingsGroup>.value(
  title: String,
  name: String,
): String = group(title).value(name)

/** Every title, name, and value the view shows, one per line, to search for a secret. */
internal fun List<SettingsGroup>.text(): String =
  joinToString("\n") { group -> group.title + "\n" + group.rows.joinToString("\n") { "${it.name}: ${it.value}" } }

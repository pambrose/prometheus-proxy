@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import java.io.File
import java.net.URLClassLoader
import kotlin.reflect.KClass

/**
 * The classes and files of [classPath], this JVM's unless given another, loaded again: every class but the JDK's, whose
 * loader, the platform's, is the parent. For a spec of the agent in an app whose class path isn't this one's.
 */
open class ReloadedClassPath(
  classPath: List<String> = ofThisJvm(),
) : URLClassLoader(
    classPath.map { File(it).toURI().toURL() }.toTypedArray(),
    getPlatformClassLoader(),
  ) {
  /** A new [type], which has a constructor with no parameters, as this class path has it. */
  fun newInstance(type: KClass<*>): Any = loadClass(type.java.name).getDeclaredConstructor().newInstance()

  companion object {
    fun ofThisJvm(): List<String> = System.getProperty("java.class.path").split(File.pathSeparator)
  }
}

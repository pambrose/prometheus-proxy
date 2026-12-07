@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import com.pambrose.common.service.AdminConfig
import com.pambrose.common.service.MetricsConfig
import com.pambrose.common.service.ZipkinConfig

@Suppress("unused")
internal object ConfigWrappers {
  // The proxy.* and agent.* admin/metrics/zipkin blocks have identical fields but tscfg emits
  // distinct types per path (Proxy2.Admin2 vs Agent.Admin, etc.), so each config needs an overload
  // per role. Each overload only extracts the role-specific fields and delegates to a single private
  // builder, so the actual AdminConfig/MetricsConfig/ZipkinConfig construction is defined once.

  fun newAdminConfig(
    enabled: Boolean,
    port: Int,
    host: String,
    admin: ConfigVals.Proxy2.Admin2,
  ) = adminConfig(enabled, port, host, admin.pingPath, admin.versionPath, admin.healthCheckPath, admin.threadDumpPath)

  fun newAdminConfig(
    enabled: Boolean,
    port: Int,
    host: String,
    admin: ConfigVals.Agent.Admin,
  ) = adminConfig(enabled, port, host, admin.pingPath, admin.versionPath, admin.healthCheckPath, admin.threadDumpPath)

  fun newMetricsConfig(
    enabled: Boolean,
    port: Int,
    host: String,
    metrics: ConfigVals.Proxy2.Metrics2,
  ) = metricsConfig(
    enabled = enabled,
    port = port,
    host = host,
    path = metrics.path,
    standardExportsEnabled = metrics.standardExportsEnabled,
    memoryPoolsExportsEnabled = metrics.memoryPoolsExportsEnabled,
    garbageCollectorExportsEnabled = metrics.garbageCollectorExportsEnabled,
    threadExportsEnabled = metrics.threadExportsEnabled,
    classLoadingExportsEnabled = metrics.classLoadingExportsEnabled,
    versionInfoExportsEnabled = metrics.versionInfoExportsEnabled,
    bufferPoolExportsEnabled = metrics.bufferPoolExportsEnabled,
    compilationExportsEnabled = metrics.compilationExportsEnabled,
    nativeMemoryExportsEnabled = metrics.nativeMemoryExportsEnabled,
  )

  fun newMetricsConfig(
    enabled: Boolean,
    port: Int,
    host: String,
    metrics: ConfigVals.Agent.Metrics,
  ) = metricsConfig(
    enabled = enabled,
    port = port,
    host = host,
    path = metrics.path,
    standardExportsEnabled = metrics.standardExportsEnabled,
    memoryPoolsExportsEnabled = metrics.memoryPoolsExportsEnabled,
    garbageCollectorExportsEnabled = metrics.garbageCollectorExportsEnabled,
    threadExportsEnabled = metrics.threadExportsEnabled,
    classLoadingExportsEnabled = metrics.classLoadingExportsEnabled,
    versionInfoExportsEnabled = metrics.versionInfoExportsEnabled,
    bufferPoolExportsEnabled = metrics.bufferPoolExportsEnabled,
    compilationExportsEnabled = metrics.compilationExportsEnabled,
    nativeMemoryExportsEnabled = metrics.nativeMemoryExportsEnabled,
  )

  fun newZipkinConfig(zipkin: ConfigVals.Proxy2.Internal2.Zipkin2) =
    zipkinConfig(zipkin.enabled, zipkin.hostname, zipkin.port, zipkin.path, zipkin.serviceName)

  fun newZipkinConfig(zipkin: ConfigVals.Agent.Internal.Zipkin) =
    zipkinConfig(zipkin.enabled, zipkin.hostname, zipkin.port, zipkin.path, zipkin.serviceName)

  private fun adminConfig(
    enabled: Boolean,
    port: Int,
    host: String,
    pingPath: String,
    versionPath: String,
    healthCheckPath: String,
    threadDumpPath: String,
  ) = AdminConfig(
    enabled = enabled,
    port = port,
    host = host,
    pingPath = pingPath,
    versionPath = versionPath,
    healthCheckPath = healthCheckPath,
    threadDumpPath = threadDumpPath,
  )

  // Parameters are in MetricsConfig field order, but for host, kept next to port; callers pass the matching tscfg
  // fields in that order.
  private fun metricsConfig(
    enabled: Boolean,
    port: Int,
    host: String,
    path: String,
    standardExportsEnabled: Boolean,
    memoryPoolsExportsEnabled: Boolean,
    garbageCollectorExportsEnabled: Boolean,
    threadExportsEnabled: Boolean,
    classLoadingExportsEnabled: Boolean,
    versionInfoExportsEnabled: Boolean,
    bufferPoolExportsEnabled: Boolean,
    compilationExportsEnabled: Boolean,
    nativeMemoryExportsEnabled: Boolean,
  ) = MetricsConfig(
    enabled = enabled,
    port = port,
    host = host,
    path = path,
    standardExportsEnabled = standardExportsEnabled,
    memoryPoolsExportsEnabled = memoryPoolsExportsEnabled,
    garbageCollectorExportsEnabled = garbageCollectorExportsEnabled,
    threadExportsEnabled = threadExportsEnabled,
    classLoadingExportsEnabled = classLoadingExportsEnabled,
    versionInfoExportsEnabled = versionInfoExportsEnabled,
    bufferPoolExportsEnabled = bufferPoolExportsEnabled,
    compilationExportsEnabled = compilationExportsEnabled,
    nativeMemoryExportsEnabled = nativeMemoryExportsEnabled,
  )

  private fun zipkinConfig(
    enabled: Boolean,
    hostname: String,
    port: Int,
    path: String,
    serviceName: String,
  ) = ZipkinConfig(
    enabled = enabled,
    hostname = hostname,
    port = port,
    path = path,
    serviceName = serviceName,
  )
}

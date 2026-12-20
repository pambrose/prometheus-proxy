@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

/**
 * A least-squares line through measured points, such as the proxy's heap after a GC against the paths it holds: its
 * [slope] is the cost of one more path, its [intercept] what the proxy holds with none, and [r2] how well a line fits
 * (1 for a perfect one). A slope that stays under a budget as the ladder grows shows memory growing linearly, at a
 * bounded cost per path or agent.
 */
data class ScalingFit(
  val slope: Double,
  val intercept: Double,
  val r2: Double,
  val points: Int,
) {
  companion object {
    /** The fit through [points] (x to y), or null with fewer than two distinct x values, which no line fits. */
    fun of(points: List<Pair<Double, Double>>): ScalingFit? {
      if (points.map { it.first }.distinct().size < 2) return null
      val n = points.size.toDouble()
      val meanX = points.sumOf { it.first } / n
      val meanY = points.sumOf { it.second } / n
      val sxx = points.sumOf { (x, _) -> (x - meanX) * (x - meanX) }
      val sxy = points.sumOf { (x, y) -> (x - meanX) * (y - meanY) }
      val slope = sxy / sxx
      val intercept = meanY - slope * meanX
      val ssTotal = points.sumOf { (_, y) -> (y - meanY) * (y - meanY) }
      val ssResidual = points.sumOf { (x, y) -> (y - (intercept + slope * x)).let { it * it } }
      val r2 = if (ssTotal == 0.0) 1.0 else 1.0 - ssResidual / ssTotal
      return ScalingFit(slope, intercept, r2, points.size)
    }
  }
}

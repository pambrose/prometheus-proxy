@file:Suppress("ktlint:standard:filename")

package io.prometheus.common

internal typealias ScrapeRequestAction = suspend () -> ScrapeResults

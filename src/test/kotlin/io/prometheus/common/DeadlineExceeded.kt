package io.prometheus.common

import io.grpc.Status
import io.grpc.StatusException

// A DEADLINE_EXCEEDED failure described as grpc-java 1.85 describes one: the description carries the call's [elapsed]
// seconds and its connection delays, so no two such failures share a message (November #9, #39).
internal fun deadlineExceeded(elapsed: String): StatusException =
  StatusException(
    Status.DEADLINE_EXCEEDED.withDescription(
      "CallOptions deadline exceeded after ${elapsed}s. Name resolution delay 0.000000000 seconds. " +
        "[closed=[], open=[[connecting_and_lb_delay=30001748917ns, was_still_waiting]]]",
    ),
  )

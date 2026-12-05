package io.prometheus.common

import com.google.protobuf.Empty
import io.grpc.Metadata
import io.grpc.Metadata.ASCII_STRING_MARSHALLER

internal object Messages {
  // A path or agentId of only whitespace is as unusable as an empty one: the proxy's scrape route answers a blank
  // path with a 404, so the registration guards reject both.
  const val BLANK_AGENT_ID_MSG = "Blank agentId"
  const val BLANK_PATH_MSG = "Blank path"
}

internal object GrpcConstants {
  const val AGENT_ID = "agent-id"
  val META_AGENT_ID_KEY: Metadata.Key<String> = Metadata.Key.of(AGENT_ID, ASCII_STRING_MARSHALLER)

  const val AGENT_TOKEN = "agent-token"
  val META_AGENT_TOKEN_KEY: Metadata.Key<String> = Metadata.Key.of(AGENT_TOKEN, ASCII_STRING_MARSHALLER)

  // The largest message the proxy takes from an agent: gRPC's default, set on the proxy's server, so a change of the
  // default can't move it. The agent sizes its chunks to fit (AgentOptions.MAX_GRPC_PAYLOAD_BYTES).
  const val MAX_INBOUND_MESSAGE_BYTES = 4 * 1024 * 1024
}

internal object DefaultObjects {
  val EMPTY_INSTANCE: Empty = Empty.getDefaultInstance()
}

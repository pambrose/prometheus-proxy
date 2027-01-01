//! What having the agent as a dependency changes for a program, though it never runs one. Cargo builds a library once,
//! for the program and the agent both, with every feature that either asks for.

use std::convert::Infallible;

use hyper_util::rt::TokioIo;
use tokio::io::duplex;
use tonic::transport::Endpoint;
use tower::service_fn;

// rustls has to choose a cryptography library for these, and panics when it has two, as the ring feature gives this
// program, which is on rustls's defaults
#[cfg(not(feature = "ring"))]
#[test]
#[allow(deprecated)]
fn rustls_makes_its_configurations() {
    let _ = rustls::ClientConfig::builder();
    let _ = rustls::ServerConfig::builder();
}

// As over hyper-rustls. With any of its features for TLS on, tonic has to be told of the TLS, and refuses this
#[tokio::test]
async fn a_grpc_client_can_bring_its_own_tls() {
    let (secured, _server) = duplex(1024);
    let mut secured = Some(TokioIo::new(secured));
    let connector = service_fn(move |_| {
        let connection = secured.take().expect("it's dialed once");
        async { Ok::<_, Infallible>(connection) }
    });
    Endpoint::from_static("https://example.com").connect_with_connector(connector).await.unwrap();
}

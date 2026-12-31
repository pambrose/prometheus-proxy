//! How the agent connects with TLS.

use std::{fmt, sync::Arc};

#[cfg(not(feature = "ring"))]
use rustls::crypto::aws_lc_rs::default_provider;
#[cfg(feature = "ring")]
#[allow(deprecated)] // For having no post-quantum key exchange
use rustls::crypto::ring::default_provider;
use rustls::{
    CertificateError, ClientConfig, DigitallySignedStruct, RootCertStore, SignatureScheme,
    client::{
        WebPkiServerVerifier,
        danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
        verify_server_cert_signed_by_trust_anchor, verify_server_name,
    },
    crypto::CryptoProvider,
    pki_types::{CertificateDer, PrivateKeyDer, ServerName, UnixTime, pem::PemObject},
    server::ParsedCertificate,
};
use tokio_rustls::TlsConnector;
use tonic::transport::Endpoint;

use crate::{
    dial::{Address, BoxError, Io, in_url},
    log::describe,
};

/// How a connection says that it's for HTTP/2, which gRPC needs.
pub(crate) const H2: &[u8] = b"h2";

/// How to connect to a proxy with TLS. As it is, the agent trusts the machine's root certificates, and checks that the
/// proxy's certificate is for the host it connects to.
///
/// ```
/// use prometheus_proxy_agent::Tls;
///
/// # let (ca, certificate, key) = ("", "", "");
/// let tls = Tls::new()
///     .ca_certificate(ca) // Trusts the proxy's CA alone, given in PEM
///     .server_name("proxy.example.com") // When that isn't the host to connect to
///     .client_certificate(certificate, key); // For a proxy that asks for one
/// ```
#[derive(Clone, Default)]
pub struct Tls {
    trusted: Vec<Vec<u8>>,
    server_name: Option<String>,
    identity: Option<(Vec<u8>, Vec<u8>)>,
}

impl Tls {
    /// TLS that trusts the machine's root certificates.
    pub fn new() -> Self {
        Self::default()
    }

    /// Trusts the certificates in `pem`, and those of any other call of this, in place of the machine's. Each can be a CA's,
    /// or the proxy's.
    pub fn ca_certificate(mut self, pem: impl Into<Vec<u8>>) -> Self {
        self.trusted.push(pem.into());
        self
    }

    /// Checks the proxy's certificate for this name, when that isn't the host the agent connects to.
    pub fn server_name(mut self, name: impl Into<String>) -> Self {
        self.server_name = Some(name.into());
        self
    }

    /// Presents a certificate, with any others of its chain after it, and its private key, both in PEM, to a proxy that
    /// asks for one.
    pub fn client_certificate(mut self, certificate: impl Into<Vec<u8>>, key: impl Into<Vec<u8>>) -> Self {
        self.identity = Some((certificate.into(), key.into()));
        self
    }

    /// Why the settings can't work, whatever the proxy, but for what only [`client`](Self::client) finds.
    pub(crate) fn problems(&self) -> Vec<String> {
        let mut problems = Vec::new();
        if !self.trusted.iter().all(|pem| holds_certificates(pem)) {
            problems.push("the CA certificate isn't one in PEM".to_owned());
        }
        if let Some(name) = self.server_name.as_deref().filter(|name| ServerName::try_from(*name).is_err()) {
            problems.push(format!("the server name {name:?} isn't a host's"));
        }
        if let Some((certificate, key)) = &self.identity {
            if CertificateDer::from_pem_slice(certificate).is_err() {
                problems.push("the client certificate isn't one in PEM".to_owned());
            }
            if PrivateKeyDer::from_pem_slice(key).is_err() {
                problems.push("the client certificate's key isn't one in PEM".to_owned());
            }
        }
        problems
    }

    /// TLS to the proxy at `address`, or why it can't be set up.
    pub(crate) fn client(&self, address: &Address) -> Result<Client, String> {
        let client = self.set_up(address);
        client.map_err(|error| format!("TLS can't be set up: {}", describe(&*error)))
    }

    fn set_up(&self, address: &Address) -> Result<Client, BoxError> {
        let provider = provider();
        let builder = ClientConfig::builder_with_provider(provider.clone()).with_safe_default_protocol_versions()?;
        let builder = if self.trusted.is_empty() {
            builder.with_root_certificates(machine_roots()?)
        } else {
            let verifier = Verifier::trusting(&self.trusted, provider)?;
            builder.dangerous().with_custom_certificate_verifier(Arc::new(verifier))
        };
        let mut config = match &self.identity {
            Some((certificate, key)) => {
                let chain = CertificateDer::pem_slice_iter(certificate).collect::<Result<_, _>>()?;
                builder.with_client_auth_cert(chain, PrivateKeyDer::from_pem_slice(key)?)?
            }
            None => builder.with_no_client_auth(),
        };
        config.alpn_protocols.push(H2.to_vec());
        let name = self.server_name.as_ref().unwrap_or(&address.host).clone();
        Ok(Client { config: Arc::new(config), name: name.try_into()? })
    }
}

/// TLS to one proxy. The agent does it itself, and not tonic, which with any of its features for TLS on refuses the
/// program's gRPC clients that bring their own.
#[derive(Clone)]
pub(crate) struct Client {
    config: Arc<ClientConfig>,
    /// What the proxy's certificate has to name.
    name: ServerName<'static>,
}

impl Client {
    /// TLS over `io`, once the proxy has shown that it's the one meant.
    pub(crate) async fn connect(self, io: Box<dyn Io>) -> Result<Box<dyn Io>, BoxError> {
        let io = TlsConnector::from(self.config).connect(self.name, io).await?;
        if io.get_ref().1.alpn_protocol() != Some(H2) {
            return Err("the TLS handshake didn't agree on HTTP/2, which gRPC needs".into());
        }
        Ok(Box::new(io))
    }
}

/// The cryptography the agent's TLS uses: the program's, if it has installed one, or else the crate's feature's, ring's
/// if both are on.
#[allow(deprecated)] // As ring's is
pub(crate) fn provider() -> Arc<CryptoProvider> {
    CryptoProvider::get_default().cloned().unwrap_or_else(|| Arc::new(default_provider()))
}

/// Checks the proxy's certificate as rustls does, but also takes one that is itself among those to trust, as Go's TLS and
/// the JVM's do. rustls takes a trusted certificate only as the issuer of others, and refuses a proxy one that is marked
/// as a CA's, as `openssl req -x509` marks what it makes.
#[derive(Debug)]
struct Verifier {
    trusted: Vec<CertificateDer<'static>>,
    issued: Arc<WebPkiServerVerifier>,
}

impl Verifier {
    fn trusting(pems: &[Vec<u8>], provider: Arc<CryptoProvider>) -> Result<Self, BoxError> {
        let trusted: Vec<_> = pems.iter().flat_map(|pem| CertificateDer::pem_slice_iter(pem).flatten()).collect();
        let mut roots = RootCertStore::empty();
        roots.add_parsable_certificates(trusted.iter().cloned());
        let issued = WebPkiServerVerifier::builder_with_provider(Arc::new(roots), provider).build()?;
        Ok(Self { trusted, issued })
    }
}

impl ServerCertVerifier for Verifier {
    fn verify_server_cert(
        &self,
        certificate: &CertificateDer<'_>,
        intermediates: &[CertificateDer<'_>],
        name: &ServerName<'_>,
        ocsp_response: &[u8],
        now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        if !self.trusted.contains(certificate) {
            return self.issued.verify_server_cert(certificate, intermediates, name, ocsp_response, now);
        }
        // A trusted one needs no issuer, and rustls could refuse it over one: an expired one the proxy sends, or another
        // the agent trusts, by the same name but with a newer key. Given none, rustls checks the certificate's dates, and
        // then finds that it has no issuer, or is a CA's.
        let parsed = ParsedCertificate::try_from(certificate)?;
        match verify_server_cert_signed_by_trust_anchor(&parsed, &RootCertStore::empty(), &[], now, &[]) {
            Ok(())
            | Err(rustls::Error::InvalidCertificate(CertificateError::UnknownIssuer | CertificateError::Other(_))) => {}
            Err(problem) => return Err(problem),
        }
        verify_server_name(&parsed, name)?;
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        certificate: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        self.issued.verify_tls12_signature(message, certificate, signature)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        certificate: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        self.issued.verify_tls13_signature(message, certificate, signature)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.issued.supported_verify_schemes()
    }
}

impl fmt::Debug for Tls {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Tls")
            .field("own_ca_certificate", &!self.trusted.is_empty())
            .field("server_name", &self.server_name)
            .field("client_certificate", &self.identity.is_some())
            .finish()
    }
}

/// Whether `pem` holds certificates, all of which can be trusted: [`Verifier`] passes over one that can't.
pub(crate) fn holds_certificates(pem: &[u8]) -> bool {
    let mut roots = RootCertStore::empty();
    let all = CertificateDer::pem_slice_iter(pem).all(|found| found.is_ok_and(|found| roots.add(found).is_ok()));
    all && !roots.is_empty()
}

/// The root certificates the machine trusts.
fn machine_roots() -> Result<RootCertStore, String> {
    let found = rustls_native_certs::load_native_certs();
    let mut roots = RootCertStore::empty();
    roots.add_parsable_certificates(found.certs);
    if roots.is_empty() {
        let cause = found.errors.first().map(|error| format!(": {}", describe(error))).unwrap_or_default();
        return Err(format!("the machine has no root certificates{cause}"));
    }
    Ok(roots)
}

/// How to call the proxy at `address`, over a connection that has any TLS already.
pub(crate) fn endpoint(address: &Address, tls: Option<&Tls>) -> Endpoint {
    let endpoint = Endpoint::from(address.uri("http"));
    let Some(tls) = tls else { return endpoint };
    // A reverse proxy can choose where a call goes by the name, as the JVM's agent and Go's have it
    let named = tls.server_name.as_ref().and_then(|name| format!("https://{}", in_url(name)).parse().ok());
    endpoint.origin(named.unwrap_or_else(|| address.uri("https")))
}

#[cfg(test)]
impl Tls {
    pub(crate) fn name(&self) -> Option<&str> {
        self.server_name.as_deref()
    }

    pub(crate) fn trusted(&self) -> &[Vec<u8>] {
        &self.trusted
    }
}

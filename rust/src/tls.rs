//! How the agent connects with TLS.

use std::{fmt, sync::Arc};

use rustls::{
    CertificateError, DigitallySignedStruct, RootCertStore, SignatureScheme,
    client::{
        WebPkiServerVerifier,
        danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
        verify_server_cert_signed_by_trust_anchor, verify_server_name,
    },
    crypto::CryptoProvider,
    pki_types::{CertificateDer, PrivateKeyDer, ServerName, UnixTime, pem::PemObject},
    server::ParsedCertificate,
};
use tonic::transport::{ClientTlsConfig, Endpoint, Identity};

use crate::{
    dial::{Address, in_url},
    log::describe,
};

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

    /// Why the settings can't work, whatever the proxy, but for what only [`endpoint`] finds.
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

    fn client_config(&self, address: &Address) -> ClientTlsConfig {
        let config = ClientTlsConfig::new().domain_name(self.server_name.as_ref().unwrap_or(&address.host));
        match &self.identity {
            Some((certificate, key)) => config.identity(Identity::from_pem(certificate, key)),
            None => config,
        }
    }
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
    fn trusting(pems: &[Vec<u8>]) -> Result<Self, String> {
        let trusted: Vec<_> = pems.iter().flat_map(|pem| CertificateDer::pem_slice_iter(pem).flatten()).collect();
        let mut roots = RootCertStore::empty();
        roots.add_parsable_certificates(trusted.iter().cloned());
        // The one tonic uses for the rest. It's deprecated for having no post-quantum key exchange.
        #[allow(deprecated)]
        let provider = CryptoProvider::get_default()
            .cloned()
            .unwrap_or_else(|| Arc::new(rustls::crypto::ring::default_provider()));
        let issued = WebPkiServerVerifier::builder_with_provider(Arc::new(roots), provider)
            .build()
            .map_err(|error| error.to_string())?;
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

/// How to call the proxy at `address`, or why TLS can't be set up.
pub(crate) fn endpoint(address: &Address, tls: Option<&Tls>) -> Result<Endpoint, String> {
    let Some(tls) = tls else { return Ok(Endpoint::from(address.uri("http"))) };
    let mut endpoint = Endpoint::from(address.uri("https"));
    // A reverse proxy can choose where a call goes by the name, as the JVM's agent and Go's have it
    if let Some(origin) = tls.server_name.as_ref().and_then(|name| format!("https://{}", in_url(name)).parse().ok()) {
        endpoint = endpoint.origin(origin);
    }
    let config = tls.client_config(address);
    let endpoint = if tls.trusted.is_empty() {
        endpoint.tls_config(config.with_native_roots())
    } else {
        endpoint.tls_config_with_verifier(config, Arc::new(Verifier::trusting(&tls.trusted)?))
    };
    endpoint.map_err(|error| format!("TLS can't be set up: {}", describe(&error)))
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

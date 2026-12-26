//! How the agent connects with TLS.

use std::fmt;

use rustls::{
    RootCertStore,
    pki_types::{CertificateDer, PrivateKeyDer, ServerName, pem::PemObject},
};
use tonic::transport::{Certificate, ClientTlsConfig, Endpoint, Identity};

use crate::{dial::Address, log::describe};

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

    /// Trusts the certificates in `pem`, and those of any other call of this, in place of the machine's.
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
            if CertificateDer::pem_slice_iter(certificate).next().is_none_or(|first| first.is_err()) {
                problems.push("the client certificate isn't one in PEM".to_owned());
            }
            if PrivateKeyDer::from_pem_slice(key).is_err() {
                problems.push("the client certificate's key isn't one in PEM".to_owned());
            }
        }
        problems
    }

    fn client_config(&self, address: &Address) -> ClientTlsConfig {
        // Not left to tonic, which would look for an IPv6 address's brackets in the certificate
        let mut config = ClientTlsConfig::new().domain_name(self.server_name.as_ref().unwrap_or(&address.host));
        if self.trusted.is_empty() {
            config = config.with_native_roots();
        }
        if let Some((certificate, key)) = &self.identity {
            config = config.identity(Identity::from_pem(certificate, key));
        }
        config.ca_certificates(self.trusted.iter().map(Certificate::from_pem))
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

/// Whether `pem` holds certificates, all of which can be trusted: tonic passes over one that can't.
pub(crate) fn holds_certificates(pem: &[u8]) -> bool {
    let mut roots = RootCertStore::empty();
    let all = CertificateDer::pem_slice_iter(pem).all(|found| found.is_ok_and(|found| roots.add(found).is_ok()));
    all && !roots.is_empty()
}

/// How to call the proxy at `address`, or why the agent can't. The host may not be one a URL holds.
pub(crate) fn endpoint(address: &Address, tls: Option<&Tls>) -> Result<Endpoint, String> {
    let uri = |scheme| address.uri(scheme).ok_or_else(|| format!("proxy \"{address}\" isn't a host and port"));
    let Some(tls) = tls else { return Ok(Endpoint::from(uri("http")?)) };
    let mut endpoint = Endpoint::from(uri("https")?);
    // A reverse proxy can choose where a call goes by the name, as the JVM's agent and Go's have it
    if let Some(origin) = tls.server_name.as_ref().and_then(|name| format!("https://{name}").parse().ok()) {
        endpoint = endpoint.origin(origin);
    }
    endpoint
        .tls_config(tls.client_config(address))
        .map_err(|error| format!("TLS can't be set up: {}", describe(&error)))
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

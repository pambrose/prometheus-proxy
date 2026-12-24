package docs

// --8<-- [start:mutual-tls]
import (
	"crypto/tls"

	"github.com/pambrose/prometheus-proxy/go/agent"
)

// presentCertificate has the agent present a certificate, for a proxy that
// asks for one.
func presentCertificate(config *agent.Config, certFile, keyFile string) error {
	cert, err := tls.LoadX509KeyPair(certFile, keyFile)
	if err != nil {
		return err
	}
	if config.TLS == nil {
		config.TLS = &tls.Config{}
	}
	config.TLS.Certificates = []tls.Certificate{cert}
	return nil
}

// --8<-- [end:mutual-tls]

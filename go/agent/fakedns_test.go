package agent

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"net/netip"
	"testing"
)

const (
	dnsHeaderLength = 12
	dnsTypeA        = 1
	dnsTypeAAAA     = 28
)

// fakeDNS has this process look up names in records until the test is done. A name that isn't in them doesn't exist.
func fakeDNS(t *testing.T, records map[string][]netip.Addr) {
	t.Helper()
	original := net.DefaultResolver
	t.Cleanup(func() { net.DefaultResolver = original })
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(context.Context, string, string) (net.Conn, error) {
			client, server := net.Pipe()
			go func() {
				defer func() { _ = server.Close() }()
				for {
					query, err := readDNS(server)
					if err != nil {
						return
					}
					if err := writeDNS(server, dnsAnswer(query, records)); err != nil {
						return
					}
				}
			}()
			return client, nil
		},
	}
}

// readDNS reads a message with its length before it, as DNS sends one over a stream.
func readDNS(r io.Reader) ([]byte, error) {
	length := make([]byte, 2)
	if _, err := io.ReadFull(r, length); err != nil {
		return nil, err
	}
	message := make([]byte, binary.BigEndian.Uint16(length))
	_, err := io.ReadFull(r, message)
	return message, err
}

func writeDNS(w io.Writer, message []byte) error {
	_, err := w.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(message))), message...))
	return err
}

// dnsAnswer answers a query, whose one question is for the addresses of one kind that a name has.
func dnsAnswer(query []byte, records map[string][]netip.Addr) []byte {
	name, end := "", dnsHeaderLength
	for query[end] != 0 {
		label := end + 1
		end = label + int(query[end])
		name += string(query[label:end]) + "."
	}
	kind := binary.BigEndian.Uint16(query[end+1:])
	question := query[dnsHeaderLength : end+5]

	addresses, exists := records[name]
	var answers []byte
	count := 0
	for _, address := range addresses {
		if (kind == dnsTypeA && address.Is4()) || (kind == dnsTypeAAAA && address.Is6()) {
			count++
			answers = append(answers, 0xc0, dnsHeaderLength) // The question's name
			answers = binary.BigEndian.AppendUint16(answers, kind)
			answers = append(answers, 0, 1, 0, 0, 0, 0) // On the internet, and not to be kept
			answers = binary.BigEndian.AppendUint16(answers, uint16(address.BitLen()/8))
			answers = append(answers, address.AsSlice()...)
		}
	}
	code := byte(0x80) // Recursion is available, and no error
	if !exists {
		code |= 3
	}
	answer := append([]byte{query[0], query[1], 0x81, code, 0, 1, 0, byte(count), 0, 0, 0, 0}, question...)
	return append(answer, answers...)
}

package gate

import (
	"bufio"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"
)

var errRevoked = errors.New("tunnel closed by account policy")

// session is one CONNECT tunnel. A client usually has many per address.
type session struct {
	account *account
	ip      netip.Addr
	active  atomic.Int64 // Unix seconds of the last transfer
	revoked atomic.Bool

	// The response controller must not be used once the handler has returned.
	mu       sync.Mutex
	control  *http.ResponseController
	hijacked net.Conn
	running  bool
}

func (s *session) start() {
	s.mu.Lock()
	s.running = true
	s.mu.Unlock()
	if s.revoked.Load() {
		s.revoke()
	}
}

func (s *session) finish() {
	s.mu.Lock()
	s.running = false
	s.mu.Unlock()
}

// revoke unblocks pending reads and writes. forward_proxy then closes its side.
func (s *session) revoke() {
	s.revoked.Store(true)
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.running {
		return
	}
	if s.hijacked != nil {
		_ = s.hijacked.Close()
		return
	}
	past := time.Unix(1, 0)
	_ = s.control.SetReadDeadline(past)
	_ = s.control.SetWriteDeadline(past)
}

func (s *session) count(total *atomic.Int64, n int) {
	if n > 0 {
		total.Add(int64(n))
		s.active.Store(time.Now().Unix())
	}
}

type countedBody struct {
	io.ReadCloser
	s *session
}

func (b *countedBody) Read(p []byte) (int, error) {
	if b.s.revoked.Load() {
		return 0, errRevoked
	}
	n, err := b.ReadCloser.Read(p)
	b.s.count(&b.s.account.up, n)
	return n, err
}

type countedWriter struct {
	http.ResponseWriter
	s *session
}

// Unwrap lets http.ResponseController reach Flush and the deadlines.
func (w *countedWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

func (w *countedWriter) Write(p []byte) (int, error) {
	if w.s.revoked.Load() {
		return 0, errRevoked
	}
	n, err := w.ResponseWriter.Write(p)
	w.s.count(&w.s.account.down, n)
	return n, err
}

// Hijack serves HTTP/1.1 clients. HTTP/2 and HTTP/3 tunnels never use it.
func (w *countedWriter) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	conn, brw, err := http.NewResponseController(w.ResponseWriter).Hijack()
	if err != nil {
		return nil, nil, err
	}
	w.s.mu.Lock()
	w.s.hijacked = conn
	w.s.mu.Unlock()
	if w.s.revoked.Load() {
		w.s.revoke()
	}
	return &countedConn{conn, w.s}, brw, nil
}

type countedConn struct {
	net.Conn
	s *session
}

func (c *countedConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	c.s.count(&c.s.account.up, n)
	return n, err
}

func (c *countedConn) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	c.s.count(&c.s.account.down, n)
	return n, err
}

func (c *countedConn) CloseWrite() error {
	if half, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return half.CloseWrite()
	}
	return nil
}

package gate

import (
	"encoding/binary"
	"errors"
	"io"
	"math/rand/v2"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"go.uber.org/zap"
)

const (
	// The panel exists only as a tunnel destination. It has no public address.
	panelHost = "panel.internal"
	// Naive pads the first reads and writes in each direction.
	paddedFrames = 8
	maxPayload   = 32 << 10
)

func isPanelTarget(r *http.Request) bool {
	host, port, err := net.SplitHostPort(r.Host)
	return err == nil && port == "80" && strings.EqualFold(host, panelHost)
}

// tunnelServer runs the panel's HTTP server on connections that arrive as
// CONNECT streams instead of through a listening port.
type tunnelServer struct {
	conns  chan net.Conn
	done   chan struct{}
	once   sync.Once
	server *http.Server
}

func newTunnelServer(handler http.Handler, log *zap.Logger) *tunnelServer {
	t := &tunnelServer{conns: make(chan net.Conn), done: make(chan struct{})}
	t.server = &http.Server{Handler: handler, ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout: 2 * time.Minute, ErrorLog: zap.NewStdLog(log)}
	go func() { _ = t.server.Serve(t) }()
	return t
}

func (t *tunnelServer) Accept() (net.Conn, error) {
	select {
	case c := <-t.conns:
		return c, nil
	case <-t.done:
		return nil, net.ErrClosed
	}
}

func (t *tunnelServer) Close() error {
	t.once.Do(func() { close(t.done) })
	return nil
}

func (t *tunnelServer) Addr() net.Addr { return clientAddr(panelHost) }

type clientAddr string

func (clientAddr) Network() string  { return "tcp" }
func (a clientAddr) String() string { return string(a) }

// pipeConn reports the client's address so that failed logins are tracked.
type pipeConn struct {
	net.Conn
	remote clientAddr
}

func (c pipeConn) RemoteAddr() net.Addr { return c.remote }

// serve answers a CONNECT the way forward_proxy does, then bridges the stream
// to the panel. It returns when either side closes.
func (t *tunnelServer) serve(w http.ResponseWriter, r *http.Request) error {
	padding := make([]byte, 30+rand.IntN(32))
	for i := range padding {
		padding[i] = '~'
		if i < 16 {
			padding[i] = "!#$()+<>?@[]^`{}"[rand.IntN(16)]
		}
	}
	w.Header().Set("Padding", string(padding))
	w.WriteHeader(http.StatusOK)
	control := http.NewResponseController(w)
	if err := control.Flush(); err != nil {
		return err
	}
	var in io.Reader = r.Body
	var out io.Writer = w
	flush := control.Flush
	padded := r.Header.Get("Padding") != ""
	if r.ProtoMajor == 1 {
		conn, brw, err := control.Hijack()
		if err != nil {
			return err
		}
		defer conn.Close()
		in, out, padded = brw, conn, false
		flush = func() error { return nil }
	}

	near, far := net.Pipe()
	defer near.Close()
	select {
	case t.conns <- pipeConn{far, clientAddr(r.RemoteAddr)}:
	case <-t.done:
		far.Close()
		return net.ErrClosed
	}
	go func() {
		defer near.Close()
		if padded {
			if err := unpad(near, in); err != nil {
				return
			}
		}
		_, _ = io.Copy(near, in)
	}()

	buf := make([]byte, 3+maxPayload+255)
	for frame := 0; ; frame++ {
		n, err := near.Read(buf[3 : 3+maxPayload])
		if n > 0 {
			data := buf[3 : 3+n]
			if padded && frame < paddedFrames {
				size := rand.IntN(256)
				binary.BigEndian.PutUint16(buf, uint16(n))
				buf[2] = byte(size)
				clear(buf[3+n : 3+n+size])
				data = buf[:3+n+size]
			}
			if _, err := out.Write(data); err != nil {
				return nil
			}
			if err := flush(); err != nil {
				return nil
			}
		}
		if err != nil {
			return nil
		}
	}
}

// unpad copies the payload of the padded frames that start a Naive stream.
func unpad(dst io.Writer, src io.Reader) error {
	var header [3]byte
	for range paddedFrames {
		if _, err := io.ReadFull(src, header[:]); err != nil {
			return err
		}
		size := int64(binary.BigEndian.Uint16(header[:]))
		if _, err := io.CopyN(dst, src, size); err != nil {
			return err
		}
		if _, err := io.CopyN(io.Discard, src, int64(header[2])); err != nil {
			return errors.New("truncated padding")
		}
	}
	return nil
}

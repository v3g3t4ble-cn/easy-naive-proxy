package gate

import (
	"io"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/caddyserver/caddy/v2/modules/caddyhttp"
	"go.uber.org/zap"
)

const (
	envPassword   = "env-password-0123456789"
	panelPassword = "panel-password-0123456789"
)

func newStore(t *testing.T) *store {
	t.Helper()
	s, err := openStore(filepath.Join(t.TempDir(), "gate", "accounts.json"), " owner:"+envPassword+" reader:"+envPassword)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func ip(s string) netip.Addr { return netip.MustParseAddr(s) }

func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func TestAccountsPersistWithoutPlaintextPasswords(t *testing.T) {
	s := newStore(t)
	password, err := s.create("phone")
	must(t, err)
	must(t, s.setPolicy("phone", policy{Allow: []string{"203.0.113.7", "2001:db8::/32"}, MaxIPs: 2}))
	must(t, s.setPolicy("reader", policy{MaxIPs: 3}))
	s.accounts["phone"].down.Add(42)
	must(t, s.save())
	data, _ := os.ReadFile(s.path)
	if strings.Contains(string(data), password) || strings.Contains(string(data), envPassword) {
		t.Fatal("password stored in plain text")
	}
	if info, _ := os.Stat(s.path); info.Mode().Perm() != 0o600 {
		t.Fatal(info.Mode())
	}
	again, err := openStore(s.path, "owner:"+envPassword+" reader:"+envPassword)
	must(t, err)
	a := again.accounts["phone"]
	if a.maxIPs != 2 || len(a.allow) != 2 || a.down.Load() != 42 || again.accounts["reader"].maxIPs != 3 {
		t.Fatalf("lost settings: %+v", a)
	}
	if again.admit("phone", password, ip("203.0.113.7"), time.Now()) == nil {
		t.Fatal("password rejected after restart")
	}
	// Removing an account from .env must revoke it.
	gone, err := openStore(s.path, "other:"+envPassword)
	must(t, err)
	if gone.accounts["reader"] != nil {
		t.Fatal("removed environment account still exists")
	}
	must(t, os.WriteFile(s.path, []byte("{"), 0o600))
	if _, err := openStore(s.path, ""); err == nil {
		t.Fatal("damaged file accepted")
	}
}

func TestSourceAddressRules(t *testing.T) {
	s := newStore(t)
	now := time.Now()
	try := func(addr string) bool { return s.admit("reader", envPassword, ip(addr), now) != nil }
	if s.admit("reader", "wrong", ip("203.0.113.1"), now) != nil || s.admit("nobody", envPassword, ip("203.0.113.1"), now) != nil {
		t.Fatal("bad credentials accepted")
	}
	if !try("203.0.113.1") || !try("198.51.100.1") {
		t.Fatal("default must accept any address")
	}
	must(t, s.setPolicy("reader", policy{Allow: []string{"203.0.113.0/24"}}))
	if !try("203.0.113.9") || try("198.51.100.1") {
		t.Fatal("allow list not enforced")
	}
	if n := len(s.accounts["reader"].sessions); n != 2 {
		t.Fatalf("tunnel outside the new allow list survived: %d", n)
	}
	for _, bad := range []string{"", "x", "1.2.3.4/33", "::ffff:1.2.3.0/120", "fe80::1%eth0"} {
		if s.setPolicy("reader", policy{Allow: []string{bad}}) == nil {
			t.Fatalf("accepted %q", bad)
		}
	}
	must(t, s.setPolicy("reader", policy{Disabled: true}))
	if try("203.0.113.9") || len(s.accounts["reader"].sessions) != 0 {
		t.Fatal("disabled account still works")
	}
	if got := sourceIP("[::ffff:203.0.113.5]:99"); got != ip("203.0.113.5") {
		t.Fatal(got)
	}
	if sourceIP("garbage").IsValid() {
		t.Fatal("invalid address")
	}
}

func TestConcurrentAddressLimit(t *testing.T) {
	s := newStore(t)
	must(t, s.setPolicy("reader", policy{MaxIPs: 1}))
	now := time.Now()
	try := func(addr string, at time.Time) *session { return s.admit("reader", envPassword, ip(addr), at) }
	first := try("2001:db8::1", now)
	if first == nil || try("2001:db8::2", now) == nil {
		t.Fatal("one /64 is one device")
	}
	if try("203.0.113.1", now) != nil {
		t.Fatal("second address admitted")
	}
	// Dead tunnels of a phone that changed networks must not lock it out.
	if try("203.0.113.1", now.Add(staleAfter*time.Second)) == nil {
		t.Fatal("stale address kept its slot")
	}
	if !first.revoked.Load() || len(s.accounts["reader"].sessions) != 1 {
		t.Fatal("stale tunnels not closed")
	}
	must(t, s.setPolicy("reader", policy{}))
	try("198.51.100.1", now)
	must(t, s.setPolicy("reader", policy{MaxIPs: 1}))
	if len(s.accounts["reader"].lastActive()) != 1 {
		t.Fatal("lower limit not applied to open tunnels")
	}
}

func testGate(t *testing.T) (*Gate, *panel) {
	s := newStore(t)
	p := newPanel(s, zap.NewNop(), panelPassword, "proxy.example")
	g := &Gate{log: zap.NewNop(), store: s, internal: "Basic internal", panel: newTunnelServer(p, zap.NewNop())}
	t.Cleanup(func() { _ = g.panel.server.Close() })
	return g, p
}

func call(h http.Handler, method, path, password, body string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.RemoteAddr = "203.0.113.5:1234"
	r.Header.Set("Authorization", "Bearer "+password)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}

// padFrames encodes data the way a Naive client starts a stream.
func padFrames(data string) string {
	var b strings.Builder
	for i := range paddedFrames {
		size := len(data) / (paddedFrames - i)
		b.Write([]byte{byte(size >> 8), byte(size), 7})
		b.WriteString(data[:size] + strings.Repeat("\x00", 7))
		data = data[size:]
	}
	return b.String()
}

func TestPanelOnlyThroughPrimaryTunnel(t *testing.T) {
	g, _ := testGate(t)
	connect := func(user, host string) (body string, forwarded bool) {
		request := "GET / HTTP/1.1\r\nHost: panel.internal\r\nConnection: close\r\n\r\n"
		// Keep the upload open. A real client does not half-close.
		reader, writer := io.Pipe()
		defer writer.Close()
		go func() { _, _ = writer.Write([]byte(padFrames(request))) }()
		r := httptest.NewRequest("CONNECT", "//"+host, reader)
		r.Host, r.ProtoMajor, r.RemoteAddr = host, 2, "203.0.113.5:1"
		r.Header.Set("Padding", "x")
		r.SetBasicAuth(user, envPassword)
		r.Header.Set("Proxy-Authorization", r.Header.Get("Authorization"))
		w := httptest.NewRecorder()
		must(t, g.ServeHTTP(w, r, caddyhttp.HandlerFunc(func(http.ResponseWriter, *http.Request) error {
			forwarded = true
			return nil
		})))
		return w.Body.String(), forwarded
	}
	body, forwarded := connect("owner", "Panel.Internal:80")
	if forwarded || !strings.Contains(body, "HTTP/1.1 200 OK") || body[0] == 'H' {
		t.Fatalf("panel not served with padding: %q", body)
	}
	for _, c := range [][2]string{{"reader", "panel.internal:80"}, {"owner", "panel.internal:443"},
		{"owner", "example.com:80"}, {"nobody", "panel.internal:80"}} {
		if body, forwarded := connect(c[0], c[1]); !forwarded || body != "" {
			t.Fatal(c, body)
		}
	}
	// A plain request must never reach the panel, whatever host it names.
	r := httptest.NewRequest("GET", "http://panel.internal/", nil)
	w := httptest.NewRecorder()
	must(t, g.ServeHTTP(w, r, caddyhttp.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) error {
		w.WriteHeader(http.StatusTeapot)
		return nil
	})))
	if w.Code != http.StatusTeapot {
		t.Fatal(w.Code)
	}
}

func TestPrimaryAccountCannotBeLockedOut(t *testing.T) {
	s := newStore(t)
	if s.setPolicy("owner", policy{Disabled: true}) == nil || s.setPolicy("owner", policy{MaxIPs: 1}) == nil {
		t.Fatal("primary account restricted")
	}
	must(t, s.setPolicy("reader", policy{Disabled: true}))
	again, err := openStore(s.path, "reader:"+envPassword)
	must(t, err)
	if a := again.accounts["reader"]; !a.primary || a.disabled {
		t.Fatal("old restriction applies to the new primary account")
	}
}

func TestPanelAccountsAndLockout(t *testing.T) {
	_, p := testGate(t)
	w := call(p, "POST", "/api/accounts", panelPassword, `{"name":"phone"}`)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "password") {
		t.Fatal(w.Code, w.Body)
	}
	for _, c := range []struct {
		method, path, body string
		code               int
	}{
		{"POST", "accounts", `{"name":"phone"}`, 400},
		{"POST", "accounts", `{"name":"a:b"}`, 400},
		{"POST", "accounts", `{"name":"x","extra":1}`, 400},
		{"PUT", "accounts/phone", `{"allow":["203.0.113.5"],"maxIPs":1}`, 200},
		{"PUT", "accounts/phone", `{"allow":[],"maxIPs":-1}`, 400},
		{"PUT", "accounts/none", `{"allow":[]}`, 404},
		{"DELETE", "accounts/reader", "", 400},
		{"POST", "accounts/reader/password", "", 400},
		{"DELETE", "accounts/phone/traffic", "", 200},
		{"DELETE", "accounts/phone", "", 200},
		{"GET", "state", "", 200},
	} {
		w := call(p, c.method, "/api/"+c.path, panelPassword, c.body)
		if w.Code != c.code {
			t.Fatal(c, w.Code, w.Body)
		}
		if strings.Contains(w.Body.String(), envPassword) {
			t.Fatal("password exposed")
		}
	}
	now := time.Now()
	p.now = func() time.Time { return now }
	for i := 0; i < maxFailures; i++ {
		if w := call(p, "GET", "/api/state", "wrong", ""); w.Code != 401 {
			t.Fatal(i, w.Code)
		}
	}
	if w := call(p, "GET", "/api/state", panelPassword, ""); w.Code != 429 {
		t.Fatal(w.Code)
	}
	now = now.Add(lockout)
	if w := call(p, "GET", "/api/state", panelPassword, ""); w.Code != 200 {
		t.Fatal(w.Code)
	}
}

func TestTunnelNeverForwardsClientCredentials(t *testing.T) {
	g, _ := testGate(t)
	forwarded := func(user, password string) string {
		r := httptest.NewRequest("CONNECT", "//example.com:443", nil)
		r.RemoteAddr = "203.0.113.5:1"
		r.SetBasicAuth(user, password)
		r.Header.Set("Proxy-Authorization", r.Header.Get("Authorization"))
		var got string
		_ = g.ServeHTTP(httptest.NewRecorder(), r, caddyhttp.HandlerFunc(func(w http.ResponseWriter, r *http.Request) error {
			got = r.Header.Get("Proxy-Authorization")
			_, err := w.Write([]byte("12345"))
			return err
		}))
		return got
	}
	if got := forwarded("reader", envPassword); got != "Basic internal" {
		t.Fatal(got)
	}
	if a := g.store.accounts["reader"]; a.down.Load() != 5 || len(a.sessions) != 0 {
		t.Fatal("traffic or session not tracked")
	}
	if got := forwarded("reader", "wrong"); got != "" {
		t.Fatal(got)
	}
}

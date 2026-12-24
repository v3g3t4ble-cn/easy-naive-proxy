// Package gate authenticates tunnels against accounts that can change at
// runtime, restricts them by source IP, and serves the management panel to
// tunnels of the primary account.
//
// It runs before forward_proxy, which only knows a random credential that is
// generated on each start. Requests that fail a check continue without any
// credentials, so they get exactly the same response as on a plain website.
package gate

import (
	"encoding/base64"
	"errors"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/caddyserver/caddy/v2"
	"github.com/caddyserver/caddy/v2/caddyconfig/caddyfile"
	"github.com/caddyserver/caddy/v2/caddyconfig/httpcaddyfile"
	"github.com/caddyserver/caddy/v2/modules/caddyhttp"
	"go.uber.org/zap"
)

const saveInterval = 30 * time.Second

func init() {
	caddy.RegisterModule(&Gate{})
	httpcaddyfile.RegisterHandlerDirective("naive_gate",
		func(h httpcaddyfile.Helper) (caddyhttp.MiddlewareHandler, error) {
			g := new(Gate)
			return g, g.UnmarshalCaddyfile(h.Dispenser)
		})
}

// Gate has no options. Settings come from the environment that entrypoint.sh
// validates, which keeps credentials out of the Caddy configuration.
type Gate struct {
	log      *zap.Logger
	store    *store
	panel    *tunnelServer
	internal string
}

func (*Gate) CaddyModule() caddy.ModuleInfo {
	return caddy.ModuleInfo{ID: "http.handlers.naive_gate", New: func() caddy.Module { return new(Gate) }}
}

func (g *Gate) UnmarshalCaddyfile(d *caddyfile.Dispenser) error {
	d.Next()
	if d.NextArg() || d.NextBlock(0) {
		return d.ArgErr()
	}
	return nil
}

func (g *Gate) Provision(ctx caddy.Context) error {
	g.log = ctx.Logger()
	secret := os.Getenv("NAIVE_GATE_SECRET")
	if secret == "" {
		return errors.New("NAIVE_GATE_SECRET is not set")
	}
	g.internal = "Basic " + base64.StdEncoding.EncodeToString([]byte("gate:"+secret))
	var err error
	if g.store, err = openStore(filepath.Join(caddy.AppDataDir(), "gate", "accounts.json"),
		os.Getenv("NAIVE_ENV_ACCOUNTS")); err != nil {
		return err
	}
	if password := os.Getenv("NAIVE_PANEL_PASSWORD"); password != "" {
		g.panel = newTunnelServer(newPanel(g.store, g.log, password, os.Getenv("NAIVE_DOMAIN")), g.log)
	}
	go func() {
		tick := time.NewTicker(saveInterval)
		defer tick.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-tick.C:
				g.save()
			}
		}
	}()
	return nil
}

func (g *Gate) save() {
	if err := g.store.save(); err != nil {
		g.log.Error("cannot save accounts", zap.Error(err))
	}
}

// Cleanup keeps traffic counted since the last periodic save.
func (g *Gate) Cleanup() error {
	if g.panel != nil {
		_ = g.panel.server.Close()
	}
	if g.store != nil {
		g.save()
	}
	return nil
}

func (g *Gate) ServeHTTP(w http.ResponseWriter, r *http.Request, next caddyhttp.Handler) error {
	// Caddy sets this before any handler, so this also covers error responses.
	w.Header().Del("Server")
	if r.Method != http.MethodConnect {
		return next.ServeHTTP(w, r)
	}

	name, password, ok := proxyAuth(r.Header.Get("Proxy-Authorization"))
	// Also drops the internal credential if a client ever sends it.
	r.Header.Del("Proxy-Authorization")
	if !ok {
		return next.ServeHTTP(w, r)
	}
	// Never honor forwarding headers. Clients connect directly to this server.
	s := g.store.admit(name, password, sourceIP(r.RemoteAddr), time.Now())
	if s == nil {
		return next.ServeHTTP(w, r)
	}
	defer g.store.release(s)
	s.control = http.NewResponseController(w)
	s.start()
	if r.Body != nil {
		r.Body = &countedBody{r.Body, s}
	}
	counted := &countedWriter{w, s}
	// Other accounts get the usual result for a name that does not resolve.
	if g.panel != nil && s.account.primary && isPanelTarget(r) {
		return g.panel.serve(counted, r)
	}
	r.Header.Set("Proxy-Authorization", g.internal)
	return next.ServeHTTP(counted, r)
}

func proxyAuth(header string) (name, password string, ok bool) {
	scheme, encoded, _ := strings.Cut(header, " ")
	if !strings.EqualFold(scheme, "basic") {
		return
	}
	raw, err := base64.StdEncoding.DecodeString(encoded)
	if err != nil {
		return
	}
	return strings.Cut(string(raw), ":")
}

// An unparsable address yields the zero Addr, which matches no rule.
func sourceIP(remote string) netip.Addr {
	addr, _ := netip.ParseAddrPort(remote)
	return addr.Addr().Unmap().WithZone("")
}

func parsePrefixes(items []string) ([]netip.Prefix, error) {
	out := make([]netip.Prefix, 0, len(items))
	for _, item := range items {
		if ip, err := netip.ParseAddr(item); err == nil && ip.Zone() == "" {
			ip = ip.Unmap()
			out = append(out, netip.PrefixFrom(ip, ip.BitLen()))
			continue
		}
		p, err := netip.ParsePrefix(item)
		if err != nil || p.Addr().Is4In6() {
			return nil, errors.New("invalid IP address or CIDR range")
		}
		out = append(out, p.Masked())
	}
	return out, nil
}

func contains(prefixes []netip.Prefix, ip netip.Addr) bool {
	for _, p := range prefixes {
		if p.Contains(ip) {
			return true
		}
	}
	return false
}

var (
	_ caddy.Provisioner           = (*Gate)(nil)
	_ caddy.CleanerUpper          = (*Gate)(nil)
	_ caddyhttp.MiddlewareHandler = (*Gate)(nil)
	_ caddyfile.Unmarshaler       = (*Gate)(nil)
)

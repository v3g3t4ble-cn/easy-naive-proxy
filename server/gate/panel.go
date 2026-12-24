package gate

import (
	"crypto/sha256"
	"crypto/subtle"
	"embed"
	"encoding/json"
	"errors"
	"io/fs"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"time"

	"go.uber.org/zap"
)

const (
	maxFailures = 5
	lockout     = time.Minute
)

//go:embed ui
var uiFiles embed.FS

type failures struct {
	count int
	until time.Time
}

type panel struct {
	store    *store
	log      *zap.Logger
	password [32]byte
	allow    []netip.Prefix
	prefix   string // "/name/"
	domain   string
	mux      *http.ServeMux
	now      func() time.Time

	mu     sync.Mutex
	failed map[netip.Addr]failures
}

func newPanel(s *store, log *zap.Logger, password string, allow []netip.Prefix, path, domain string) *panel {
	path = strings.Trim(path, "/")
	if path == "" {
		path = "panel"
	}
	p := &panel{store: s, log: log, password: sha256.Sum256([]byte(password)), allow: allow,
		prefix: "/" + path + "/", domain: domain, now: time.Now, failed: map[netip.Addr]failures{}}

	ui, _ := fs.Sub(uiFiles, "ui")
	api := http.NewServeMux()
	api.HandleFunc("GET /api/state", func(w http.ResponseWriter, r *http.Request) {
		reply(w, map[string]any{"ip": sourceIP(r.RemoteAddr).String(), "domain": p.domain, "accounts": s.view()})
	})
	api.HandleFunc("POST /api/accounts", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Name string `json:"name"`
		}
		if !read(w, r, &body) {
			return
		}
		password, err := s.create(body.Name)
		p.result(w, map[string]string{"password": password}, err)
	})
	api.HandleFunc("PUT /api/accounts/{name}", func(w http.ResponseWriter, r *http.Request) {
		var body policy
		if read(w, r, &body) {
			p.result(w, struct{}{}, s.setPolicy(r.PathValue("name"), body))
		}
	})
	api.HandleFunc("DELETE /api/accounts/{name}", func(w http.ResponseWriter, r *http.Request) {
		p.result(w, struct{}{}, s.remove(r.PathValue("name")))
	})
	api.HandleFunc("POST /api/accounts/{name}/password", func(w http.ResponseWriter, r *http.Request) {
		password, err := s.rotate(r.PathValue("name"))
		p.result(w, map[string]string{"password": password}, err)
	})
	api.HandleFunc("DELETE /api/accounts/{name}/traffic", func(w http.ResponseWriter, r *http.Request) {
		p.result(w, struct{}{}, s.resetTraffic(r.PathValue("name")))
	})
	p.mux = http.NewServeMux()
	p.mux.Handle("/", http.FileServerFS(ui))
	p.mux.Handle("/api/", p.authenticate(api))
	return p
}

func (p *panel) matches(path string) bool {
	return path+"/" == p.prefix || strings.HasPrefix(path, p.prefix)
}

func (p *panel) allowed(ip netip.Addr) bool { return contains(p.allow, ip) }

func (p *panel) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path+"/" == p.prefix {
		http.Redirect(w, r, p.prefix, http.StatusFound)
		return
	}
	h := w.Header()
	h.Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; "+
		"img-src data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
	h.Set("Cache-Control", "no-store")
	h.Set("Referrer-Policy", "no-referrer")
	h.Set("X-Content-Type-Options", "nosniff")
	http.StripPrefix(strings.TrimSuffix(p.prefix, "/"), p.mux).ServeHTTP(w, r)
}

// The password travels in a header that only the page's own script can set.
// There is no cookie, so other sites cannot forge requests.
func (p *panel) authenticate(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ip := deviceKey(sourceIP(r.RemoteAddr))
		token, _ := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		hash := sha256.Sum256([]byte(token))
		now := p.now()

		p.mu.Lock()
		f := p.failed[ip]
		locked := now.Before(f.until)
		ok := !locked && subtle.ConstantTimeCompare(hash[:], p.password[:]) == 1
		if ok {
			delete(p.failed, ip)
		} else if !locked {
			for other, old := range p.failed {
				if now.Sub(old.until) > lockout && old.count >= maxFailures {
					delete(p.failed, other)
				}
			}
			if f.count >= maxFailures {
				f.count = 0
			}
			f.count++
			if f.count == maxFailures {
				f.until = now.Add(lockout)
			}
			p.failed[ip] = f
		}
		p.mu.Unlock()

		switch {
		case locked:
			fail(w, http.StatusTooManyRequests, "尝试次数过多，请一分钟后再试")
		case !ok:
			p.log.Warn("panel login failed", zap.Stringer("ip", ip))
			fail(w, http.StatusUnauthorized, "密码错误")
		default:
			next.ServeHTTP(w, r)
		}
	})
}

func (p *panel) result(w http.ResponseWriter, value any, err error) {
	switch {
	case err == nil:
		reply(w, value)
	case errors.Is(err, errMissing):
		fail(w, http.StatusNotFound, err.Error())
	case errors.Is(err, errExists), errors.Is(err, errName), errors.Is(err, errManaged),
		errors.Is(err, errTooMany), errors.Is(err, errAllow), errors.Is(err, errMaxIPs):
		fail(w, http.StatusBadRequest, err.Error())
	default:
		p.log.Error("cannot save accounts", zap.Error(err))
		fail(w, http.StatusInternalServerError, "更改已生效，但无法写入磁盘，重启后会丢失")
	}
}

func read(w http.ResponseWriter, r *http.Request, value any) bool {
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10))
	d.DisallowUnknownFields()
	if d.Decode(value) != nil {
		fail(w, http.StatusBadRequest, "请求无效")
		return false
	}
	return true
}

func reply(w http.ResponseWriter, value any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(value)
}

func fail(w http.ResponseWriter, status int, message string) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]string{"error": message})
}

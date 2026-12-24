package gate

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io/fs"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	// A phone that switches networks leaves dead tunnels behind. An address
	// without transfers for this long no longer counts towards the limit.
	staleAfter  = 60 // seconds
	maxAccounts = 256
	maxAllow    = 64
)

var (
	errExists   = errors.New("用户名已存在")
	errMissing  = errors.New("账号不存在")
	errName     = errors.New("用户名只能使用英文字母、数字和 ._~-，最多 64 个字符")
	errManaged  = errors.New("该账号由 .env 管理，请在服务器上修改")
	errPrimary  = errors.New("主账号用于打开面板，不能停用或限制")
	errTooMany  = errors.New("账号数量已达上限")
	errAllow    = errors.New("IP 或 CIDR 格式无效，最多 64 条")
	errMaxIPs   = errors.New("在线 IP 数需要在 0 至 1000 之间")
	namePattern = regexp.MustCompile(`^[a-zA-Z0-9._~-]{1,64}$`)
)

// Passwords are long random strings, so a fast hash is sufficient.
type account struct {
	name     string
	hash     [32]byte
	env      bool
	primary  bool // NAIVE_USER, the only account that can open the panel
	disabled bool
	allow    []netip.Prefix // empty accepts any address
	maxIPs   int            // 0 is unlimited
	up, down atomic.Int64
	sessions map[*session]struct{}
}

type record struct {
	Name     string         `json:"name"`
	Hash     string         `json:"password_sha256,omitempty"`
	Disabled bool           `json:"disabled,omitempty"`
	Allow    []netip.Prefix `json:"allow,omitempty"`
	MaxIPs   int            `json:"max_ips,omitempty"`
	Up       int64          `json:"up"`
	Down     int64          `json:"down"`
}

type store struct {
	path     string
	mu       sync.Mutex
	accounts map[string]*account
	saving   sync.Mutex
	saved    string
}

// env holds user:password pairs validated by entrypoint.sh, the primary
// account first. They always win
// over a saved account with the same name.
func openStore(path, env string) (*store, error) {
	s := &store{path: path, accounts: map[string]*account{}}
	data, err := os.ReadFile(path)
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return nil, errors.New("cannot read the saved accounts")
	}
	var records []record
	if err == nil {
		// Refuse to start rather than overwrite a damaged file later.
		if json.Unmarshal(data, &records) != nil {
			return nil, errors.New("saved accounts are damaged: " + path)
		}
	}
	passwords := map[string]string{}
	primary := ""
	for _, pair := range strings.Fields(env) {
		name, password, _ := strings.Cut(pair, ":")
		if !namePattern.MatchString(name) || password == "" {
			return nil, errors.New("invalid account in the environment")
		}
		passwords[name] = password
		if primary == "" {
			primary = name
		}
	}
	for _, r := range records {
		a := &account{name: r.Name, disabled: r.Disabled, allow: r.Allow, maxIPs: r.MaxIPs,
			sessions: map[*session]struct{}{}}
		a.up.Store(r.Up)
		a.down.Store(r.Down)
		if _, managed := passwords[r.Name]; !managed {
			hash, err := hex.DecodeString(r.Hash)
			if err != nil || len(hash) != len(a.hash) {
				continue // The account was removed from the environment.
			}
			copy(a.hash[:], hash)
		}
		s.accounts[r.Name] = a
	}
	for name, password := range passwords {
		a := s.accounts[name]
		if a == nil {
			a = &account{name: name, sessions: map[*session]struct{}{}}
			s.accounts[name] = a
		}
		a.env = true
		if name == primary {
			// A restriction saved under another role must not lock out the panel.
			a.primary, a.disabled, a.allow, a.maxIPs = true, false, nil, 0
		}
		a.hash = sha256.Sum256([]byte(password))
	}
	return s, nil
}

func (s *store) sorted() []*account {
	list := make([]*account, 0, len(s.accounts))
	for _, a := range s.accounts {
		list = append(list, a)
	}
	sort.Slice(list, func(i, j int) bool {
		if list[i].primary != list[j].primary {
			return list[i].primary
		}
		if list[i].env != list[j].env {
			return list[i].env
		}
		return list[i].name < list[j].name
	})
	return list
}

func (s *store) save() error {
	s.saving.Lock()
	defer s.saving.Unlock()
	s.mu.Lock()
	records := []record{}
	for _, a := range s.sorted() {
		r := record{Name: a.name, Disabled: a.disabled, Allow: a.allow, MaxIPs: a.maxIPs,
			Up: a.up.Load(), Down: a.down.Load()}
		if !a.env {
			r.Hash = hex.EncodeToString(a.hash[:])
		}
		records = append(records, r)
	}
	s.mu.Unlock()
	data, err := json.MarshalIndent(records, "", "  ")
	if err != nil || string(data) == s.saved {
		return err
	}
	dir := filepath.Dir(s.path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".accounts-*") // created with mode 0600
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	_, err = tmp.Write(data)
	if err == nil {
		err = tmp.Sync()
	}
	if closeErr := tmp.Close(); err == nil {
		err = closeErr
	}
	if err == nil {
		err = os.Rename(tmp.Name(), s.path)
	}
	if err == nil {
		s.saved = string(data)
	}
	return err
}

// Providers hand out whole IPv6 /64 networks and devices rotate within them.
func deviceKey(ip netip.Addr) netip.Addr {
	if ip.Is6() {
		p, _ := ip.Prefix(64)
		return p.Addr()
	}
	return ip
}

func (a *account) permits(ip netip.Addr) bool {
	return !a.disabled && ip.IsValid() && (len(a.allow) == 0 || contains(a.allow, ip))
}

// lastActive maps each connected address to its most recent transfer.
func (a *account) lastActive() map[netip.Addr]int64 {
	seen := map[netip.Addr]int64{}
	for s := range a.sessions {
		key := deviceKey(s.ip)
		seen[key] = max(seen[key], s.active.Load())
	}
	return seen
}

// admit returns nil unless the credentials and the source address are valid.
func (s *store) admit(name, password string, ip netip.Addr, now time.Time) *session {
	hash := sha256.Sum256([]byte(password))
	s.mu.Lock()
	var evicted []*session
	defer func() {
		s.mu.Unlock()
		revokeAll(evicted)
	}()
	a := s.accounts[name]
	if a == nil || subtle.ConstantTimeCompare(hash[:], a.hash[:]) != 1 || !a.permits(ip) {
		return nil
	}
	if a.maxIPs > 0 {
		seen := a.lastActive()
		if _, known := seen[deviceKey(ip)]; !known && len(seen) >= a.maxIPs {
			live := 0
			for _, last := range seen {
				if now.Unix()-last < staleAfter {
					live++
				}
			}
			if live >= a.maxIPs {
				return nil
			}
			for old := range a.sessions {
				if now.Unix()-seen[deviceKey(old.ip)] >= staleAfter {
					evicted = append(evicted, old)
					delete(a.sessions, old)
				}
			}
		}
	}
	created := &session{account: a, ip: ip}
	created.active.Store(now.Unix())
	a.sessions[created] = struct{}{}
	return created
}

func (s *store) release(x *session) {
	x.finish()
	s.mu.Lock()
	delete(x.account.sessions, x)
	s.mu.Unlock()
}

func revokeAll(list []*session) {
	for _, x := range list {
		x.revoke()
	}
}

// change applies edit under the lock, persists it, and closes the returned
// tunnels. Failing to save is reported, but the change stays in effect.
func (s *store) change(edit func() ([]*session, error)) error {
	s.mu.Lock()
	closed, err := edit()
	s.mu.Unlock()
	if err != nil {
		return err
	}
	revokeAll(closed)
	return s.save()
}

func (a *account) take(match func(*session) bool) (out []*session) {
	for x := range a.sessions {
		if match(x) {
			out = append(out, x)
			delete(a.sessions, x)
		}
	}
	return out
}

func everything(*session) bool { return true }

func (s *store) create(name string) (string, error) {
	password := newPassword()
	return password, s.change(func() ([]*session, error) {
		if !namePattern.MatchString(name) {
			return nil, errName
		}
		if s.accounts[name] != nil {
			return nil, errExists
		}
		if len(s.accounts) >= maxAccounts {
			return nil, errTooMany
		}
		s.accounts[name] = &account{name: name, hash: sha256.Sum256([]byte(password)),
			sessions: map[*session]struct{}{}}
		return nil, nil
	})
}

func (s *store) rotate(name string) (string, error) {
	password := newPassword()
	return password, s.change(func() ([]*session, error) {
		a := s.accounts[name]
		if a == nil {
			return nil, errMissing
		}
		if a.env {
			return nil, errManaged
		}
		a.hash = sha256.Sum256([]byte(password))
		return a.take(everything), nil
	})
}

func (s *store) remove(name string) error {
	return s.change(func() ([]*session, error) {
		a := s.accounts[name]
		if a == nil {
			return nil, errMissing
		}
		if a.env {
			return nil, errManaged
		}
		delete(s.accounts, name)
		return a.take(everything), nil
	})
}

func (s *store) resetTraffic(name string) error {
	return s.change(func() ([]*session, error) {
		a := s.accounts[name]
		if a == nil {
			return nil, errMissing
		}
		a.up.Store(0)
		a.down.Store(0)
		return nil, nil
	})
}

type policy struct {
	Disabled bool     `json:"disabled"`
	Allow    []string `json:"allow"`
	MaxIPs   int      `json:"maxIPs"`
}

func (s *store) setPolicy(name string, p policy) error {
	allow, err := parsePrefixes(p.Allow)
	if err != nil || len(allow) > maxAllow {
		return errAllow
	}
	if p.MaxIPs < 0 || p.MaxIPs > 1000 {
		return errMaxIPs
	}
	return s.change(func() ([]*session, error) {
		a := s.accounts[name]
		if a == nil {
			return nil, errMissing
		}
		if a.primary {
			return nil, errPrimary
		}
		a.disabled, a.allow, a.maxIPs = p.Disabled, allow, p.MaxIPs
		closed := a.take(func(x *session) bool { return !a.permits(x.ip) })
		// Keep the most recently active addresses when the limit shrinks.
		if seen := a.lastActive(); a.maxIPs > 0 && len(seen) > a.maxIPs {
			keys := make([]netip.Addr, 0, len(seen))
			for key := range seen {
				keys = append(keys, key)
			}
			sort.Slice(keys, func(i, j int) bool { return seen[keys[i]] > seen[keys[j]] })
			drop := map[netip.Addr]bool{}
			for _, key := range keys[a.maxIPs:] {
				drop[key] = true
			}
			closed = append(closed, a.take(func(x *session) bool { return drop[deviceKey(x.ip)] })...)
		}
		return closed, nil
	})
}

type onlineIP struct {
	IP      string `json:"ip"`
	Tunnels int    `json:"tunnels"`
}

type accountView struct {
	Name     string         `json:"name"`
	Env      bool           `json:"env"`
	Primary  bool           `json:"primary"`
	Disabled bool           `json:"disabled"`
	Allow    []netip.Prefix `json:"allow"`
	MaxIPs   int            `json:"maxIPs"`
	Up       int64          `json:"up"`
	Down     int64          `json:"down"`
	Online   []onlineIP     `json:"online"`
}

func (s *store) view() []accountView {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := []accountView{}
	for _, a := range s.sorted() {
		v := accountView{Name: a.name, Env: a.env, Primary: a.primary, Disabled: a.disabled, MaxIPs: a.maxIPs,
			Allow: append([]netip.Prefix{}, a.allow...), Up: a.up.Load(), Down: a.down.Load(), Online: []onlineIP{}}
		tunnels := map[netip.Addr]int{}
		for x := range a.sessions {
			tunnels[x.ip]++
		}
		for ip, n := range tunnels {
			v.Online = append(v.Online, onlineIP{ip.String(), n})
		}
		sort.Slice(v.Online, func(i, j int) bool { return v.Online[i].IP < v.Online[j].IP })
		out = append(out, v)
	}
	return out
}

func newPassword() string {
	var b [24]byte
	_, _ = rand.Read(b[:]) // never fails
	return hex.EncodeToString(b[:])
}

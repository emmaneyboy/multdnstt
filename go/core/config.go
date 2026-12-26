package core

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// Load balancing strategies understood by the engine.
const (
	StrategyRoundRobin = "round_robin"
	StrategyLeastConn  = "least_conn"
	StrategyLatency    = "latency"
	StrategyFailover   = "failover"
	StrategyAdaptive   = "adaptive"

	StrategyWeightedLeastConn = "weighted_least_conn"
	StrategyP2C               = "p2c"
)

// Connection stability defaults. These are the policy defaults used when a
// config document omits the fields, so older configuration documents stay
// compatible.
const (
	defaultHealthCheckTimeoutSec              = 15
	defaultHealthCheckFailuresBeforeReconnect = 5
	defaultHealthCheckSuccessesToRecover      = 2
	defaultReconnectCooldownSec               = 30
	defaultMainConnectionTimeoutSec           = 60

	minHealthCheckTimeoutSec              = 3
	maxHealthCheckTimeoutSec              = 120
	minHealthCheckFailuresBeforeReconnect = 2
	maxHealthCheckFailuresBeforeReconnect = 20
	minHealthCheckSuccessesToRecover      = 1
	maxHealthCheckSuccessesToRecover      = 10
	minReconnectCooldownSec               = 5
	maxReconnectCooldownSec               = 600
	minMainConnectionTimeoutSec           = 10
	maxMainConnectionTimeoutSec           = 600
)

// ResolverConfig is one reusable DNS resolver assigned to a clone.
type ResolverConfig struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	Address string `json:"address"`
	Type    string `json:"type"` // udp | dot | doh
}

// ShareAuthConfig controls optional SOCKS5 user/pass authentication for Hotshare.
type ShareAuthConfig struct {
	Mode     string `json:"mode"` // none | userpass
	Username string `json:"username"`
	Password string `json:"password"`
}

// ShareConfig controls optional LAN/hotspot sharing of the SOCKS5/HTTP balancer.
type ShareConfig struct {
	Enabled     bool            `json:"enabled"`
	Bind        string          `json:"bind"`
	SocksPort   int             `json:"socksPort"`
	HTTPEnabled bool            `json:"httpEnabled"`
	Auth        ShareAuthConfig `json:"auth"`
}

// CloneConfig is a fully resolved clone, i.e. the profile plus every override
// applied by the Kotlin layer.
type CloneConfig struct {
	ID              string           `json:"id"`
	Name            string           `json:"name"`
	ProfileID       string           `json:"profileId"`
	Enabled         bool             `json:"enabled"`
	Priority        int              `json:"priority"`
	Weight          int              `json:"weight"`
	Domain          string           `json:"domain"`
	PublicKey       string           `json:"publicKey"`
	SSHHost         string           `json:"sshHost"`
	SSHPort         int              `json:"sshPort"`
	SSHUser         string           `json:"sshUser"`
	SSHPassword     string           `json:"sshPassword"`
	SSHPrivateKey   string           `json:"sshPrivateKey"`
	Resolvers       []ResolverConfig `json:"resolvers"`
	KeepAliveTarget string           `json:"keepAliveTarget"`
}

// Config is the complete engine configuration.
type Config struct {
	Strategy          string `json:"strategy"`
	BalancerProfile   string `json:"balancerProfile"` // balanced | stable | unstable
	// CapacityAwareBalancing makes adaptive/p2c scoring use each clone's observed
	// peak throughput and current utilisation instead of the legacy short-term
	// rate bonus. Off by default; applies live.
	CapacityAwareBalancing bool `json:"capacityAwareBalancing"`
	SocksHost         string `json:"socksHost"`
	SocksPort         int    `json:"socksPort"`
	HevSocksPort      int    `json:"hevSocksPort"`
	Share             ShareConfig `json:"share"`
	UdpGwEnabled      bool   `json:"udpgwEnabled"`
	UdpGwPort         int    `json:"udpgwPort"`
	UdpGwRemote       string `json:"udpgwRemote"`
	StickyUDP         bool   `json:"stickyUdp"`
	MappedDns         bool   `json:"mappedDns"`
	MappedDNSNetwork  string `json:"mappedDnsNetwork"` // CIDR of hev's mapped-DNS address pool
	MappedDNSAddress  string `json:"mappedDnsAddress"` // address hev's mapped DNS listens on
	KeepAliveSeconds  int    `json:"keepAliveSeconds"`
	KeepAliveTarget   string `json:"keepAliveTarget"`
	UTLS              string `json:"utls"` // default | none | uTLS distribution
	MaxConns          int    `json:"maxConns"`
	ConnectTimeoutSec int    `json:"connectTimeoutSec"`
	AutoReconnect     bool   `json:"autoReconnect"`
	LogLevel          string `json:"logLevel"`
	QuickProbeOnConnect bool `json:"quickProbeOnConnect"`

	// Advanced connection stability. All fields are optional in JSON so
	// existing configuration files keep the defaults below. These are live
	// policy values and are deliberately excluded from transportFingerprint so
	// tuning them never recycles an active tunnel.
	HealthCheckTimeoutSec              int  `json:"healthCheckTimeoutSec"`
	HealthCheckFailuresBeforeReconnect int  `json:"healthCheckFailuresBeforeReconnect"`
	HealthCheckSuccessesToRecover      int  `json:"healthCheckSuccessesToRecover"`
	ReconnectCooldownSec               int  `json:"reconnectCooldownSec"`
	PreserveDegradedTunnel             bool `json:"preserveDegradedTunnel"`
	MainConnectionTimeoutSec           int  `json:"mainConnectionTimeoutSec"`

	// Slow-DNS transport tuning.
	SendBufferKB         int    `json:"sendBufferKb"`
	RecvBufferKB         int    `json:"recvBufferKb"`
	Cipher               string `json:"cipher"`      // auto | chacha20-poly1305 | aes128-gcm | ...
	Compression          bool   `json:"compression"` // reserved: SSH zlib is not negotiated by the bundled client
	TCPNoDelay           bool   `json:"tcpNoDelay"`
	MaxReconnect         int    `json:"maxReconnect"` // consecutive failures before quarantine; 0 = unlimited
	KCPNoDelay           bool   `json:"kcpNoDelay"`
	DNSPollIntervalMs    int    `json:"dnsPollIntervalMs"`
	DNSMaxPollIntervalMs int    `json:"dnsMaxPollIntervalMs"`

	Clones []CloneConfig `json:"clones"`
}

// defaultConfig returns the values used when a field is absent from the JSON
// document. Boolean options that default to true cannot be represented by the
// zero value, so they are seeded before Unmarshal instead of in applyDefaults.
func defaultConfig() Config {
	return Config{
		Strategy:             StrategyAdaptive,
		BalancerProfile:      BalancerBalanced,
		QuickProbeOnConnect:  true,
		Share:                ShareConfig{HTTPEnabled: true},
		SendBufferKB:         1024,
		RecvBufferKB:         4096,
		Cipher:               "auto",
		TCPNoDelay:           true,
		MaxReconnect:         quarantineAfter,
		ConnectTimeoutSec:    20,
		KCPNoDelay:           false,
		DNSPollIntervalMs:    500,
		DNSMaxPollIntervalMs: 10000,

		HealthCheckTimeoutSec:              defaultHealthCheckTimeoutSec,
		HealthCheckFailuresBeforeReconnect: defaultHealthCheckFailuresBeforeReconnect,
		HealthCheckSuccessesToRecover:      defaultHealthCheckSuccessesToRecover,
		ReconnectCooldownSec:               defaultReconnectCooldownSec,
		PreserveDegradedTunnel:             true,
		MainConnectionTimeoutSec:           defaultMainConnectionTimeoutSec,
	}
}

func (c *Config) applyDefaults() {
	if c.SocksHost == "" {
		c.SocksHost = "127.0.0.1"
	}
	if c.SocksPort <= 0 || c.SocksPort > 65535 {
		c.SocksPort = 10808
	}
	c.Share.Bind = strings.TrimSpace(c.Share.Bind)
	if c.Share.Bind == "" {
		c.Share.Bind = "0.0.0.0"
	}
	if c.Share.SocksPort <= 0 || c.Share.SocksPort > 65535 {
		c.Share.SocksPort = c.SocksPort
	}
	c.Share.Auth.Mode = normalizeShareAuthMode(c.Share.Auth.Mode)
	c.Share.Auth.Username = strings.TrimSpace(c.Share.Auth.Username)
	if c.Share.Auth.Mode == "none" {
		c.Share.Auth.Username = ""
		c.Share.Auth.Password = ""
	}
	if c.HevSocksPort <= 0 || c.HevSocksPort > 65535 {
		c.HevSocksPort = c.SocksPort + 1
		if c.HevSocksPort > 65535 {
			c.HevSocksPort = c.SocksPort - 1
		}
	}
	if c.HevSocksPort <= 0 {
		c.HevSocksPort = 1
	}
	publicPort := c.SocksPort
	if c.Share.Enabled {
		publicPort = c.Share.SocksPort
	}
	if c.HevSocksPort == publicPort {
		c.HevSocksPort++
		if c.HevSocksPort > 65535 {
			c.HevSocksPort = c.SocksPort - 1
			if c.HevSocksPort <= 0 {
				c.HevSocksPort = 1
			}
		}
	}
	if c.UdpGwPort <= 0 || c.UdpGwPort > 65535 {
		c.UdpGwPort = 7300
	}
	if c.UdpGwRemote == "" {
		c.UdpGwRemote = "127.0.0.1:7300"
	}
	if c.KeepAliveSeconds < 10 {
		c.KeepAliveSeconds = 10
	}
	if c.KeepAliveTarget == "" || !strings.Contains(c.KeepAliveTarget, ":") {
		c.KeepAliveTarget = "1.1.1.1:443"
	}
	if strings.TrimSpace(c.UTLS) == "" {
		c.UTLS = "default"
	}
	if c.MaxConns <= 0 {
		c.MaxConns = 512
	}
	if c.ConnectTimeoutSec <= 0 {
		c.ConnectTimeoutSec = 20
	}
	c.ConnectTimeoutSec = clampInt(c.ConnectTimeoutSec, 5, 300)

	if c.HealthCheckTimeoutSec <= 0 {
		c.HealthCheckTimeoutSec = defaultHealthCheckTimeoutSec
	}
	c.HealthCheckTimeoutSec = clampInt(c.HealthCheckTimeoutSec, minHealthCheckTimeoutSec, maxHealthCheckTimeoutSec)
	if c.HealthCheckFailuresBeforeReconnect <= 0 {
		c.HealthCheckFailuresBeforeReconnect = defaultHealthCheckFailuresBeforeReconnect
	}
	c.HealthCheckFailuresBeforeReconnect = clampInt(c.HealthCheckFailuresBeforeReconnect, minHealthCheckFailuresBeforeReconnect, maxHealthCheckFailuresBeforeReconnect)
	if c.HealthCheckSuccessesToRecover <= 0 {
		c.HealthCheckSuccessesToRecover = defaultHealthCheckSuccessesToRecover
	}
	c.HealthCheckSuccessesToRecover = clampInt(c.HealthCheckSuccessesToRecover, minHealthCheckSuccessesToRecover, maxHealthCheckSuccessesToRecover)
	if c.ReconnectCooldownSec <= 0 {
		c.ReconnectCooldownSec = defaultReconnectCooldownSec
	}
	c.ReconnectCooldownSec = clampInt(c.ReconnectCooldownSec, minReconnectCooldownSec, maxReconnectCooldownSec)
	if c.MainConnectionTimeoutSec <= 0 {
		c.MainConnectionTimeoutSec = defaultMainConnectionTimeoutSec
	}
	c.MainConnectionTimeoutSec = clampInt(c.MainConnectionTimeoutSec, minMainConnectionTimeoutSec, maxMainConnectionTimeoutSec)

	if c.SendBufferKB <= 0 {
		c.SendBufferKB = 1024
	}
	if c.RecvBufferKB <= 0 {
		c.RecvBufferKB = 4096
	}
	c.SendBufferKB = clampInt(c.SendBufferKB, 32, 8192)
	c.RecvBufferKB = clampInt(c.RecvBufferKB, 32, 8192)
	c.Cipher = normalizeSSHCipher(c.Cipher)
	if c.MaxReconnect < 0 {
		c.MaxReconnect = 0
	}
	if c.MaxReconnect > 1000 {
		c.MaxReconnect = 1000
	}
	if c.DNSPollIntervalMs <= 0 {
		c.DNSPollIntervalMs = 500
	}
	c.DNSPollIntervalMs = clampInt(c.DNSPollIntervalMs, 100, 5000)
	if c.DNSMaxPollIntervalMs <= 0 {
		c.DNSMaxPollIntervalMs = 10000
	}
	if c.DNSMaxPollIntervalMs < c.DNSPollIntervalMs {
		c.DNSMaxPollIntervalMs = c.DNSPollIntervalMs
	}
	c.DNSMaxPollIntervalMs = clampInt(c.DNSMaxPollIntervalMs, c.DNSPollIntervalMs, 60000)

	c.Strategy = normalizeStrategy(c.Strategy)
	c.BalancerProfile = normalizeBalancerProfile(c.BalancerProfile)
	c.LogLevel = normalizeLevel(c.LogLevel)
	for i := range c.Clones {
		c.Clones[i].applyDefaults()
	}
}

func (c *Config) validate() error {
	seen := make(map[string]bool, len(c.Clones))
	for i := range c.Clones {
		if c.Clones[i].ID == "" {
			return fmt.Errorf("clone #%d has an empty id", i+1)
		}
		if seen[c.Clones[i].ID] {
			return fmt.Errorf("duplicate clone id %q", c.Clones[i].ID)
		}
		seen[c.Clones[i].ID] = true
	}
	if _, err := url.Parse("http://" + net.JoinHostPort(c.SocksHost, strconv.Itoa(c.SocksPort))); err != nil {
		return fmt.Errorf("invalid socks address: %w", err)
	}
	if c.Share.Enabled {
		if net.ParseIP(c.Share.Bind) == nil {
			return fmt.Errorf("invalid share bind address %q", c.Share.Bind)
		}
		if c.Share.Auth.Mode != "none" {
			if c.Share.Auth.Username == "" || c.Share.Auth.Password == "" {
				return errors.New("share authentication requires both username and password")
			}
			if len(c.Share.Auth.Username) > 255 || len(c.Share.Auth.Password) > 255 {
				return errors.New("share username and password must be 255 bytes or shorter")
			}
		}
	}
	return nil
}

func normalizeShareAuthMode(mode string) string {
	switch strings.ToLower(strings.TrimSpace(mode)) {
	case "userpass", "user_pass", "password", "basic", "auth", "on", "true":
		return "userpass"
	case "", "none", "off", "false", "noauth":
		return "none"
	default:
		return "none"
	}
}

func (c *CloneConfig) applyDefaults() {
	c.ID = strings.TrimSpace(c.ID)
	c.Name = strings.TrimSpace(c.Name)
	if c.Name == "" {
		c.Name = c.ID
	}
	if c.SSHPort <= 0 || c.SSHPort > 65535 {
		c.SSHPort = 22
	}
	if c.SSHUser == "" {
		c.SSHUser = "root"
	}
	if c.Priority == 0 {
		c.Priority = 10
	}
	if c.Weight <= 0 {
		c.Weight = 1
	}
	c.Domain = strings.TrimSuffix(strings.TrimSpace(c.Domain), ".")
	c.PublicKey = strings.ToLower(strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(c.PublicKey), "0x")))
	c.SSHHost = strings.TrimSpace(c.SSHHost)
	c.SSHPrivateKey = strings.ReplaceAll(c.SSHPrivateKey, "\r\n", "\n")

	out := c.Resolvers[:0]
	seen := map[string]bool{}
	for _, r := range c.Resolvers {
		r = normalizeResolver(r)
		if r.Address == "" || seen[r.Address] {
			continue
		}
		seen[r.Address] = true
		out = append(out, r)
	}
	c.Resolvers = out
}

func normalizeResolver(r ResolverConfig) ResolverConfig {
	r.Type = strings.ToLower(strings.TrimSpace(r.Type))
	if r.Type == "" {
		r.Type = "udp"
	}
	r.Address = strings.TrimSpace(r.Address)
	if r.Name == "" {
		r.Name = r.Address
	}
	switch r.Type {
	case "udp", "dot":
		if !strings.Contains(r.Address, ":") {
			if r.Type == "dot" {
				r.Address = net.JoinHostPort(r.Address, "853")
			} else {
				r.Address = net.JoinHostPort(r.Address, "53")
			}
		}
	case "doh":
		if !strings.Contains(r.Address, "://") {
			r.Address = "https://" + r.Address
		}
	}
	return r
}

func normalizeStrategy(s string) string {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case StrategyLeastConn, "least_connections", "least":
		return StrategyLeastConn
	case StrategyLatency, "rtt", "latency_weighted":
		return StrategyLatency
	case StrategyFailover, "priority":
		return StrategyFailover
	case StrategyAdaptive, "smart", "auto":
		return StrategyAdaptive
	case StrategyWeightedLeastConn, "wlc", "weighted_least_connections":
		return StrategyWeightedLeastConn
	case StrategyP2C, "power_of_two", "p2c_adaptive":
		return StrategyP2C
	default:
		return StrategyRoundRobin
	}
}

func clampInt(value, min, max int) int {
	if value < min {
		return min
	}
	if value > max {
		return max
	}
	return value
}

// normalizeSSHCipher maps the UI wire value to the short name used in the
// engine config. Unknown values fall back to auto-selection so a stale setting
// can never break the SSH handshake.
func normalizeSSHCipher(s string) string {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "chacha20-poly1305", "chacha20poly1305", "chacha20-poly1305@openssh.com":
		return "chacha20-poly1305"
	case "aes128-gcm", "aes-128-gcm", "aes128-gcm@openssh.com":
		return "aes128-gcm"
	case "aes256-gcm", "aes-256-gcm", "aes256-gcm@openssh.com":
		return "aes256-gcm"
	case "aes128-ctr", "aes-128-ctr":
		return "aes128-ctr"
	case "aes192-ctr", "aes-192-ctr":
		return "aes192-ctr"
	case "aes256-ctr", "aes-256-ctr":
		return "aes256-ctr"
	default:
		return "auto"
	}
}

func (c Config) sendBufferBytes() int { return c.SendBufferKB * 1024 }
func (c Config) recvBufferBytes() int { return c.RecvBufferKB * 1024 }

func (c Config) healthCheckTimeout() time.Duration {
	sec := c.HealthCheckTimeoutSec
	if sec <= 0 {
		sec = defaultHealthCheckTimeoutSec
	}
	return time.Duration(clampInt(sec, minHealthCheckTimeoutSec, maxHealthCheckTimeoutSec)) * time.Second
}

func (c Config) healthFailuresBeforeReconnect() int {
	n := c.HealthCheckFailuresBeforeReconnect
	if n <= 0 {
		n = defaultHealthCheckFailuresBeforeReconnect
	}
	return clampInt(n, minHealthCheckFailuresBeforeReconnect, maxHealthCheckFailuresBeforeReconnect)
}

func (c Config) healthSuccessesToRecover() int {
	n := c.HealthCheckSuccessesToRecover
	if n <= 0 {
		n = defaultHealthCheckSuccessesToRecover
	}
	return clampInt(n, minHealthCheckSuccessesToRecover, maxHealthCheckSuccessesToRecover)
}

func (c Config) reconnectCooldown() time.Duration {
	sec := c.ReconnectCooldownSec
	if sec <= 0 {
		sec = defaultReconnectCooldownSec
	}
	return time.Duration(clampInt(sec, minReconnectCooldownSec, maxReconnectCooldownSec)) * time.Second
}

func (c Config) mainConnectionTimeout() time.Duration {
	sec := c.MainConnectionTimeoutSec
	if sec <= 0 {
		sec = defaultMainConnectionTimeoutSec
	}
	return time.Duration(clampInt(sec, minMainConnectionTimeoutSec, maxMainConnectionTimeoutSec)) * time.Second
}

// transportFingerprint covers global options that are only read when a clone
// establishes a new session. When any of them changes, running clones must be
// recycled so the new transport tuning takes effect.
func (c Config) transportFingerprint() string {
	payload := struct {
		SendBufferKB         int
		RecvBufferKB         int
		Cipher               string
		TCPNoDelay           bool
		ConnectTimeoutSec    int
		KCPNoDelay           bool
		DNSPollIntervalMs    int
		DNSMaxPollIntervalMs int
		UTLS                 string
	}{
		SendBufferKB:         c.SendBufferKB,
		RecvBufferKB:         c.RecvBufferKB,
		Cipher:               c.Cipher,
		TCPNoDelay:           c.TCPNoDelay,
		ConnectTimeoutSec:    c.ConnectTimeoutSec,
		KCPNoDelay:           c.KCPNoDelay,
		DNSPollIntervalMs:    c.DNSPollIntervalMs,
		DNSMaxPollIntervalMs: c.DNSMaxPollIntervalMs,
		UTLS:                 c.UTLS,
	}
	data, _ := json.Marshal(payload)
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

// shareFingerprint covers listener and authentication options. A change
// requires rebinding SOCKS5, but never restarts clones.
func (c Config) shareFingerprint() string {
	payload := struct {
		Enabled      bool
		Bind         string
		SocksPort    int
		HevSocksPort int
		HTTPEnabled  bool
		AuthMode     string
		Username     string
		Password     string
	}{
		Enabled:      c.Share.Enabled,
		Bind:         c.Share.Bind,
		SocksPort:    c.Share.SocksPort,
		HevSocksPort: c.HevSocksPort,
		HTTPEnabled:  c.Share.HTTPEnabled,
		AuthMode:     c.Share.Auth.Mode,
		Username:     c.Share.Auth.Username,
		Password:     c.Share.Auth.Password,
	}
	data, _ := json.Marshal(payload)
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func normalizeLevel(level string) string {
	switch strings.ToLower(strings.TrimSpace(level)) {
	case "debug":
		return "debug"
	case "warn", "warning":
		return "warn"
	case "error":
		return "error"
	default:
		return "info"
	}
}

func parseConfig(raw string) (Config, error) {
	cfg := defaultConfig()
	if strings.TrimSpace(raw) == "" {
		return cfg, errors.New("empty configuration")
	}
	if err := json.Unmarshal([]byte(raw), &cfg); err != nil {
		return cfg, fmt.Errorf("invalid configuration json: %w", err)
	}
	cfg.applyDefaults()
	if err := cfg.validate(); err != nil {
		return cfg, err
	}
	return cfg, nil
}

// fingerprintClone returns a stable hash of everything that affects a clone's
// runtime transport. Only clones whose fingerprint changed are restarted.
func fingerprintClone(c CloneConfig) string {
	data, _ := json.Marshal(c)
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func (c CloneConfig) effectiveKeepAlive(fallback string) string {
	t := strings.TrimSpace(c.KeepAliveTarget)
	if t == "" {
		t = fallback
	}
	if !strings.Contains(t, ":") {
		t += ":443"
	}
	return t
}

func (c CloneConfig) effectiveSSHAddr() string {
	host := c.SSHHost
	if host == "" {
		host = "127.0.0.1"
	}
	return net.JoinHostPort(host, strconv.Itoa(c.SSHPort))
}

// resolverFor returns the resolver for a zero-based attempt: the first
// connection uses Resolvers[0] (the clone's preferred resolver) and later
// reconnects rotate through the remaining pool when an attempt fails.
func (c CloneConfig) resolverFor(attempt uint64) *ResolverConfig {
	if len(c.Resolvers) == 0 {
		return nil
	}
	r := c.Resolvers[int(attempt%uint64(len(c.Resolvers)))]
	return &r
}

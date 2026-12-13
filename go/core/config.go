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
)

// ResolverConfig is one reusable DNS resolver assigned to a clone.
type ResolverConfig struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	Address string `json:"address"`
	Type    string `json:"type"` // udp | dot | doh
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
	Strategy          string        `json:"strategy"`
	SocksHost         string        `json:"socksHost"`
	SocksPort         int           `json:"socksPort"`
	UdpGwEnabled      bool          `json:"udpgwEnabled"`
	UdpGwPort         int           `json:"udpgwPort"`
	UdpGwRemote       string        `json:"udpgwRemote"`
	StickyUDP         bool          `json:"stickyUdp"`
	MappedDns         bool          `json:"mappedDns"`
	KeepAliveSeconds  int           `json:"keepAliveSeconds"`
	KeepAliveTarget   string        `json:"keepAliveTarget"`
	DNSTTCompat       bool          `json:"dnsCompat"`
	RecordType        string        `json:"recordType"`
	MaxQnameLen       int           `json:"maxQnameLen"`
	MaxNumLabels      int           `json:"maxNumLabels"`
	MaxConns          int           `json:"maxConns"`
	ConnectTimeoutSec int           `json:"connectTimeoutSec"`
	AutoReconnect     bool          `json:"autoReconnect"`
	LogLevel          string        `json:"logLevel"`
	Clones            []CloneConfig `json:"clones"`
}

func (c *Config) applyDefaults() {
	if c.SocksHost == "" {
		c.SocksHost = "127.0.0.1"
	}
	if c.SocksPort <= 0 || c.SocksPort > 65535 {
		c.SocksPort = 10808
	}
	if c.UdpGwPort <= 0 || c.UdpGwPort > 65535 {
		c.UdpGwPort = 7300
	}
	if c.UdpGwRemote == "" {
		c.UdpGwRemote = "127.0.0.1:7300"
	}
	if c.KeepAliveSeconds < 5 {
		c.KeepAliveSeconds = 10
	}
	if c.KeepAliveTarget == "" || !strings.Contains(c.KeepAliveTarget, ":") {
		c.KeepAliveTarget = "1.1.1.1:443"
	}
	if c.RecordType == "" {
		c.RecordType = "txt"
	}
	if c.MaxConns <= 0 {
		c.MaxConns = 512
	}
	if c.ConnectTimeoutSec <= 0 {
		c.ConnectTimeoutSec = 20
	}
	c.Strategy = normalizeStrategy(c.Strategy)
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
	return nil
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
	default:
		return StrategyRoundRobin
	}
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
	var cfg Config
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

func timeoutFrom(sec int) time.Duration {
	if sec <= 0 {
		sec = 20
	}
	return time.Duration(sec) * time.Second
}

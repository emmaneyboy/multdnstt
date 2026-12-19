package core

// CloneSnapshot is the per-clone telemetry row.
type CloneSnapshot struct {
	ID          string  `json:"id"`
	Name        string  `json:"name"`
	ProfileID   string  `json:"profileId"`
	Domain      string  `json:"domain"`
	State       string  `json:"state"`
	Enabled     bool    `json:"enabled"`
	Priority    int     `json:"priority"`
	Weight      int     `json:"weight"`
	Resolver    string  `json:"resolver"`
	LatencyMs   int64   `json:"latencyMs"`
	TxBytes     int64   `json:"txBytes"`
	RxBytes     int64   `json:"rxBytes"`
	TxBps       float64 `json:"txBps"`
	RxBps       float64 `json:"rxBps"`
	ActiveConns     int64   `json:"activeConns"`
	TotalConns      int64   `json:"totalConns"`
	Failures        int     `json:"failures"`
	FailureStreak   int     `json:"failureStreak"`
	SoftFailures    int     `json:"softFailures"`
	Score           int64   `json:"score"`
	ResolverState   string  `json:"resolverState"`
	ResolverScore   int64   `json:"resolverScore"`
	LastError       string  `json:"lastError"`
	UptimeMs        int64   `json:"uptimeMs"`
}

// ResolverSnapshot is the live per-resolver health row.
type ResolverSnapshot struct {
	ID                  string  `json:"id"`
	Name                string  `json:"name"`
	Address             string  `json:"address"`
	Type                string  `json:"type"`
	State               string  `json:"state"`
	RTTMs               int64   `json:"rttMs"`
	Score               int64   `json:"score"`
	SuccessRate         float64 `json:"successRate"`
	Successes           int64   `json:"successes"`
	Failures            int64   `json:"failures"`
	Timeouts            int64   `json:"timeouts"`
	SoftFailures        int64   `json:"softFailures"`
	ConsecutiveFailures int     `json:"consecutiveFailures"`
	Probes              int64   `json:"probes"`
	ActiveClones        int     `json:"activeClones"`
	PreferredClones     int     `json:"preferredClones"`
	LastError           string  `json:"lastError"`
	LastProbeMs         int64   `json:"lastProbeMs"`
}

// UdpGwSnapshot is the sticky UDP gateway status.
type UdpGwSnapshot struct {
	Enabled         bool   `json:"enabled"`
	Health          string `json:"health"`
	PinnedHealthy   bool   `json:"pinnedHealthy"`
	PinnedCloneID   string `json:"pinnedCloneId"`
	PinnedCloneName string `json:"pinnedCloneName"`
	Datagrams       int64  `json:"datagrams"`
	Failovers       int64  `json:"failovers"`
	ActiveSessions  int    `json:"activeSessions"`
	LocalAddr       string `json:"localAddr"`
	LastError       string `json:"lastError"`
}

// ShareSnapshot reports the live Hotshare listener state without secrets.
type ShareSnapshot struct {
	Enabled     bool   `json:"enabled"`
	Active      bool   `json:"active"`
	Bind        string `json:"bind"`
	Address     string `json:"address"`
	Port        int    `json:"port"`
	HTTPEnabled bool   `json:"httpEnabled"`
	AuthMode    string `json:"authMode"`
	LastError   string `json:"lastError"`
}

// Snapshot is the complete telemetry document polled by Kotlin.
type Snapshot struct {
	Running      bool               `json:"running"`
	Version      string             `json:"version"`
	StartedAtMs  int64              `json:"startedAtMs"`
	Strategy     string             `json:"strategy"`
	SocksAddr    string             `json:"socksAddr"`
	Healthy      int                `json:"healthy"`
	Active       int                `json:"active"`
	Total        int                `json:"total"`
	TotalTxBytes int64              `json:"totalTxBytes"`
	TotalRxBytes int64              `json:"totalRxBytes"`
	TxBps        float64            `json:"txBps"`
	RxBps        float64            `json:"rxBps"`
	ActiveConns  int64              `json:"activeConns"`
	TotalConns   int64              `json:"totalConns"`
	UdpGw        UdpGwSnapshot      `json:"udpgw"`
	Share        ShareSnapshot      `json:"share"`
	Resolvers    []ResolverSnapshot `json:"resolvers"`
	Clones       []CloneSnapshot    `json:"clones"`
	Balancer     BalancerSnapshot   `json:"balancer"`
}

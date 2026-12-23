package config

import (
	"encoding/json"
	"sync"

	"github.com/metacubex/mihomo/config"
)

// UiConfiguration mirrors the Kotlin UiConfiguration model: the effective
// inbound settings of the loaded profile, for the home-screen LAN line.
type UiConfiguration struct {
	MixedPort         int  `json:"mixed-port"`
	SocksPort         int  `json:"socks-port"`
	HttpPort          int  `json:"port"`
	AllowLan          bool `json:"allow-lan"`
	HasAuthentication bool `json:"has-authentication"`
}

var (
	uiMu      sync.RWMutex
	uiCurrent UiConfiguration
)

// RecordUiConfiguration snapshots the inbound fields of a raw config that
// has been through process() (profile + override slots merged). Fields are
// read through the JSON form so this does not depend on RawConfig's Go
// field layout; the kebab-case keys are the same ones override decoding
// accepts.
func RecordUiConfiguration(rawCfg *config.RawConfig) {
	var fields map[string]any
	if data, err := json.Marshal(rawCfg); err == nil {
		_ = json.Unmarshal(data, &fields)
	}

	port := func(key string) int {
		if value, ok := fields[key].(float64); ok {
			return int(value)
		}
		return 0
	}
	allowLan, _ := fields["allow-lan"].(bool)
	authentication, _ := fields["authentication"].([]any)

	uiMu.Lock()
	uiCurrent = UiConfiguration{
		MixedPort:         port("mixed-port"),
		SocksPort:         port("socks-port"),
		HttpPort:          port("port"),
		AllowLan:          allowLan,
		HasAuthentication: len(authentication) > 0,
	}
	uiMu.Unlock()
}

func ResetUiConfiguration() {
	uiMu.Lock()
	uiCurrent = UiConfiguration{}
	uiMu.Unlock()
}

func QueryUiConfiguration() UiConfiguration {
	uiMu.RLock()
	defer uiMu.RUnlock()
	return uiCurrent
}

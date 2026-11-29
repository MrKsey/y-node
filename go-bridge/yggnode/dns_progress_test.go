package yggnode

import (
	"encoding/json"
	"strings"
	"testing"
)

// The exit resolver downloads the Alfis chain on its first start. The progress
// must survive the bridge and reach the status JSON the app reads, otherwise
// every client shows a resolver that is not ready yet with no explanation.
func TestExitStatusCarriesDNSProgress(t *testing.T) {
	manager, err := newExitManager(`{"enabled":true,"profiles":[{"address":"200::1","socksPort":1080,"apiPort":1081}]}`, nil, nil, &goLogger{})
	if err != nil {
		t.Fatal(err)
	}
	manager.markCapabilities("200::1:1080", &exitAPICapabilities{
		DNS:            true,
		DNSAddress:     "200::1",
		DNSPort:        53,
		DNSState:       "syncing",
		DNSSyncPercent: 42,
		DNSSyncHave:    1000,
		DNSSyncHeight:  24786,
	})

	item := manager.status().Profiles[0]
	if item.DNSState != "syncing" || item.DNSSyncPercent != 42 {
		t.Fatalf("dns state = %q %d, want syncing 42", item.DNSState, item.DNSSyncPercent)
	}

	raw, err := json.Marshal(manager.status())
	if err != nil {
		t.Fatal(err)
	}
	payload := string(raw)
	for _, want := range []string{`"dnsState":"syncing"`, `"dnsSyncPercent":42`, `"dnsSyncHeight":24786`} {
		if !strings.Contains(payload, want) {
			t.Fatalf("status JSON misses %s: %s", want, payload)
		}
	}
}

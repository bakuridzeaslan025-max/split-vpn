package tunnel

import (
	"cmp"
	"errors"
	"fmt"
	"log"
	"net/http"
	"slices"
	"strings"
	"sync"
	"time"
)

const (
	busyWindow = 10 * time.Second
	busyTop    = 8 // sites named in the line, the rest only counted
)

// busySites counts, per site, the sessions the relay turned away with 503:
// the device is at its connection cap (relay/http.go). They come by the
// hundred within seconds and health's lines name no site, so one line per
// busyWindow says who was opening them.
type busySites struct {
	mu    sync.Mutex
	sites map[string]int // nil: no line is due
}

var busyLog busySites

// note counts err if it is that refusal. site is the name, or ip:port of a
// session without one.
func (b *busySites) note(site string, err error) {
	var status httpStatus
	if !errors.As(err, &status) || status != http.StatusServiceUnavailable {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.sites == nil {
		b.sites = map[string]int{}
		time.AfterFunc(busyWindow, func() {
			defer guard("busy log")
			if line := b.take(); line != "" {
				log.Print(line)
			}
		})
	}
	b.sites[site]++
}

// take returns the line for what was counted, "" for nothing, and starts over.
func (b *busySites) take() string {
	b.mu.Lock()
	sites := b.sites
	b.sites = nil
	b.mu.Unlock()
	if len(sites) == 0 {
		return ""
	}
	names, total := make([]string, 0, len(sites)), 0
	for s, n := range sites {
		names = append(names, s)
		total += n
	}
	slices.SortFunc(names, func(a, b string) int {
		return cmp.Or(cmp.Compare(sites[b], sites[a]), cmp.Compare(a, b))
	})
	var top []string
	for _, s := range names[:min(busyTop, len(names))] {
		top = append(top, fmt.Sprintf("%s %d", s, sites[s]))
	}
	if more := len(names) - len(top); more > 0 {
		top = append(top, fmt.Sprintf("%d more sites", more))
	}
	return fmt.Sprintf("relay: busy, %d conns refused in %s: %s", total, busyWindow, strings.Join(top, ", "))
}

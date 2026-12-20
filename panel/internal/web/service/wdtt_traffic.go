package service

import (
	"encoding/json"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/mhsanaei/3x-ui/v3/internal/database"
	"github.com/mhsanaei/3x-ui/v3/internal/database/model"
	"github.com/mhsanaei/3x-ui/v3/internal/xray"
)

// WDTT traffic bypasses Xray's counters: what WDTT's own per-access counters grew since the last
// reading is added to the client like Xray traffic, so it counts for usage, limits and "online".

var (
	wdttTrafficFile  = "/etc/x-ui/wdtt-traffic.json"
	wdttTrafficEvery = 20 * time.Second
	wdttOnlineFor    = 90 * time.Second
	// wdttList reads the accesses; a variable so tests can stand in for the WDTT server.
	wdttList = func() ([]wdttAccess, error) {
		if _, err := os.Stat(wdttDB); err != nil {
			return nil, err
		}
		wdttMu.Lock()
		defer wdttMu.Unlock()
		r, err := wdttCall("list")
		if err != nil {
			return nil, err
		}
		return r.Accesses, nil
	}
	// wdttEmails lists the panel's clients, from whose names the WDTT labels are made.
	wdttEmails = func() ([]string, error) {
		var emails []string
		err := database.GetDB().Model(&model.ClientRecord{}).Pluck("email", &emails).Error
		return emails, err
	}
)

type wdttCounter struct {
	Down int64 `json:"down"`
	Up   int64 `json:"up"`
}

var wdttTraffic = struct {
	sync.Mutex
	polled time.Time
	ready  bool                    // counters known: an access seen for the first time later is new and counts from zero
	last   map[string]wdttCounter  // by access password
	online map[string]time.Time    // by client email: when it last moved traffic through WDTT
}{last: map[string]wdttCounter{}, online: map[string]time.Time{}}

// MergeWdttTraffic adds the WDTT traffic since the previous reading to the Xray sample, at most once in
// wdttTrafficEvery. A client in both is summed, so the sample keeps one row per email.
func MergeWdttTraffic(clients []*xray.ClientTraffic, now time.Time) []*xray.ClientTraffic {
	grown := wdttGrowth(now)
	if len(grown) == 0 {
		return clients
	}
	byEmail := make(map[string]*xray.ClientTraffic, len(clients))
	for _, c := range clients {
		if c != nil {
			byEmail[c.Email] = c
		}
	}
	emails := make([]string, 0, len(grown))
	for email := range grown {
		emails = append(emails, email)
	}
	sort.Strings(emails)
	for _, email := range emails {
		g := grown[email]
		if c := byEmail[email]; c != nil {
			c.Down += g.Down
			c.Up += g.Up
			continue
		}
		clients = append(clients, &xray.ClientTraffic{Email: email, Down: g.Down, Up: g.Up})
	}
	return clients
}

func wdttGrowth(now time.Time) map[string]wdttCounter {
	t := &wdttTraffic
	t.Lock()
	defer t.Unlock()
	if now.Sub(t.polled) < wdttTrafficEvery {
		return nil
	}
	t.polled = now
	if !t.ready {
		if raw, err := os.ReadFile(wdttTrafficFile); err == nil {
			var saved map[string]wdttCounter
			if json.Unmarshal(raw, &saved) == nil && saved != nil {
				t.last = saved
				t.ready = true
			}
		}
	}
	accesses, err := wdttList()
	if err != nil {
		return nil
	}
	emails, err := wdttEmails()
	if err != nil {
		return nil
	}
	byLabel := make(map[string]string, len(emails))
	for _, e := range emails {
		byLabel[wdttLabel(e)] = e
	}
	grown := map[string]wdttCounter{}
	next := make(map[string]wdttCounter, len(accesses))
	for _, a := range accesses {
		if !strings.HasPrefix(a.Label, wdttLabelPrefix) {
			continue
		}
		now := wdttCounter{Down: a.DownBytes, Up: a.UpBytes}
		next[a.Password] = now
		email := byLabel[a.Label]
		if email == "" {
			continue
		}
		before, known := t.last[a.Password]
		if !known {
			if !t.ready {
				continue // First reading after installing this version: earlier traffic is not counted at once.
			}
			before = wdttCounter{}
		}
		down, up := now.Down-before.Down, now.Up-before.Up
		if down < 0 || up < 0 { // The counter started over: WDTT reset it.
			down, up = now.Down, now.Up
		}
		if down+up <= 0 {
			continue
		}
		g := grown[email]
		g.Down += down
		g.Up += up
		grown[email] = g
	}
	for email := range grown {
		t.online[email] = time.Now()
	}
	changed := !t.ready || len(next) != len(t.last)
	if !changed {
		for k, v := range next {
			if t.last[k] != v {
				changed = true
				break
			}
		}
	}
	t.last = next
	t.ready = true
	if changed {
		if raw, err := json.Marshal(next); err == nil {
			tmp := wdttTrafficFile + ".tmp"
			if os.MkdirAll(filepath.Dir(wdttTrafficFile), 0o700) == nil && os.WriteFile(tmp, raw, 0o600) == nil {
				_ = os.Rename(tmp, wdttTrafficFile)
			}
		}
	}
	return grown
}

// wdttOnlineEmails are the clients that moved traffic through WDTT lately.
func wdttOnlineEmails(now time.Time) []string {
	t := &wdttTraffic
	t.Lock()
	defer t.Unlock()
	out := make([]string, 0, len(t.online))
	for email, at := range t.online {
		if now.Sub(at) > wdttOnlineFor {
			delete(t.online, email)
			continue
		}
		out = append(out, email)
	}
	sort.Strings(out)
	return out
}

package service

import (
	"path/filepath"
	"reflect"
	"testing"
	"time"

	"github.com/mhsanaei/3x-ui/v3/internal/xray"
)

type fakeWdtt struct{ accesses []wdttAccess }

func (f *fakeWdtt) set(password, email string, down, up int64) {
	for i := range f.accesses {
		if f.accesses[i].Password == password {
			f.accesses[i].DownBytes, f.accesses[i].UpBytes = down, up
			return
		}
	}
	f.accesses = append(f.accesses, wdttAccess{Password: password, Label: wdttLabel(email), DownBytes: down, UpBytes: up})
}

// startWdttTraffic gives the tracker a fresh state, as after a panel restart, with this file and server.
func startWdttTraffic(t *testing.T, file string, server *fakeWdtt) {
	t.Helper()
	oldList, oldEmails, oldFile := wdttList, wdttEmails, wdttTrafficFile
	t.Cleanup(func() { wdttList, wdttEmails, wdttTrafficFile = oldList, oldEmails, oldFile })
	wdttList = func() ([]wdttAccess, error) { return append([]wdttAccess(nil), server.accesses...), nil }
	wdttEmails = func() ([]string, error) { return []string{"ann", "bob"}, nil }
	wdttTrafficFile = file
	wdttTraffic.Lock()
	wdttTraffic.polled, wdttTraffic.ready = time.Time{}, false
	wdttTraffic.last, wdttTraffic.online = map[string]wdttCounter{}, map[string]time.Time{}
	wdttTraffic.Unlock()
}

func rows(clients []*xray.ClientTraffic) map[string][2]int64 {
	out := map[string][2]int64{}
	for _, c := range clients {
		out[c.Email] = [2]int64{c.Down, c.Up}
	}
	return out
}

func TestWdttTrafficCountsWhatTheCountersGrew(t *testing.T) {
	file := filepath.Join(t.TempDir(), "wdtt-traffic.json")
	server := &fakeWdtt{}
	server.set("pa", "ann", 5000, 700) // traffic from before this version: not billed at once
	startWdttTraffic(t, file, server)
	clock := time.Unix(1_000_000, 0)
	if got := MergeWdttTraffic(nil, clock); len(got) != 0 {
		t.Fatalf("the first reading billed old traffic: %v", rows(got))
	}

	server.set("pa", "ann", 5300, 750)
	server.set("pb", "bob", 40, 10) // a new access counts from zero
	xrayRows := []*xray.ClientTraffic{{Email: "ann", Down: 1, Up: 2}}
	clock = clock.Add(wdttTrafficEvery)
	got := rows(MergeWdttTraffic(xrayRows, clock))
	want := map[string][2]int64{"ann": {301, 52}, "bob": {40, 10}}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("growth = %v, want %v", got, want)
	}
	if online := wdttOnlineEmails(time.Now()); !reflect.DeepEqual(online, []string{"ann", "bob"}) {
		t.Fatalf("online = %v", online)
	}

	server.set("pa", "ann", 5400, 760)
	if got := MergeWdttTraffic(nil, clock.Add(time.Second)); len(got) != 0 {
		t.Fatalf("read again before %v: %v", wdttTrafficEvery, rows(got))
	}

	// A panel restart keeps the counters in the file: nothing is lost or billed twice.
	startWdttTraffic(t, file, server)
	clock = clock.Add(2 * wdttTrafficEvery)
	if got := rows(MergeWdttTraffic(nil, clock)); !reflect.DeepEqual(got, map[string][2]int64{"ann": {100, 10}}) {
		t.Fatalf("after restart = %v", got)
	}

	server.set("pa", "ann", 30, 3) // WDTT reset its counter
	clock = clock.Add(wdttTrafficEvery)
	if got := rows(MergeWdttTraffic(nil, clock)); !reflect.DeepEqual(got, map[string][2]int64{"ann": {30, 3}}) {
		t.Fatalf("after a reset = %v", got)
	}
}

func TestWdttOnlineFades(t *testing.T) {
	startWdttTraffic(t, filepath.Join(t.TempDir(), "w.json"), &fakeWdtt{})
	wdttTraffic.Lock()
	wdttTraffic.online["ann"] = time.Now().Add(-wdttOnlineFor - time.Second)
	wdttTraffic.online["bob"] = time.Now()
	wdttTraffic.Unlock()
	if online := wdttOnlineEmails(time.Now()); !reflect.DeepEqual(online, []string{"bob"}) {
		t.Fatalf("online = %v, want only bob", online)
	}
}

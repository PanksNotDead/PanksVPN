package service

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"

	"github.com/mhsanaei/3x-ui/v3/internal/config"
)

// MirrorService keeps the subscription addresses of the owner's other servers. Every server
// announces the rest, so no one of them is the main one and clients survive losing any.
type MirrorService struct{}

const maxMirrors = 31

var mirrorsMu sync.RWMutex

func mirrorsFile() string { return filepath.Join(config.GetDBFolderPath(), "panks-mirrors.json") }

func normalizeMirrors(list []string) ([]string, error) {
	out := []string{}
	seen := map[string]bool{}
	for _, raw := range list {
		raw = strings.TrimSpace(raw)
		if raw == "" {
			continue
		}
		u, err := url.Parse(raw)
		if err != nil || u.Scheme != "https" || u.Host == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" || strings.ContainsAny(raw, ", ") {
			return nil, fmt.Errorf("mirror must be a plain https address: %q", raw)
		}
		value := strings.TrimRight(u.String(), "/") + "/"
		if !seen[value] {
			seen[value] = true
			out = append(out, value)
		}
	}
	if len(out) > maxMirrors {
		return nil, errors.New("too many mirrors")
	}
	return out, nil
}

func (s *MirrorService) Get() []string {
	mirrorsMu.RLock()
	defer mirrorsMu.RUnlock()
	list := []string{}
	if raw, err := os.ReadFile(mirrorsFile()); err == nil {
		_ = json.Unmarshal(raw, &list)
	}
	return list
}

func (s *MirrorService) Set(list []string) error {
	clean, err := normalizeMirrors(list)
	if err != nil {
		return err
	}
	raw, err := json.Marshal(clean)
	if err != nil {
		return err
	}
	mirrorsMu.Lock()
	defer mirrorsMu.Unlock()
	tmp := mirrorsFile() + ".tmp"
	if err := os.WriteFile(tmp, raw, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, mirrorsFile())
}

// Header is the X-Panks-Mirrors value for one subscription.
func (s *MirrorService) Header(subID string) string {
	list := s.Get()
	for i := range list {
		list[i] += url.PathEscape(subID)
	}
	return strings.Join(list, ", ")
}

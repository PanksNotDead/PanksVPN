package service

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/mhsanaei/3x-ui/v3/internal/database"
	"github.com/mhsanaei/3x-ui/v3/internal/database/model"
)

// WDTT runs beside the panel as wdtt.service. The panel manages its accesses over the
// root-only admin socket and puts each one into its client's subscription.
var (
	wdttSocket = "/run/wdtt/admin.sock"
	wdttDB     = "/etc/wdtt/passwords.json"
	wdttMu     sync.Mutex
)

const (
	wdttScheme      = "wdtt://"
	wdttLabelPrefix = "3x:"
	// The server purges expired rows; a managed access outlives its expiry so a renewal can revive it.
	wdttRetention = 365 * 24 * time.Hour
)

var ErrWdttMissing = errors.New("WDTT is not installed on this server")

type WdttService struct{ clientService ClientService }

type wdttAccess struct {
	Password  string `json:"password"`
	Label     string `json:"label"`
	Ports     string `json:"ports"`
	Status    string `json:"status"`
	ExpiresAt int64  `json:"expires_at"`
	DownBytes int64  `json:"down_bytes"`
	UpBytes   int64  `json:"up_bytes"`
	LastSeen  int64  `json:"device_last_seen"`
}

type wdttResponse struct {
	OK       bool         `json:"ok"`
	Message  string       `json:"message"`
	Access   *wdttAccess  `json:"password"`
	Accesses []wdttAccess `json:"passwords"`
	Server   *struct {
		Host              string `json:"effective_public_ip"`
		Ports             string `json:"default_ports"`
		Version           string `json:"wdtt_plus_version"`
		ActiveConnections int    `json:"active_connections"`
	} `json:"server"`
}

// WdttClient is one panel client that has a WDTT access.
type WdttClient struct {
	Email      string `json:"email"`
	Link       string `json:"link"`
	Status     string `json:"status"`
	ExpiryTime int64  `json:"expiryTime"`
	Down       int64  `json:"down"`
	Up         int64  `json:"up"`
	LastSeen   int64  `json:"lastSeen"`
}

// WdttStatus describes the WDTT server next to this panel.
type WdttStatus struct {
	Installed         bool         `json:"installed"`
	Running           bool         `json:"running"`
	Host              string       `json:"host"`
	Ports             string       `json:"ports"`
	Version           string       `json:"version"`
	ActiveConnections int          `json:"activeConnections"`
	Clients           []WdttClient `json:"clients"`
}

// wdttLabel identifies a client without its name: WDTT shortens labels and drops some characters.
func wdttLabel(email string) string {
	sum := sha256.Sum256([]byte(strings.ToLower(email)))
	return wdttLabelPrefix + hex.EncodeToString(sum[:12])
}

func wdttCall(args ...string) (*wdttResponse, error) {
	raw, err := os.ReadFile(wdttDB)
	if err != nil {
		return nil, ErrWdttMissing
	}
	var stored struct {
		MainPassword string `json:"main_password"`
	}
	if err := json.Unmarshal(raw, &stored); err != nil || stored.MainPassword == "" {
		return nil, errors.New("cannot read the WDTT settings")
	}
	conn, err := net.DialTimeout("unix", wdttSocket, 3*time.Second)
	if err != nil {
		return nil, errors.New("WDTT is not running")
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(30 * time.Second))
	request := map[string]any{"main_password": stored.MainPassword, "args": args}
	if err := json.NewEncoder(conn).Encode(request); err != nil {
		return nil, err
	}
	var response wdttResponse
	if err := json.NewDecoder(io.LimitReader(conn, 16<<20)).Decode(&response); err != nil {
		return nil, err
	}
	if !response.OK {
		return nil, fmt.Errorf("WDTT: %s", response.Message)
	}
	return &response, nil
}

func wdttLink(host, fallbackPorts string, access *wdttAccess) (string, error) {
	ports := strings.Split(access.Ports, ",")
	if len(ports) != 3 {
		ports = strings.Split(fallbackPorts, ",")
	}
	if host == "" || len(ports) != 3 || access.Password == "" {
		return "", errors.New("WDTT has no public address yet")
	}
	q := func(v string) string { return strings.ReplaceAll(url.QueryEscape(strings.TrimSpace(v)), "+", "%20") }
	return wdttScheme + "connect?v=1&host=" + q(host) + "&dtls=" + q(ports[0]) + "&wg=" + q(ports[1]) +
		"&local=" + q(ports[2]) + "&password=" + q(access.Password) + "&hashes=&name=" + q("WDTT "+host), nil
}

func wdttManaged(list []wdttAccess) map[string]*wdttAccess {
	out := make(map[string]*wdttAccess)
	for i := range list {
		if strings.HasPrefix(list[i].Label, wdttLabelPrefix) {
			out[list[i].Label] = &list[i]
		}
	}
	return out
}

func (s *WdttService) Status() (*WdttStatus, error) {
	status := &WdttStatus{Clients: []WdttClient{}}
	if _, err := os.Stat(wdttDB); err != nil {
		return status, nil
	}
	status.Installed = true
	list, err := wdttCall("list")
	if err != nil {
		return status, nil
	}
	status.Running = true
	if list.Server != nil {
		status.Host, status.Ports = list.Server.Host, list.Server.Ports
		status.Version, status.ActiveConnections = list.Server.Version, list.Server.ActiveConnections
	}
	managed := wdttManaged(list.Accesses)
	var records []model.ClientRecord
	if err := database.GetDB().Order("email ASC").Find(&records).Error; err != nil {
		return nil, err
	}
	for i := range records {
		access := managed[wdttLabel(records[i].Email)]
		if access == nil {
			continue
		}
		link, _ := wdttLink(status.Host, status.Ports, access)
		status.Clients = append(status.Clients, WdttClient{
			Email: records[i].Email, Link: link, Status: access.Status, ExpiryTime: records[i].ExpiryTime,
			Down: access.DownBytes, Up: access.UpBytes, LastSeen: access.LastSeen,
		})
	}
	return status, nil
}

// Create gives a panel client a WDTT access and returns its link. Repeating it returns the same one.
func (s *WdttService) Create(email string) (string, error) {
	wdttMu.Lock()
	defer wdttMu.Unlock()
	rec, err := s.clientService.GetRecordByEmail(nil, strings.TrimSpace(email))
	if err != nil {
		return "", err
	}
	list, err := wdttCall("list")
	if err != nil {
		return "", err
	}
	if list.Server == nil {
		return "", errors.New("WDTT returned no server information")
	}
	access := wdttManaged(list.Accesses)[wdttLabel(rec.Email)]
	if access == nil {
		created, err := wdttCall("create", "--label", wdttLabel(rec.Email), "--expires-at", "0")
		if err != nil {
			return "", err
		}
		access = created.Access
		if access == nil {
			return "", errors.New("WDTT returned no access")
		}
	}
	if err := wdttApply(rec, access); err != nil {
		return "", err
	}
	link, err := wdttLink(list.Server.Host, list.Server.Ports, access)
	if err != nil {
		return "", err
	}
	return link, s.replaceLink(rec.Id, list.Server.Host, link)
}

// replaceLink swaps this server's own WDTT row and leaves links of other servers alone.
func (s *WdttService) replaceLink(clientID int, host, link string) error {
	rows, err := s.clientService.GetExternalLinksForRecord(clientID)
	if err != nil {
		return err
	}
	inputs := make([]ExternalLinkInput, 0, len(rows)+1)
	remark := "WDTT " + host
	for _, row := range rows {
		if strings.HasPrefix(row.Value, wdttScheme) && strings.EqualFold(wdttHost(row.Value), host) {
			// The name given by the admin app survives a new link.
			if strings.TrimSpace(row.Remark) != "" {
				remark = row.Remark
			}
			continue
		}
		inputs = append(inputs, ExternalLinkInput{Kind: row.Kind, Value: row.Value, Remark: row.Remark, Enable: row.Enable, ExpiryTime: row.ExpiryTime, NamePrefix: row.NamePrefix})
	}
	if link != "" {
		inputs = append(inputs, ExternalLinkInput{Kind: model.ExternalLinkKindLink, Value: link, Remark: remark})
	}
	return s.clientService.SetExternalLinksForRecord(clientID, inputs)
}

func wdttHost(link string) string {
	u, err := url.Parse(link)
	if err != nil {
		return ""
	}
	return u.Query().Get("host")
}

func (s *WdttService) Delete(email string) error {
	wdttMu.Lock()
	defer wdttMu.Unlock()
	list, err := wdttCall("list")
	if err != nil {
		return err
	}
	if access := wdttManaged(list.Accesses)[wdttLabel(strings.TrimSpace(email))]; access != nil {
		if _, err := wdttCall("delete", "--password", access.Password); err != nil {
			return err
		}
	}
	rec, err := s.clientService.GetRecordByEmail(nil, strings.TrimSpace(email))
	if err != nil || list.Server == nil {
		return err
	}
	return s.replaceLink(rec.Id, list.Server.Host, "")
}

// wdttPlan compares a client with its access: the panel decides who may connect and until when.
func wdttPlan(enable bool, expiryMs int64, access *wdttAccess, now time.Time) [][]string {
	// A negative panel expiry is "N days from the first use": unlimited until the panel fixes a date.
	expires := max(expiryMs/1000, 0)
	allowed := enable && (expires == 0 || expires > now.Unix())
	active := access.Status != "deactivated"
	var plan [][]string
	if allowed && access.ExpiresAt != expires {
		purge := int64(0)
		if expires > 0 {
			purge = expires + int64(wdttRetention/time.Second)
		}
		plan = append(plan, []string{"set-expiry", "--password", access.Password, "--expires-at", strconv.FormatInt(expires, 10), "--purge-after", strconv.FormatInt(purge, 10)})
	}
	if allowed && !active {
		plan = append(plan, []string{"activate", "--password", access.Password})
	}
	if !allowed && active {
		plan = append(plan, []string{"deactivate", "--password", access.Password})
	}
	return plan
}

func wdttApply(rec *model.ClientRecord, access *wdttAccess) error {
	for _, args := range wdttPlan(rec.Enable, rec.ExpiryTime, access, time.Now()) {
		if _, err := wdttCall(args...); err != nil {
			return err
		}
	}
	return nil
}

// Sync carries renewals, switch-offs and deletions made in the panel over to WDTT.
func (s *WdttService) Sync() error {
	if _, err := os.Stat(wdttDB); err != nil {
		return nil
	}
	wdttMu.Lock()
	defer wdttMu.Unlock()
	list, err := wdttCall("list")
	if err != nil {
		return err
	}
	managed := wdttManaged(list.Accesses)
	if len(managed) == 0 {
		return nil
	}
	var records []model.ClientRecord
	if err := database.GetDB().Find(&records).Error; err != nil {
		return err
	}
	var problems []error
	for i := range records {
		label := wdttLabel(records[i].Email)
		if access := managed[label]; access != nil {
			delete(managed, label)
			problems = append(problems, wdttApply(&records[i], access))
		}
	}
	for _, orphan := range managed {
		_, err := wdttCall("delete", "--password", orphan.Password)
		problems = append(problems, err)
	}
	return errors.Join(problems...)
}
